package io.screentrace.adapter.spring;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.stmt.*;
import io.screentrace.core.ApplicationGraph;
import io.screentrace.core.ApplicationGraph.*;
import io.screentrace.scanner.ProjectScanner.ProjectInventory;
import io.screentrace.scanner.SafeProjectFiles;
import java.io.IOException;
import java.io.StringReader;
import java.util.*;
import java.util.regex.Pattern;

/**
 * What a page request can answer besides its normal result (ADR 0194): the messages a handler puts
 * in the model or flash attributes on each of its paths, the messages of a caught exception, and
 * the field errors of a rejected binding. Every text is written in the source; which one a real
 * request gets is not decided here, so the report offers them as choices.
 */
final class SpringPageOutcomes {
  private static final ObjectMapper JSON = new ObjectMapper();
  static final String OUTCOMES = "pageOutcomes";
  private static final int MAX_OUTCOMES = 40, MAX_TEXT = 400;
  private static final Set<String> CARRIERS =
      Set.of("addAttribute", "addFlashAttribute", "addObject");
  private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");

  /** One text a path of the handler shows; {@code params} are the request values it depends on. */
  private record Entry(
      Map<String, String> model,
      Map<String, String> fields,
      String when,
      Expression condition,
      boolean main,
      List<String> to) {}

  private final SpringThrownMessages thrown;
  private final Properties messages = new Properties();
  private final Map<String, GraphNode> nodes = new TreeMap<>();
  private final Map<String, List<Relationship>> outgoing = new HashMap<>();
  private final List<ValidationRule> rules;
  private final Map<String, List<Entry>> known = new HashMap<>();

  private SpringPageOutcomes(
      ApplicationGraph graph, ProjectInventory inventory, SpringThrownMessages thrown) {
    this.thrown = thrown;
    this.rules = graph.validationRules();
    graph.nodes().forEach(n -> nodes.put(n.id(), n));
    for (var edge : graph.relationships())
      outgoing.computeIfAbsent(edge.from(), k -> new ArrayList<>()).add(edge);
    // The default bundles only; a translated file says the same thing for another language.
    for (var file : inventory.files()) {
      String name = file.getFileName().toString();
      if (!name.equals("ValidationMessages.properties") && !name.equals("messages.properties"))
        continue;
      try {
        var bundle = new Properties();
        bundle.load(
            new StringReader(
                SafeProjectFiles.readUtf8Limited(
                    inventory.root(), file, SafeProjectFiles.MAX_SOURCE_FILE_BYTES)));
        bundle.forEach(messages::putIfAbsent);
      } catch (IOException | IllegalArgumentException unreadable) {
        // Messages of an unreadable bundle stay as their keys.
      }
    }
  }

  static ApplicationGraph enrich(
      ApplicationGraph graph, ProjectInventory inventory, SpringThrownMessages thrown) {
    var reader = new SpringPageOutcomes(graph, inventory, thrown);
    for (var node : graph.nodes())
      if (node.type() == NodeType.HANDLER) {
        var method = thrown.handler(node);
        if (method != null) reader.known.put(node.id(), reader.outcomes(node, method));
      }
    reader.uncaught(graph);
    for (var node : graph.nodes())
      if (node.type() == NodeType.HANDLER && node.attributes().containsKey("processor"))
        reader.known.put(node.id(), reader.processor(node));
    List<GraphNode> nodes = new ArrayList<>();
    for (var node : graph.nodes()) {
      var found = reader.known.getOrDefault(node.id(), List.of());
      if (found.isEmpty()) {
        nodes.add(node);
        continue;
      }
      List<Map<String, Object>> written = new ArrayList<>();
      for (var entry : found.subList(0, Math.min(found.size(), MAX_OUTCOMES))) {
        Map<String, Object> value = new TreeMap<>();
        if (!entry.model().isEmpty()) value.put("model", entry.model());
        if (!entry.fields().isEmpty()) value.put("fields", entry.fields());
        if (!entry.when().isEmpty()) value.put("when", entry.when());
        if (entry.main()) value.put("main", true);
        value.put("to", entry.to());
        if (!written.contains(value)) written.add(value);
      }
      Map<String, String> attributes = new TreeMap<>(node.attributes());
      try {
        attributes.put(OUTCOMES, JSON.writeValueAsString(written));
      } catch (JsonProcessingException error) {
        throw new IllegalStateException("Cannot serialize page outcomes", error);
      }
      nodes.add(
          new GraphNode(
              node.id(),
              node.type(),
              node.name(),
              attributes,
              node.source(),
              node.confidence(),
              node.evidence(),
              node.audience()));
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

  /**
   * A business exception a handler does not catch is answered by the application's
   * {@code @ExceptionHandler}: that handler's pages, saying the thrown message.
   */
  private void uncaught(ApplicationGraph graph) {
    for (var advice : graph.nodes()) {
      if (advice.type() != NodeType.HANDLER || !advice.attributes().containsKey("exceptionMapping"))
        continue;
      var method = thrown.handler(advice);
      if (method == null || method.getParameters().isEmpty()) continue;
      Set<String> types = new TreeSet<>();
      method
          .getAnnotationByName("ExceptionHandler")
          .ifPresent(
              a ->
                  a.findAll(ClassExpr.class)
                      .forEach(c -> types.add(c.getTypeAsString().replaceFirst("^.*\\.", ""))));
      String key = null;
      for (var call : method.findAll(MethodCallExpr.class))
        if (CARRIERS.contains(call.getNameAsString())
            && call.getArguments().size() == 2
            && call.getArgument(0).isStringLiteralExpr()
            && method.getParameters().stream()
                .anyMatch(
                    p ->
                        types.contains(p.getTypeAsString())
                            && call.getArgument(1)
                                .toString()
                                .equals(p.getNameAsString() + ".getMessage()")))
          key = call.getArgument(0).asStringLiteralExpr().asString();
      if (key == null || !NAME.matcher(key).matches()) continue;
      for (var handler : graph.nodes()) {
        if (handler.type() != NodeType.HANDLER
            || handler.id().equals(advice.id())
            || handler.attributes().containsKey("exceptionMapping")) continue;
        var source = thrown.handler(handler);
        if (source == null || !thrown.answers(method, source)) continue;
        var to = errorPages(advice, handler);
        if (to.isEmpty()) continue;
        List<Entry> entries = new ArrayList<>(known.getOrDefault(handler.id(), List.of()));
        for (String message : thrown.uncaught(source, types))
          entries.add(entry(key, message, "發生 " + String.join("、", types), null, false, to));
        known.put(handler.id(), entries);
      }
    }
  }

  /** The advice's pages for this handler's paths, when it chooses them by the path's prefix. */
  private List<String> errorPages(GraphNode advice, GraphNode handler) {
    Set<String> paths = new TreeSet<>();
    for (var edges : outgoing.values())
      for (var edge : edges)
        if (edge.type() == EdgeType.HANDLED_BY && edge.to().equals(handler.id()))
          paths.add(nodes.get(edge.from()).attributes().getOrDefault("path", ""));
    Set<String> result = new TreeSet<>();
    for (var edge : outgoing.getOrDefault(advice.id(), List.of())) {
      if (edge.type() != EdgeType.RENDERS) continue;
      boolean possible = true;
      for (var proof : edge.evidence())
        if (proof.parser().equals("SpringRequestCondition"))
          try {
            var data = JSON.readTree(proof.detail());
            String prefix = data.path("servletPrefix").asText("");
            boolean negated = data.path("negated").asText("").equals("true");
            if (!prefix.isEmpty() && !paths.isEmpty())
              possible = paths.stream().anyMatch(p -> p.startsWith(prefix) != negated);
          } catch (IOException unreadable) {
            // An unreadable condition decides nothing.
          }
      if (possible) result.add(edge.to());
    }
    return List.copyOf(result);
  }

  private List<Entry> outcomes(GraphNode handler, MethodDeclaration method) {
    if (!Set.of("String", "ModelAndView", "View").contains(method.getTypeAsString()))
      return List.of();
    List<Entry> result = new ArrayList<>();
    var returns =
        method.findAll(ReturnStmt.class).stream()
            .filter(r -> r.findAncestor(LambdaExpr.class).isEmpty())
            .toList();
    for (var statement : returns)
      if (rejectsBinding(statement)) {
        var fields = fieldErrors(handler, method);
        var to = destinations(handler, statement);
        if (!fields.isEmpty() && !to.isEmpty())
          result.add(new Entry(Map.of(), fields, "輸入檢核未通過", null, false, to));
      }
    for (var call : method.findAll(MethodCallExpr.class)) {
      if (!CARRIERS.contains(call.getNameAsString())
          || call.getArguments().size() != 2
          || !call.getArgument(0).isStringLiteralExpr()
          || call.findAncestor(LambdaExpr.class).isPresent()) continue;
      String key = call.getArgument(0).asStringLiteralExpr().asString();
      if (!NAME.matcher(key).matches()) continue;
      var use = following(call, returns);
      if (use == null) continue;
      var to = destinations(handler, use);
      if (to.isEmpty()) continue;
      Node limit = use.getParentNode().orElse(method);
      var guard = call.findAncestor(IfStmt.class).orElse(null);
      var caught = call.findAncestor(CatchClause.class).orElse(null);
      boolean plain =
          (guard == null || !limit.isAncestorOf(guard) && !unconditionalBefore(guard, use))
              && caught == null
              && use.findAncestor(IfStmt.class).isEmpty()
              && use.findAncestor(CatchClause.class).isEmpty();
      String when =
          caught != null
              ? "發生 " + caught.getParameter().getTypeAsString()
              : guard == null ? "" : guard.getCondition().toString();
      Expression value = unwrap(call.getArgument(1));
      if (value.isConditionalExpr()) {
        var choice = value.asConditionalExpr();
        String yes = text(choice.getThenExpr()), no = text(choice.getElseExpr());
        String condition = choice.getCondition().toString();
        if (yes != null) result.add(entry(key, yes, condition, choice.getCondition(), false, to));
        if (no != null) result.add(entry(key, no, "!(" + condition + ")", null, false, to));
        continue;
      }
      if (caught != null && thrown.usesMessage(value, caught)) {
        for (String message : thrown.messages(caught, method))
          result.add(entry(key, message, when, null, false, to));
        continue;
      }
      String text = text(value);
      if (text != null)
        result.add(entry(key, text, when, guard == null ? null : guard.getCondition(), plain, to));
    }
    return result;
  }

  private static boolean unconditionalBefore(IfStmt guard, ReturnStmt use) {
    // A guard around both the message and its return belongs to the path, not to the message.
    return guard.isAncestorOf(use);
  }

  private static Entry entry(
      String key, String text, String when, Expression condition, boolean main, List<String> to) {
    return new Entry(
        Map.of(key, text.length() > MAX_TEXT ? text.substring(0, MAX_TEXT) : text),
        Map.of(),
        when,
        condition,
        main,
        to);
  }

  /** The first return after the statement whose block also holds it. */
  private static ReturnStmt following(MethodCallExpr call, List<ReturnStmt> returns) {
    for (var statement : returns)
      if (statement.getBegin().orElseThrow().isAfter(call.getBegin().orElseThrow())
          && statement.getParentNode().filter(p -> p.isAncestorOf(call)).isPresent())
        return statement;
    return null;
  }

  private static boolean rejectsBinding(ReturnStmt statement) {
    return statement
        .findAncestor(IfStmt.class)
        .filter(i -> i.getThenStmt() == statement || i.getThenStmt().isAncestorOf(statement))
        .filter(
            i ->
                unwrap(i.getCondition()) instanceof MethodCallExpr call
                    && Set.of("hasErrors", "hasFieldErrors").contains(call.getNameAsString()))
        .isPresent();
  }

  /** Written text; a run-time part inside a longer text is shown as an ellipsis. */
  private static String text(Expression expression) {
    String text = SpringThrownMessages.literal(unwrap(expression));
    return text == null || text.isBlank() ? null : text;
  }

  private static Expression unwrap(Expression expression) {
    while (expression.isEnclosedExpr()) expression = expression.asEnclosedExpr().getInner();
    return expression;
  }

  /** The screens this return leads to, by the line its edges were read from. */
  private List<String> destinations(GraphNode handler, ReturnStmt statement) {
    int line = statement.getBegin().orElseThrow().line;
    String file = handler.source().file();
    Set<String> result = new TreeSet<>();
    for (var edge : outgoing.getOrDefault(handler.id(), List.of()))
      if (Set.of(EdgeType.RENDERS, EdgeType.FORWARDS_TO).contains(edge.type())
          && edge.evidence().stream()
              .anyMatch(
                  e ->
                      e.parser().equals("SpringControllerReturns")
                          && e.source().file().equals(file)
                          && e.source().line() == line)) result.add(edge.to());
    return List.copyOf(result);
  }

  /** One message per field a blank form fails, from the validation groups this handler checks. */
  private Map<String, String> fieldErrors(GraphNode handler, MethodDeclaration method) {
    Set<String> groups = new TreeSet<>();
    boolean checked = false;
    // A field that starts with a value of its own is not blank on a form nobody filled in.
    Set<String> filled = new TreeSet<>();
    for (var parameter : method.getParameters())
      for (var annotation : parameter.getAnnotations())
        if (Set.of("Valid", "Validated").contains(annotation.getName().getIdentifier())) {
          checked = true;
          if (parameter.getType().isClassOrInterfaceType()) {
            var types =
                thrown
                    .types()
                    .getOrDefault(
                        parameter.getType().asClassOrInterfaceType().getNameAsString(), List.of());
            if (types.size() == 1) filled.addAll(SpringFormDefaults.initialized(types.get(0)));
          }
          annotation
              .findAll(ClassExpr.class)
              .forEach(c -> groups.add(c.getTypeAsString().replaceFirst("^.*\\.", "")));
        }
    if (!checked) return Map.of();
    Set<String> endpoints = new TreeSet<>();
    for (var edges : outgoing.values())
      for (var edge : edges)
        if (edge.type() == EdgeType.HANDLED_BY && edge.to().equals(handler.id()))
          endpoints.add(edge.from());
    Map<String, String> required = new TreeMap<>(),
        shape = new TreeMap<>(),
        other = new TreeMap<>();
    for (var rule : rules) {
      String ids = rule.parameters().getOrDefault("endpointIds", "");
      if (endpoints.stream().noneMatch(ids::contains)) continue;
      String own = rule.parameters().getOrDefault("groups", "");
      // The rule names only endpoints that check its groups, unless the groups could not be read.
      boolean applies =
          rule.evidence().stream().noneMatch(e -> e.resolution() == ResolutionStatus.UNRESOLVED)
              || (groups.isEmpty()
                  ? own.isEmpty()
                  : groups.stream()
                      .anyMatch(
                          g -> Pattern.compile("\\b" + g + "\\.class\\b").matcher(own).find()));
      String message = message(rule.message());
      if (!applies || message == null) continue;
      boolean blank =
          Set.of("NotBlank", "NotEmpty", "NotNull")
              .contains(rule.parameters().getOrDefault("constraint", ""));
      for (String field : rule.fields())
        if (NAME.matcher(field.replace(".", "_")).matches())
          (filled.contains(field) ? other : blank ? required : refusesBlank(rule) ? shape : other)
              .putIfAbsent(field, message);
    }
    shape.forEach(required::putIfAbsent);
    return required.isEmpty() ? other : required;
  }

  /**
   * Whether a rule about the shape of a text also turns away the empty text a blank field sends.
   */
  private static boolean refusesBlank(ValidationRule rule) {
    String constraint = rule.parameters().getOrDefault("constraint", "");
    if (Set.of("Size", "Length").contains(constraint))
      return rule.parameters().getOrDefault("min", "0").matches("[1-9][0-9]*");
    String written = rule.parameters().get("regexp");
    if (!constraint.equals("Pattern") || written == null || written.length() > 300) return false;
    try {
      return !Pattern.compile(written).matcher("").matches();
    } catch (java.util.regex.PatternSyntaxException unusable) {
      return false;
    }
  }

  private String message(String written) {
    if (written == null || written.isBlank()) return null;
    String text = written;
    if (text.startsWith("{") && text.endsWith("}"))
      text = messages.getProperty(text.substring(1, text.length() - 1));
    return text == null || text.isBlank() ? null : text;
  }

  /**
   * Security filters answer with a redirect (`/login?error=…`); what that page then says is one of
   * the outcomes of its own handler whose condition reads the query value.
   */
  private List<Entry> processor(GraphNode handler) {
    List<Entry> result = new ArrayList<>();
    boolean login = "authentication".equals(handler.attributes().get("processor"));
    String url = handler.attributes().get(login ? "failureUrl" : "successUrl");
    if (url == null || !url.contains("?")) return result;
    String path = url.substring(0, url.indexOf('?'));
    Map<String, String> query = new TreeMap<>();
    for (String pair : url.substring(url.indexOf('?') + 1).split("&")) {
      String[] parts = pair.split("=", 2);
      query.put(parts[0], parts.length > 1 ? parts[1] : "");
    }
    for (var endpoint : nodes.values())
      if (endpoint.type() == NodeType.ENDPOINT
          && path.equals(endpoint.attributes().get("path"))
          && !"POST".equals(endpoint.attributes().get("httpMethod")))
        for (var edge : outgoing.getOrDefault(endpoint.id(), List.of()))
          if (edge.type() == EdgeType.HANDLED_BY && nodes.containsKey(edge.to())) {
            var page = nodes.get(edge.to());
            var method = thrown.handler(page);
            if (method == null) continue;
            for (var entry : known.getOrDefault(edge.to(), List.of()))
              if (reads(entry.condition(), method, query))
                result.add(new Entry(entry.model(), entry.fields(), "", null, !login, entry.to()));
          }
    return result;
  }

  /** Whether the condition can hold for this query; a value unknown here is marked {@code …}. */
  private static boolean reads(
      Expression condition, MethodDeclaration method, Map<String, String> query) {
    if (condition == null) return false;
    for (var parameter : method.getParameters()) {
      String name = requestName(parameter);
      if (!query.containsKey(name)) continue;
      String variable = parameter.getNameAsString(), text = condition.toString();
      if (text.equals(variable + " != null")) return true;
      var literal =
          java.util.regex.Pattern.compile(
                  "^(?:\"([^\"]*)\"\\.equals\\("
                      + Pattern.quote(variable)
                      + "\\)|"
                      + Pattern.quote(variable)
                      + "\\.equals\\(\"([^\"]*)\"\\))$")
              .matcher(text);
      if (literal.matches()) {
        String value = literal.group(1) != null ? literal.group(1) : literal.group(2);
        return query.get(name).equals("…") || query.get(name).equals(value);
      }
    }
    return false;
  }

  private static String requestName(Parameter parameter) {
    for (AnnotationExpr annotation : ((NodeWithAnnotations<?>) parameter).getAnnotations())
      if (annotation.getName().getIdentifier().equals("RequestParam")) {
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
}
