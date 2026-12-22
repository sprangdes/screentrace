package io.screentrace.adapter.spring;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import io.screentrace.core.ApplicationGraph;
import io.screentrace.core.ApplicationGraph.*;
import java.util.*;

/**
 * What a handler that writes a JSON body can reply (ADR 0192): one outcome per return, read from
 * the source. Literals, factory methods and constructors keep their written values; anything only
 * known at run time is a sample of the declared type, and request values are named in braces so the
 * report can show the value of the simulated request. No target code runs.
 */
final class SpringResponses {
  private static final ObjectMapper JSON = new ObjectMapper();
  static final String OUTCOMES = "responseOutcomes";
  private static final int MAX_DEPTH = 4, MAX_OUTCOMES = 12, ROWS = 3;
  private static final Set<String> TEXT = Set.of("String", "CharSequence", "Object");
  private static final Set<String> NUMBERS =
      Set.of(
          "int",
          "long",
          "short",
          "byte",
          "double",
          "float",
          "Integer",
          "Long",
          "Short",
          "Double",
          "Float",
          "BigDecimal",
          "BigInteger",
          "Number");
  private static final Set<String> DATES =
      Set.of("Date", "LocalDate", "LocalDateTime", "Timestamp", "Instant", "Calendar");
  private static final Set<String> LISTS =
      Set.of("List", "Collection", "Set", "Iterable", "ArrayList", "SortedSet");

  private final SpringThrownMessages thrown;
  private final Map<String, List<TypeDeclaration<?>>> types;

  private SpringResponses(SpringThrownMessages thrown) {
    this.thrown = thrown;
    this.types = thrown.types();
  }

  static ApplicationGraph enrich(ApplicationGraph graph, SpringThrownMessages thrown) {
    var responses = new SpringResponses(thrown);
    List<GraphNode> nodes = new ArrayList<>();
    for (var node : graph.nodes()) {
      var method = node.type() == NodeType.HANDLER ? thrown.handler(node) : null;
      var outcomes = method == null ? List.<Map<String, Object>>of() : responses.outcomes(method);
      if (outcomes.isEmpty()) {
        nodes.add(node);
        continue;
      }
      Map<String, String> attributes = new TreeMap<>(node.attributes());
      try {
        attributes.put(OUTCOMES, JSON.writeValueAsString(outcomes));
      } catch (JsonProcessingException error) {
        throw new IllegalStateException("Cannot serialize response outcomes", error);
      }
      nodes.add(
          new GraphNode(
              node.id(),
              node.type(),
              node.name(),
              attributes,
              node.source(),
              node.confidence(),
              node.evidence()));
    }
    return new ApplicationGraph(
        graph.application(),
        nodes,
        graph.relationships(),
        graph.diagnostics(),
        graph.apiContracts(),
        graph.schemaVersion(),
        graph.behaviors(),
        graph.validationRules());
  }

  private List<Map<String, Object>> outcomes(MethodDeclaration method) {
    var owner = method.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
    if (owner == null || method.getType().isVoidType()) return List.of();
    boolean body =
        annotated(method, "ResponseBody")
            || annotated(owner, "ResponseBody")
            || annotated(owner, "RestController")
            || method.getTypeAsString().startsWith("ResponseEntity");
    if (!body) return List.of();
    List<Map<String, Object>> result = new ArrayList<>();
    for (var statement : method.findAll(ReturnStmt.class)) {
      if (statement.findAncestor(LambdaExpr.class).isPresent()
          || statement.getExpression().isEmpty()) continue;
      boolean plain =
          statement.findAncestor(IfStmt.class).isEmpty()
              && statement.findAncestor(CatchClause.class).isEmpty()
              && statement.findAncestor(SwitchEntry.class).isEmpty();
      expand(statement.getExpression().get(), statement, method, plain, "", result);
    }
    if (result.isEmpty() || result.size() > MAX_OUTCOMES)
      return result.isEmpty() ? result : result.subList(0, MAX_OUTCOMES);
    // `flag ? fail : ok`: neither side is the unconditional reply; the one the source itself marks
    // as success is what the request does normally.
    if (result.stream().noneMatch(o -> o.containsKey("main"))) {
      var success =
          result.stream()
              .filter(
                  o ->
                      o.get("value") instanceof Map<?, ?> v
                          && Boolean.TRUE.equals(v.get("success")))
              .toList();
      if (success.size() == 1) success.get(0).put("main", true);
    }
    return result;
  }

  private void expand(
      Expression expression,
      ReturnStmt statement,
      MethodDeclaration method,
      boolean plain,
      String when,
      List<Map<String, Object>> result) {
    while (expression.isEnclosedExpr()) expression = expression.asEnclosedExpr().getInner();
    if (expression.isConditionalExpr()) {
      var choice = expression.asConditionalExpr();
      expand(
          choice.getThenExpr(), statement, method, false, choice.getCondition().toString(), result);
      expand(
          choice.getElseExpr(),
          statement,
          method,
          false,
          "!(" + choice.getCondition() + ")",
          result);
      return;
    }
    if (expression.isNameExpr() && filled(expression.asNameExpr(), statement, method, result))
      return;
    // A caught exception's message is one of the messages its try block can throw.
    var caught = statement.findAncestor(CatchClause.class);
    List<String> messages =
        caught.isPresent() && thrown.usesMessage(expression, caught.get())
            ? thrown.messages(caught.get(), method)
            : List.of();
    String condition =
        !when.isEmpty()
            ? when
            : caught
                .map(c -> "發生 " + c.getParameter().getTypeAsString())
                .orElseGet(
                    () ->
                        statement
                            .findAncestor(IfStmt.class)
                            .map(i -> i.getCondition().toString())
                            .orElse(""));
    if (messages.isEmpty()) {
      add(value(expression, method, Map.of(), 0), plain, condition, result);
      return;
    }
    for (String message : messages)
      add(
          value(expression, method, Map.of(thrown.name(caught.get()), message), 0),
          false,
          condition,
          result);
  }

  /** One write into a reply that is filled step by step: `r.put("k", v)` or `r.setK(v)`. */
  private record Write(String key, Expression value, MethodCallExpr call) {}

  /**
   * `Map r = new HashMap(); if (…) { r.put(…) } else { r.put(…) } return r;`: one outcome per branch
   * that writes into the reply. Returns false when the reply is not filled in branches.
   */
  private boolean filled(
      NameExpr name, ReturnStmt statement, MethodDeclaration method, List<Map<String, Object>> result) {
    var declared = reply(name.getNameAsString(), method);
    if (declared == null) return false;
    var writes = writes(name, method);
    List<BlockStmt> branches = new ArrayList<>();
    for (var write : writes) {
      var block = write.call().findAncestor(BlockStmt.class).orElse(null);
      if (block != null && !block.isAncestorOf(name) && !branches.contains(block))
        branches.add(block);
    }
    branches.removeIf(b -> branches.stream().anyMatch(b::isAncestorOf));
    if (branches.isEmpty()) return false;
    boolean open = false;
    for (var block : branches) {
      var caught = block.getParentNode().filter(CatchClause.class::isInstance);
      var choice =
          block.getParentNode().filter(IfStmt.class::isInstance).map(IfStmt.class::cast);
      if (choice.isPresent() && choice.get().getElseStmt().isEmpty()) open = true;
      String when =
          caught
              .map(c -> "發生 " + ((CatchClause) c).getParameter().getTypeAsString())
              .orElseGet(
                  () ->
                      choice
                          .map(
                              i ->
                                  i.getThenStmt() == block
                                      ? i.getCondition().toString()
                                      : "!(" + i.getCondition() + ")")
                          .orElse(""));
      List<String> messages =
          caught.isPresent()
                  && writes.stream()
                      .anyMatch(
                          w ->
                              block.isAncestorOf(w.call())
                                  && thrown.usesMessage(w.value(), (CatchClause) caught.get()))
              ? thrown.messages((CatchClause) caught.get(), method)
              : List.of();
      if (messages.isEmpty())
        add(assembled(name, declared, method, Map.of(), 0, block), false, when, result);
      for (String message : messages)
        add(
            assembled(
                name,
                declared,
                method,
                Map.of(thrown.name((CatchClause) caught.get()), message),
                0,
                block),
            false,
            when,
            result);
    }
    if (open)
      add(
          assembled(name, declared, method, Map.of(), 0, null),
          statement.findAncestor(IfStmt.class).isEmpty()
              && statement.findAncestor(CatchClause.class).isEmpty(),
          "",
          result);
    return true;
  }

  /** The local a method fills and returns: a map, or an object it creates itself. */
  private static VariableDeclarator reply(String name, CallableDeclaration<?> method) {
    var local =
        method.findAll(VariableDeclarator.class).stream()
            .filter(v -> v.getNameAsString().equals(name))
            .toList();
    return local.size() == 1
            && local.get(0).getInitializer().filter(Expression::isObjectCreationExpr).isPresent()
        ? local.get(0)
        : null;
  }

  private static List<Write> writes(NameExpr name, CallableDeclaration<?> method) {
    List<Write> result = new ArrayList<>();
    for (var call : method.findAll(MethodCallExpr.class)) {
      if (call.getScope().filter(s -> s.toString().equals(name.getNameAsString())).isEmpty()
          || !before(call, name)) continue;
      if (call.getNameAsString().equals("put")
          && call.getArguments().size() == 2
          && call.getArgument(0).isStringLiteralExpr())
        result.add(
            new Write(
                call.getArgument(0).asStringLiteralExpr().asString(), call.getArgument(1), call));
      else if (call.getNameAsString().matches("set[A-Z]\\w*") && call.getArguments().size() == 1) {
        String property = call.getNameAsString().substring(3);
        result.add(
            new Write(
                Character.toLowerCase(property.charAt(0)) + property.substring(1),
                call.getArgument(0),
                call));
      }
    }
    return result;
  }

  private static boolean before(
      com.github.javaparser.ast.Node first, com.github.javaparser.ast.Node second) {
    return first.getBegin().isPresent()
        && second.getBegin().isPresent()
        && first.getBegin().get().isBefore(second.getBegin().get());
  }

  /** The reply as filled on one path: the writes around the return and those of `branch`. */
  private Object assembled(
      NameExpr name,
      VariableDeclarator declared,
      CallableDeclaration<?> method,
      Map<String, ?> bound,
      int depth,
      BlockStmt branch) {
    Map<String, Object> known = new LinkedHashMap<>();
    var creation = declared.getInitializer().orElseThrow().asObjectCreationExpr();
    String type = creation.getType().getNameAsString();
    for (var write : writes(name, method)) {
      var block = write.call().findAncestor(BlockStmt.class).orElse(null);
      if (block != null
          && (block.isAncestorOf(name)
              || branch != null && (block == branch || block.isAncestorOf(branch))))
        known.put(write.key(), value(write.value(), method, bound, depth + 1));
    }
    if (type.endsWith("Map")) return known;
    return construct(
        type, arguments(creation.getArguments(), method, bound, depth), known, depth);
  }

  private static void add(
      Object value, boolean main, String when, List<Map<String, Object>> result) {
    Map<String, Object> outcome = new LinkedHashMap<>();
    if (main) outcome.put("main", true);
    outcome.put("value", value);
    if (!when.isEmpty()) outcome.put("when", when);
    if (!result.contains(outcome)) result.add(outcome);
  }

  /** The written value of an expression, or a sample of its declared type. */
  private Object value(
      Expression expression, CallableDeclaration<?> method, Map<String, ?> bound, int depth) {
    while (expression.isEnclosedExpr()) expression = expression.asEnclosedExpr().getInner();
    if (depth > MAX_DEPTH + 2) return "示例";
    if (expression.isStringLiteralExpr()) return expression.asStringLiteralExpr().asString();
    if (expression.isBooleanLiteralExpr()) return expression.asBooleanLiteralExpr().getValue();
    if (expression.isIntegerLiteralExpr())
      return expression.asIntegerLiteralExpr().asNumber().longValue();
    if (expression.isNullLiteralExpr()) return null;
    if (expression.isCastExpr())
      return value(expression.asCastExpr().getExpression(), method, bound, depth);
    if (expression.isBinaryExpr()
        && expression.asBinaryExpr().getOperator() == BinaryExpr.Operator.PLUS) {
      var plus = expression.asBinaryExpr();
      Object left = value(plus.getLeft(), method, bound, depth + 1),
          right = value(plus.getRight(), method, bound, depth + 1);
      return text(left) + text(right);
    }
    if (expression.isNameExpr()) {
      String name = expression.asNameExpr().getNameAsString();
      if (bound.containsKey(name)) return bound.get(name);
      for (var parameter : method.getParameters())
        if (parameter.getNameAsString().equals(name))
          return TEXT.contains(parameter.getTypeAsString())
                  || NUMBERS.contains(parameter.getTypeAsString())
              ? "{" + requestName(parameter) + "}"
              : sample(parameter.getType(), name, depth + 1, 1);
      var local =
          method.findAll(VariableDeclarator.class).stream()
              .filter(v -> v.getNameAsString().equals(name))
              .toList();
      if (local.size() == 1) {
        var declared = local.get(0);
        if (reply(name, method) != null && depth < MAX_DEPTH)
          return assembled(expression.asNameExpr(), declared, method, bound, depth, null);
        if (declared.getInitializer().isPresent()
            && !declared.getInitializer().get().isMethodCallExpr()
            && !declared.getInitializer().get().isObjectCreationExpr())
          return value(declared.getInitializer().get(), method, bound, depth + 1);
        return sample(declared.getType(), name, depth + 1, 1);
      }
      return "示例";
    }
    if (expression.isObjectCreationExpr()) {
      var creation = expression.asObjectCreationExpr();
      String name = creation.getType().getNameAsString();
      if (name.equals("ResponseEntity") && !creation.getArguments().isEmpty())
        return value(creation.getArgument(0), method, bound, depth + 1);
      return construct(
          name, arguments(creation.getArguments(), method, bound, depth), Map.of(), depth);
    }
    if (expression.isMethodCallExpr()) {
      var call = expression.asMethodCallExpr();
      String name = call.getNameAsString();
      if (name.equals("getMessage")
          && call.getScope().filter(Expression::isNameExpr).isPresent()
          && bound.containsKey(call.getScope().get().toString()))
        return bound.get(call.getScope().get().toString());
      if (Set.of("ok", "body").contains(name)
          && call.getArguments().size() == 1
          && call.getScope().filter(s -> s.toString().startsWith("ResponseEntity")).isPresent())
        return value(call.getArgument(0), method, bound, depth + 1);
      var target = thrown.resolve(call, method);
      if (target == null) return "示例";
      // A factory (`Result.ok(…)`) says what the reply contains.
      if (depth < MAX_DEPTH) {
        var returns = target.findAll(ReturnStmt.class);
        if (returns.size() == 1
            && returns.get(0).getExpression().isPresent()
            && (target.isStatic() || builds(returns.get(0).getExpression().get(), target))) {
          Map<String, Object> arguments = new HashMap<>();
          var values = arguments(call.getArguments(), method, bound, depth);
          for (int i = 0; i < target.getParameters().size() && i < values.size(); i++)
            arguments.put(target.getParameter(i).getNameAsString(), values.get(i));
          return value(returns.get(0).getExpression().get(), target, arguments, depth + 1);
        }
      }
      return sample(target.getType(), name, depth + 1, 1);
    }
    return "示例";
  }

  private List<Object> arguments(
      List<Expression> expressions,
      CallableDeclaration<?> method,
      Map<String, ?> bound,
      int depth) {
    List<Object> values = new ArrayList<>();
    for (var e : expressions) values.add(value(e, method, bound, depth + 1));
    return values;
  }

  /** A helper method that only puts its reply together, as a static factory does. */
  private static boolean builds(Expression expression, MethodDeclaration method) {
    return expression.isObjectCreationExpr()
        || expression.isNameExpr()
            && reply(expression.asNameExpr().getNameAsString(), method) != null;
  }

  /** Constructor arguments reach the reply through the fields its getters return. */
  private Object construct(
      String name, List<Object> values, Map<String, Object> written, int depth) {
    var type = unique(name);
    if (type == null) return "示例";
    Map<String, Object> fields = new HashMap<>();
    for (var constructor : type.getConstructors())
      if (constructor.getParameters().size() == values.size())
        for (var assignment : constructor.findAll(AssignExpr.class)) {
          String field = assignment.getTarget().toString().replaceFirst("^this\\.", "");
          for (int i = 0; i < values.size(); i++)
            if (assignment
                .getValue()
                .toString()
                .equals(constructor.getParameter(i).getNameAsString()))
              fields.put(field, values.get(i));
        }
    fields.putAll(written);
    return properties(type, fields, depth, 1);
  }

  private Object properties(
      TypeDeclaration<?> type, Map<String, Object> known, int depth, int row) {
    Map<String, Object> result = new LinkedHashMap<>();
    for (var getter : type.getMethods()) {
      String name = getter.getNameAsString();
      if (!getter.isPublic()
          || getter.isStatic()
          || !getter.getParameters().isEmpty()
          || !name.matches("(?:get|is)[A-Z]\\w*")
          || annotated(getter, "JsonIgnore")) continue;
      String property = name.replaceFirst("^(?:get|is)", "");
      property = Character.toLowerCase(property.charAt(0)) + property.substring(1);
      String field =
          getter.findAll(ReturnStmt.class).stream()
              .flatMap(r -> r.getExpression().stream())
              .map(e -> e.toString().replaceFirst("^this\\.", ""))
              .findFirst()
              .orElse(property);
      result.put(
          property,
          known.containsKey(field)
              ? known.get(field)
              : known.containsKey(property)
                  ? known.get(property)
                  : sample(getter.getType(), property, depth + 1, row));
    }
    return result;
  }

  private Object sample(Type type, String name, int depth, int row) {
    String simple =
        type.isClassOrInterfaceType()
            ? type.asClassOrInterfaceType().getNameAsString()
            : type.asString();
    if (simple.equals("boolean") || simple.equals("Boolean")) return true;
    if (NUMBERS.contains(simple))
      return name.toLowerCase(Locale.ROOT).matches(".*(?:premium|amount|price|fee|total)")
          ? 1000
          : row;
    if (DATES.contains(simple)) return "2026-01-0" + row;
    if (TEXT.contains(simple) || depth > MAX_DEPTH) return "示例 " + row;
    if (type.isArrayType() || LISTS.contains(simple)) {
      Type element =
          type.isArrayType()
              ? type.asArrayType().getComponentType()
              : type.asClassOrInterfaceType()
                  .getTypeArguments()
                  .filter(a -> a.size() == 1)
                  .map(a -> a.get(0))
                  .orElse(new ClassOrInterfaceType(null, "Object"));
      List<Object> rows = new ArrayList<>();
      for (int i = 1; i <= ROWS; i++) rows.add(sample(element, name, depth + 1, i));
      return rows;
    }
    var declared = unique(simple);
    if (declared instanceof EnumDeclaration constants && !constants.getEntries().isEmpty())
      return constants.getEntry(0).getNameAsString();
    return declared == null ? "示例 " + row : properties(declared, Map.of(), depth, row);
  }

  private TypeDeclaration<?> unique(String name) {
    var found = types.getOrDefault(name, List.of());
    return found.size() == 1 ? found.get(0) : null;
  }

  private static String requestName(Parameter parameter) {
    for (var annotation : parameter.getAnnotations())
      if (Set.of("RequestParam", "PathVariable").contains(annotation.getNameAsString())) {
        if (annotation.isSingleMemberAnnotationExpr()
            && annotation.asSingleMemberAnnotationExpr().getMemberValue().isStringLiteralExpr())
          return annotation
              .asSingleMemberAnnotationExpr()
              .getMemberValue()
              .asStringLiteralExpr()
              .asString();
        if (annotation.isNormalAnnotationExpr())
          for (var pair : annotation.asNormalAnnotationExpr().getPairs())
            if (Set.of("value", "name").contains(pair.getNameAsString())
                && pair.getValue().isStringLiteralExpr())
              return pair.getValue().asStringLiteralExpr().asString();
      }
    return parameter.getNameAsString();
  }

  private static String text(Object value) {
    return value == null ? "" : String.valueOf(value);
  }

  private static boolean annotated(
      com.github.javaparser.ast.nodeTypes.NodeWithAnnotations<?> node, String name) {
    return node.getAnnotations().stream().anyMatch(a -> a.getName().getIdentifier().equals(name));
  }
}
