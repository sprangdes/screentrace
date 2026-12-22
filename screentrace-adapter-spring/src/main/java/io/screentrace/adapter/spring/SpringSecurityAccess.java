package io.screentrace.adapter.spring;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.expr.*;
import com.github.javaparser.ast.stmt.*;
import io.screentrace.core.ApplicationGraph;
import io.screentrace.core.ApplicationGraph.*;
import io.screentrace.parser.jsp.MarkupTag;
import io.screentrace.scanner.ProjectScanner.ProjectInventory;
import io.screentrace.scanner.SafeProjectFiles;
import java.io.IOException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Which roles may open a screen (ADR 0194): the {@code <intercept-url>} rules of the Spring
 * Security XML namespace, matched to the screen's URLs in the order Spring checks them, and the
 * names the pages give those roles. The report uses both to show a page as one role sees it.
 */
final class SpringSecurityAccess {
  private static final ObjectMapper JSON = new ObjectMapper();
  static final String ACCESS = "securityAccess", ROLES = "securityRoles";
  private static final Pattern ROLE = Pattern.compile("\\bROLE_[A-Z][A-Z0-9_]*\\b");

  private record Rule(Pattern path, String method, String access, SourceLocation source) {}

  private SpringSecurityAccess() {}

  static ApplicationGraph enrich(
      ApplicationGraph graph, ProjectInventory inventory, ParsedJavaUnits units) {
    List<Rule> rules = new ArrayList<>();
    Set<String> roles = new TreeSet<>();
    Map<String, Set<String>> labels = new TreeMap<>();
    for (var file : inventory.files()) {
      String name = file.getFileName().toString();
      boolean xml = name.endsWith(".xml"), page = name.matches(".*\\.(?:jsp|jspf|tag)");
      if (!xml && !page) continue;
      String text;
      try {
        text =
            SafeProjectFiles.readUtf8Limited(
                inventory.root(),
                file,
                xml ? SafeProjectFiles.MAX_XML_FILE_BYTES : SafeProjectFiles.MAX_JSP_FILE_BYTES);
      } catch (IOException | RuntimeException unreadable) {
        continue;
      }
      if (xml ? !text.contains("intercept-url") : !text.contains("ROLE_")) continue;
      String relative = inventory.root().relativize(file).toString().replace('\\', '/');
      var tags = MarkupTag.scan(text);
      for (int i = 0; i < tags.size(); i++) {
        var tag = tags.get(i);
        if (tag.closing()) continue;
        String local = tag.name().replaceFirst("^.*:", "").toLowerCase(Locale.ROOT);
        if (xml && local.equals("intercept-url")) {
          String pattern = tag.attribute("pattern"), access = tag.attribute("access");
          if (pattern == null || access == null || !pattern.startsWith("/")) continue;
          rules.add(
              new Rule(
                  ant(pattern),
                  tag.attribute("method"),
                  access.trim(),
                  new SourceLocation(relative, tag.line())));
        } else if (page && local.equals("option") && tag.attribute("value") != null) {
          String value = tag.attribute("value"), label = tag.attribute("label");
          if (!ROLE.matcher(value).matches()) continue;
          if (label == null) {
            int end = text.indexOf('<', tag.end());
            label = end < 0 ? "" : text.substring(tag.end() + 1, end);
          }
          if (!label.isBlank() && !label.contains("${"))
            labels.computeIfAbsent(value, k -> new TreeSet<>()).add(label.strip());
        }
      }
      var used = ROLE.matcher(text);
      while (used.find()) roles.add(used.group());
    }
    if (rules.isEmpty()) return graph;
    for (var file : inventory.javaFiles())
      try {
        javaLabels(units.parse(file), labels);
      } catch (IOException | RuntimeException unreadable) {
        // Another source may name the role.
      }
    Map<String, String> named = new TreeMap<>();
    for (String role : roles) {
      var found = labels.getOrDefault(role, Set.of());
      named.put(role, found.size() == 1 ? found.iterator().next() : role);
    }
    Map<String, Set<String>> endpoints = new HashMap<>();
    for (var edge : graph.relationships())
      if (edge.type() == EdgeType.HANDLED_BY)
        endpoints.computeIfAbsent(edge.to(), k -> new TreeSet<>()).add(edge.from());
    Map<String, GraphNode> byId = new HashMap<>();
    graph.nodes().forEach(n -> byId.put(n.id(), n));
    Map<String, Set<Rule>> applied = new HashMap<>();
    Set<String> open = new HashSet<>();
    for (var edge : graph.relationships())
      if (edge.type() == EdgeType.RENDERS)
        for (String endpoint : endpoints.getOrDefault(edge.from(), Set.of())) {
          var node = byId.get(endpoint);
          String path = node == null ? null : node.attributes().get("path");
          if (path == null) continue;
          var rule =
              rules.stream()
                  .filter(r -> r.path().matcher(path).matches())
                  .filter(
                      r ->
                          r.method() == null
                              || r.method().equals(node.attributes().get("httpMethod")))
                  .findFirst();
          if (rule.isEmpty()) open.add(edge.to());
          else applied.computeIfAbsent(edge.to(), k -> new LinkedHashSet<>()).add(rule.get());
        }
    List<GraphNode> nodes = new ArrayList<>();
    for (var node : graph.nodes()) {
      var own = applied.get(node.id());
      if (node.type() != NodeType.SCREEN || own == null) {
        nodes.add(node);
        continue;
      }
      Map<String, String> attributes = new TreeMap<>(node.attributes());
      // One URL without a rule means the page can also be opened without a role.
      if (!open.contains(node.id()))
        attributes.put(ACCESS, json(own.stream().map(Rule::access).distinct().sorted().toList()));
      attributes.put(ROLES, json(named));
      var evidence = new ArrayList<>(node.evidence());
      for (var rule : own)
        evidence.add(
            new AnalysisEvidence(
                rule.source(),
                "SpringSecurityAccess",
                ResolutionStatus.CONFIRMED,
                "intercept-url 存取規則=" + rule.access()));
      nodes.add(
          new GraphNode(
              node.id(),
              node.type(),
              node.name(),
              attributes,
              node.source(),
              node.confidence(),
              evidence,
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

  /** A role's name written in Java: {@code if ("ROLE_X".equals(role)) return "…"} or an enum. */
  private static void javaLabels(CompilationUnit unit, Map<String, Set<String>> labels) {
    for (var branch : unit.findAll(IfStmt.class)) {
      if (!(branch.getCondition() instanceof MethodCallExpr call)
          || !call.getNameAsString().equals("equals")) continue;
      String text = call.toString();
      var role = ROLE.matcher(text);
      if (!text.matches("\"ROLE_\\w+\"\\.equals\\(\\w+\\)|\\w+\\.equals\\(\"ROLE_\\w+\"\\)")
          || !role.find()) continue;
      var then = branch.getThenStmt();
      if (then instanceof BlockStmt block && block.getStatements().size() == 1)
        then = block.getStatement(0);
      if (then instanceof ReturnStmt result
          && result.getExpression().filter(Expression::isStringLiteralExpr).isPresent())
        labels
            .computeIfAbsent(role.group(), k -> new TreeSet<>())
            .add(result.getExpression().get().asStringLiteralExpr().asString());
    }
    for (var constant : unit.findAll(EnumConstantDeclaration.class))
      if (ROLE.matcher(constant.getNameAsString()).matches()
          && constant.getArguments().size() == 1
          && constant.getArgument(0).isStringLiteralExpr())
        labels
            .computeIfAbsent(constant.getNameAsString(), k -> new TreeSet<>())
            .add(constant.getArgument(0).asStringLiteralExpr().asString());
  }

  /** Spring's Ant patterns; a path variable in the mapping stands for one segment. */
  private static Pattern ant(String pattern) {
    StringBuilder regex = new StringBuilder();
    for (int i = 0; i < pattern.length(); i++) {
      if (pattern.startsWith("/**", i) && i + 3 == pattern.length()) {
        regex.append("(?:/.*)?");
        i += 2;
      } else if (pattern.startsWith("**", i)) {
        regex.append(".*");
        i++;
      } else if (pattern.charAt(i) == '*') regex.append("[^/]*");
      else if (pattern.charAt(i) == '?') regex.append("[^/]");
      else regex.append(Pattern.quote(String.valueOf(pattern.charAt(i))));
    }
    return Pattern.compile(regex.toString());
  }

  private static String json(Object value) {
    try {
      return JSON.writeValueAsString(value);
    } catch (JsonProcessingException error) {
      throw new IllegalStateException("Cannot serialize access rules", error);
    }
  }
}
