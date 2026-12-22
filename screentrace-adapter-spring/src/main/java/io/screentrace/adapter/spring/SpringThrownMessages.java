package io.screentrace.adapter.spring;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import io.screentrace.core.ApplicationGraph.GraphNode;
import io.screentrace.scanner.ProjectScanner.ProjectInventory;
import java.util.*;

/**
 * The messages a caught business exception can carry (ADR 0193): the literal texts of the {@code
 * throw new …("…")} statements reachable from the try block through the project's own unique
 * implementations. A call that cannot be resolved adds nothing; texts are never made up.
 */
final class SpringThrownMessages {
  private static final int MAX_DEPTH = 5, MAX_MESSAGES = 30;
  private final Map<String, List<TypeDeclaration<?>>> types = new TreeMap<>();
  private final Map<String, List<ClassOrInterfaceDeclaration>> implementations = new TreeMap<>();
  private final Map<TypeDeclaration<?>, String> files = new IdentityHashMap<>();

  SpringThrownMessages(ProjectInventory inventory, ParsedJavaUnits units) {
    for (var file : inventory.javaFiles())
      try {
        String path = inventory.root().relativize(file).toString().replace('\\', '/');
        for (var type : units.parse(file).findAll(TypeDeclaration.class)) {
          TypeDeclaration<?> declared = (TypeDeclaration<?>) type;
          files.put(declared, path);
          types.computeIfAbsent(declared.getNameAsString(), k -> new ArrayList<>()).add(declared);
          if (declared instanceof ClassOrInterfaceDeclaration c && !c.isInterface())
            for (var parent : c.getImplementedTypes())
              implementations
                  .computeIfAbsent(parent.getNameAsString(), k -> new ArrayList<>())
                  .add(c);
        }
      } catch (java.io.IOException | RuntimeException ignored) {
        // An unreadable source contributes no message.
      }
  }

  Map<String, List<TypeDeclaration<?>>> types() {
    return types;
  }

  /** The controller method a handler node stands for, when its class and name identify one. */
  MethodDeclaration handler(GraphNode node) {
    if (node.source() == null) return null;
    for (var type : types.getOrDefault(node.attributes().getOrDefault("class", ""), List.of()))
      if (node.source().file().equals(files.get(type))) {
        var methods = type.getMethodsByName(node.attributes().getOrDefault("method", ""));
        if (methods.size() == 1) return methods.get(0);
        for (var method : methods)
          if (method
              .getRange()
              .filter(
                  r -> r.begin.line <= node.source().line() && node.source().line() <= r.end.line)
              .isPresent()) return method;
      }
    return null;
  }

  String name(CatchClause clause) {
    return clause.getParameter().getNameAsString();
  }

  boolean usesMessage(Node expression, CatchClause clause) {
    String name = name(clause);
    return expression.findAll(MethodCallExpr.class).stream()
        .anyMatch(
            c ->
                c.getNameAsString().equals("getMessage")
                    && c.getScope().filter(s -> s.toString().equals(name)).isPresent());
  }

  List<String> messages(CatchClause clause, CallableDeclaration<?> method) {
    if (!(clause.getParentNode().orElse(null) instanceof TryStmt attempt)) return List.of();
    Set<String> caught = new TreeSet<>();
    var type = clause.getParameter().getType();
    if (type.isUnionType())
      type.asUnionType().getElements().forEach(t -> caught.add(simple(t.asString())));
    else caught.add(simple(type.asString()));
    Set<String> result = new LinkedHashSet<>();
    collect(attempt.getTryBlock(), method, caught, result, new HashSet<>(), 0);
    return List.copyOf(result).subList(0, Math.min(result.size(), MAX_MESSAGES));
  }

  /** Whether an exception handler covers this one: controller advice, or a class it extends. */
  boolean answers(MethodDeclaration advice, MethodDeclaration handler) {
    var from = advice.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
    var type = handler.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
    if (from == null || type == null) return false;
    if (from.getAnnotationByName("ControllerAdvice").isPresent()) return true;
    for (int i = 0; type != null && i < 6; i++) {
      if (type == from) return true;
      var parent =
          type.getExtendedTypes().isEmpty()
              ? List.<TypeDeclaration<?>>of()
              : types.getOrDefault(type.getExtendedTypes(0).getNameAsString(), List.of());
      type =
          parent.size() == 1 && parent.get(0) instanceof ClassOrInterfaceDeclaration c ? c : null;
    }
    return false;
  }

  /** Messages thrown while the handler runs that no `catch` of its own takes. */
  List<String> uncaught(MethodDeclaration handler, Set<String> thrownTypes) {
    Set<String> all = new LinkedHashSet<>();
    if (handler.getBody().isEmpty()) return List.of();
    Set<Node> guarded = Collections.newSetFromMap(new IdentityHashMap<>());
    for (var attempt : handler.findAll(TryStmt.class))
      if (attempt.getCatchClauses().stream()
          .anyMatch(
              c -> {
                var type = c.getParameter().getType();
                Set<String> caught = new TreeSet<>();
                if (type.isUnionType())
                  type.asUnionType().getElements().forEach(t -> caught.add(simple(t.asString())));
                else caught.add(simple(type.asString()));
                return thrownTypes.stream().anyMatch(t -> catches(caught, t));
              })) guarded.add(attempt.getTryBlock());
    for (var statement : handler.getBody().get().findAll(Statement.class)) {
      // Only the outermost simple statements, so each call is read once and in its own place.
      if (statement.isBlockStmt()
          || !(statement.isExpressionStmt() || statement.isReturnStmt() || statement.isThrowStmt()))
        continue;
      boolean own = false;
      for (Node at = statement; at != null && at != handler; at = at.getParentNode().orElse(null))
        own |= guarded.contains(at);
      if (!own) collect(statement, handler, thrownTypes, all, new HashSet<>(), 0);
    }
    return List.copyOf(all).subList(0, Math.min(all.size(), MAX_MESSAGES));
  }

  private void collect(
      Node body,
      CallableDeclaration<?> method,
      Set<String> caught,
      Set<String> result,
      Set<Node> seen,
      int depth) {
    if (depth > MAX_DEPTH || !seen.add(body)) return;
    body.walk(
        Node.TreeTraversal.PREORDER,
        node -> {
          if (node instanceof ThrowStmt thrown
              && thrown.getExpression() instanceof ObjectCreationExpr creation
              && catches(caught, creation.getType().getNameAsString())
              && !creation.getArguments().isEmpty()) {
            String text = literal(creation.getArgument(0));
            if (text != null && !text.isBlank()) result.add(text);
          } else if (node instanceof MethodCallExpr call) {
            var target = resolve(call, method);
            String passed = target == null ? null : rethrown(target, call, caught);
            if (passed != null) result.add(passed);
            if (target != null && target.getBody().isPresent())
              collect(target.getBody().get(), target, caught, result, seen, depth + 1);
          }
        });
  }

  /** `fail("…")`: a helper that throws the text it is given says that text at each of its calls. */
  private String rethrown(MethodDeclaration target, MethodCallExpr call, Set<String> caught) {
    for (var statement : target.findAll(ThrowStmt.class))
      if (statement.getExpression() instanceof ObjectCreationExpr creation
          && catches(caught, creation.getType().getNameAsString())
          && !creation.getArguments().isEmpty()
          && creation.getArgument(0).isNameExpr())
        for (int i = 0; i < target.getParameters().size() && i < call.getArguments().size(); i++)
          if (target.getParameter(i).getNameAsString().equals(creation.getArgument(0).toString())) {
            String text = literal(call.getArgument(i));
            if (text != null && !text.isBlank()) return text;
          }
    return null;
  }

  private boolean catches(Set<String> caught, String thrown) {
    for (int i = 0; i < 6 && thrown != null; i++) {
      if (caught.contains(thrown)) return true;
      var found = types.getOrDefault(thrown, List.of());
      thrown =
          found.size() == 1
                  && found.get(0) instanceof ClassOrInterfaceDeclaration c
                  && !c.getExtendedTypes().isEmpty()
              ? c.getExtendedTypes(0).getNameAsString()
              : null;
    }
    return caught.contains("Exception") || caught.contains("RuntimeException");
  }

  /** Written text; a run-time part inside a longer text is shown as an ellipsis. */
  static String literal(Expression expression) {
    if (expression.isStringLiteralExpr()) return expression.asStringLiteralExpr().asString();
    if (expression.isBinaryExpr()
        && expression.asBinaryExpr().getOperator() == BinaryExpr.Operator.PLUS) {
      String left = literal(expression.asBinaryExpr().getLeft()),
          right = literal(expression.asBinaryExpr().getRight());
      return left == null && right == null
          ? null
          : (left == null ? "…" : left) + (right == null ? "…" : right);
    }
    return null;
  }

  /** The one project method a call runs: an own method, or a field's, local's or class's method. */
  MethodDeclaration resolve(MethodCallExpr call, CallableDeclaration<?> method) {
    var owner = method.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
    if (owner == null) return null;
    ClassOrInterfaceDeclaration target;
    var scope = call.getScope().orElse(null);
    if (scope == null || scope.isThisExpr()) target = owner;
    else if (scope.isNameExpr()
        || scope.isFieldAccessExpr() && scope.asFieldAccessExpr().getScope().isThisExpr()) {
      String name =
          scope.isNameExpr()
              ? scope.asNameExpr().getNameAsString()
              : scope.asFieldAccessExpr().getNameAsString();
      String type = typeOf(name, method, owner);
      target = type == null ? null : implementation(type);
    } else return null;
    for (int i = 0; target != null && i < 6; i++) {
      var found =
          target.getMethodsByName(call.getNameAsString()).stream()
              .filter(m -> m.getParameters().size() == call.getArguments().size())
              .toList();
      if (found.size() == 1) return found.get(0);
      if (found.size() > 1) return null;
      target =
          target.getExtendedTypes().isEmpty()
              ? null
              : implementation(target.getExtendedTypes(0).getNameAsString());
    }
    return null;
  }

  private String typeOf(
      String name, CallableDeclaration<?> method, ClassOrInterfaceDeclaration owner) {
    for (var parameter : method.getParameters())
      if (parameter.getNameAsString().equals(name)) return simple(parameter.getTypeAsString());
    for (var variable : method.findAll(VariableDeclarator.class))
      if (variable.getNameAsString().equals(name)) return simple(variable.getTypeAsString());
    for (int i = 0; owner != null && i < 6; i++) {
      var field = owner.getFieldByName(name).orElse(null);
      if (field != null)
        return simple(
            field.getVariables().stream()
                .filter(v -> v.getNameAsString().equals(name))
                .findFirst()
                .orElseThrow()
                .getTypeAsString());
      var parent =
          owner.getExtendedTypes().isEmpty()
              ? List.<TypeDeclaration<?>>of()
              : types.getOrDefault(owner.getExtendedTypes(0).getNameAsString(), List.of());
      owner =
          parent.size() == 1 && parent.get(0) instanceof ClassOrInterfaceDeclaration c ? c : null;
    }
    return types.containsKey(name) ? name : null;
  }

  private ClassOrInterfaceDeclaration implementation(String name) {
    var found = types.getOrDefault(name, List.of());
    if (found.size() != 1 || !(found.get(0) instanceof ClassOrInterfaceDeclaration type))
      return null;
    if (!type.isInterface()) return type;
    var known = implementations.getOrDefault(name, List.of());
    return known.size() == 1 ? known.get(0) : null;
  }

  private static String simple(String type) {
    return type.replaceAll("<.*", "").replaceAll("^.*\\.", "");
  }
}
