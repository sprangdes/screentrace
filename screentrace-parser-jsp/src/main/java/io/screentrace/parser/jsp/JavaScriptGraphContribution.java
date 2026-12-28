package io.screentrace.parser.jsp;

import com.fasterxml.jackson.databind.*;
import io.screentrace.core.*;
import io.screentrace.core.ApplicationGraph.*;
import io.screentrace.scanner.ProjectScanner.ProjectInventory;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Executes only the trusted analyzer module; target sources travel as inert JSON data. */
public final class JavaScriptGraphContribution {
  private static final ObjectMapper JSON = new ObjectMapper();

  private JavaScriptGraphContribution() {}

  /**
   * A JSP that a script src uniquely resolves to serves JavaScript (chrisekelley/zeprs:
   * js/engine2.jsp); when nothing renders, forwards to, links to or contains anything on its
   * screen, it is a script resource, not a screen.
   */
  private static void demoteScriptResourceScreens(
      List<ScriptSources.Reference> references,
      Map<String, GraphNode> nodes,
      Map<String, Relationship> edges,
      Map<String, Behavior> behaviors,
      List<Diagnostic> diagnostics) {
    Map<String, List<ScriptSources.Reference>> byFile = new TreeMap<>();
    for (var reference : references)
      if (reference.candidates().size() == 1 && reference.candidates().get(0).endsWith(".jsp"))
        byFile
            .computeIfAbsent(reference.candidates().get(0), k -> new ArrayList<>())
            .add(reference);
    for (var entry : byFile.entrySet())
      for (var screen : List.copyOf(nodes.values())) {
        if (screen.type() != NodeType.SCREEN
            || !entry.getKey().equals(screen.attributes().get("view"))
            || "true".equals(screen.attributes().get("tilesDefinition"))) continue;
        String id = screen.id();
        if (edges.values().stream().anyMatch(e -> e.from().equals(id) || e.to().equals(id)))
          continue;
        if (behaviors.values().stream()
            .anyMatch(b -> id.equals(b.triggerId()) || id.equals(b.targetId()))) continue;
        nodes.remove(id);
        List<AnalysisEvidence> proof = new ArrayList<>();
        for (var reference : entry.getValue())
          proof.add(
              new AnalysisEvidence(
                  reference.source(),
                  "ScriptSourceCollector",
                  ResolutionStatus.INFERRED,
                  "script src=" + reference.expression()));
        var source = new SourceLocation(entry.getKey(), 1);
        diagnostics.add(
            new Diagnostic(
                "JSP 僅作為 script 來源載入，不列為畫面：" + entry.getKey(),
                Confidence.INFERRED,
                source,
                "JSP_SCRIPT_RESOURCE",
                proof.stream().distinct().sorted().toList()));
      }
  }

  public static ApplicationGraph enrich(ApplicationGraph graph, ProjectInventory inventory) {
    var collected = ScriptSources.collect(inventory);
    List<Diagnostic> diagnostics = new ArrayList<>(graph.diagnostics());
    Map<String, GraphNode> nodes = new TreeMap<>();
    graph.nodes().forEach(n -> nodes.put(n.id(), n));
    Map<String, Relationship> edges = new TreeMap<>();
    graph.relationships().forEach(e -> edges.put(e.id(), e));
    Map<String, Behavior> behaviors = new TreeMap<>();
    graph.behaviors().forEach(b -> behaviors.put(b.id(), b));
    Map<String, ValidationRule> rules = new TreeMap<>();
    graph.validationRules().forEach(r -> rules.put(r.id(), r));
    Map<String, Set<String>> owners = new TreeMap<>();
    Set<String> sourcePaths = new TreeSet<>();
    collected.dom().forEach(d -> sourcePaths.add((String) d.get("ownerFile")));
    collected.scripts().forEach(script -> sourcePaths.add(script.ownerFile()));
    for (var screen : graph.nodes())
      if (screen.type() == NodeType.SCREEN)
        for (String path : sourcePaths)
          if (path.equals(screen.attributes().get("view"))
              || (screen.source() != null && path.equals(screen.source().file())))
            owners.computeIfAbsent(path, k -> new TreeSet<>()).add(screen.id());
    for (var edge : graph.relationships())
      if (edge.type() == EdgeType.CONTAINS
          && nodes.get(edge.from()) != null
          && nodes.get(edge.from()).type() == NodeType.SCREEN) {
        var node = nodes.get(edge.to());
        if (node != null && node.source() != null)
          owners.computeIfAbsent(node.source().file(), k -> new TreeSet<>()).add(edge.from());
      }
    for (var edge : graph.relationships())
      if (edge.type() == EdgeType.INCLUDES
          && nodes.get(edge.from()) != null
          && nodes.get(edge.from()).type() == NodeType.SCREEN) {
        var view = nodes.get(edge.to());
        if (view != null && view.type() == NodeType.VIEW) {
          String path = view.attributes().get("view");
          if (path != null && sourcePaths.contains(path))
            owners.computeIfAbsent(path, k -> new TreeSet<>()).add(edge.from());
        }
      }
    try {
      var jsp = new JspProjectParser().analyze(inventory.root(), inventory.files());
      boolean changed = true;
      while (changed) {
        changed = false;
        for (var include : jsp.includes()) {
          Set<String> parents = owners.getOrDefault(include.sourceViewPath(), Set.of());
          if (parents.isEmpty()) continue;
          String target = include.targetPath();
          List<String> matches =
              sourcePaths.stream()
                  .filter(
                      p ->
                          p.equals(target)
                              || (!target.contains("${")
                                  && p.endsWith("/" + target.replaceFirst("^/", "")))
                              || Path.of(include.sourceViewPath()).getParent() != null
                                  && Path.of(include.sourceViewPath())
                                      .getParent()
                                      .resolve(target)
                                      .normalize()
                                      .toString()
                                      .replace('\\', '/')
                                      .equals(p))
                  .toList();
          if (matches.size() == 1)
            changed |= owners.computeIfAbsent(matches.get(0), k -> new TreeSet<>()).addAll(parents);
        }
      }
      Map<String, List<String>> requestDirectories = new TreeMap<>();
      var directories = new UrlGraphContribution.RequestDirectories(graph);
      for (var entry : owners.entrySet())
        requestDirectories.put(entry.getKey(), directories.of(entry.getValue()));
      collected = ScriptSources.collect(inventory, requestDirectories);
      diagnostics.addAll(collected.diagnostics());
      List<Map<String, Object>> units = new ArrayList<>(), dom = new ArrayList<>();
      for (var entry : collected.dom())
        for (String screen : owners.getOrDefault((String) entry.get("ownerFile"), Set.of())) {
          var copy = new TreeMap<>(entry);
          copy.put("screenId", screen);
          dom.add(copy);
        }
      Map<String, List<AnalysisEvidence>> inclusionEvidence = new HashMap<>();
      for (var script : collected.scripts()) {
        for (String screen : owners.getOrDefault(script.ownerFile(), Set.of())) {
          Map<String, Object> unit = new TreeMap<>();
          unit.put("file", script.file());
          unit.put("line", script.line());
          unit.put("code", ScriptSources.contextPath(script.code()));
          unit.put("module", script.module());
          unit.put("screenId", screen);
          unit.put("ownerFile", script.ownerFile());
          unit.put("status", script.status());
          unit.put("elValues", script.elValues());
          unit.put("entryFile", script.file());
          if (script.guard() != null) unit.put("guard", script.guard());
          if (script.controllerName() != null) unit.put("controllerName", script.controllerName());
          if (!script.event().isEmpty()) unit.put("event", script.event());
          if (script.componentId() != null) unit.put("triggerId", script.componentId());
          units.add(unit);
          inclusionEvidence
              .computeIfAbsent(screen + ":" + script.file(), k -> new ArrayList<>())
              .addAll(script.evidence());
        }
        if (owners.getOrDefault(script.ownerFile(), Set.of()).isEmpty())
          diagnostics.add(
              diagnostic(
                  new SourceLocation(script.file(), script.line()),
                  "JS_SCREEN_OWNER",
                  "JS 來源沒有可證明的畫面所有者：" + script.ownerFile()));
      }
      if (!units.isEmpty()) {
        JsonNode result =
            run(
                Map.of(
                    "sources",
                    units,
                    "dom",
                    dom,
                    "moduleFiles",
                    collected.moduleFiles(),
                    "maxDepth",
                    Integer.getInteger("screentrace.js.maxDepth", 10)));
        for (var item : result.path("rules")) {
          var source = source(item);
          var confidence = confidence(item);
          Map<String, String> parameters = new TreeMap<>();
          item.path("parameters")
              .fields()
              .forEachRemaining(
                  e ->
                      parameters.put(
                          e.getKey(),
                          e.getValue().isNull() ? "UNRESOLVED" : e.getValue().asText()));
          List<String> fields = new ArrayList<>();
          item.path("fields").forEach(f -> fields.add(f.asText()));
          var rule =
              new ValidationRule(
                  item.path("id").asText(),
                  item.path("kind").asText(),
                  fields,
                  nullable(item, "message"),
                  ValidationLayer.CLIENT,
                  parameters,
                  proof(source, confidence, item.toString()));
          rules.putIfAbsent(rule.id(), rule);
        }
        for (var item : result.path("behaviors")) {
          // An analyzer type this version does not know is reported for that behavior only; it
          // used to discard every later behavior, rule and diagnostic (RV-414).
          var type = behaviorType(item);
          if (type == null) {
            diagnostics.add(
                diagnostic(
                    source(item),
                    "JS_BEHAVIOR_UNSUPPORTED",
                    "不支援的 JavaScript 行為類型：" + item.path("type").asText()));
            continue;
          }
          String trigger = nullable(item, "triggerId");
          if (trigger != null && !nodes.containsKey(trigger)) {
            var declaration =
                collected.dom().stream()
                    .filter(d -> trigger.equals(d.get("componentId")))
                    .findFirst();
            if (declaration.isPresent()) {
              var d = declaration.get();
              Map<String, String> attrs = new TreeMap<>();
              ((Map<?, ?>) d.get("attrs")).forEach((k, v) -> attrs.put(k.toString(), v.toString()));
              attrs.put("tag", d.get("sourceTag").toString());
              attrs.put("kind", d.get("kind").toString());
              attrs.put("javascriptInteractive", "true");
              if (d.get("guard") != null) {
                attrs.put("guard", d.get("guard").toString());
                attrs.put("conditional", "true");
              }
              var location = (SourceLocation) d.get("source");
              nodes.put(
                  trigger,
                  new GraphNode(
                      trigger,
                      NodeType.COMPONENT,
                      attrs.getOrDefault("id", attrs.get("tag")),
                      attrs,
                      location,
                      Confidence.CONFIRMED,
                      proof(location, Confidence.CONFIRMED, "靜態 DOM 的 JS 事件來源")));
              for (String screen : owners.getOrDefault(location.file(), Set.of())) {
                String id = "contains:" + screen + ":" + trigger;
                edges.put(
                    id,
                    new Relationship(
                        id,
                        EdgeType.CONTAINS,
                        screen,
                        trigger,
                        Confidence.CONFIRMED,
                        location,
                        proof(location, Confidence.CONFIRMED, "JS 事件來源畫面所有權")));
              }
            }
          }
          if (trigger == null || !nodes.containsKey(trigger)) {
            diagnostics.add(diagnostic(source(item), "JS_TRIGGER_UNRESOLVED", item.toString()));
            continue;
          }
          var source = source(item);
          var confidence = confidence(item);
          String target = nullable(item, "targetId");
          List<AnalysisEvidence> evidence =
              new ArrayList<>(proof(source, confidence, item.toString()));
          Set<String> screenIds =
              nodes.get(trigger).type() == NodeType.SCREEN
                  ? Set.of(trigger)
                  : owners.getOrDefault(nodes.get(trigger).source().file(), Set.of());
          for (String screen : screenIds)
            evidence.addAll(
                inclusionEvidence.getOrDefault(
                    screen + ":" + item.path("entryFile").asText(source.file()), List.of()));
          for (var trace : item.path("trace"))
            if (trace.has("source")) {
              var s = trace.path("source");
              evidence.addAll(
                  proof(
                      new SourceLocation(s.path("file").asText(), s.path("line").asInt(1)),
                      confidence,
                      "跨函式呼叫：" + trace.path("callee").asText()));
            }
          String url = nullable(item, "url"), method = nullable(item, "method");
          if (type == BehaviorType.CALL_API && url != null && method != null) {
            target =
                ApplicationGraph.id(NodeType.ENDPOINT, "javascript-request:" + method + ":" + url);
            Map<String, String> attrs = new TreeMap<>();
            attrs.put("path", url);
            attrs.put("httpMethod", method);
            attrs.put("origin", "javascript-request");
            attrs.put("backendStatus", "UNRESOLVED");
            attrs.put("dataFields", item.path("dataFields").toString());
            var old = nodes.get(target);
            List<AnalysisEvidence> endpointProof = new ArrayList<>(evidence);
            if (old != null) endpointProof.addAll(old.evidence());
            nodes.put(
                target,
                new GraphNode(
                    target,
                    NodeType.ENDPOINT,
                    method + " " + url,
                    attrs,
                    old == null ? source : old.source(),
                    old == null ? confidence : old.confidence(),
                    endpointProof.stream().distinct().toList()));
            EdgeType edgeType =
                nodes.get(trigger).type() == NodeType.SCREEN ? EdgeType.CALLS : EdgeType.TRIGGERS;
            String edgeId = edgeType.name().toLowerCase(Locale.ROOT) + ":" + trigger + ":" + target;
            var existing = edges.get(edgeId);
            List<AnalysisEvidence> edgeProof = new ArrayList<>(evidence);
            if (existing != null) edgeProof.addAll(existing.evidence());
            edges.put(
                edgeId,
                new Relationship(
                    edgeId,
                    edgeType,
                    trigger,
                    target,
                    confidence,
                    source,
                    edgeProof.stream().distinct().toList()));
          }
          var behavior =
              new Behavior(
                  item.path("id").asText(),
                  trigger,
                  item.path("event").asText(),
                  type,
                  target,
                  nullable(item, "guard"),
                  nullable(item, "parentId"),
                  item.path("expression").asText(),
                  evidence.stream().distinct().toList());
          var existing = behaviors.get(behavior.id());
          if (existing != null) {
            var combined = new ArrayList<>(existing.evidence());
            combined.addAll(behavior.evidence());
            behavior =
                new Behavior(
                    behavior.id(),
                    behavior.triggerId(),
                    behavior.event(),
                    behavior.type(),
                    behavior.targetId(),
                    behavior.guard(),
                    behavior.parentId(),
                    behavior.expression(),
                    combined.stream().distinct().toList());
          }
          behaviors.put(behavior.id(), behavior);
        }
        attachPagePlans(result.path("plans"), nodes);
        for (var item : result.path("diagnostics"))
          diagnostics.add(
              new Diagnostic(
                  item.path("message").asText(),
                  Confidence.UNRESOLVED,
                  source(item),
                  item.path("code").asText(),
                  proof(source(item), Confidence.UNRESOLVED, item.path("message").asText())));
      }
    } catch (Exception error) {
      diagnostics.add(
          diagnostic(
              new SourceLocation(".", 1),
              "JS_ANALYZER_FAILURE",
              "JavaScript 靜態分析失敗：" + error.getMessage()));
      if (error instanceof InterruptedException) Thread.currentThread().interrupt();
    }
    demoteScriptResourceScreens(collected.references(), nodes, edges, behaviors, diagnostics);
    return new ApplicationGraph(
        graph.application(),
        List.copyOf(nodes.values()),
        List.copyOf(edges.values()),
        diagnostics,
        graph.apiContracts(),
        graph.schemaVersion(),
        List.copyOf(behaviors.values()),
        List.copyOf(rules.values()));
  }

  /**
   * Page plans (ADR 0192) belong to the screen whose scripts they come from, sorted so the same
   * source always gives the same attribute.
   */
  private static void attachPagePlans(JsonNode plans, Map<String, GraphNode> nodes)
      throws IOException {
    Map<String, TreeSet<String>> byScreen = new TreeMap<>();
    for (var item : plans) {
      var plan = ((com.fasterxml.jackson.databind.node.ObjectNode) item).deepCopy();
      String screen = plan.remove("screenId").asText();
      byScreen.computeIfAbsent(screen, k -> new TreeSet<>()).add(JSON.writeValueAsString(plan));
    }
    for (var entry : byScreen.entrySet()) {
      var node = nodes.get(entry.getKey());
      if (node == null) continue;
      Map<String, String> attributes = new TreeMap<>(node.attributes());
      attributes.put(PAGE_PLANS, "[" + String.join(",", entry.getValue()) + "]");
      nodes.put(
          node.id(),
          new GraphNode(
              node.id(),
              node.type(),
              node.name(),
              attributes,
              node.source(),
              node.confidence(),
              node.evidence()));
    }
  }

  static final String PAGE_PLANS = "pagePlans";

  static JsonNode run(Map<String, Object> request) throws Exception {
    Path current = Path.of("").toAbsolutePath(),
        module =
            System.getProperty("screentrace.js.module") == null
                ? null
                : Path.of(System.getProperty("screentrace.js.module")).toAbsolutePath();
    while (module == null && current != null) {
      var candidate = current.resolve("screentrace-js/cli.mjs");
      if (io.screentrace.scanner.SafeProjectFiles.isSafeRegularFile(current, candidate)) {
        module = candidate;
        break;
      }
      current = current.getParent();
    }
    if (module == null) throw new IOException("找不到工具 screentrace-js/cli.mjs");
    module =
        io.screentrace.scanner.SafeProjectFiles.requireExistingRegularFileWithin(
            module.getParent(), module);
    var process =
        new ProcessBuilder("node", module.toString())
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start();
    var executor = Executors.newSingleThreadExecutor();
    try {
      var output = executor.submit(() -> process.getInputStream().readAllBytes());
      try (var input = process.getOutputStream()) {
        JSON.writeValue(input, request);
      }
      byte[] bytes =
          output.get(analyzerTimeoutSeconds(JSON.valueToTree(request)), TimeUnit.SECONDS);
      if (!process.waitFor(5, TimeUnit.SECONDS) || process.exitValue() != 0)
        throw new IOException("AST 工具退出失敗");
      return JSON.readTree(bytes);
    } finally {
      // `node` may be a version-manager shim (Volta, asdf) that runs the real Node as its child;
      // stop the whole tree,
      // children first, so a cancelled or timed-out analysis leaves no Node process behind. A
      // system that does not
      // let us list processes (some sandboxes) still gets the direct child stopped.
      try {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
      } catch (RuntimeException listingNotPermitted) {
        // Listing processes is not permitted here; the direct child is still stopped below.
      }
      process.destroyForcibly();
      executor.shutdownNow();
    }
  }

  private static SourceLocation source(JsonNode item) {
    return new SourceLocation(
        item.path("source").path("file").asText("."), item.path("source").path("line").asInt(1));
  }

  /** The analyzer's status; an unknown value is treated as UNRESOLVED, never as proof. */
  static Confidence confidence(JsonNode item) {
    try {
      return Confidence.valueOf(item.path("status").asText("UNRESOLVED"));
    } catch (IllegalArgumentException unknown) {
      return Confidence.UNRESOLVED;
    }
  }

  /** The analyzer's behavior type, or null when this version does not know it. */
  static BehaviorType behaviorType(JsonNode item) {
    try {
      return BehaviorType.valueOf(item.path("type").asText());
    } catch (IllegalArgumentException unknown) {
      return null;
    }
  }

  private static String nullable(JsonNode item, String key) {
    return item.hasNonNull(key) ? item.path(key).asText() : null;
  }

  private static List<AnalysisEvidence> proof(
      SourceLocation source, Confidence confidence, String detail) {
    return List.of(
        new AnalysisEvidence(
            source, "AcornStaticAnalyzer", ResolutionStatus.valueOf(confidence.name()), detail));
  }

  private static Diagnostic diagnostic(SourceLocation source, String code, String message) {
    return new Diagnostic(
        message,
        Confidence.UNRESOLVED,
        source,
        code,
        proof(source, Confidence.UNRESOLVED, message));
  }

  /**
   * Seconds the Node analyzer may take: 60 plus one per two source units, at most 10 minutes, or
   * {@code -Dscreentrace.js.timeoutSeconds}. A fixed 60 seconds dropped every JS behavior or React
   * screen of a large project (RV-415).
   */
  static long analyzerTimeoutSeconds(JsonNode request) {
    long scaled = Math.min(600, 60 + request.path("sources").size() / 2);
    return Long.getLong("screentrace.js.timeoutSeconds", scaled);
  }
}
