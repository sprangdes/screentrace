package io.screentrace.adapter.spring;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import io.screentrace.core.ApplicationGraph;
import io.screentrace.core.ApplicationGraph.*;
import java.util.*;

/**
 * Query parameters a handler copies into the model it shows (`form.setKind(kind)`), so a link's own
 * parameters reach the next page as they do in the real system (ADR 0194). Only a plain copy, or a
 * copy guarded by comparing that parameter with one literal, is used.
 */
final class SpringRequestValues {
  private static final ObjectMapper JSON = new ObjectMapper();
  static final String REQUEST_MODEL = "requestModel";

  private SpringRequestValues() {}

  static ApplicationGraph enrich(ApplicationGraph graph, SpringThrownMessages sources) {
    List<GraphNode> nodes = new ArrayList<>();
    for (var node : graph.nodes()) {
      var method = node.type() == NodeType.HANDLER ? sources.handler(node) : null;
      var copies = method == null ? List.<Map<String, String>>of() : copies(method);
      if (copies.isEmpty()) {
        nodes.add(node);
        continue;
      }
      Map<String, String> attributes = new TreeMap<>(node.attributes());
      try {
        attributes.put(REQUEST_MODEL, JSON.writeValueAsString(copies));
      } catch (JsonProcessingException error) {
        throw new IllegalStateException("Cannot serialize request values", error);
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

  private static List<Map<String, String>> copies(MethodDeclaration method) {
    Map<String, String> parameters = new HashMap<>();
    for (var parameter : method.getParameters())
      if (parameter.getAnnotationByName("RequestParam").isPresent())
        parameters.put(parameter.getNameAsString(), SpringResponses.requestName(parameter));
    List<Map<String, String>> result = new ArrayList<>();
    for (var call : method.findAll(MethodCallExpr.class)) {
      if (!call.getNameAsString().matches("set[A-Z]\\w*")
          || call.getArguments().size() != 1
          || !call.getArgument(0).isNameExpr()
          || call.getScope().filter(Expression::isNameExpr).isEmpty()) continue;
      String variable = call.getArgument(0).toString(), parameter = parameters.get(variable);
      if (parameter == null) continue;
      Map<String, String> copy = new LinkedHashMap<>();
      String property = call.getNameAsString().substring(3);
      copy.put("param", parameter);
      copy.put("property", Character.toLowerCase(property.charAt(0)) + property.substring(1));
      var guard = call.findAncestor(IfStmt.class).orElse(null);
      if (guard != null) {
        String literal = compared(guard.getCondition(), variable);
        if (literal == null
            || guard.getElseStmt().filter(e -> e.isAncestorOf(call)).isPresent()
            || guard.findAncestor(IfStmt.class).isPresent()) continue;
        copy.put("equals", literal);
      }
      if (!result.contains(copy)) result.add(copy);
    }
    return result;
  }

  /** The literal in `"X".equals(parameter)` or `parameter.equals("X")`. */
  private static String compared(Expression condition, String variable) {
    if (!condition.isMethodCallExpr()) return null;
    var call = condition.asMethodCallExpr();
    if (!call.getNameAsString().equals("equals")
        || call.getArguments().size() != 1
        || call.getScope().isEmpty()) return null;
    var scope = call.getScope().get();
    var argument = call.getArgument(0);
    if (scope.isStringLiteralExpr() && argument.toString().equals(variable))
      return scope.asStringLiteralExpr().asString();
    if (argument.isStringLiteralExpr() && scope.toString().equals(variable))
      return argument.asStringLiteralExpr().asString();
    return null;
  }
}
