package io.screentrace.parser.backend;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import io.screentrace.core.ApplicationGraph.SourceLocation;
import io.screentrace.parser.backend.JavaProject.TypeInfo;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The calls that leave the application: SQL handed to a database API, requests sent to another
 * server, and what the same method says about them (headers, bodies, columns and fields read back).
 * A call whose text comes in as a parameter is reported at each place that fills the parameter in.
 */
final class Calls {
  enum Kind {
    SQL,
    ENTITY_QUERY,
    PROCEDURE,
    INSERT_TABLE,
    MAPPED,
    ENTITY,
    HTTP,
    AXIS_CALL,
    SOAP_CONNECTION,
    AXIS_CLIENT,
    SPRING_WS,
    DYNAMIC_CLIENT,
    OTHER
  }

  /**
   * One such call. {@code texts} hold what the program passes, by role ({@code sql}, {@code
   * address}, {@code body}, {@code action}); {@code facts} what the call itself says.
   */
  record Effect(
      Kind kind,
      Map<String, List<TextValue>> texts,
      Map<String, String> facts,
      Node member,
      Node node,
      List<Node> through) {
    List<TextValue> text(String role) {
      return texts.getOrDefault(role, List.of());
    }
  }

  /** A named value a method sends or reads: a parameter, a JSON key, an element, a column. */
  record Named(String name, String type, List<TextValue> value, SourceLocation source) {}

  /** What one method says around its outgoing calls. */
  static final class Facts {
    final List<Named> headers = new ArrayList<>();
    final List<Named> parameters = new ArrayList<>();
    final List<Built> json = new ArrayList<>();
    final List<Built> built = new ArrayList<>();

    /** Entries put into maps, by the map's variable, and the map this method sends as its body. */
    final List<Built> mapped = new ArrayList<>();

    String bodyMap;

    /** Which object was put inside which: owner variable, child variable. */
    final List<String[]> inside = new ArrayList<>();

    /** Text given to an element built earlier: its variable. */
    final Map<String, List<TextValue>> content = new LinkedHashMap<>();

    final List<Named> rpcParameters = new ArrayList<>();
    final List<Named> reads = new ArrayList<>();
    final List<Named> columnReads = new ArrayList<>();
    final Map<String, TypeInfo> responseTypes = new LinkedHashMap<>();
    List<TextValue> body = List.of();
    List<TextValue> httpMethod = List.of();
    List<TextValue> endpoint = List.of();
    List<TextValue> operation = List.of();
    List<TextValue> action = List.of();
    String returnType;

    /** Values set on prepared statements: variable, position from 1, Java type. */
    final List<Setter> setters = new ArrayList<>();

    /** Methods of the same class this one calls directly. */
    final Set<Node> helpers = new LinkedHashSet<>();
  }

  /**
   * A part of a message the program builds step by step: the variable of what it is put in, and the
   * variable that then stands for it (each may be null).
   */
  record Built(String owner, String variable, Named named) {}

  record Setter(
      String variable, int position, String type, List<TextValue> value, SourceLocation source) {}

  /** A call to a project method with the texts it passes; {@code values} are those of an array. */
  private record Site(
      Node member,
      MethodCallExpr call,
      List<List<TextValue>> arguments,
      List<List<TextValue>> values) {}

  /** A value and the method that decides it: a constant may be passed through several calls. */
  record Given(Node member, TextValue value) {}

  /**
   * A name read inside a small helper that is told the name: {@code text(element, "brand")}. {@code
   * from} is the parameter that is read, or -1.
   */
  private record ToldRead(Node member, TextValue name, boolean attribute, String type, int from) {}

  /** A call on a value of a project type, for generated service clients and repositories. */
  record TypedCall(Node member, MethodCallExpr call, TypeInfo type) {}

  private static final int MAX_THROUGH = 4;
  private static final int MAX_TOLD = 20_000;

  private final JavaProject project;
  private final TextFlow flow;
  private final List<Effect> found = new ArrayList<>();
  private final Map<Node, Facts> facts = new IdentityHashMap<>();
  private final Map<Node, List<Site>> sites = new IdentityHashMap<>();
  final List<TypedCall> typedCalls = new ArrayList<>();

  /** String literals some reported SQL starts at: they need no second look. */
  private final Set<String> usedSql = new java.util.HashSet<>();

  private final List<ToldRead> toldReads = new ArrayList<>();
  private final Answers answers;

  private Calls(JavaProject project, TextFlow flow) {
    this.project = project;
    this.flow = flow;
    this.answers =
        new Answers(
            project,
            this::constant,
            call ->
                flow.targets(call).stream()
                    .map(JavaProject.MethodRef::method)
                    .filter(m -> m.getBody().isPresent())
                    .toList());
  }

  /** The one text an expression always has, or null. */
  String constant(Expression e) {
    var text = flow.textOf(e);
    return text.size() == 1 && text.get(0).known() ? text.get(0).render() : null;
  }

  static Calls read(JavaProject project, TextFlow flow) {
    var calls = new Calls(project, flow);
    for (var unit : project.units()) {
      for (var callable : unit.findAll(CallableDeclaration.class))
        // An anonymous class's methods run where they are written, as part of the outer method.
        if (project.callable(callable) == callable) calls.member(callable);
      for (var field : unit.findAll(FieldDeclaration.class))
        if (field.getParentNode().map(p -> !(p instanceof ObjectCreationExpr)).orElse(false))
          calls.member(field);
      for (var block : unit.findAll(InitializerDeclaration.class)) calls.member(block);
    }
    for (int i = 0; i < calls.toldReads.size() && i < MAX_TOLD; i++)
      calls.told(calls.toldReads.get(i));
    return calls;
  }

  /** The name a helper reads, at each place that tells it. */
  private void told(ToldRead read) {
    if (!(read.member() instanceof CallableDeclaration<?> callable)) return;
    for (var site : sites.getOrDefault(callable, List.of())) {
      if (site.member() == read.member()) continue;
      var known = facts.get(site.member());
      if (known == null) continue;
      var from =
          read.from() >= 0 && read.from() < site.call().getArguments().size()
              ? site.call().getArgument(read.from())
              : null;
      String before = from == null ? "" : answers.path(from);
      for (var name : read.name().bind(site.arguments())) {
        if (name.known())
          read(
              known,
              name,
              read.type(),
              site.call(),
              before == null ? "" : before,
              read.attribute());
        else if (name.usesParameter())
          toldReads.add(
              new ToldRead(site.member(), name, read.attribute(), read.type(), parameter(from)));
      }
    }
  }

  private int parameter(Expression from) {
    var member = from == null ? null : project.callable(from);
    if (!(from instanceof NameExpr name) || member == null) return -1;
    for (int i = 0; i < member.getParameters().size(); i++)
      if (member.getParameter(i).getNameAsString().equals(name.getNameAsString())) return i;
    return -1;
  }

  Facts facts(Node member) {
    return facts.getOrDefault(member, new Facts());
  }

  private void member(Node member) {
    var known = new Facts();
    List<Effect> own = new ArrayList<>();
    TextFlow.Listener listener = (call, state) -> call(member, call, state, known, own);
    try {
      if (member instanceof CallableDeclaration<?> callable) flow.follow(callable, listener);
      else if (member instanceof FieldDeclaration f) flow.follow(f, listener);
      else if (member instanceof InitializerDeclaration b) flow.follow(b, listener);
    } catch (StackOverflowError tooDeep) {
      // Generated code nested thousands of levels deep; what was read before it stays.
      own.removeIf(e -> e.texts().isEmpty());
    }
    facts.put(member, known);
    for (var effect : own) found.add(complete(effect, known, own));
  }

  /** Adds what the method set on its only request; with several requests nobody can tell which. */
  private Effect complete(Effect effect, Facts known, List<Effect> own) {
    if (!remote(effect.kind())) return effect;
    long requests = own.stream().filter(e -> remote(e.kind())).count();
    Map<String, List<TextValue>> texts = new LinkedHashMap<>(effect.texts());
    Map<String, String> notes = new LinkedHashMap<>(effect.facts());
    if (requests > 1) notes.put("shared", "true");
    else {
      if (!known.body.isEmpty()) texts.putIfAbsent("body", known.body);
      if (!known.httpMethod.isEmpty()) texts.putIfAbsent("method", known.httpMethod);
      if (!known.action.isEmpty()) texts.putIfAbsent("action", known.action);
      for (var header : known.headers) {
        if (header.name().equalsIgnoreCase("SOAPAction"))
          texts.putIfAbsent("action", header.value());
        if (header.name().equalsIgnoreCase("Content-Type"))
          texts.putIfAbsent("contentType", header.value());
      }
      if (!known.endpoint.isEmpty()) texts.putIfAbsent("address", known.endpoint);
      if (!known.operation.isEmpty()) texts.putIfAbsent("operation", known.operation);
    }
    return new Effect(
        effect.kind(), texts, notes, effect.member(), effect.node(), effect.through());
  }

  static boolean remote(Kind kind) {
    return switch (kind) {
      case HTTP, AXIS_CALL, SOAP_CONNECTION, AXIS_CLIENT, SPRING_WS, DYNAMIC_CLIENT -> true;
      default -> false;
    };
  }

  // ---- one call

  private void call(Node member, Node node, TextFlow.State state, Facts known, List<Effect> own) {
    if (node instanceof ExplicitConstructorInvocationStmt invocation) {
      superCall(member, invocation, state, own);
      return;
    }
    if (node instanceof ObjectCreationExpr created) {
      creation(member, created, state, known, own);
      return;
    }
    if (!(node instanceof MethodCallExpr call)) return;
    projectCall(member, call, state, known);
    database(member, call, state, known, own);
    remoteCall(member, call, state, known, own);
    details(call, state, known);
  }

  private void add(
      List<Effect> own,
      Kind kind,
      Node member,
      Node node,
      Map<String, List<TextValue>> texts,
      Map<String, String> notes) {
    own.add(new Effect(kind, texts, notes, member, node, List.of()));
  }

  private static Map<String, List<TextValue>> texts(String role, List<TextValue> value) {
    Map<String, List<TextValue>> result = new LinkedHashMap<>();
    result.put(role, value);
    return result;
  }

  private void projectCall(Node member, MethodCallExpr call, TextFlow.State state, Facts known) {
    var scope = call.getScope().orElse(null);
    var holder = scope == null ? project.enclosing(call) : project.holder(scope, 0);
    if (holder == null) return;
    if (scope != null) typedCalls.add(new TypedCall(member, call, holder));
    // `locator.getOrderPort(new URL(address))`, `locator.setOrderPortEndpointAddress(address)`
    if (call.getArguments().size() == 1
        && holder.name().matches(".*(Locator|Service|Stub)")
        && call.getNameAsString().matches("get\\w+|set\\w*(EndpointAddress|Endpoint)")) {
      var text = state.text(call.getArgument(0));
      if (text.stream().anyMatch(Calls::address)) known.endpoint = text;
    }
    var targets = flow.targets(call);
    if (targets.isEmpty()) return;
    List<List<TextValue>> arguments = new ArrayList<>();
    for (var argument : call.getArguments()) arguments.add(state.text(argument));
    var site = new Site(member, call, arguments, values(call.getArguments(), state));
    for (var target : targets) {
      sites.computeIfAbsent(target.method(), k -> new ArrayList<>()).add(site);
      if (project.enclosing(target.method()) == project.enclosing(member))
        known.helpers.add(target.method());
      if (target.method().getBody().isPresent()) continue;
      for (var implementation : project.implementations(target.owner()))
        for (var method :
            project.methods(implementation, call.getNameAsString(), call.getArguments().size()))
          if (method.method().getBody().isPresent())
            sites.computeIfAbsent(method.method(), k -> new ArrayList<>()).add(site);
    }
  }

  // ---- database

  private static final Set<String> STATEMENT_CALLS =
      Set.of(
          "prepareStatement",
          "prepareCall",
          "executeQuery",
          "executeUpdate",
          "executeLargeUpdate",
          "nativeSQL",
          "createSQLQuery",
          "createNativeQuery",
          "queryForRowSet",
          "queryForInt",
          "queryForLong",
          "newPreparedStatementCreator");
  private static final Set<String> QUERY_CALLS =
      Set.of(
          "execute",
          "addBatch",
          "query",
          "update",
          "batchUpdate",
          "batch",
          "insert",
          "queryForObject",
          "queryForList",
          "queryForMap",
          "queryForStream",
          "call",
          "sql");
  private static final Set<String> ENTITY_QUERIES =
      Set.of(
          "createQuery",
          "find",
          "iterate",
          "bulkUpdate",
          "findByNamedParam",
          "createSelectionQuery");
  private static final Set<String> MAPPED_CALLS =
      Set.of(
          "selectOne",
          "selectList",
          "selectMap",
          "selectCursor",
          "select",
          "insert",
          "update",
          "delete",
          "queryForObject",
          "queryForList",
          "queryForMap",
          "queryForPaginatedList",
          "queryWithRowHandler",
          "getNamedQuery",
          "createNamedQuery",
          "findByNamedQuery",
          "findByNamedQueryAndNamedParam");
  private static final Map<String, String> ENTITY_CALLS =
      Map.ofEntries(
          Map.entry("persist", "INSERT"),
          Map.entry("save", "INSERT"),
          Map.entry("saveOrUpdate", "INSERT,UPDATE"),
          Map.entry("saveOrUpdateAll", "INSERT,UPDATE"),
          Map.entry("merge", "INSERT,UPDATE"),
          Map.entry("update", "UPDATE"),
          Map.entry("delete", "DELETE"),
          Map.entry("deleteAll", "DELETE"),
          Map.entry("remove", "DELETE"),
          Map.entry("get", "SELECT"),
          Map.entry("load", "SELECT"),
          Map.entry("loadAll", "SELECT"),
          Map.entry("find", "SELECT"),
          Map.entry("getReference", "SELECT"),
          Map.entry("createCriteria", "SELECT"),
          Map.entry("forClass", "SELECT"),
          Map.entry("from", "SELECT"));

  private void database(
      Node member, MethodCallExpr call, TextFlow.State state, Facts known, List<Effect> own) {
    String name = call.getNameAsString();
    var arguments = call.getArguments();
    var scope = call.getScope().orElse(null);
    String receiver = scope == null ? "" : receiver(scope);
    if (scope != null && project.holder(scope, 0) != null) return; // the project's own class
    if (scope == null && !flow.targets(call).isEmpty()) return;
    boolean certainCall = STATEMENT_CALLS.contains(name);
    boolean databaseReceiver =
        receiver.matches(
            "(?i).*(jdbc|queryrunner|statement|stmt|connection|session|entitymanager|\\bem\\b|"
                + "hibernate|template|jdbi|handle|\\bps(mt)?\\b|\\bdb\\b|dao).*");
    if (certainCall || (QUERY_CALLS.contains(name) && databaseReceiver)) {
      for (var argument : arguments) {
        var text = state.text(argument);
        boolean sql =
            text.stream().anyMatch(t -> !t.nothingWritten() && SqlText.starts(t.render()));
        boolean passedOn =
            text.stream()
                .anyMatch(
                    t -> t.nothingWritten() && !t.parts().isEmpty() && stringTyped(argument, t));
        if (!sql && !(passedOn && (certainCall || first(arguments, argument)))) continue;
        Map<String, String> notes = new LinkedHashMap<>();
        notes.put("call", name);
        String variable = assigned(call);
        if (variable != null) notes.put("variable", variable);
        var texts = texts("sql", text);
        // jdbcTemplate.update(sql, a, b) or query(sql, new Object[] {a, b}, mapper)
        var after = arguments.subList(arguments.indexOf(argument) + 1, arguments.size());
        var values = values(after, state);
        if (values.isEmpty()) for (var item : after) values.add(state.text(item));
        values(texts, values);
        add(own, Kind.SQL, member, call, texts, notes);
        rowReaders(call, own.get(own.size() - 1));
        break;
      }
    }
    if (ENTITY_QUERIES.contains(name) && !arguments.isEmpty()) {
      var text = state.text(arguments.get(0));
      if (text.stream()
          .anyMatch(
              t ->
                  t.render()
                      .stripLeading()
                      .matches("(?is)(from|select|update|delete|insert)\\s+.*")))
        add(own, Kind.ENTITY_QUERY, member, call, texts("sql", text), new LinkedHashMap<>());
    }
    if (name.matches("withProcedureName|withFunctionName") && arguments.size() == 1) {
      var texts = texts("name", state.text(arguments.get(0)));
      chained(call, "withSchemaName", state).ifPresent(v -> texts.put("schema", v));
      chained(call, "withCatalogName", state).ifPresent(v -> texts.put("catalog", v));
      add(own, Kind.PROCEDURE, member, call, texts, new LinkedHashMap<>());
    }
    if (name.equals("withTableName") && arguments.size() == 1) {
      var texts = texts("name", state.text(arguments.get(0)));
      chained(call, "withSchemaName", state).ifPresent(v -> texts.put("schema", v));
      add(own, Kind.INSERT_TABLE, member, call, texts, new LinkedHashMap<>());
    }
    if (MAPPED_CALLS.contains(name) && !arguments.isEmpty()) {
      var text = state.text(arguments.get(0));
      if (text.stream().anyMatch(t -> t.known() && t.render().matches("[\\w.$-]+")))
        add(own, Kind.MAPPED, member, call, texts("id", text), new LinkedHashMap<>());
    }
    if (ENTITY_CALLS.containsKey(name) && !arguments.isEmpty())
      for (var argument : arguments) {
        var type =
            argument instanceof ClassExpr literal
                ? project.type(literal.getType(), call).info()
                : project.typeOf(argument).info();
        if (type == null) continue;
        boolean reads = ENTITY_CALLS.get(name).equals("SELECT");
        if (reads && !(argument instanceof ClassExpr)) break;
        if (!receiver.matches(
            "(?i).*(session|entitymanager|\\bem\\b|hibernate|criteria|root|query).*")) break;
        add(
            own,
            Kind.ENTITY,
            member,
            call,
            new LinkedHashMap<>(),
            new LinkedHashMap<>(
                Map.of("type", type.qualified(), "access", ENTITY_CALLS.get(name))));
        break;
      }
    if (name.matches("set[A-Z][A-Za-z]*")
        && arguments.size() >= 2
        && arguments.get(0) instanceof IntegerLiteralExpr position
        && scope instanceof NameExpr variable
        && receiver.matches("(?i).*(PreparedStatement|CallableStatement).*"))
      known.setters.add(
          new Setter(
              variable.getNameAsString(),
              Integer.parseInt(position.getValue().replace("_", "")),
              name.substring(3),
              state.text(arguments.get(1)),
              project.source(call)));
    if (name.matches(
            "get(String|NString|Int|Long|Short|Double|Float|BigDecimal|Date|Time|Timestamp|Boolean|"
                + "Object|Clob|NClob|Blob|Bytes|Byte|CharacterStream|BinaryStream)")
        && arguments.size() == 1
        && receiver.matches("(?i).*(ResultSet|SqlRowSet|\\brs\\w*\\b|\\w*rs\\b).*"))
      for (var text : state.text(arguments.get(0)))
        if (text.known() && text.render().matches("[\\p{L}_][\\w$#\\p{L}]*"))
          known.columnReads.add(
              new Named(text.render(), name.substring(3), List.of(), project.source(call)));
  }

  /** The elements of an array written in the call. */
  private static List<List<TextValue>> values(List<Expression> arguments, TextFlow.State state) {
    List<List<TextValue>> result = new ArrayList<>();
    for (var argument : arguments)
      if (argument instanceof com.github.javaparser.ast.expr.ArrayCreationExpr array
          && array.getInitializer().isPresent()) {
        for (var item : array.getInitializer().get().getValues()) result.add(state.text(item));
        break;
      }
    return result;
  }

  private static void values(Map<String, List<TextValue>> texts, List<List<TextValue>> values) {
    for (int i = 0; i < values.size(); i++)
      if (!values.get(i).isEmpty()) texts.put("value" + (i + 1), values.get(i));
  }

  record Caller(Node member, MethodCallExpr call) {}

  /** The calls that reach a member. */
  List<Caller> callers(Node member) {
    return sites.getOrDefault(member, List.of()).stream()
        .map(s -> new Caller(s.member(), s.call()))
        .toList();
  }

  /** The values a text can take, each with the method whose code decides it. */
  List<Given> given(Node member, List<TextValue> texts) {
    List<Given> result = new ArrayList<>();
    for (var text : texts) given(member, text, result, new ArrayList<>());
    return result;
  }

  private void given(Node member, TextValue text, List<Given> result, List<Node> seen) {
    var callers =
        text.usesParameter() && text.nothingWritten() && !seen.contains(member) && seen.size() < 6
            ? sites.getOrDefault(member, List.of())
            : List.<Site>of();
    if (callers.isEmpty()) {
      result.add(new Given(member, text));
      return;
    }
    List<Node> path = new ArrayList<>(seen);
    path.add(member);
    for (var site : callers)
      for (var bound : text.bind(site.arguments())) given(site.member(), bound, result, path);
  }

  private static boolean first(List<Expression> arguments, Expression argument) {
    return arguments.get(0) == argument;
  }

  /** The variable a call's result goes to: {@code ps = con.prepareStatement(...)}. */
  private static String assigned(Expression call) {
    Node parent = call.getParentNode().orElse(null);
    while (parent instanceof com.github.javaparser.ast.expr.CastExpr
        || parent instanceof com.github.javaparser.ast.expr.EnclosedExpr)
      parent = parent.getParentNode().orElse(null);
    if (parent instanceof VariableDeclarator v) return v.getNameAsString();
    if (parent instanceof AssignExpr a && a.getTarget() instanceof NameExpr n)
      return n.getNameAsString();
    return null;
  }

  private boolean stringTyped(Expression argument, TextValue text) {
    String declared = text.parts().get(0).type();
    if (declared != null && !declared.isEmpty())
      return declared.matches("(java\\.lang\\.)?(String|StringBuffer|StringBuilder)");
    String type = project.typeOf(argument).simple();
    return type.isEmpty()
        ? argument instanceof MethodCallExpr || argument instanceof NameExpr
        : type.matches("String|StringBuffer|StringBuilder");
  }

  /** Classes that turn rows into objects, given to the query call: their reads are its columns. */
  private void rowReaders(MethodCallExpr call, Effect effect) {
    List<String> readers = new ArrayList<>();
    for (var argument : call.getArguments()) {
      if (argument instanceof ObjectCreationExpr o && o.getAnonymousClassBody().isPresent())
        continue;
      var type = project.typeOf(argument).info();
      if (type != null
          && type.node().getMethods().stream()
              .anyMatch(m -> m.getNameAsString().matches("mapRow|extractData|processRow|handle")))
        readers.add(type.qualified());
    }
    if (!readers.isEmpty()) effect.facts().put("readers", String.join(",", readers));
  }

  /**
   * {@code super(ds, "PKG.PROC")} in a StoredProcedure, {@code super(ds, SQL)} in a query object.
   */
  private void superCall(
      Node member,
      ExplicitConstructorInvocationStmt invocation,
      TextFlow.State state,
      List<Effect> own) {
    if (invocation.isThis()) return;
    var owner = project.enclosing(invocation);
    if (owner == null) return;
    var library = project.libraryAncestors(owner);
    for (var argument : invocation.getArguments()) {
      var text = state.text(argument);
      if (library.contains("StoredProcedure")
          && text.stream().anyMatch(t -> t.known() && t.render().matches("[\\w.$#]+")))
        add(own, Kind.PROCEDURE, member, invocation, texts("name", text), new LinkedHashMap<>());
      else if (text.stream().anyMatch(t -> SqlText.starts(t.render())))
        add(own, Kind.SQL, member, invocation, texts("sql", text), new LinkedHashMap<>());
    }
  }

  // ---- other servers

  private void creation(
      Node member,
      ObjectCreationExpr created,
      TextFlow.State state,
      Facts known,
      List<Effect> own) {
    var arguments = created.getArguments();
    String type = created.getType().getNameAsString();
    var info = project.type(created.getType(), created).info();
    if (info != null) {
      // `new OrderServiceStub(address)`
      if (type.endsWith("Stub") && !arguments.isEmpty())
        for (var argument : arguments) {
          var text = state.text(argument);
          if (text.stream().anyMatch(Calls::address)) known.endpoint = text;
        }
      return;
    }
    if (type.matches("(Http(Get|Post|Put|Delete|Patch|Head)|(Get|Post|Put|Delete|Head)Method)")
        && !arguments.isEmpty()) {
      Map<String, String> notes = new LinkedHashMap<>();
      notes.put("method", type.replace("Http", "").replace("Method", "").toUpperCase(Locale.ROOT));
      add(own, Kind.HTTP, member, created, texts("address", state.text(arguments.get(0))), notes);
    } else if (type.matches("(Basic)?NameValuePair") && arguments.size() == 2) {
      named(known.parameters, arguments.get(0), arguments.get(1), state, created);
    } else if (type.matches("StringEntity|StringRequestEntity|ByteArrayEntity")
        && !arguments.isEmpty()) known.body = append(known.body, state.text(arguments.get(0)));
    else if (type.equals("HttpEntity") && !arguments.isEmpty()) {
      var body = project.typeOf(arguments.get(0)).info();
      if (body != null) known.responseTypes.putIfAbsent("request", body);
      else known.body = append(known.body, state.text(arguments.get(0)));
    } else if (type.equals("Socket") && arguments.size() >= 2)
      other(own, member, created, "SOCKET", state, 0, 1);
    else if (type.equals("MQQueueManager")) other(own, member, created, "MQ", state, 0, -1);
    else if (type.equals("InitialDirContext") || type.equals("InitialLdapContext"))
      other(own, member, created, "LDAP", state, -1, -1);
  }

  /** Text that is an address, or that a setting or parameter named like one gives. */
  private static boolean address(TextValue text) {
    return text.render().matches("(?is)\\s*https?://.*")
        || !text.keys().isEmpty()
        || text.parts().size() == 1
            && text.parts().get(0).hole()
            && text.parts().get(0).expression().matches("(?i).*(url|address|endpoint|uri).*");
  }

  private void other(
      List<Effect> own,
      Node member,
      Node node,
      String protocol,
      TextFlow.State state,
      int address,
      int port) {
    var arguments =
        node instanceof MethodCallExpr m
            ? m.getArguments()
            : ((ObjectCreationExpr) node).getArguments();
    Map<String, List<TextValue>> texts = new LinkedHashMap<>();
    if (address >= 0 && address < arguments.size()) {
      var host = state.text(arguments.get(address));
      if (port >= 0 && port < arguments.size())
        host =
            TextFlow.cross(
                TextFlow.cross(host, List.of(TextValue.literal(":", project.source(node)))),
                state.text(arguments.get(port)));
      texts.put("address", host);
    }
    add(own, Kind.OTHER, member, node, texts, new LinkedHashMap<>(Map.of("protocol", protocol)));
  }

  private void remoteCall(
      Node member, MethodCallExpr call, TextFlow.State state, Facts known, List<Effect> own) {
    String name = call.getNameAsString();
    var arguments = call.getArguments();
    var scope = call.getScope().orElse(null);
    if (scope == null || project.holder(scope, 0) != null) return;
    String receiver = receiver(scope);
    Map<String, String> notes = new LinkedHashMap<>();
    if (name.matches("openConnection|openStream")) {
      // A file on the class path is opened the same way.
      if (scope.toString().contains("getResource")) return;
      add(own, Kind.HTTP, member, call, texts("address", state.text(scope)), notes);
      return;
    }
    if (receiver.matches("(?i).*rest(template|operations).*") && !arguments.isEmpty()) {
      var matcher =
          java.util.regex.Pattern.compile("(get|post|put|patch|delete|head|exchange|execute).*")
              .matcher(name);
      if (!matcher.matches()) return;
      String method = matcher.group(1).toUpperCase(Locale.ROOT);
      var texts = texts("address", state.text(arguments.get(0)));
      if (method.equals("EXCHANGE") || method.equals("EXECUTE")) {
        method = "";
        for (var argument : arguments) {
          var constant =
              java.util.regex.Pattern.compile("(?:HttpMethod\\.)?(GET|POST|PUT|PATCH|DELETE|HEAD)")
                  .matcher(argument.toString());
          if (constant.matches()) method = constant.group(1);
        }
      }
      if (!method.isEmpty()) notes.put("method", method);
      if (method.matches("POST|PUT|PATCH") && arguments.size() > 1) {
        var body = arguments.get(1);
        if (body.toString().matches("(HttpMethod\\.)?(GET|POST|PUT|PATCH|DELETE|HEAD)")
            && arguments.size() > 2) body = arguments.get(2);
        requestBody(body, state, known, notes, texts);
      }
      responseClass(call, notes);
      add(own, Kind.HTTP, member, call, texts, notes);
      return;
    }
    if (name.equals("url")
        && arguments.size() == 1
        && scope.toString().matches("(?s)(new Request\\.Builder\\(\\)|.*[Bb]uilder).*")) {
      add(own, Kind.HTTP, member, call, texts("address", state.text(arguments.get(0))), notes);
      return;
    }
    if (name.matches("newBuilder|uri")
        && arguments.size() == 1
        && (scope.toString().endsWith("HttpRequest") || receiver.matches("(?i).*webclient.*"))) {
      add(own, Kind.HTTP, member, call, texts("address", state.text(arguments.get(0))), notes);
      return;
    }
    if (name.equals("connect") && scope.toString().endsWith("Jsoup") && arguments.size() == 1) {
      notes.put("method", "GET");
      add(own, Kind.HTTP, member, call, texts("address", state.text(arguments.get(0))), notes);
      return;
    }
    // Jersey and JAX-RS: client.target(x).path(y).request().get(X.class)
    if (name.matches("get|post|put|delete")
        && scope.toString().contains(".request(")
        && call.toString().matches("(?s).*\\.(target|path)\\(.*")) {
      Expression target = scope;
      while (target instanceof MethodCallExpr inner
          && !inner.getNameAsString().matches("target|path"))
        target = inner.getScope().orElse(null);
      if (target != null) {
        notes.put("method", name.toUpperCase(Locale.ROOT));
        responseClass(call, notes);
        add(own, Kind.HTTP, member, call, texts("address", state.text(target)), notes);
      }
      return;
    }
    // Axis 1 dynamic calls and JAX-RPC.
    boolean rpcCall = receiver.matches("(?:.*\\b)?Call\\b.*") || receiver.matches("(?i)call");
    if (rpcCall || name.matches("setTargetEndpointAddress")) {
      switch (name) {
        case "setTargetEndpointAddress" -> known.endpoint = state.text(arguments.get(0));
        case "setOperationName", "setOperation" -> {
          if (!arguments.isEmpty())
            known.operation = qualifiedName(arguments.get(arguments.size() - 1), state);
        }
        case "setSOAPActionURI" -> known.action = state.text(arguments.get(0));
        case "setReturnType" -> known.returnType = simpleType(arguments.get(0));
        case "addParameter" -> {
          if (arguments.size() >= 2)
            for (var text : qualifiedName(arguments.get(0), state))
              known.rpcParameters.add(
                  new Named(
                      text.readable(),
                      simpleType(arguments.get(1)),
                      List.of(),
                      project.source(call)));
        }
        case "invoke" -> {
          if (rpcCall) {
            var texts = new LinkedHashMap<String, List<TextValue>>();
            if (arguments.size() == 2
                && arguments.get(0) instanceof com.github.javaparser.ast.expr.StringLiteralExpr)
              texts.put("operation", state.text(arguments.get(0)));
            add(own, Kind.AXIS_CALL, member, call, texts, notes);
          }
        }
        default -> {
          // Other settings on the call do not change what is sent.
        }
      }
      return;
    }
    if (name.equals("call")
        && receiver.matches("(?i).*(SOAPConnection|soapCon\\w*).*")
        && arguments.size() == 2) {
      add(
          own,
          Kind.SOAP_CONNECTION,
          member,
          call,
          texts("address", state.text(arguments.get(1))),
          notes);
      return;
    }
    if (receiver.matches(".*(ServiceClient|RPCServiceClient|OperationClient).*")
        && name.matches("sendReceive|sendRobust|fireAndForget|invokeBlocking|invokeRobust")) {
      var texts = new LinkedHashMap<String, List<TextValue>>();
      if (name.startsWith("invoke") && !arguments.isEmpty())
        texts.put("operation", qualifiedName(arguments.get(0), state));
      add(own, Kind.AXIS_CLIENT, member, call, texts, notes);
      return;
    }
    if (name.equals("setTo") && arguments.size() == 1)
      known.endpoint = state.text(arguments.get(0));
    if (name.equals("setAction") && arguments.size() == 1)
      known.action = state.text(arguments.get(0));
    if (name.matches("marshalSendAndReceive|sendSourceAndReceive\\w*|sendAndReceive")
        && receiver.matches("(?i).*(webservicetemplate|gateway).*")) {
      var texts = new LinkedHashMap<String, List<TextValue>>();
      for (var argument : arguments) {
        var type = project.typeOf(argument);
        if (type.info() != null && !notes.containsKey("requestType"))
          notes.put("requestType", type.info().qualified());
        else if (type.simple().equals("String") && !texts.containsKey("address"))
          texts.put("address", state.text(argument));
      }
      Node parent = call.getParentNode().orElse(null);
      if (parent instanceof com.github.javaparser.ast.expr.CastExpr cast) {
        var type = project.type(cast.getType(), call).info();
        if (type != null) notes.put("responseType", type.qualified());
      }
      add(own, Kind.SPRING_WS, member, call, texts, notes);
      return;
    }
    if (name.equals("createClient")
        && !arguments.isEmpty()
        && receiver.matches("(?i).*(ClientFactory|\\bdcf\\b|factory).*")) {
      known.endpoint = state.text(arguments.get(0));
      notes.put("wsdl", "true");
      return;
    }
    if (name.equals("invoke")
        && !arguments.isEmpty()
        && receiver.matches("(?:.*\\b)?Client\\b.*")) {
      add(
          own,
          Kind.DYNAMIC_CLIENT,
          member,
          call,
          texts("operation", qualifiedName(arguments.get(0), state)),
          notes);
      return;
    }
    if (name.equals("connect") && receiver.matches(".*FTPS?Client.*"))
      other(own, member, call, "FTP", state, 0, -1);
    else if (name.equals("getSession") && receiver.matches("(?:.*\\b)?JSch\\b.*"))
      other(own, member, call, "SFTP", state, 1, 2);
    else if (name.equals("send") && scope.toString().endsWith("Transport"))
      other(own, member, call, "SMTP", state, -1, -1);
    else if (name.equals("send") && receiver.matches(".*MailSender.*"))
      other(own, member, call, "SMTP", state, -1, -1);
    else if (name.matches("send|convertAndSend")
        && receiver.matches(
            ".*(JmsTemplate|QueueSender|MessageProducer|KafkaTemplate|RabbitTemplate).*"))
      other(
          own,
          member,
          call,
          receiver.contains("Kafka") ? "KAFKA" : receiver.contains("Rabbit") ? "AMQP" : "JMS",
          state,
          arguments.size() > 1 ? 0 : -1,
          -1);
    else if (name.equals("lookup") && scope.toString().endsWith("Naming"))
      other(own, member, call, "RMI", state, 0, -1);
  }

  private void requestBody(
      Expression body,
      TextFlow.State state,
      Facts known,
      Map<String, String> notes,
      Map<String, List<TextValue>> texts) {
    var type = project.typeOf(body);
    if (type.info() == null) {
      var inner = content(body, 0);
      if (inner != null && project.typeOf(inner).info() != null) type = project.typeOf(inner);
      String map = map(inner, state, known);
      if (map != null) notes.put("bodyMap", map);
      if (map != null) return;
    }
    if (type.info() != null) {
      notes.put("requestType", type.info().qualified());
      return;
    }
    if (type.simple().equals("HttpEntity")
        && type.syntax() instanceof com.github.javaparser.ast.type.ClassOrInterfaceType generic)
      generic
          .getTypeArguments()
          .filter(list -> !list.isEmpty())
          .map(list -> project.type(list.get(0), body).info())
          .ifPresent(info -> notes.put("requestType", info.qualified()));
    var text = state.text(body);
    if (text.stream().anyMatch(t -> !t.nothingWritten() || t.usesParameter()))
      texts.put("body", text);
  }

  /** The part an XPath is looked up in, when it does not start at the top. */
  private String inside(List<Expression> arguments) {
    if (arguments.size() < 2 || arguments.get(0).toString().startsWith("\"/")) return "";
    String path = answers.path(arguments.get(1));
    return path == null ? "" : path;
  }

  /** An element or a JSON name looked for as text: {@code "<brand>"}, {@code "\"id\"\\s*:"}. */
  private static final java.util.regex.Pattern SEARCHED =
      java.util.regex.Pattern.compile(
          "(?s)(?:\\(\\?[a-z]+\\))?(?:<(?!/|\\()(?:[\\w.-]+:)?|<\\(\\?:[^)]*\\)\\??|\\\\?\"(?=[^\"]+\\\\?\"\\s*(?:\\\\s\\*)?:))"
              + "([A-Za-z_][\\w-]*|\\u0000)(?:\\W.*)?");

  private void searched(MethodCallExpr call, TextValue text, Facts known) {
    TextValue.Part hole = null;
    var plain = new StringBuilder();
    for (var part : text.parts()) {
      if (part.hole() && hole == null) hole = part;
      plain.append(part.hole() ? "\u0000" : part.text());
    }
    var found = SEARCHED.matcher(plain);
    if (!found.matches()) return;
    if (!found.group(1).equals("\u0000"))
      read(known, TextValue.literal(found.group(1), project.source(call)), "", call);
    else if (hole.parameter() >= 0)
      toldReads.add(
          new ToldRead(
              project.callable(call),
              TextValue.hole(hole.expression(), hole.parameter(), hole.type(), hole.source()),
              false,
              "",
              -1));
  }

  /** {@code "brand".equals(child.getLocalName())} and {@code switch (child.getLocalName())}. */
  private void children(MethodCallExpr name, String receiver, Facts known) {
    String before =
        receiver.matches(".*XML(Stream|Event)Reader") ? "" : answers.path(name.getScope().get());
    var member = project.callable(name);
    if (before == null || member == null) return;
    String kept =
        name.getParentNode().orElse(null) instanceof VariableDeclarator v
            ? v.getNameAsString()
            : name.toString();
    List<Expression> names = new ArrayList<>();
    for (var test : ((Node) member).findAll(MethodCallExpr.class)) {
      if (!test.getNameAsString().matches("equals|equalsIgnoreCase")
          || test.getArguments().size() != 1
          || test.getScope().isEmpty()) continue;
      if (test.getArgument(0).toString().equals(kept)) names.add(test.getScope().get());
      else if (test.getScope().get().toString().equals(kept)) names.add(test.getArgument(0));
    }
    for (var choice : ((Node) member).findAll(com.github.javaparser.ast.stmt.SwitchStmt.class))
      if (choice.getSelector().toString().equals(kept))
        for (var entry : choice.getEntries()) names.addAll(entry.getLabels());
    for (var item : names)
      for (var text : flow.textOf(item)) read(known, text, "", item, before, false);
  }

  /** What is sent in the end: the content of an entity, the object a text is made from. */
  private Expression content(Expression body, int depth) {
    if (depth > 6) return null;
    if (body.isEnclosedExpr()) return content(body.asEnclosedExpr().getInner(), depth + 1);
    if (body.isCastExpr()) return content(body.asCastExpr().getExpression(), depth + 1);
    if (body instanceof ObjectCreationExpr created) {
      if (!created
              .getType()
              .getNameAsString()
              .matches("\\w*Entity|JSONObject|JSONArray|BufferedInputStream|String")
          || created.getArguments().isEmpty()) return body;
      return content(created.getArgument(0), depth + 1);
    }
    if (body instanceof MethodCallExpr call) {
      String name = call.getNameAsString();
      // The entity or the map is put together in a method of its own.
      var made = flow.targets(call);
      if (made.size() == 1 && made.get(0).method().getBody().isPresent())
        for (var returned :
            made.get(0).method().findAll(com.github.javaparser.ast.stmt.ReturnStmt.class))
          if (returned.getExpression().filter(e -> !e.isNullLiteralExpr()).isPresent())
            return content(returned.getExpression().get(), depth + 1);
      if (name.matches(
              "writeValueAsString|writeValueAsBytes|toJson|toJSONString|valueToTree|json|entity|form"
                  + "|fromObject|fromValue|bodyValue|toJsonTree")
          && !call.getArguments().isEmpty()) return content(call.getArgument(0), depth + 1);
      if (name.matches("getBytes|toString|build") && call.getScope().isPresent())
        return content(call.getScope().get(), depth + 1);
      return body;
    }
    if (body instanceof NameExpr name
        && !MAP.matcher(project.typeOf(name).simple()).matches()
        && project.typeOf(name).info() == null
        && JavaProject.local(name, name.getNameAsString()) instanceof VariableDeclarator variable
        && variable.getInitializer().isPresent())
      return content(variable.getInitializer().get(), depth + 1);
    return body;
  }

  private static final java.util.regex.Pattern MAP =
      java.util.regex.Pattern.compile(
          "(?:\\w*Hash|\\w*Tree|\\w*Sorted|\\w*Multi\\w*)?Map|Properties");

  /** The variable of a map, or a name for one written in place; its entries join the facts. */
  private String map(Expression content, TextFlow.State state, Facts known) {
    if (content instanceof NameExpr name) {
      if (!MAP.matcher(project.typeOf(name).simple()).matches()) return null;
      if (JavaProject.local(name, name.getNameAsString()) instanceof VariableDeclarator variable
          && variable.getInitializer().orElse(null) instanceof MethodCallExpr made)
        entries(name.getNameAsString(), made, state, known);
      return name.getNameAsString();
    }
    if (content instanceof MethodCallExpr made) {
      String key = "map:" + JavaProject.line(made);
      return entries(key, made, state, known) ? key : null;
    }
    return null;
  }

  /** {@code Map.of("a", x, "b", y)} and {@code Collections.singletonMap("a", x)}. */
  private boolean entries(String owner, MethodCallExpr made, TextFlow.State state, Facts known) {
    if (!made.getNameAsString().matches("of|singletonMap")
        || !made.getScope().map(Object::toString).orElse("").matches(".*(Map|Collections)")
        || made.getArguments().size() % 2 != 0) return false;
    for (int i = 0; i + 1 < made.getArguments().size(); i += 2) {
      List<Named> named = new ArrayList<>();
      named(named, made.getArgument(i), made.getArgument(i + 1), state, made);
      for (var item : named)
        known.mapped.add(new Built(owner, variable(made.getArgument(i + 1)), item));
    }
    return true;
  }

  private void responseClass(MethodCallExpr call, Map<String, String> notes) {
    for (var argument : call.getArguments())
      if (argument instanceof ClassExpr literal) {
        var type = project.type(literal.getType(), call);
        notes.put("responseType", type.info() == null ? type.name() : type.info().qualified());
        String text = literal.getTypeAsString();
        if (text.endsWith("[]")) notes.put("responseMany", "true");
      }
  }

  /** {@code new QName(ns, "op")} is its local name; anything else its text. */
  private List<TextValue> qualifiedName(Expression expression, TextFlow.State state) {
    if (expression instanceof ObjectCreationExpr o
        && o.getType().getNameAsString().equals("QName")
        && !o.getArguments().isEmpty())
      return state.text(o.getArgument(o.getArguments().size() > 1 ? 1 : 0));
    if (expression instanceof NameExpr n
        && JavaProject.local(n, n.getNameAsString()) instanceof VariableDeclarator v
        && v.getInitializer().isPresent()
        && v.getInitializer().get() instanceof ObjectCreationExpr)
      return qualifiedName(v.getInitializer().get(), state);
    return state.text(expression);
  }

  /** {@code XMLType.XSD_STRING} is {@code string}. */
  private static String simpleType(Expression expression) {
    String text = expression.toString();
    var constant = java.util.regex.Pattern.compile(".*\\bXSD_(\\w+)").matcher(text);
    if (constant.matches()) return constant.group(1).toLowerCase(Locale.ROOT);
    var name = java.util.regex.Pattern.compile("(?s).*\"(\\w+)\"\\s*\\)?$").matcher(text);
    return name.matches() ? name.group(1) : text;
  }

  // ---- what the method says around the call

  private void details(MethodCallExpr call, TextFlow.State state, Facts known) {
    String name = call.getNameAsString();
    var arguments = call.getArguments();
    var scope = call.getScope().orElse(null);
    if (scope == null || project.holder(scope, 0) != null) return;
    String receiver = receiver(scope);
    if (name.equals("put")
        && arguments.size() == 2
        && arguments
            .get(0)
            .toString()
            .matches("(?s).*(ENDPOINT_ADDRESS_PROPERTY|service\\.endpoint\\.address).*"))
      known.endpoint = state.text(arguments.get(1));
    else if (name.equals("setAddress")
        && arguments.size() == 1
        && receiver.matches(".*(ProxyFactoryBean|ClientFactoryBean).*"))
      known.endpoint = state.text(arguments.get(0));
    else if (name.matches("marshal|writeValueAsString|toJson|toJSONString|valueToTree")
        && !arguments.isEmpty()
        && project.typeOf(arguments.get(0)).info() != null)
      known.responseTypes.putIfAbsent("request", project.typeOf(arguments.get(0)).info());
    else if (name.equals("setRequestMethod") && arguments.size() == 1)
      known.httpMethod = state.text(arguments.get(0));
    else if (name.matches(
            "setRequestProperty|addRequestProperty|setHeader|addHeader|header|setRequestHeader|addRequestHeader")
        && arguments.size() == 2)
      named(known.headers, arguments.get(0), arguments.get(1), state, call);
    else if (name.equals("setContentType") && arguments.size() == 1)
      contentType(arguments.get(0), state, call, known);
    else if (name.matches("put|set|add|addAttribute|putIfAbsent")
        && arguments.size() == 2
        && MAP.matcher(project.typeOf(scope).simple()).matches()
        && variable(scope) != null) {
      List<Named> named = new ArrayList<>();
      named(named, arguments.get(0), arguments.get(1), state, call);
      for (var item : named)
        known.mapped.add(new Built(variable(scope), variable(arguments.get(1)), item));
      if (name.equals("add") && project.typeOf(scope).simple().contains("Multi"))
        known.parameters.addAll(named);
    } else if (name.equals("addParameter") && arguments.size() == 2)
      named(known.parameters, arguments.get(0), arguments.get(1), state, call);
    else if (name.equals("add")
        && arguments.size() == 2
        && receiver.matches("(?i).*(MultiValueMap|FormBody|FormEncodingBuilder).*"))
      named(known.parameters, arguments.get(0), arguments.get(1), state, call);
    else if (name.matches("put|addProperty|element|accumulate")
        && arguments.size() == 2
        && receiver.matches("(?i).*(JSONObject|JsonObject|ObjectNode).*")) {
      List<Named> named = new ArrayList<>();
      named(named, arguments.get(0), arguments.get(1), state, call);
      for (var item : named)
        known.json.add(new Built(variable(scope), variable(arguments.get(1)), item));
    } else if (name.matches("write|writeBytes|print|println|writeUTF|append")
        && arguments.size() >= 1
        && receiver.matches(
            "(?i).*(OutputStream|Writer|PrintStream|\\bout\\b|\\bos\\b|\\bdos\\b).*")
        && !receiver.matches("(?i).*(File|Servlet|Response|System|String).*")
        && !receiver.matches("(?i).*StringBu.*")) {
      known.body = append(known.body, state.text(arguments.get(0)));
      String map = map(content(arguments.get(0), 0), state, known);
      if (map != null) known.bodyMap = map;
    } else if (name.equals("setRequestBody") && arguments.size() == 1)
      known.body = append(known.body, state.text(arguments.get(0)));
    else if (name.equals("create")
        && !arguments.isEmpty()
        && scope.toString().endsWith("RequestBody"))
      known.body =
          append(
              known.body,
              state.text(
                  arguments.get(0).toString().contains("MediaType") && arguments.size() > 1
                      ? arguments.get(1)
                      : arguments.get(0)));
    else if (name.equals("ofString") && scope.toString().endsWith("BodyPublishers"))
      known.body = append(known.body, state.text(arguments.get(0)));
    else if (name.matches(
            "addChildElement|createOMElement|createElement|addElement|createElementNS")
        && !arguments.isEmpty())
      for (var argument : arguments) {
        var text = state.text(argument);
        if (text.size() == 1
            && text.get(0).known()
            && text.get(0).render().matches("[\\p{L}_][\\w.-]*")) {
          known.built.add(
              new Built(
                  variable(scope),
                  assigned(call),
                  new Named(text.get(0).render(), "", written(call, state), project.source(call))));
          break;
        }
      }
    else if (name.matches("addChild|appendChild|addElement") && arguments.size() == 1) {
      String owner = variable(scope), child = variable(arguments.get(0));
      if (owner != null && child != null) known.inside.add(new String[] {owner, child});
    } else if (name.matches("addTextNode|setText|setTextContent|setValue|addText")
        && arguments.size() == 1
        && variable(scope) != null)
      known.content.put(variable(scope), state.text(arguments.get(0)));
    reads(call, name, receiver, state, known);
  }

  /** {@code headers.setContentType(MediaType.APPLICATION_JSON)}. */
  private void contentType(Expression value, TextFlow.State state, Node at, Facts known) {
    String constant = value.toString().replaceFirst(".*\\.", "").replaceFirst("_UTF8$", "");
    String type =
        switch (constant) {
          case "APPLICATION_JSON" -> "application/json";
          case "APPLICATION_FORM_URLENCODED" -> "application/x-www-form-urlencoded";
          case "MULTIPART_FORM_DATA" -> "multipart/form-data";
          case "TEXT_XML" -> "text/xml";
          case "APPLICATION_XML" -> "application/xml";
          case "TEXT_PLAIN" -> "text/plain";
          default -> null;
        };
    if (type == null && value instanceof MethodCallExpr parsed && !parsed.getArguments().isEmpty())
      for (var text : state.text(parsed.getArgument(0))) if (text.known()) type = text.render();
    if (type == null || type.isBlank()) return;
    known.headers.add(
        new Named(
            "Content-Type",
            "",
            List.of(TextValue.literal(type, project.source(at))),
            project.source(at)));
  }

  private static String variable(Expression expression) {
    return expression instanceof NameExpr n ? n.getNameAsString() : null;
  }

  /** The text given in the same breath: {@code body.addChildElement("id").addTextNode(id)}. */
  private static List<TextValue> written(MethodCallExpr call, TextFlow.State state) {
    return call.getParentNode().orElse(null) instanceof MethodCallExpr outer
            && outer.getScope().orElse(null) == call
            && outer.getNameAsString().matches("addTextNode|setText|setTextContent|addText")
            && outer.getArguments().size() == 1
        ? state.text(outer.getArgument(0))
        : List.of();
  }

  private void reads(
      MethodCallExpr call, String name, String receiver, TextFlow.State state, Facts known) {
    var arguments = call.getArguments();
    if (name.matches(Answers.OWN_NAME)) children(call, receiver, known);
    if (arguments.isEmpty()) return;
    var scope = call.getScope().orElseThrow();
    if (name.matches("compile|indexOf|split|matches|replaceAll|replaceFirst"))
      for (var text : state.text(arguments.get(0))) searched(call, text, known);
    String before = answers.path(scope);
    if (name.matches("getAttribute|getAttributeNS|attributeValue|getAttributeValue")
        && (before != null && !before.isEmpty()
            || receiver.matches("(?:.*\\.)?(Element|OMElement)"))) {
      for (var text : state.text(arguments.get(arguments.size() - 1)))
        part(call, known, text, "", before, true);
      return;
    }
    if (name.matches(
        "getElementsByTagName|getElementsByTagNameNS|elementText|elementTextTrim|getChildText|getChildTextTrim|getChild|getChildren|element|elements|getFirstChildWithName|getChildrenWithName|getChildrenWithLocalName")) {
      for (var text : qualifiedName(arguments.get(arguments.size() - 1), state))
        part(call, known, text, "", before, false);
    } else if (name.matches("evaluate|compile|selectSingleNode|selectNodes|valueOf|selectObject")
        && !receiver.matches("(?i).*(Pattern|String).*")) {
      for (var text : state.text(arguments.get(0)))
        if (text.known() && (text.render().contains("/") || receiver.matches("(.*\\.)?XPath")))
          read(known, text, "", call, inside(arguments), false);
    } else if ((receiver.matches("(?i).*(JSONObject|JsonObject|JsonNode|ObjectNode|JSONArray).*")
            || before != null && !name.equals("getBytes"))
        && name.matches("get\\w*|opt\\w*|path|at|findValue|has|hasNonNull|containsKey")) {
      String type =
          name.replaceFirst(
              "^(get|opt|path|at|findValue|hasNonNull|has|containsKey)(AsJson|As|OrDefault)?", "");
      if (type.isEmpty()
          && call.getParentNode().orElse(null) instanceof MethodCallExpr turned
          && turned.getNameAsString().matches("as[A-Z]\\w*|\\w+Value"))
        type =
            turned
                .getNameAsString()
                .replaceFirst("^as", "")
                .replaceFirst("Value$", "")
                .replaceFirst("^Text$", "String");
      if (type.matches("JSONObject|JSONArray|Object|Array")) type = "";
      if (!arguments.get(0).isIntegerLiteralExpr())
        for (var text : state.text(arguments.get(0))) part(call, known, text, type, before, false);
    } else if (name.equals("substringBetween") && arguments.size() >= 2) {
      for (var text : state.text(arguments.get(1))) read(known, text, "", call);
    } else if (name.matches(
        "readValue|fromJson|parseObject|toBean|unmarshal|convertValue|toJavaObject|treeToValue"))
      for (var argument : arguments)
        if (argument instanceof ClassExpr literal) {
          var type = project.type(literal.getType(), call).info();
          if (type != null) known.responseTypes.putIfAbsent("response", type);
        }
  }

  /** A named part read from {@code before}; a name that comes in as a parameter waits. */
  private void part(
      MethodCallExpr call,
      Facts known,
      TextValue name,
      String type,
      String before,
      boolean attribute) {
    if (name.known()) read(known, name, type, call, before == null ? "" : before, attribute);
    else if (name.nothingWritten() && name.usesParameter())
      toldReads.add(
          new ToldRead(
              project.callable(call), name, attribute, type, parameter(call.getScope().get())));
  }

  private void read(Facts known, TextValue text, String type, Node at) {
    read(known, text, type, at, "", false);
  }

  private void read(
      Facts known, TextValue text, String type, Node at, String before, boolean attribute) {
    if (!text.known()) return;
    String path =
        text.render()
            .replaceAll("^</?|/?>$", "")
            .replaceAll("\\[[^\\]]*]|/text\\(\\)|/node\\(\\)", "")
            .replaceAll("^\\$?\\.?/*", "");
    List<String> steps = new ArrayList<>();
    if (!before.isEmpty()) steps.addAll(List.of(before.split("/+")));
    for (String step : path.split("/+")) {
      String local = step.substring(step.indexOf(':') + 1).replaceFirst("^@", "");
      if (!local.matches("[\\p{L}_][\\w.-]*")) return;
      steps.add((attribute || step.contains("@") ? "@" : "") + local);
    }
    known.reads.add(new Named(String.join("/", steps), type, List.of(), project.source(at)));
  }

  private void named(
      List<Named> list, Expression name, Expression value, TextFlow.State state, Node at) {
    String type = project.typeOf(value).simple();
    for (var text : state.text(name))
      if (text.known() && !text.render().isBlank())
        list.add(new Named(text.render(), type, state.text(value), project.source(at)));
  }

  private static List<TextValue> append(List<TextValue> body, List<TextValue> more) {
    return body.isEmpty() ? more : TextFlow.cross(body, more);
  }

  /** The receiver's declared type, or when that is a library's or unknown, the text itself. */
  private String receiver(Expression scope) {
    var type = project.typeOf(scope);
    return type.name().isEmpty() ? scope.toString() : type.name();
  }

  private java.util.Optional<List<TextValue>> chained(
      MethodCallExpr call, String name, TextFlow.State state) {
    Node top = call;
    while (top.getParentNode().orElse(null) instanceof MethodCallExpr outer
        && outer.getScope().orElse(null) == top) top = outer;
    for (Expression e = (Expression) top;
        e instanceof MethodCallExpr m;
        e = m.getScope().orElse(null))
      if (m.getNameAsString().equals(name) && m.getArguments().size() == 1)
        return java.util.Optional.of(state.text(m.getArgument(0)));
    return java.util.Optional.empty();
  }

  // ---- texts that come in as parameters

  /** Every effect at the place that decides what it sends. */
  List<Effect> resolved() {
    List<Effect> result = new ArrayList<>();
    for (var effect : found) resolve(effect, result, new ArrayList<>());
    for (var effect : result)
      for (var text : effect.text("sql"))
        if (text.source() != null) usedSql.add(key(text.source()));
    return result;
  }

  boolean used(SourceLocation source) {
    return usedSql.contains(key(source));
  }

  private static String key(SourceLocation source) {
    return source.file() + ":" + source.line();
  }

  private void resolve(Effect effect, List<Effect> result, List<Node> seen) {
    if (!(effect.member() instanceof CallableDeclaration<?> callable)
        || !passedIn(effect)
        || effect.through().size() >= MAX_THROUGH
        || callable instanceof ConstructorDeclaration) {
      result.add(effect);
      return;
    }
    var callers = sites.getOrDefault(callable, List.of());
    if (callers.isEmpty() || seen.contains(callable)) {
      result.add(effect);
      return;
    }
    List<Node> path = new ArrayList<>(seen);
    path.add(callable);
    for (var site : callers) {
      Map<String, List<TextValue>> texts = new LinkedHashMap<>();
      for (var entry : effect.texts().entrySet()) {
        List<TextValue> bound = new ArrayList<>();
        for (var text : entry.getValue()) bound.addAll(text.bind(site.arguments()));
        texts.put(
            entry.getKey(), bound.stream().distinct().limit(TextFlow.MAX_ALTERNATIVES).toList());
      }
      if (texts.containsKey("sql") && !texts.containsKey("value1")) values(texts, site.values());
      List<Node> through = new ArrayList<>(effect.through());
      through.add(callable);
      resolve(
          new Effect(effect.kind(), texts, effect.facts(), site.member(), site.call(), through),
          result,
          path);
    }
  }

  /** True when the part that decides where the call goes is a parameter of the method. */
  private static boolean passedIn(Effect effect) {
    return switch (effect.kind()) {
      case SQL, ENTITY_QUERY ->
          effect.text("sql").stream()
              .anyMatch(
                  t -> {
                    if (!t.usesParameter()) return false;
                    var parsed = SqlText.parse(t.render(), effect.kind() == Kind.ENTITY_QUERY);
                    return !parsed.valid()
                        || parsed.tables.stream().anyMatch(SqlText.Table::dynamic);
                  });
      case PROCEDURE, INSERT_TABLE, MAPPED ->
          effect.texts().values().stream()
              .flatMap(List::stream)
              .anyMatch(t -> t.nothingWritten() && t.usesParameter());
      case ENTITY -> false;
      default ->
          java.util.stream.Stream.of("address", "body", "operation")
              .flatMap(role -> effect.text(role).stream())
              .anyMatch(t -> t.nothingWritten() && t.usesParameter());
    };
  }

  static boolean declaredInInterface(Node member) {
    return member
        .getParentNode()
        .map(p -> p instanceof ClassOrInterfaceDeclaration c && c.isInterface())
        .orElse(false);
  }
}
