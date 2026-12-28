package io.screentrace.parser.backend;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Where in an answer a value comes from: {@code asset} for {@code (Element)
 * doc.getElementsByTagName("asset").item(0)}, {@code data/id} for {@code
 * root.path("data").get("id")}. It follows local variables back to the call that received the
 * answer and runs nothing.
 */
final class Answers {
  private static final int MAX_DEPTH = 12;

  /** Steps to a named part, the name being the last text argument. */
  private static final String ELEMENT =
      "getElementsByTagName|getElementsByTagNameNS|getChild|getChildren|element|elements"
          + "|elementIterator|getFirstChildWithName|getChildrenWithName|getChildrenWithLocalName";

  private static final String ENTRY =
      "get|path|with|withArray|findValue|getOrDefault|(?:get|opt)JSON(?:Object|Array)"
          + "|getAsJson(?:Object|Array|Primitive)";

  /** Steps that stay on the same part, or on one of several alike. */
  private static final String SAME =
      "item|getChildNodes|getChildElements|getFirstChild|getNextSibling|getBody|getDocumentElement|getRootElement|getFirst|iterator|next|stream|asList"
          + "|getAsJsonObject|getAsJsonArray|getOwnerDocument|getContent|body|orElse|orElseThrow";

  /** The name of the part itself, as in a loop over the children of one. */
  static final String OWN_NAME = "getLocalName|getNodeName|getTagName|getLocalPart|getFieldName";

  /** Calls that turn a received text into something with parts. */
  private static final String RECEIVED =
      "(?:get|post|put|patch|delete)For(?:Object|Entity)|patchForObject|exchange|readTree|readValue"
          + "|parseObject|parseText|fromJson|fromObject|parse|parseString|toBean|retrieve"
          + "|bodyToMono|block|execute|read|build";

  private final JavaProject project;
  private final Function<Expression, String> literal;
  private final Function<MethodCallExpr, List<MethodDeclaration>> targets;

  /** {@code literal} gives the text an expression always has, or null. */
  Answers(
      JavaProject project,
      Function<Expression, String> literal,
      Function<MethodCallExpr, List<MethodDeclaration>> targets) {
    this.project = project;
    this.targets = targets;
    this.literal = literal;
  }

  /** The names down to the part, joined by {@code /}; empty for the whole answer; null if none. */
  String path(Expression expression) {
    return path(expression, 0, Map.of());
  }

  private String path(Expression e, int depth, Map<String, String> told) {
    if (e == null || depth > MAX_DEPTH) return null;
    if (e.isEnclosedExpr()) return path(e.asEnclosedExpr().getInner(), depth + 1, told);
    if (e.isCastExpr()) return path(e.asCastExpr().getExpression(), depth + 1, told);
    if (e.isArrayAccessExpr()) return path(e.asArrayAccessExpr().getName(), depth + 1, told);
    if (e instanceof NameExpr name) return variable(name, depth, told);
    if (e instanceof ObjectCreationExpr created)
      return created.getType().getNameAsString().matches("JSONObject|JSONArray")
              && created.getArguments().size() == 1
          ? ""
          : null;
    if (!(e instanceof MethodCallExpr call)) return null;
    var scope = call.getScope().orElse(null);
    if (scope == null || project.holder(scope, 0) != null) return helper(call, depth, told);
    String name = call.getNameAsString();
    if (name.matches(ELEMENT) && !call.getArguments().isEmpty()) {
      String part = literal.apply(call.getArgument(call.getArguments().size() - 1));
      if (part == null) return null;
      String before = path(scope, depth + 1, told);
      return join(before == null ? "" : before, part);
    }
    if (name.matches(ENTRY) && !call.getArguments().isEmpty()) {
      String before = path(scope, depth + 1, told);
      if (before == null) return null;
      if (project.typeOf(call.getArgument(0)).simple().equals("int")
          || call.getArgument(0).isIntegerLiteralExpr()) return before;
      String part = literal.apply(call.getArgument(0));
      return part == null ? null : join(before, part);
    }
    if (name.matches(SAME)) return path(scope, depth + 1, told);
    return name.matches(RECEIVED) ? "" : null;
  }

  private String variable(NameExpr name, int depth, Map<String, String> told) {
    var declared = JavaProject.local(name, name.getNameAsString());
    if (declared instanceof Parameter) return told.get(name.getNameAsString());
    if (!(declared instanceof VariableDeclarator variable)) return null;
    if (variable.getParentNode().flatMap(Node::getParentNode).orElse(null)
        instanceof ForEachStmt loop) return path(loop.getIterable(), depth + 1, told);
    var value = variable.getInitializer().orElse(null);
    if (value instanceof ObjectCreationExpr created
        && created.getType().getNameAsString().endsWith("Map")) return children(name, depth, told);
    if (value != null && !value.isNullLiteralExpr()) return path(value, depth + 1, told);
    var member = variable.findAncestor(CallableDeclaration.class).orElse(null);
    if (member == null) return null;
    Expression only = null;
    for (var assign : ((Node) member).findAll(AssignExpr.class))
      if (assign.getTarget().toString().equals(name.getNameAsString())) {
        if (only != null) return null;
        only = assign.getValue();
      }
    return path(only, depth + 1, told);
  }

  /** What a project method gives back, its parameters being what this call passes. */
  private String helper(MethodCallExpr call, int depth, Map<String, String> told) {
    var found = targets.apply(call);
    if (found.size() != 1) return null;
    var method = found.get(0);
    Map<String, String> passed = new HashMap<>();
    for (int i = 0; i < method.getParameters().size() && i < call.getArguments().size(); i++) {
      String path = path(call.getArgument(i), depth + 1, told);
      if (path != null) passed.put(method.getParameter(i).getNameAsString(), path);
    }
    for (var returned : method.findAll(ReturnStmt.class)) {
      var value = returned.getExpression().orElse(null);
      if (value == null || value.isNullLiteralExpr()) continue;
      String path = path(value, depth + 1, passed);
      if (path != null) return path;
    }
    return null;
  }

  /** A map filled with a part's children by their own names stands for that part. */
  private String children(NameExpr map, int depth, Map<String, String> told) {
    var member = project.callable(map);
    if (member == null) return null;
    for (var put : ((Node) member).findAll(MethodCallExpr.class))
      if (put.getNameAsString().equals("put")
          && put.getArguments().size() == 2
          && put.getScope().map(Object::toString).orElse("").equals(map.getNameAsString()))
        for (var named : put.getArgument(0).findAll(MethodCallExpr.class))
          if (named.getNameAsString().matches(OWN_NAME) && named.getScope().isPresent())
            return path(named.getScope().get(), depth + 1, told);
    return null;
  }

  static String join(String before, String part) {
    return before.isEmpty() ? part : before + "/" + part;
  }
}
