package io.screentrace.adapter.spring;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.type.Type;
import io.screentrace.core.ApplicationGraph;
import io.screentrace.core.ApplicationGraph.*;
import java.util.*;

/**
 * What a page's form object holds before anyone types: the literal initial values its class writes
 * for its own fields (`private int copies = 1;`), so the preview's bound fields open as the real
 * ones do (ADR 0196). Computed values, and a name that stands for several classes, are left out.
 */
final class SpringFormDefaults {
  private static final ObjectMapper JSON = new ObjectMapper();
  static final String FORM_DEFAULTS = "formDefaults";
  private static final int MAX_FIELDS = 64, MAX_TEXT = 200;

  private SpringFormDefaults() {}

  static ApplicationGraph enrich(ApplicationGraph graph, SpringThrownMessages sources) {
    Map<String, GraphNode> handlers = new HashMap<>();
    for (var node : graph.nodes())
      if (node.type() == NodeType.HANDLER) handlers.put(node.id(), node);
    Map<String, Set<ClassOrInterfaceDeclaration>> controllers = new HashMap<>();
    for (var edge : graph.relationships()) {
      if (edge.type() != EdgeType.RENDERS || !handlers.containsKey(edge.from())) continue;
      var method = sources.handler(handlers.get(edge.from()));
      if (method != null)
        method
            .findAncestor(ClassOrInterfaceDeclaration.class)
            .ifPresent(
                c ->
                    controllers
                        .computeIfAbsent(
                            edge.to(), k -> Collections.newSetFromMap(new IdentityHashMap<>()))
                        .add(c));
    }
    List<GraphNode> nodes = new ArrayList<>();
    for (var node : graph.nodes()) {
      Map<String, Map<String, String>> forms =
          node.type() == NodeType.SCREEN
              ? forms(controllers.getOrDefault(node.id(), Set.of()), sources)
              : Map.of();
      if (forms.isEmpty()) {
        nodes.add(node);
        continue;
      }
      Map<String, String> attributes = new TreeMap<>(node.attributes());
      try {
        attributes.put(FORM_DEFAULTS, JSON.writeValueAsString(forms));
      } catch (JsonProcessingException error) {
        throw new IllegalStateException("Cannot serialize form defaults", error);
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

  private static Map<String, Map<String, String>> forms(
      Set<ClassOrInterfaceDeclaration> controllers, SpringThrownMessages sources) {
    Map<String, Set<String>> named = new TreeMap<>();
    for (var controller : controllers)
      for (var method : controller.getMethods()) {
        for (var parameter : method.getParameters())
          parameter
              .getAnnotationByName("ModelAttribute")
              .ifPresent(a -> add(named, name(a, parameter.getType()), parameter.getType()));
        method
            .getAnnotationByName("ModelAttribute")
            .filter(a -> !method.getType().isVoidType())
            .ifPresent(a -> add(named, name(a, method.getType()), method.getType()));
        for (var call : method.findAll(MethodCallExpr.class)) {
          if (!Set.of("addAttribute", "addObject").contains(call.getNameAsString())
              || call.getArguments().size() != 2
              || !call.getArgument(0).isStringLiteralExpr()) continue;
          var type = type(call.getArgument(1), method);
          if (type != null) add(named, call.getArgument(0).asStringLiteralExpr().asString(), type);
        }
      }
    Map<String, Map<String, String>> result = new TreeMap<>();
    named.forEach(
        (name, types) -> {
          if (types.size() != 1) return;
          var declared = sources.types().getOrDefault(types.iterator().next(), List.of());
          if (declared.size() != 1) return;
          var values = initialValues(declared.get(0));
          if (!values.isEmpty()) result.put(name, values);
        });
    return result;
  }

  private static void add(Map<String, Set<String>> named, String name, Type type) {
    if (type.isClassOrInterfaceType())
      named
          .computeIfAbsent(name, k -> new TreeSet<>())
          .add(type.asClassOrInterfaceType().getNameAsString());
  }

  /** `@ModelAttribute("form")`, or the type's own name when none is written. */
  private static String name(AnnotationExpr annotation, Type type) {
    Expression value = null;
    if (annotation.isSingleMemberAnnotationExpr())
      value = annotation.asSingleMemberAnnotationExpr().getMemberValue();
    else if (annotation.isNormalAnnotationExpr())
      for (var pair : annotation.asNormalAnnotationExpr().getPairs())
        if (Set.of("value", "name").contains(pair.getNameAsString())) value = pair.getValue();
    if (value != null && value.isStringLiteralExpr()) return value.asStringLiteralExpr().asString();
    String own = type.asString();
    return own.isEmpty() ? own : Character.toLowerCase(own.charAt(0)) + own.substring(1);
  }

  private static Type type(Expression value, MethodDeclaration method) {
    if (value.isObjectCreationExpr()) return value.asObjectCreationExpr().getType();
    if (!value.isNameExpr()) return null;
    String name = value.asNameExpr().getNameAsString();
    for (var parameter : method.getParameters())
      if (parameter.getNameAsString().equals(name)) return parameter.getType();
    for (var variable : method.findAll(VariableDeclarator.class))
      if (variable.getNameAsString().equals(name)) return variable.getType();
    return null;
  }

  static Map<String, String> initialValues(TypeDeclaration<?> type) {
    Map<String, String> values = new TreeMap<>();
    for (var field : type.getFields())
      if (!field.isStatic())
        for (var variable : field.getVariables()) {
          String value = variable.getInitializer().map(SpringFormDefaults::literal).orElse(null);
          if (value != null && values.size() < MAX_FIELDS)
            values.put(variable.getNameAsString(), value);
        }
    return values;
  }

  /** Fields that hold something from the start, written as a text or computed. */
  static Set<String> initialized(TypeDeclaration<?> type) {
    Set<String> names = new TreeSet<>();
    for (var field : type.getFields())
      if (!field.isStatic())
        for (var variable : field.getVariables())
          if (variable
              .getInitializer()
              .filter(
                  v ->
                      literal(v) != null
                          || v.isBooleanLiteralExpr()
                          || v.isMethodCallExpr()
                          || v.isFieldAccessExpr())
              .isPresent()) names.add(variable.getNameAsString());
    return names;
  }

  private static String literal(Expression value) {
    if (value.isStringLiteralExpr()) {
      String text = value.asStringLiteralExpr().asString();
      return text.isEmpty() || text.length() > MAX_TEXT ? null : text;
    }
    // An unticked box is how the preview opens anyway.
    if (value.isBooleanLiteralExpr())
      return value.asBooleanLiteralExpr().getValue() ? "true" : null;
    if (value.isIntegerLiteralExpr() || value.isLongLiteralExpr())
      return value.toString().matches("[0-9]+[lL]?")
          ? value.toString().replaceAll("[lL]$", "")
          : null;
    if (value.isFieldAccessExpr()
        && value.asFieldAccessExpr().getScope().toString().matches("(?:java\\.math\\.)?Big\\w+"))
      return switch (value.asFieldAccessExpr().getNameAsString()) {
        case "ZERO" -> "0";
        case "ONE" -> "1";
        case "TEN" -> "10";
        default -> null;
      };
    if (value.isObjectCreationExpr()
        && value.asObjectCreationExpr().getType().getNameAsString().equals("BigDecimal")
        && value.asObjectCreationExpr().getArguments().size() == 1
        && value.asObjectCreationExpr().getArgument(0).isStringLiteralExpr())
      return literal(value.asObjectCreationExpr().getArgument(0));
    return null;
  }
}
