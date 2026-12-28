package io.screentrace.parser.jsp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.*;
import io.screentrace.core.*;
import io.screentrace.core.ApplicationGraph.*;
import io.screentrace.scanner.ProjectScanner.ProjectInventory;
import io.screentrace.scanner.SafeProjectFiles;
import java.util.*;

/** Correlates inert frontend requests with every statically compatible backend endpoint. */
public final class UrlGraphContribution {
  private static final ObjectMapper JSON = new ObjectMapper();

  private UrlGraphContribution() {}

  public static ApplicationGraph enrich(ApplicationGraph input, ProjectInventory inventory) {
    return enrich(input, inventory, false);
  }

  public static ApplicationGraph enrich(
      ApplicationGraph input, ProjectInventory inventory, boolean springApiPolicy) {
    ApplicationGraph graph =
        ConditionalUrlTargets.enrich(
            ResourceGraphContribution.enrich(
                SourceEncodingContribution.enrich(input, inventory), inventory),
            inventory);
    Map<String, GraphNode> nodes = new TreeMap<>();
    graph.nodes().forEach(n -> nodes.put(n.id(), n));
    RelationshipsByFrom edges = new RelationshipsByFrom();
    graph.relationships().forEach(e -> edges.put(e.id(), e));
    Map<String, Behavior> behaviors = new TreeMap<>();
    graph.behaviors().forEach(b -> behaviors.put(b.id(), b));
    List<Diagnostic> diagnostics = new ArrayList<>(graph.diagnostics());
    var context = UrlResolution.context(inventory, List.of(), springApiPolicy);
    boolean springOnly =
        !graph.application().technologies().contains("Struts 1")
            && graph.application().technologies().contains("Spring MVC");
    var extensions = extensions(inventory, diagnostics);
    var directories = new Lazy<>(() -> new RequestDirectories(graph));
    for (var node : graph.nodes())
      if (node.type() == NodeType.COMPONENT
          && "FORM".equals(node.attributes().get("kind"))
          && behaviors.values().stream()
              .noneMatch(
                  b -> b.triggerId().equals(node.id()) && b.type() == BehaviorType.SUBMIT_FORM)) {
        String raw = node.attributes().getOrDefault("target", node.attributes().get("action"));
        if (raw != null && !raw.startsWith("javascript:")) {
          String id =
              StableGraphIds.behavior(node.id(), "submit", BehaviorType.SUBMIT_FORM, raw, 0);
          behaviors.put(
              id,
              new Behavior(
                  id,
                  node.id(),
                  "submit",
                  BehaviorType.SUBMIT_FORM,
                  null,
                  node.attributes().get("guard"),
                  null,
                  raw,
                  node.evidence()));
        }
      }
    var endpoints =
        nodes.values().stream()
            .filter(
                n ->
                    n.type() == NodeType.ENDPOINT
                        && !"javascript-request".equals(n.attributes().get("origin")))
            .map(
                n ->
                    new UrlResolution.Endpoint(
                        n.id(),
                        n.attributes().getOrDefault("path", ""),
                        n.attributes().getOrDefault("httpMethod", "ANY"),
                        n.evidence()))
            .toList();
    for (var b : new ArrayList<>(behaviors.values())) {
      if (!Set.of(BehaviorType.CALL_API, BehaviorType.SUBMIT_FORM, BehaviorType.NAVIGATE)
          .contains(b.type())) continue;
      var trigger = nodes.get(b.triggerId());
      if (trigger == null) continue;
      // A request of the component's own script is still open, whatever its form's action is.
      var called = b.targetId() == null ? null : nodes.get(b.targetId());
      boolean openRequest =
          b.type() == BehaviorType.CALL_API
              && called != null
              && "javascript-request".equals(called.attributes().get("origin"));
      if (!openRequest
          && "true".equals(trigger.attributes().get("strutsInheritedFormAction"))
          && !trigger.attributes().containsKey("requestAlternatives")) continue;
      boolean strutsRouteAlreadyProven =
          edges.from(b.triggerId()).stream()
              .filter(edge -> edge.type() == EdgeType.TRIGGERS)
              .map(edge -> nodes.get(edge.to()))
              .filter(Objects::nonNull)
              .anyMatch(
                  endpoint ->
                      endpoint.type() == NodeType.ENDPOINT
                          && "ACTION".equals(endpoint.attributes().get("category"))
                          && "PROVEN".equals(endpoint.attributes().get("servletMappingStatus")));
      if (strutsRouteAlreadyProven && !openRequest) continue;
      String raw = null, method = null;
      // What a script on the component requests itself, not the action of the form it stands in.
      boolean dynamicMethod = false, scripted = b.type() == BehaviorType.CALL_API;
      SourceLocation source =
          b.evidence().isEmpty() ? trigger.source() : b.evidence().get(0).source();
      if (b.type() == BehaviorType.CALL_API
          || b.type() == BehaviorType.NAVIGATE
          || b.type() == BehaviorType.SUBMIT_FORM
              && b.evidence().stream()
                  .anyMatch(
                      e ->
                          e.parser().equals("AcornStaticAnalyzer")
                              && Objects.toString(e.detail(), "").contains("\"url\""))) {
        for (var e : b.evidence())
          try {
            var item = JSON.readTree(Objects.toString(e.detail(), ""));
            if (item != null && item.has("url")) {
              raw = item.path("url").isNull() ? null : item.path("url").asText();
              method = item.path("method").isNull() ? null : item.path("method").asText();
              if (b.type() == BehaviorType.NAVIGATE) method = "GET";
              dynamicMethod = method == null;
              scripted |= raw != null;
              source = e.source();
              break;
            }
          } catch (JsonProcessingException | IllegalArgumentException notJson) {
            // Evidence detail that is not JSON names no URL.
          }
        if (raw == null && b.targetId() != null) {
          var target = nodes.get(b.targetId());
          if (target != null && "javascript-request".equals(target.attributes().get("origin"))) {
            raw = target.attributes().get("path");
            method = target.attributes().get("httpMethod");
          }
        }
      } else {
        raw =
            trigger
                .attributes()
                .getOrDefault(
                    "target", trigger.attributes().getOrDefault("action", b.expression()));
        String module = trigger.attributes().get("module");
        if (module != null && !module.isBlank() && raw != null && raw.startsWith("/")) {
          String prefix = module.endsWith("/") ? module.substring(0, module.length() - 1) : module;
          if (!raw.equals(prefix) && !raw.startsWith(prefix + "/")) raw = prefix + raw;
        }
        method =
            trigger
                .attributes()
                .getOrDefault("httpMethod", trigger.attributes().getOrDefault("method", "GET"))
                .toUpperCase(Locale.ROOT);
      }
      // A markup link's parser-resolved target (<spring:url value='/logout'/> → /logout) is the
      // request; its raw href is template text.
      // It only fills in links the adapter left unmatched (the endpoint came later, e.g. a Security
      // processor): a request edge the
      // adapter already proved, such as an exact path beside a {id} template, is never replaced by
      // the ambiguity-keeping matcher.
      if (b.type() == BehaviorType.NAVIGATE
          && raw == null
          && edges.from(b.triggerId()).stream().anyMatch(e -> e.type() == EdgeType.TRIGGERS))
        continue;
      if (b.type() == BehaviorType.NAVIGATE && raw == null) {
        raw =
            List.of("CONFIRMED", "INFERRED")
                        .contains(Objects.toString(trigger.attributes().get("targetStatus"), ""))
                    && trigger.attributes().containsKey("target")
                ? trigger.attributes().get("target")
                : trigger.attributes().get("href");
        method = "GET";
      }
      String originalRequest = raw;
      if (b.type() != BehaviorType.CALL_API) raw = templatePath(ScriptSources.contextPath(raw));
      boolean nativeContext =
          b.type() != BehaviorType.CALL_API
              && raw != null
              && raw.matches(
                  "^\\$?\\{pageContext\\.(request|servletContext)\\.contextPath}(/.*)?$");
      if (nativeContext) raw = raw.substring(raw.indexOf('}') + 1);
      boolean proven =
          raw != null
              && (raw.startsWith("{pageContext.request.contextPath}")
                  || raw.startsWith("{pageContext.servletContext.contextPath}")
                  || raw.startsWith("${pageContext.request.contextPath}")
                  || raw.startsWith("${pageContext.servletContext.contextPath}"));
      UrlResolution.Result result;
      boolean jspSpring =
          springOnly
              && trigger.evidence().stream()
                  .anyMatch(
                      e ->
                          Set.of("JspUrlVariableResolver", "JspConditionalUrl")
                              .contains(e.parser()));
      if (!scripted
          && trigger.attributes().containsKey("requestAlternatives")
          && trigger.evidence().stream()
              .anyMatch(e -> e.parser().equals("ConditionalUrlTargets"))) {
        Set<String> candidates = new TreeSet<>();
        List<AnalysisEvidence> alternativeProof = new ArrayList<>();
        List<String> paths = new ArrayList<>(), errors = new ArrayList<>();
        try {
          for (var alternative : JSON.readTree(trigger.attributes().get("requestAlternatives"))) {
            String path = alternative.path("path").asText();
            var matched =
                jspSpring
                    ? UrlResolution.resolveSpring(
                        path, method, context, endpoints, extensions, false)
                    : UrlResolution.resolve(path, method, context, endpoints, extensions, false);
            if (jspSpring)
              for (String endpoint : matched.candidates())
                alternativeProof.add(
                    new AnalysisEvidence(
                        source,
                        "JspRequestPath",
                        ResolutionStatus.INFERRED,
                        endpoint + " " + path));
            candidates.addAll(matched.candidates());
            paths.addAll(matched.paths());
            errors.addAll(matched.diagnostics());
            alternativeProof.addAll(matched.evidence());
          }
        } catch (Exception error) {
          errors.add("CONDITIONAL_URL_UNRESOLVED");
        }
        result =
            new UrlResolution.Result(
                candidates.size() > 1
                    ? Confidence.AMBIGUOUS
                    : candidates.isEmpty() ? Confidence.UNRESOLVED : Confidence.INFERRED,
                List.copyOf(candidates),
                paths,
                errors,
                alternativeProof);
      } else if (JspProjectParser.CURRENT_VIEW_TARGET.equals(raw)) {
        Set<String> owners = new TreeSet<>();
        graph.relationships().stream()
            .filter(e -> e.type() == EdgeType.CONTAINS && e.to().equals(b.triggerId()))
            .forEach(e -> owners.add(e.from()));
        Set<String> handlers = new TreeSet<>();
        graph.relationships().stream()
            .filter(e -> e.type() == EdgeType.RENDERS && owners.contains(e.to()))
            .forEach(e -> handlers.add(e.from()));
        var paths =
            endpoints.stream()
                .filter(
                    n ->
                        graph.relationships().stream()
                            .anyMatch(
                                e ->
                                    e.type() == EdgeType.HANDLED_BY
                                        && e.from().equals(n.id())
                                        && handlers.contains(e.to())))
                .map(UrlResolution.Endpoint::path)
                .collect(java.util.stream.Collectors.toSet());
        var current = endpoints.stream().filter(n -> paths.contains(n.path())).toList();
        List<String> candidates = new ArrayList<>();
        for (var endpoint : current)
          if (UrlResolution.resolve(endpoint.path(), method, context, List.of(endpoint), false)
              .candidates()
              .contains(endpoint.id())) candidates.add(endpoint.id());
        var proof = UrlResolution.resolve(null, method, context, List.of(), false).evidence();
        result =
            new UrlResolution.Result(
                candidates.isEmpty()
                    ? Confidence.UNRESOLVED
                    : candidates.size() > 1 ? Confidence.AMBIGUOUS : Confidence.INFERRED,
                candidates.stream().sorted().toList(),
                List.of(),
                List.of(),
                proof);
      } else {
        String relative = relativeRequestPath(raw, b.triggerId(), graph, directories.get());
        var baseResult =
            springApiPolicy || jspSpring
                ? UrlResolution.resolveSpring(
                    relative == null ? raw : relative,
                    dynamicMethod ? "UNKNOWN" : method,
                    context,
                    endpoints,
                    extensions,
                    proven)
                : UrlResolution.resolve(
                    relative == null ? raw : relative,
                    dynamicMethod ? "UNKNOWN" : method,
                    context,
                    endpoints,
                    extensions,
                    proven);
        if (relative != null || nativeContext) {
          var proof = new ArrayList<>(baseResult.evidence());
          if (relative != null)
            proof.add(
                new AnalysisEvidence(
                    source,
                    "RelativeRequestPath",
                    ResolutionStatus.INFERRED,
                    "原始相對 URL=" + raw + "；由所有來源畫面唯一的已證明請求目錄推導=" + relative));
          result =
              new UrlResolution.Result(
                  baseResult.confidence() == Confidence.CONFIRMED
                      ? Confidence.INFERRED
                      : baseResult.confidence(),
                  baseResult.candidates(),
                  baseResult.paths(),
                  baseResult.diagnostics(),
                  proof);
        } else result = baseResult;
      }
      final var matched = result;
      final var resolved =
          matched.confidence() == Confidence.CONFIRMED
                  && b.evidence().stream()
                      .anyMatch(
                          e ->
                              e.parser().equals("ReactDispatchTable")
                                  && e.resolution() == ResolutionStatus.INFERRED)
              ? new UrlResolution.Result(
                  Confidence.INFERRED,
                  matched.candidates(),
                  matched.paths(),
                  matched.diagnostics(),
                  matched.evidence())
              : matched;
      if (b.type() == BehaviorType.NAVIGATE && resolved.candidates().isEmpty()) continue;
      List<AnalysisEvidence> proof = new ArrayList<>(b.evidence());
      if (nativeContext)
        proof.add(
            new AnalysisEvidence(
                source,
                "ApplicationRelativeContext",
                ResolutionStatus.INFERRED,
                "來源目前 request 的 contextPath；不假設部署值；原文=" + originalRequest));
      proof.addAll(resolved.evidence());
      proof.add(
          new AnalysisEvidence(
              source,
              "UrlResolution",
              resolved.confidence().resolutionStatus(),
              "原始 URL="
                  + Objects.toString(raw, "UNRESOLVED")
                  + "；方法="
                  + Objects.toString(method, "GET")
                  + "；正規化="
                  + resolved.paths()
                  + "；候選="
                  + resolved.candidates()));
      for (String code : resolved.diagnostics())
        diagnostics.add(
            new Diagnostic(
                "URL 靜態對應：" + code,
                Confidence.UNRESOLVED,
                source,
                code,
                List.of(
                    new AnalysisEvidence(
                        source,
                        "UrlResolution",
                        ResolutionStatus.UNRESOLVED,
                        "原始 URL=" + Objects.toString(raw, "UNRESOLVED")))));
      // Rebuild only request edges; unmatched frontend descriptions still retain their caller.
      final String previous = b.targetId(), requestUrl = raw, requestMethod = method;
      // Only the trigger's own edges can match; look them up instead of scanning all (RV-702).
      for (var edge : edges.from(b.triggerId()))
        if ((edge.type() == EdgeType.CALLS || edge.type() == EdgeType.TRIGGERS)
            && (resolved.candidates().contains(edge.to())
                || Objects.equals(previous, edge.to())
                || !resolved.candidates().isEmpty()
                    && frontendRequest(nodes.get(edge.to()), requestUrl, requestMethod)))
          edges.remove(edge.id());
      String target =
          resolved.candidates().size() == 1
              ? resolved.candidates().get(0)
              : resolved.candidates().isEmpty() && b.type() == BehaviorType.CALL_API
                  ? previous
                  : null;
      behaviors.put(
          b.id(),
          new Behavior(
              b.id(),
              b.triggerId(),
              b.event(),
              b.type(),
              target,
              b.guard(),
              b.parentId(),
              b.expression(),
              proof.stream().distinct().sorted().toList()));
      var destinations =
          new ArrayList<>(
              resolved.candidates().isEmpty() && target != null
                  ? List.of(target)
                  : resolved.candidates());
      String originalRaw = raw;
      if (resolved.confidence() == Confidence.AMBIGUOUS && originalRaw != null)
        nodes.values().stream()
            .filter(
                node ->
                    node.type() == NodeType.ENDPOINT
                        && "UNRESOLVED".equals(node.attributes().get("mappingStatus"))
                        && Objects.equals(originalRaw, node.attributes().get("path")))
            .map(GraphNode::id)
            .forEach(destinations::add);
      for (String destination : destinations.stream().distinct().toList()) {
        EdgeType type = trigger.type() == NodeType.SCREEN ? EdgeType.CALLS : EdgeType.TRIGGERS;
        String id =
            ApplicationGraph.id(NodeType.COMPONENT, type + ":" + b.triggerId() + ":" + destination);
        var old = edges.get(id);
        List<AnalysisEvidence> combined = new ArrayList<>(proof);
        if (old != null) combined.addAll(old.evidence());
        Confidence confidence = resolved.confidence();
        var endpoint = nodes.get(destination);
        if (confidence == Confidence.CONFIRMED
            && endpoint != null
            && endpoint.confidence() != Confidence.CONFIRMED) confidence = endpoint.confidence();
        if (endpoint != null && "PROVEN".equals(endpoint.attributes().get("servletMappingStatus")))
          combined.addAll(
              endpoint.evidence().stream()
                  .filter(
                      evidence ->
                          Objects.toString(evidence.detail(), "").contains("servlet mapping 已證明"))
                  .toList());
        edges.put(
            id,
            new Relationship(
                id,
                type,
                b.triggerId(),
                destination,
                confidence,
                source,
                combined.stream().distinct().sorted().toList()));
      }
    }
    removeUnusedRequestEndpoints(nodes, behaviors.values(), edges.values());
    var enriched =
        new ApplicationGraph(
            graph.application(),
            List.copyOf(nodes.values()),
            List.copyOf(edges.values()),
            diagnostics.stream().distinct().toList(),
            graph.apiContracts(),
            graph.schemaVersion(),
            List.copyOf(behaviors.values()),
            graph.validationRules());
    return hidePrivateLocations(enriched);
  }

  private static String templatePath(String raw) {
    if (raw == null) return null;
    var matcher =
        java.util.regex.Pattern.compile(
                "\\$\\{\\s*([A-Za-z_][A-Za-z0-9_]*(?:\\s*\\.\\s*[A-Za-z_][A-Za-z0-9_]*)*)\\s*}")
            .matcher(raw);
    StringBuffer text = new StringBuffer();
    while (matcher.find())
      matcher.appendReplacement(
          text,
          java.util.regex.Matcher.quoteReplacement(
              "{" + matcher.group(1).replaceAll("\\s+", "") + "}"));
    matcher.appendTail(text);
    return text.toString();
  }

  private static String resolveRelative(String base, String raw) {
    Map<String, String> slots = new LinkedHashMap<>();
    var matcher = java.util.regex.Pattern.compile("\\{[^{}]*}").matcher(raw);
    StringBuffer clean = new StringBuffer();
    while (matcher.find()) {
      String slot = "__ST_SLOT_" + slots.size() + "__";
      slots.put(slot, matcher.group());
      matcher.appendReplacement(clean, slot);
    }
    matcher.appendTail(clean);
    String result = java.net.URI.create(base).resolve(clean.toString()).normalize().toString();
    for (var slot : slots.entrySet()) result = result.replace(slot.getKey(), slot.getValue());
    return result;
  }

  private static String relativeRequestPath(
      String raw, String trigger, ApplicationGraph graph, RequestDirectories directories) {
    if (raw == null
        || raw.isBlank()
        || raw.startsWith("/")
        || raw.startsWith("#")
        || raw.startsWith("{")
        || raw.startsWith("${")
        || raw.contains(":")
        || raw.contains("<")) return null;
    Set<String> owners = new TreeSet<>();
    graph.relationships().stream()
        .filter(e -> e.type() == EdgeType.CONTAINS && e.to().equals(trigger))
        .forEach(e -> owners.add(e.from()));
    graph.nodes().stream()
        .filter(n -> n.id().equals(trigger) && n.type() == NodeType.SCREEN)
        .forEach(n -> owners.add(n.id()));
    var bases = directories.of(owners);
    if (bases.size() != 1) return null;
    try {
      return resolveRelative(bases.iterator().next(), raw);
    } catch (Exception ignored) {
      return null;
    }
  }

  public static List<String> requestDirectories(ApplicationGraph graph, Set<String> owners) {
    return new RequestDirectories(graph).of(owners);
  }

  /**
   * Request directories against one fixed graph; HANDLED_BY, RENDERS and FORWARDS_TO edges are
   * indexed once, not rescanned per owner.
   */
  public static final class RequestDirectories {
    private final Map<String, List<GraphNode>> nodesById = new HashMap<>();
    private final Map<String, List<String>> handlersByView = new HashMap<>();
    private final Map<String, Set<String>> endpointsByHandler = new HashMap<>();
    private final Map<String, List<UrlResolution.Endpoint>> routesById = new HashMap<>();
    private final Set<String> redirects = new HashSet<>();

    public RequestDirectories(ApplicationGraph graph) {
      for (var n : graph.nodes()) {
        nodesById.computeIfAbsent(n.id(), k -> new ArrayList<>()).add(n);
        if ("REDIRECT".equals(n.attributes().get("category"))) redirects.add(n.id());
        if (n.type() == NodeType.ENDPOINT) {
          var e =
              new UrlResolution.Endpoint(
                  n.id(),
                  n.attributes().getOrDefault("path", ""),
                  n.attributes().getOrDefault("httpMethod", "ANY"),
                  n.evidence());
          if (Set.of("GET", "ANY").contains(e.method()))
            routesById.computeIfAbsent(e.id(), k -> new ArrayList<>()).add(e);
        }
      }
      for (var e : graph.relationships()) {
        if (e.type() == EdgeType.RENDERS || e.type() == EdgeType.FORWARDS_TO)
          handlersByView.computeIfAbsent(e.to(), k -> new ArrayList<>()).add(e.from());
        if (e.type() == EdgeType.HANDLED_BY)
          endpointsByHandler.computeIfAbsent(e.to(), k -> new HashSet<>()).add(e.from());
      }
    }

    public List<String> of(Set<String> owners) {
      Set<String> bases = new TreeSet<>();
      for (String owner : owners) {
        var paths = new TreeSet<String>();
        for (String handler : new HashSet<>(handlersByView.getOrDefault(owner, List.of())))
          for (String endpoint : endpointsByHandler.getOrDefault(handler, Set.of()))
            if (!redirects.contains(endpoint))
              routesById.getOrDefault(endpoint, List.of()).forEach(r -> paths.add(r.path()));
        nodesById.getOrDefault(owner, List.of()).stream()
            .filter(n -> n.type() == NodeType.SCREEN)
            .forEach(
                n -> {
                  String view = n.attributes().getOrDefault("view", "");
                  if (n.attributes().containsKey("sourceRequestPaths")
                      && n.evidence().stream()
                          .anyMatch(e -> e.parser().equals("StrutsRequestPath"))) {
                    paths.clear();
                    for (String request : n.attributes().get("sourceRequestPaths").split("\\u001f"))
                      paths.add(request);
                    return;
                  }
                  if (!view.toLowerCase(Locale.ROOT).contains("/web-inf/")
                      && !view.contains("/resources/templates/"))
                    for (String alias :
                        n.attributes().getOrDefault("routeAliases", "").split("\\u001f")) {
                      String path = alias.split("[?#]", 2)[0];
                      if (path.startsWith("/")
                          && !path.startsWith("//")
                          && !path.contains("..")
                          && !path.contains("{")
                          && !path.contains(":")
                          && (path.endsWith(".jsp") || path.endsWith(".html"))
                          && view.endsWith(path)) paths.add(path);
                    }
                });
        if (paths.isEmpty()) return List.of();
        for (String path : paths) {
          String base = path.substring(0, path.lastIndexOf('/') + 1);
          if (!base.startsWith("/") || base.contains("{")) return List.of();
          bases.add(base);
        }
      }
      return List.copyOf(bases);
    }
  }

  private static final class Lazy<T> {
    private final java.util.function.Supplier<T> supplier;
    private T value;

    Lazy(java.util.function.Supplier<T> supplier) {
      this.supplier = supplier;
    }

    T get() {
      if (value == null) value = supplier.get();
      return value;
    }
  }

  private static boolean frontendRequest(GraphNode node, String url, String method) {
    return node != null
        && "javascript-request".equals(node.attributes().get("origin"))
        && Objects.equals(url, node.attributes().get("path"))
        && Objects.equals(method, node.attributes().get("httpMethod"));
  }

  /** The same user.home redaction hidePrivateLocations applies to every graph string. */
  public static String hidePrivateLocation(String text) {
    return redactHome(text, homeForms());
  }

  /**
   * Replaces each home path that ends at a path boundary; "/root" must not turn "/rootCategory"
   * into "[home]Category" (RV-412).
   */
  static String redactHome(String text, List<String> homes) {
    for (String home : homes)
      // Almost no value holds the home path; skip the regex for those (it is compiled per call).
      if (text.contains(home))
        text =
            text.replaceAll(
                java.util.regex.Pattern.quote(home) + "(?=[/\\\\\"'\\s]|$)",
                java.util.regex.Matcher.quoteReplacement("[home]"));
    return text;
  }

  public static ApplicationGraph hidePrivateLocations(ApplicationGraph graph) {
    List<String> homes = homeForms();
    if (homes.isEmpty()) return graph;
    try {
      // Source paths are project-relative, so the home path is rarely anywhere; a streaming scan
      // finds that out without building a JSON tree of the whole graph, which took a fifth of the
      // analysis time and most of its memory on large projects (RV-706).
      // The application holds the project's absolute path, which usually is under the home.
      Application application =
          JSON.treeToValue(redact(JSON.valueToTree(graph.application()), homes), Application.class);
      if (!mentionsAny(
          homes,
          graph.nodes(),
          graph.relationships(),
          graph.diagnostics(),
          graph.apiContracts(),
          graph.schemaVersion(),
          graph.behaviors(),
          graph.validationRules()))
        return new ApplicationGraph(
            application,
            graph.nodes(),
            graph.relationships(),
            graph.diagnostics(),
            graph.apiContracts(),
            graph.schemaVersion(),
            graph.behaviors(),
            graph.validationRules());
      return JSON.treeToValue(redact(JSON.valueToTree(graph), homes), ApplicationGraph.class);
    } catch (Exception error) {
      throw new IllegalStateException("圖隱私處理失敗", error);
    }
  }

  /** Whether the JSON of any of the values contains any of the texts, as JSON writes them. */
  private static boolean mentionsAny(List<String> texts, Object... values)
      throws java.io.IOException {
    List<String> needles = new ArrayList<>();
    for (String text : texts) {
      String quoted = JSON.writeValueAsString(text);
      needles.add(quoted.substring(1, quoted.length() - 1));
    }
    int keep = needles.stream().mapToInt(String::length).max().orElse(1) - 1;
    StringBuilder window = new StringBuilder();
    boolean[] found = {false};
    try (java.io.Writer scan =
        new java.io.Writer() {
          @Override
          public void write(char[] buffer, int offset, int length) {
            if (found[0]) return;
            window.append(buffer, offset, length);
            for (String needle : needles)
              if (window.indexOf(needle) >= 0) {
                found[0] = true;
                return;
              }
            if (window.length() > keep) window.delete(0, window.length() - keep);
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        }) {
      for (Object value : values) {
        JSON.writer().without(SerializationFeature.CLOSE_CLOSEABLE).writeValue(scan, value);
        if (found[0]) return true;
      }
    }
    return found[0];
  }

  /**
   * user.home as configured and as its real path, each with '\\' and '/', longest first. Recorded
   * source paths are real paths, which differ from user.home when it is a symbolic link or a
   * Windows 8.3 short name.
   */
  private static List<String> homeForms() {
    String home = System.getProperty("user.home", "");
    if (home.length() < 2) return List.of();
    Set<String> forms = new LinkedHashSet<>();
    forms.add(home);
    try {
      forms.add(java.nio.file.Path.of(home).toRealPath().toString());
    } catch (java.io.IOException
        | java.nio.file.InvalidPathException
        | SecurityException unavailable) {
      // A home that cannot be resolved is still redacted as configured.
    }
    for (String form : List.copyOf(forms)) forms.add(form.replace('\\', '/'));
    List<String> ordered = new ArrayList<>(forms);
    ordered.sort(Comparator.comparingInt(String::length).reversed());
    return ordered;
  }

  private static JsonNode redact(JsonNode node, List<String> homes) {
    if (node.isTextual()) {
      String text = node.asText();
      text = redactHome(text, homes);
      return com.fasterxml.jackson.databind.node.TextNode.valueOf(text);
    }
    if (node.isArray()) {
      var array = JSON.createArrayNode();
      node.forEach(n -> array.add(redact(n, homes)));
      return array;
    }
    if (node.isObject()) {
      var object = JSON.createObjectNode();
      node.fields()
          .forEachRemaining(
              e -> {
                String key = e.getKey();
                for (String home : homes) key = key.replace(home, "[home]");
                object.set(key, redact(e.getValue(), homes));
              });
      return object;
    }
    return node;
  }

  private static List<String> extensions(ProjectInventory inventory, List<Diagnostic> diagnostics) {
    Set<String> result = new TreeSet<>();
    for (var file : inventory.files())
      if (file.getFileName().toString().equals("web.xml"))
        try {
          var document =
              SafeProjectFiles.parseXml(
                  SafeProjectFiles.readUtf8Limited(
                      inventory.root(), file, SafeProjectFiles.MAX_XML_FILE_BYTES),
                  false);
          var mappings = document.getElementsByTagName("servlet-mapping");
          for (int i = 0; i < mappings.getLength(); i++) {
            var patterns =
                ((org.w3c.dom.Element) mappings.item(i)).getElementsByTagName("url-pattern");
            for (int j = 0; j < patterns.getLength(); j++) {
              String value = patterns.item(j).getTextContent().strip();
              if (value.startsWith("*.")) result.add(value);
            }
          }
        } catch (Exception error) {
          var source =
              new SourceLocation(
                  inventory.root().relativize(file).toString().replace('\\', '/'), 1);
          diagnostics.add(
              new Diagnostic(
                  "Servlet 映射無法安全解析",
                  Confidence.UNRESOLVED,
                  source,
                  "URL_MAPPING_UNRESOLVED",
                  List.of(
                      new AnalysisEvidence(
                          source,
                          "UrlResolution",
                          ResolutionStatus.UNRESOLVED,
                          "Servlet 映射無法安全解析"))));
        }
    return List.copyOf(result);
  }

  /**
   * Drops endpoints made up for a script request (origin {@code javascript-request}) once nothing
   * points at them any more: no behavior targets them and no relationship ends at them.
   */
  static void removeUnusedRequestEndpoints(
      Map<String, GraphNode> nodes,
      java.util.Collection<Behavior> behaviors,
      java.util.Collection<Relationship> edges) {
    Set<String> used = new java.util.HashSet<>();
    behaviors.forEach(b -> used.add(b.targetId()));
    edges.forEach(e -> used.add(e.to()));
    nodes
        .entrySet()
        .removeIf(
            entry ->
                "javascript-request".equals(entry.getValue().attributes().get("origin"))
                    && !used.contains(entry.getKey()));
  }
}
