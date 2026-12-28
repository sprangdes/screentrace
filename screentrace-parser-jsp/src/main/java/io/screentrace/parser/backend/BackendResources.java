package io.screentrace.parser.backend;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import io.screentrace.core.ApplicationGraph;
import io.screentrace.core.ApplicationGraph.AnalysisEvidence;
import io.screentrace.core.ApplicationGraph.Confidence;
import io.screentrace.core.ApplicationGraph.Diagnostic;
import io.screentrace.core.ApplicationGraph.EdgeType;
import io.screentrace.core.ApplicationGraph.GraphNode;
import io.screentrace.core.ApplicationGraph.NodeType;
import io.screentrace.core.ApplicationGraph.Relationship;
import io.screentrace.core.ApplicationGraph.ResolutionStatus;
import io.screentrace.core.ApplicationGraph.SourceLocation;
import io.screentrace.parser.backend.DatabaseModel.TableInfo;
import io.screentrace.scanner.ProjectScanner.ProjectInventory;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Adds what the application uses behind its handlers and pages: operations of other systems (ADR
 * 0198) and the database's tables, columns and connections (ADR 0199). It reads source only; it
 * never connects to a service or a database.
 */
public final class BackendResources {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SERVICE_PARSER = "ExternalServiceAnalyzer";
  private static final String DATABASE_PARSER = "DatabaseSchemaAnalyzer";

  /** Beyond this many ways into one place only the handler is kept, not the calls in between. */
  private static final int MAX_PATHS = 50;

  private final JavaProject project;
  private final Reach reach;
  private final Map<String, GraphNode> nodes = new TreeMap<>();
  private final Map<String, Relationship> edges = new TreeMap<>();
  private final List<Diagnostic> diagnostics;
  private final Map<Node, List<Reach.Path>> ways = new IdentityHashMap<>();

  private BackendResources(ApplicationGraph graph, JavaProject project, Reach reach) {
    this.project = project;
    this.reach = reach;
    graph.nodes().forEach(n -> nodes.put(n.id(), n));
    graph.relationships().forEach(e -> edges.put(e.id(), e));
    diagnostics = new ArrayList<>(graph.diagnostics());
  }

  public static ApplicationGraph enrich(ApplicationGraph graph, ProjectInventory inventory) {
    var config = ConfigFiles.read(inventory);
    var project = JavaProject.read(inventory);
    var pages = JspSources.read(inventory, project);
    project.link();
    var xml = XmlFiles.read(inventory);
    var flow = new TextFlow(project, config);
    inject(project, config, xml, flow);
    var calls = Calls.read(project, flow);
    var effects = calls.resolved();
    var reach = Reach.read(project, graph, pages);
    var database = DatabaseSchema.read(inventory, project, config, xml, calls, effects, pages);
    var services = ExternalServices.read(inventory, project, config, xml, calls, effects);
    var result = new BackendResources(graph, project, reach);
    database.dataSources.forEach(result::dataSource);
    database.tables.values().forEach(t -> result.table(t, database));
    result.unresolved(database.unresolved);
    services.operations.values().forEach(result::operation);
    result.lost(database, services);
    result.stateWrites(database);
    result.calculations(Calculations.read(project, flow));
    var messages = MessageFiles.read(inventory);
    var rules = ServerRules.read(project, flow, messages, xml);
    result.rules(rules);
    if (!services.offered.isEmpty())
      result.note(
          "專案自己提供的 Web Service 不列入外部服務：" + String.join("、", services.offered), "OFFERED_SERVICE");
    result.count(
        project.unreadable(), "個 Java 檔無法讀取，其中的 SQL 與外部服務呼叫沒有分析", "BACKEND_JAVA_UNREADABLE");
    result.count(
        pages.unreadable,
        "個 JSP 的 scriptlet 無法組成完整的 Java，其中的 SQL 與外部服務呼叫沒有分析",
        "BACKEND_JSP_UNREADABLE");
    result.count(xml.unreadable, "個 XML 檔無法讀取，其中的設定、WSDL 或 mapper 沒有分析", "BACKEND_XML_UNREADABLE");
    return new ApplicationGraph(
        graph.application(),
        List.copyOf(result.nodes.values()),
        List.copyOf(result.edges.values()),
        result.diagnostics,
        graph.apiContracts(),
        graph.schemaVersion(),
        graph.behaviors(),
        new RuleTexts(project, flow, messages).complete(graph.validationRules()));
  }

  /** Text Spring XML puts into a bean's properties: SQL, table names, addresses. */
  private static void inject(JavaProject project, ConfigFiles config, XmlFiles xml, TextFlow flow) {
    for (var bean : xml.beans) {
      var type = project.qualified(bean.type());
      if (type == null) continue;
      for (var entry : bean.values().entrySet()) {
        var field = project.field(type, entry.getKey());
        if (field == null || Secrets.named(entry.getKey())) continue;
        List<TextValue> values = new ArrayList<>();
        String key = ConfigFiles.placeholderKey(entry.getValue());
        for (var setting : config.expand(key, entry.getValue(), bean.place(entry.getKey()))) {
          var text = TextValue.literal(setting.value(), setting.source());
          values.add(setting.key() == null ? text : text.withKey(setting.key()));
        }
        flow.inject(field.owner().qualified(), entry.getKey(), values);
      }
    }
  }

  // ---- database

  private void dataSource(DatabaseModel.DataSource source) {
    Map<String, String> attributes = new TreeMap<>();
    put(attributes, "kind", source.kind());
    put(attributes, "target", source.target());
    put(attributes, "product", source.product());
    put(attributes, "driver", source.driver());
    node(
        NodeType.DATA_SOURCE,
        source.name() + "|" + source.target(),
        source.name(),
        attributes,
        source.source(),
        ResolutionStatus.CONFIRMED,
        DATABASE_PARSER);
  }

  private void table(TableInfo table, DatabaseModel database) {
    Map<String, String> attributes = new TreeMap<>();
    attributes.put("kind", table.kind);
    put(attributes, "schema", table.schema);
    put(attributes, "table", table.name);
    put(attributes, "comment", table.comment);
    put(attributes, "entity", table.entity);
    put(attributes, "link", table.link);
    if (table.dynamic) attributes.put("dynamic", "true");
    attributes.put("bases", String.join(",", table.bases.stream().map(Enum::name).toList()));
    putList(attributes, "notes", table.notes);
    putList(
        attributes,
        "definitions",
        table.definitions.stream().map(BackendResources::place).toList());
    putList(
        attributes,
        "stateScripts",
        database.scriptWrites.stream()
            .filter(w -> w.table() == table)
            .map(
                w -> {
                  Map<String, Object> row = new LinkedHashMap<>();
                  row.put("column", column(table, w.column()));
                  if (w.value() != null) row.put("value", w.value());
                  else row.put("copied", w.copied());
                  row.put("how", w.how());
                  row.put("source", place(w.source()));
                  return row;
                })
            .distinct()
            .limit(200)
            .toList());
    putList(attributes, "columns", table.columns.values().stream().map(this::column).toList());
    putList(
        attributes,
        "relations",
        table.relations.stream()
            .map(
                r -> {
                  Map<String, Object> row = new LinkedHashMap<>();
                  row.put("columns", r.columns());
                  row.put("table", label(r.table()));
                  row.put("otherColumns", r.otherColumns());
                  row.put("basis", r.basis().name());
                  if (r.source() != null) row.put("source", place(r.source()));
                  return row;
                })
            .distinct()
            .toList());
    var status =
        table.dynamic
            ? ResolutionStatus.UNRESOLVED
            : table.bases.stream().anyMatch(b -> b != DatabaseModel.Basis.SQL)
                    || table.usages.stream()
                        .anyMatch(u -> u.resolution == ResolutionStatus.CONFIRMED)
                ? ResolutionStatus.CONFIRMED
                : ResolutionStatus.INFERRED;
    usages(
        NodeType.DATABASE_OBJECT,
        table.kind + "|" + table.key(),
        table.label(),
        attributes,
        table.definitions.isEmpty() ? null : table.definitions.get(0),
        status,
        table.usages);
  }

  private String label(String key) {
    // "SCHEMA.TABLE"; a table without a schema has an empty first part.
    return key.startsWith(".") ? key.substring(1) : key;
  }

  private Map<String, Object> column(DatabaseModel.ColumnInfo column) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("name", column.name);
    if (column.key) row.put("key", true);
    if (column.nullable != null) row.put("nullable", column.nullable);
    if (!column.defaults.isEmpty())
      row.put(
          "defaults",
          column.defaults.stream()
              .map(
                  d -> {
                    Map<String, Object> value = new LinkedHashMap<>();
                    value.put("value", d.value());
                    value.put("source", place(d.source()));
                    return value;
                  })
              .toList());
    if (column.comment != null) row.put("comment", column.comment);
    if (column.property != null) row.put("property", column.property);
    // The strongest statement first; what the code only shows as a Java type is not a column type.
    var types = new ArrayList<Map<String, Object>>();
    column.types.stream()
        .sorted(java.util.Comparator.comparing(DatabaseModel.TypeFact::basis))
        .forEach(
            t -> {
              Map<String, Object> type = new LinkedHashMap<>();
              type.put("type", t.type());
              type.put("basis", t.basis().name());
              if (types.stream()
                  .noneMatch(
                      x ->
                          x.get("type").equals(t.type())
                              && x.get("basis").equals(t.basis().name()))) {
                if (t.source() != null) type.put("source", place(t.source()));
                types.add(type);
              }
            });
    if (!types.isEmpty()) row.put("types", types);
    if (!column.roles.isEmpty()) row.put("roles", column.roles);
    row.put("bases", column.bases.stream().map(Enum::name).toList());
    if (column.inferred && column.bases.stream().allMatch(b -> b == DatabaseModel.Basis.SQL))
      row.put("inferred", true);
    row.put(
        "sources",
        column.sources.stream()
            .sorted(DatabaseModel.BY_PLACE)
            .limit(10)
            .map(BackendResources::place)
            .toList());
    return row;
  }

  /** SQL whose table is unknown: one entry for each place, so it can be looked up by hand. */
  private void unresolved(List<DatabaseModel.Usage> list) {
    Map<String, List<DatabaseModel.Usage>> places = new TreeMap<>();
    for (var usage : list)
      places
          .computeIfAbsent(
              usage.in
                  + "|"
                  + (usage.source == null ? "" : usage.source.file() + ":" + usage.source.line()),
              k -> new ArrayList<>())
          .add(usage);
    for (var entry : places.entrySet()) {
      Map<String, String> attributes = new TreeMap<>();
      attributes.put("kind", "UNRESOLVED_SQL");
      usages(
          NodeType.DATABASE_OBJECT,
          "UNRESOLVED_SQL|" + entry.getKey(),
          entry.getValue().get(0).in,
          attributes,
          null,
          ResolutionStatus.UNRESOLVED,
          entry.getValue());
    }
  }

  private void usages(
      NodeType type,
      String key,
      String name,
      Map<String, String> attributes,
      SourceLocation definition,
      ResolutionStatus status,
      List<DatabaseModel.Usage> usages) {
    List<Map<String, Object>> rows = new ArrayList<>();
    Map<String, Way> from = new TreeMap<>();
    SourceLocation source = definition;
    for (var usage : usages) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("access", usage.access);
      row.put("in", usage.in);
      if (!usage.via.isEmpty()) row.put("via", usage.via);
      if (usage.source != null) row.put("source", place(usage.source));
      row.put("resolution", usage.resolution.name());
      if (usage.sql != null) row.put("sql", usage.sql);
      if (!usage.read.isEmpty()) row.put("read", usage.read);
      if (!usage.written.isEmpty()) row.put("written", usage.written);
      if (!usage.filtered.isEmpty()) row.put("filtered", usage.filtered);
      if (!usage.notes.isEmpty()) row.put("notes", usage.notes);
      if (usage.dataSource != null) row.put("dataSource", usage.dataSource);
      var paths = usage.member == null ? page(usage.in) : ways(usage.member);
      if (!paths.isEmpty()) row.put("from", from(paths));
      if (rows.contains(row)) continue;
      rows.add(row);
      if (source == null) source = usage.source;
      for (var path : paths)
        from.merge(path.from(), new Way(path.resolution(), usage.source), Way::better);
    }
    rows.sort(java.util.Comparator.comparing(BackendResources::order));
    putList(attributes, "usages", rows);
    String id = node(type, key, name, attributes, source, status, DATABASE_PARSER);
    if (id != null)
      from.forEach((start, way) -> edge(EdgeType.ACCESSES, start, id, way, DATABASE_PARSER));
  }

  /** A page whose own tags hold the SQL. */
  private List<Reach.Path> page(String file) {
    List<Reach.Path> result = new ArrayList<>();
    for (var node : nodes.values())
      if (node.type() == NodeType.SCREEN
          && node.source() != null
          && node.source().file().equals(file))
        result.add(new Reach.Path(node.id(), List.of(file), ResolutionStatus.CONFIRMED));
    return result;
  }

  private static String order(Map<String, Object> row) {
    return row.get("in") + "|" + row.get("source") + "|" + row.get("access") + "|" + row.get("sql");
  }

  // ---- external services

  private void operation(ExternalModel.Operation operation) {
    Map<String, String> attributes = new TreeMap<>();
    attributes.put("protocol", operation.protocol);
    put(attributes, "service", operation.service);
    put(attributes, "operation", operation.name);
    put(attributes, "client", operation.client);
    put(attributes, "httpMethod", operation.method);
    put(attributes, "namespace", operation.namespace);
    put(attributes, "soapAction", operation.action);
    put(attributes, "soapVersion", operation.soapVersion);
    put(attributes, "style", operation.style);
    put(attributes, "contentType", operation.contentType);
    put(attributes, "requestBasis", operation.requestBasis);
    put(attributes, "responseBasis", operation.responseBasis);
    putList(
        attributes,
        "addresses",
        operation.addresses.values().stream()
            .map(
                a -> {
                  Map<String, Object> row = new LinkedHashMap<>();
                  row.put("url", a.url());
                  if (a.key() != null) row.put("key", a.key());
                  if (!a.known()) row.put("unresolved", true);
                  if (a.source() != null) row.put("source", place(a.source()));
                  return row;
                })
            .toList());
    fields(attributes, "headers", operation.headers);
    fields(attributes, "soapHeader", operation.soapHeader);
    fields(attributes, "request", operation.request);
    fields(attributes, "response", operation.response);
    fields(attributes, "faults", operation.faults);
    putList(attributes, "notes", operation.notes);
    List<Map<String, Object>> rows = new ArrayList<>();
    Map<String, Way> from = new TreeMap<>();
    for (var usage : operation.usages) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("in", usage.in);
      if (!usage.via.isEmpty()) row.put("via", usage.via);
      if (usage.source != null) row.put("source", place(usage.source));
      var paths = ways(usage.member);
      if (!paths.isEmpty()) row.put("from", from(paths));
      if (!rows.contains(row)) rows.add(row);
      for (var path : paths)
        from.merge(path.from(), new Way(path.resolution(), usage.source), Way::better);
    }
    rows.sort(java.util.Comparator.comparing(BackendResources::order));
    putList(attributes, "usages", rows);
    String name =
        operation.name.isEmpty()
            ? (operation.usages.isEmpty() ? operation.protocol : operation.usages.get(0).in)
            : operation.name;
    var source =
        operation.definition != null || operation.usages.isEmpty()
            ? operation.definition
            : operation.usages.get(0).source;
    String id =
        node(
            NodeType.INTEGRATION,
            operation.key,
            name,
            attributes,
            source,
            operation.resolution,
            SERVICE_PARSER);
    if (id != null)
      from.forEach((start, way) -> edge(EdgeType.CALLS, start, id, way, SERVICE_PARSER));
  }

  // ---- who gets there

  private record Way(ResolutionStatus resolution, SourceLocation source) {
    static Way better(Way a, Way b) {
      return b.resolution() == ResolutionStatus.CONFIRMED
              && a.resolution() != ResolutionStatus.CONFIRMED
          ? b
          : a;
    }
  }

  private List<Reach.Path> ways(Node member) {
    return member == null ? List.of() : ways.computeIfAbsent(member, this::find);
  }

  /**
   * SQL objects and clients are often built when the bean starts and used later. What a
   * constructor, a field or a setter prepares is reached by whoever reaches the class's methods, a
   * conclusion and not a proof.
   */
  private List<Reach.Path> find(Node member) {
    var direct = reach.to(member);
    if (!direct.isEmpty()) return direct;
    boolean prepares =
        !(member instanceof MethodDeclaration method)
            || method
                .getNameAsString()
                .matches("init\\w*|set[A-Z]\\w*|afterPropertiesSet|_init\\w*")
            || method.getAnnotationByName("PostConstruct").isPresent();
    var type = project.enclosing(member);
    if (!prepares || type == null) return List.of();
    var through = members(type.node().getMembers());
    if (through.isEmpty())
      // An object of a class that only holds one statement: whoever creates it.
      for (var unit : project.units())
        for (var created : unit.findAll(ObjectCreationExpr.class)) {
          if (!created.getType().getNameAsString().equals(type.name())) continue;
          var owner = project.enclosing(created);
          if (owner != null && !owner.qualified().equals(type.qualified()))
            through.addAll(members(owner.node().getMembers()));
        }
    Map<String, Reach.Path> result = new TreeMap<>();
    for (var path : through)
      result.putIfAbsent(
          path.from(), new Reach.Path(path.from(), path.steps(), ResolutionStatus.INFERRED));
    return List.copyOf(result.values());
  }

  private List<Reach.Path> members(Collection<? extends Node> members) {
    List<Reach.Path> result = new ArrayList<>();
    for (var member : members)
      if (member instanceof CallableDeclaration<?>) result.addAll(reach.to(member));
    return result;
  }

  private static List<Map<String, Object>> from(List<Reach.Path> paths) {
    List<Map<String, Object>> rows = new ArrayList<>();
    for (var path : paths) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("id", path.from());
      if (rows.size() < MAX_PATHS) row.put("path", path.steps());
      row.put("resolution", path.resolution().name());
      rows.add(row);
    }
    return rows;
  }

  /** Marks handlers and pages with calls that lead out of sight, unless the target is known. */
  private void lost(DatabaseModel database, ExternalModel services) {
    var known = new java.util.HashSet<String>();
    for (var table : database.tables.values())
      for (var usage : table.usages) if (usage.member != null) known.add(owner(usage.member));
    for (var id : List.copyOf(nodes.keySet())) {
      List<Map<String, Object>> rows = new ArrayList<>();
      for (var item : reach.lost(id)) {
        if (item.type() != null) {
          String type = item.type().qualified();
          if (known.contains(type)
              || item.type().name().endsWith("Repository")
              || services.operations.keySet().stream()
                  .anyMatch(k -> k.startsWith("typed|" + type + "|"))) continue;
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("in", item.in());
        row.put("call", item.call());
        row.put("reason", item.reason());
        row.put("source", place(item.source()));
        rows.add(row);
      }
      if (rows.isEmpty()) continue;
      var node = nodes.get(id);
      Map<String, String> attributes = new TreeMap<>(node.attributes());
      attributes.put("unfollowedCalls", json(rows));
      nodes.put(
          id,
          new GraphNode(
              id,
              node.type(),
              node.name(),
              attributes,
              node.source(),
              node.confidence(),
              node.evidence(),
              node.audience()));
    }
  }

  /** Adds a JSON row list to a handler's attribute, after the rows it already has. */
  private void append(String id, String name, List<Map<String, Object>> rows) {
    var node = nodes.get(id);
    if (node == null || rows.isEmpty()) return;
    List<Object> all = new ArrayList<>();
    String before = node.attributes().get(name);
    if (before != null)
      try {
        for (var item : JSON.readTree(before)) all.add(item);
      } catch (JsonProcessingException impossible) {
        throw new IllegalStateException(impossible);
      }
    all.addAll(rows);
    Map<String, String> attributes = new TreeMap<>(node.attributes());
    attributes.put(name, json(all));
    nodes.put(
        id,
        new GraphNode(
            id,
            node.type(),
            node.name(),
            attributes,
            node.source(),
            node.confidence(),
            node.evidence(),
            node.audience()));
  }

  /** State columns written by SQL join the states written to Java fields (ADR 0160, 0201). */
  private void stateWrites(DatabaseModel database) {
    Map<String, java.util.TreeSet<String>> values = new TreeMap<>();
    Map<String, List<String>> declared = new TreeMap<>();
    for (var write : database.stateWrites) {
      if (write.value() != null)
        values
            .computeIfAbsent(name(database, write), k -> new java.util.TreeSet<>())
            .add(write.value());
      // An enum's constants come in the order it declares them.
      if (!write.values().isEmpty()) declared.putIfAbsent(name(database, write), write.values());
    }
    declared.forEach(
        (name, all) -> {
          if (all.containsAll(values.getOrDefault(name, new java.util.TreeSet<>()))) return;
          declared.put(name, List.of());
        });
    Map<String, List<Map<String, Object>>> byHandler = new TreeMap<>();
    for (var write : database.stateWrites) {
      for (var path : ways(write.decidedBy())) {
        var node = nodes.get(path.from());
        if (node == null || node.type() != NodeType.HANDLER) continue;
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("depth", path.steps().size() - 1);
        row.put("in", write.in());
        row.put("enum", name(database, write));
        row.put("kind", "SQL");
        var all = declared.getOrDefault(name(database, write), List.of());
        row.put(
            "values",
            all.isEmpty()
                ? values.getOrDefault(name(database, write), new java.util.TreeSet<>())
                : all);
        row.put("field", column(database.current(write.table()), write.column()));
        if (write.value() != null) row.put("value", write.value());
        if (!write.before().isEmpty()) row.put("from", write.before());
        if (write.created()) row.put("fromCreated", true);
        if (write.beforePartial()) row.put("fromPartial", true);
        row.put(
            "resolution",
            write.value() == null
                ? ResolutionStatus.UNRESOLVED.name()
                : write.reason() != null
                    ? ResolutionStatus.INFERRED.name()
                    : path.resolution().name());
        if (write.reason() != null) row.put("reason", write.reason());
        if (write.value() == null) row.put("reason", "值由 " + write.expression() + " 決定");
        row.put("source", place(write.source()));
        var rows = byHandler.computeIfAbsent(path.from(), k -> new ArrayList<>());
        if (!rows.contains(row)) rows.add(row);
      }
    }
    byHandler.forEach((id, rows) -> append(id, "stateChanges", rows));
  }

  private static String name(DatabaseModel database, DatabaseModel.StateWrite write) {
    var table = database.current(write.table());
    return table.label() + "." + column(table, write.column());
  }

  /** The column's name as first found, however a statement spells its case. */
  private static String column(TableInfo table, String name) {
    var column = table.columns.get(name.toUpperCase(java.util.Locale.ROOT));
    return column == null ? name : column.name;
  }

  /** Methods that compute an amount, on each handler whose code runs them. */
  private void calculations(List<Calculations.Calculation> list) {
    Map<String, List<Map<String, Object>>> byHandler = new TreeMap<>();
    for (var item : list)
      for (var path : reach.to(item.method())) {
        var node = nodes.get(path.from());
        if (node == null || node.type() != NodeType.HANDLER) continue;
        byHandler.computeIfAbsent(path.from(), k -> new ArrayList<>()).add(item.json());
      }
    byHandler.forEach((id, rows) -> append(id, "calculations", rows));
  }

  /** What server code refuses, and who may call it, on each handler; URL rules on the endpoint. */
  private void rules(ServerRules rules) {
    rows(rules.checks).forEach((id, rows) -> append(id, "serverChecks", rows));
    rows(rules.access).forEach((id, rows) -> append(id, "accessRules", rows));
    for (var node : List.copyOf(nodes.values())) {
      String path = node.attributes().get("path");
      if (node.type() != NodeType.ENDPOINT || path == null) continue;
      var rule = rules.rule(path, node.attributes().get("httpMethod"));
      if (rule != null) append(node.id(), "accessRules", List.of(rule));
    }
  }

  /** Each handler's rows, those of the methods it calls first in the order the calls go down. */
  private Map<String, List<Map<String, Object>>> rows(List<ServerRules.Found> found) {
    record Row(int depth, Map<String, Object> json) {}
    Map<String, List<Row>> byHandler = new TreeMap<>();
    for (var item : found)
      for (var path : reach.to(item.member())) {
        var node = nodes.get(path.from());
        if (node == null || node.type() != NodeType.HANDLER) continue;
        Map<String, Object> row = new LinkedHashMap<>(item.json());
        row.put("resolution", path.resolution().name());
        byHandler
            .computeIfAbsent(path.from(), k -> new ArrayList<>())
            .add(new Row(path.steps().size(), row));
      }
    Map<String, List<Map<String, Object>>> result = new TreeMap<>();
    byHandler.forEach(
        (id, rows) ->
            result.put(
                id,
                rows.stream()
                    .sorted(
                        java.util.Comparator.comparingInt(Row::depth)
                            .thenComparing(r -> order(r.json())))
                    .map(Row::json)
                    .distinct()
                    .toList()));
    return result;
  }

  private String owner(Node member) {
    var type = project.enclosing(member);
    return type == null ? "" : type.qualified();
  }

  // ---- graph parts

  private String node(
      NodeType type,
      String key,
      String name,
      Map<String, String> attributes,
      SourceLocation source,
      ResolutionStatus status,
      String parser) {
    if (source == null) return null; // nothing to show for it, so nothing is claimed
    String id = ApplicationGraph.id(type, key);
    nodes.put(
        id,
        new GraphNode(
            id,
            type,
            name,
            attributes,
            source,
            Confidence.valueOf(status.name()),
            List.of(new AnalysisEvidence(source, parser, status, null))));
    return id;
  }

  private void edge(EdgeType type, String from, String to, Way way, String parser) {
    var source = way.source() == null ? nodes.get(to).source() : way.source();
    String id = type.name().toLowerCase(java.util.Locale.ROOT) + ":" + from + ">" + to;
    edges.put(
        id,
        new Relationship(
            id,
            type,
            from,
            to,
            Confidence.valueOf(way.resolution().name()),
            source,
            List.of(new AnalysisEvidence(source, parser, way.resolution(), null))));
  }

  private void count(int number, String message, String code) {
    if (number > 0) note(number + " " + message, code);
  }

  private void note(String message, String code) {
    diagnostics.add(new Diagnostic(message, Confidence.UNRESOLVED, null, code, List.of()));
  }

  private static Map<String, Object> place(SourceLocation source) {
    Map<String, Object> result = new LinkedHashMap<>();
    result.put("file", source.file());
    result.put("line", source.line());
    return result;
  }

  private static void put(Map<String, String> attributes, String name, String value) {
    if (value != null && !value.isEmpty()) attributes.put(name, value);
  }

  private static void putList(Map<String, String> attributes, String name, Collection<?> values) {
    if (!values.isEmpty()) attributes.put(name, json(values));
  }

  private static void fields(
      Map<String, String> attributes, String name, List<MessageField> fields) {
    putList(attributes, name, fields.stream().map(MessageField::json).toList());
  }

  private static String json(Object value) {
    try {
      return JSON.writeValueAsString(value);
    } catch (JsonProcessingException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
