package io.screentrace.parser.backend;

import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import io.screentrace.core.ApplicationGraph.SourceLocation;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Points to the methods that compute an amount: where they are, what goes in, the fixed numbers
 * they use and the project methods that supply the rest. The formula itself is not retold; whoever
 * needs it reads the method at the given lines.
 */
final class Calculations {
  /** A method that computes, ready to be written out. */
  record Calculation(MethodDeclaration method, Map<String, Object> json) {}

  private static final String AMOUNT =
      "(?i).*(premium|price|amount|amt|total|fee|cost|rate|discount|interest|tax|commission|refund|"
          + "calc|compute|quote|balance|charge|penalty|salary|bonus|point|score|age|proration|"
          + "subtotal|payable).*";

  private Calculations() {}

  static List<Calculation> read(JavaProject project, TextFlow flow) {
    List<Calculation> result = new ArrayList<>();
    Map<MethodDeclaration, List<MethodCallExpr>> callers = new java.util.IdentityHashMap<>();
    for (var unit : project.units())
      for (var call : unit.findAll(MethodCallExpr.class))
        for (var target : flow.targets(call))
          callers.computeIfAbsent(target.method(), k -> new ArrayList<>()).add(call);
    for (var type : project.types())
      for (var method : type.node().getMethods())
        if (computes(method)) result.add(describe(project, flow, method, callers));
    return result;
  }

  /** Multiplies or divides, and its name or what it assigns says that an amount comes out. */
  private static boolean computes(MethodDeclaration method) {
    if (method.getBody().isEmpty()) return false;
    var body = method.getBody().get();
    boolean arithmetic =
        body.findAll(MethodCallExpr.class).stream()
                .anyMatch(
                    c ->
                        c.getNameAsString().matches("multiply|divide")
                            && c.getScope().isPresent()
                            && !c.getArguments().isEmpty())
            || body.findAll(BinaryExpr.class).stream()
                .anyMatch(
                    b ->
                        b.getOperator() == BinaryExpr.Operator.MULTIPLY
                            || b.getOperator() == BinaryExpr.Operator.DIVIDE);
    if (!arithmetic) return false;
    if (method.getNameAsString().matches(AMOUNT)) return true;
    return body.findAll(AssignExpr.class).stream()
            .anyMatch(a -> a.getTarget().toString().matches(AMOUNT))
        || body.findAll(VariableDeclarator.class).stream()
            .anyMatch(v -> v.getNameAsString().matches(AMOUNT))
        || body.findAll(MethodCallExpr.class).stream()
            .anyMatch(
                c ->
                    c.getNameAsString().matches("set[A-Z]\\w*")
                        && c.getNameAsString().matches(AMOUNT));
  }

  private static Calculation describe(
      JavaProject project,
      TextFlow flow,
      MethodDeclaration method,
      Map<MethodDeclaration, List<MethodCallExpr>> callers) {
    var body = method.getBody().orElseThrow();
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("in", project.label(method));
    row.put("returns", method.getTypeAsString());
    row.put("source", place(project.source(method)));
    row.put("endLine", method.getEnd().map(p -> p.line).orElse(JavaProject.line(method)));
    row.put(
        "inputs",
        method.getParameters().stream()
            .map(p -> p.getTypeAsString() + " " + p.getNameAsString())
            .toList());
    List<Map<String, Object>> constants = new ArrayList<>();
    Set<String> seen = new LinkedHashSet<>();
    for (var expression : body.findAll(Expression.class)) {
      if (expression instanceof LiteralExpr literal
          && (literal.isIntegerLiteralExpr()
              || literal.isDoubleLiteralExpr()
              || literal.isLongLiteralExpr()
              || literal.isStringLiteralExpr()
                  && literal.toString().matches("\"-?\\d+(\\.\\d+)?\""))) {
        String value = literal.toString().replace("\"", "");
        if (value.matches("[01]") || !seen.add(value)) continue;
        constants.add(constant(null, value, project.source(literal)));
      }
      if (!(expression instanceof NameExpr || expression instanceof FieldAccessExpr)) continue;
      String name = expression.toString();
      String simple = name.substring(name.lastIndexOf('.') + 1);
      if (!simple.matches("[A-Z][A-Z0-9_]+") || Secrets.named(simple) || !seen.add(simple))
        continue;
      if (expression.getParentNode().orElse(null) instanceof FieldAccessExpr) continue;
      for (var text : flow.textOf(expression)) {
        if (text.known() && text.render().length() <= 40)
          constants.add(constant(simple, text.render(), text.source()));
        else {
          // new BigDecimal("80")
          var number =
              java.util.regex.Pattern.compile("\"(-?\\d+(?:\\.\\d+)?)\"").matcher(text.readable());
          constants.add(constant(simple, number.find() ? number.group(1) : null, text.source()));
        }
        break;
      }
    }
    if (!constants.isEmpty()) row.put("constants", constants);
    Set<String> uses = new LinkedHashSet<>();
    for (var call : body.findAll(MethodCallExpr.class))
      for (var target : flow.targets(call))
        if (!project.label(target.method()).equals(project.label(method))
            && !accessor(target.method())) uses.add(project.label(target.method()));
    if (!uses.isEmpty()) row.put("uses", uses);
    // What the callers pass in, with the methods that fetch it: the source of a rate.
    List<Map<String, Object>> from = new ArrayList<>();
    for (var call : callers.getOrDefault(method, List.of())) {
      Map<String, Object> site = new LinkedHashMap<>();
      var caller = project.callable(call);
      site.put("in", caller == null ? project.file(call) : project.label(caller));
      site.put("source", place(project.source(call)));
      Set<String> supplied = new LinkedHashSet<>();
      for (var argument : call.getArguments()) supply(project, flow, argument, supplied, 0);
      if (!supplied.isEmpty()) site.put("suppliedBy", supplied);
      if (from.size() < 10) from.add(site);
    }
    if (!from.isEmpty()) row.put("calledFrom", from);
    return new Calculation(method, row);
  }

  /** The project methods an argument's value comes from, also when held in a variable first. */
  private static void supply(
      JavaProject project, TextFlow flow, Expression value, Set<String> result, int depth) {
    if (depth > 4) return;
    for (var call : value.findAll(MethodCallExpr.class))
      for (var target : flow.targets(call))
        if (!accessor(target.method())) result.add(project.label(target.method()));
    for (var name : value.findAll(NameExpr.class))
      if (JavaProject.local(name, name.getNameAsString()) instanceof VariableDeclarator v
          && v.getInitializer().isPresent()
          && v.getInitializer().get() != value)
        supply(project, flow, v.getInitializer().get(), result, depth + 1);
  }

  private static boolean accessor(MethodDeclaration method) {
    return method.getParameters().isEmpty()
        && method
            .getBody()
            .map(b -> b.getStatements().size() <= 1 && b.findAll(MethodCallExpr.class).isEmpty())
            .orElse(false);
  }

  private static Map<String, Object> constant(String name, String value, SourceLocation source) {
    Map<String, Object> row = new LinkedHashMap<>();
    if (name != null) row.put("name", name);
    if (value != null) row.put("value", value);
    if (source != null) row.put("source", place(source));
    return row;
  }

  private static Map<String, Object> place(SourceLocation source) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("file", source.file());
    row.put("line", source.line());
    return row;
  }
}
