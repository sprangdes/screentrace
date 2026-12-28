package io.screentrace.parser.jsp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import io.screentrace.core.ApplicationGraph;
import io.screentrace.core.ApplicationGraph.AnalysisEvidence;
import io.screentrace.core.ApplicationGraph.GraphNode;
import io.screentrace.core.ApplicationGraph.NodeType;
import io.screentrace.core.ApplicationGraph.ResolutionStatus;
import io.screentrace.core.ApplicationGraph.SourceLocation;
import io.screentrace.parser.backend.ProjectCalls;
import io.screentrace.scanner.ProjectScanner.ProjectInventory;
import io.screentrace.scanner.SafeProjectFiles;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Backend calls from each handler into the project's own classes (service, DAO), as far as the
 * source proves them (ADR 0156, ADR 0200). Calls through fields, inherited ones too, local objects,
 * static methods and inherited methods are followed; an interface with several project
 * implementations is AMBIGUOUS and is not followed further, and a call on something the project
 * does not declare is UNRESOLVED. Framework-neutral: it reads plain Java and needs only the
 * handler's class and method attributes. Nothing is executed.
 */
public final class BackendCallChains {
  /** Calls deeper than this from the handler are not followed (the md says so). */
  public static final int MAX_DEPTH = 4;

  /** State writes are looked for this deep, past the listed calls (ADR 0172). */
  static final int STATE_DEPTH = 8;

  /** A field holding a state as text or a number: `status`, `orderState`, `stage`, `phase`. */
  private static final java.util.regex.Pattern STATE_FIELD =
      java.util.regex.Pattern.compile("(?i).*(status|state|stage|phase)$");

  /** A handler with more calls than this keeps the first ones, in source order. */
  static final int MAX_CALLS = 200;

  private static final ObjectMapper JSON = new ObjectMapper();

  private record Type(ClassOrInterfaceDeclaration declaration, String file, String qualified) {
    String name() {
      return declaration.getNameAsString();
    }
  }

  private final Map<String, List<Type>> bySimple = new TreeMap<>();
  private final Map<String, Type> byQualified = new TreeMap<>();
  private final ProjectCalls project = new ProjectCalls();

  /** A project enum: its constants in declaration order (ADR 0160). */
  record EnumType(String name, String qualified, List<String> constants) {}

  private final Map<String, List<EnumType>> enums = new TreeMap<>();

  /** A proven write of an enum value to a field (setter, builder or assignment), ADR 0160. */
  record StateChange(
      int depth,
      String in,
      String enumName,
      String field,
      String value,
      ResolutionStatus resolution,
      String reason,
      SourceLocation source,
      Prior prior) {}

  /**
   * What the value was before the write, read from the conditions around it (ADR 0169): only these
   * values, or none of those, or a new object built by a builder. Always INFERRED.
   */
  record Prior(
      List<String> only, List<String> not, boolean created, List<Integer> lines, boolean partial) {
    static final Prior NONE = new Prior(null, List.of(), false, List.of(), false);

    Prior(List<String> only, List<String> not, boolean created, List<Integer> lines) {
      this(only, not, created, lines, false);
    }

    boolean known() {
      return created || only != null || !not.isEmpty();
    }
  }

  private BackendCallChains() {}

  /** Adds a {@code backendCalls} attribute to every handler with at least one proven call. */
  public static ApplicationGraph enrich(ApplicationGraph graph, ProjectInventory inventory) {
    var chains = new BackendCallChains();
    chains.read(inventory);
    if (chains.byQualified.isEmpty()) return graph;
    List<GraphNode> nodes = new ArrayList<>();
    boolean changed = false;
    Map<String, List<Call>> callsOf = new TreeMap<>();
    Map<String, List<StateChange>> changesOf = new TreeMap<>();
    for (var node : graph.nodes())
      if (node.type() == NodeType.HANDLER) {
        List<StateChange> changes = new ArrayList<>();
        callsOf.put(node.id(), chains.trace(node, changes));
        changesOf.put(node.id(), changes);
      }
    var labels =
        changesOf.values().stream().anyMatch(list -> !list.isEmpty())
            ? StateLabels.read(inventory, chains.changedEnums(changesOf))
            : StateLabels.NONE;
    for (var node : graph.nodes()) {
      var calls = callsOf.getOrDefault(node.id(), List.of());
      var changes = changesOf.getOrDefault(node.id(), List.of());
      if (calls.isEmpty() && changes.isEmpty()) {
        nodes.add(node);
        continue;
      }
      changed = true;
      var attributes = new TreeMap<>(node.attributes());
      List<AnalysisEvidence> evidence = new ArrayList<>(node.evidence());
      if (!calls.isEmpty()) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (var call : calls) rows.add(call.json());
        attributes.put("backendCalls", json(rows));
        evidence.add(
            new AnalysisEvidence(
                calls.get(0).source(),
                "BackendCallChains",
                calls.stream().allMatch(c -> c.resolution() == ResolutionStatus.CONFIRMED)
                    ? ResolutionStatus.CONFIRMED
                    : ResolutionStatus.AMBIGUOUS,
                "後端呼叫 " + calls.size() + " 筆"));
      }
      if (!changes.isEmpty()) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (var change : changes) rows.add(chains.json(change, labels));
        attributes.put("stateChanges", json(rows));
        evidence.add(
            new AnalysisEvidence(
                changes.get(0).source(),
                "StateChanges",
                changes.stream().allMatch(c -> c.resolution() == ResolutionStatus.CONFIRMED)
                    ? ResolutionStatus.CONFIRMED
                    : ResolutionStatus.UNRESOLVED,
                "狀態寫入 " + changes.size() + " 筆"));
      }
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
    if (!changed) return graph;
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

  private static String json(Object value) {
    try {
      return JSON.writeValueAsString(value);
    } catch (JsonProcessingException error) {
      // Only strings, numbers and maps of them are written; failing is a bug.
      throw new IllegalStateException("Cannot serialize backend calls", error);
    }
  }

  /** Enums some handler writes, by simple name. */
  private Map<String, EnumType> changedEnums(Map<String, List<StateChange>> changes) {
    Map<String, EnumType> out = new TreeMap<>();
    for (var list : changes.values())
      for (var change : list) {
        var candidates = enums.getOrDefault(change.enumName(), List.of());
        if (candidates.size() == 1) out.put(change.enumName(), candidates.get(0));
      }
    return out;
  }

  private Map<String, Object> json(StateChange change, StateLabels labels) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("depth", change.depth());
    row.put("in", change.in());
    row.put("enum", change.enumName());
    var type = enums.getOrDefault(change.enumName(), List.of());
    if (type.size() == 1) row.put("values", type.get(0).constants());
    else if (textStates.containsKey(change.enumName())) {
      row.put("values", List.copyOf(textStates.get(change.enumName())));
      row.put("kind", "TEXT");
    }
    row.put("field", change.field());
    if (change.value() != null) row.put("value", change.value());
    if (change.value() != null) {
      var label = labels.label(change.enumName(), change.value());
      if (label != null) {
        row.put("label", label.text());
        row.put("labelSource", place(label.source()));
        // The frontend calls this value by several words: every one, with where it is written.
        if (label.words().size() > 1)
          row.put(
              "labelWords",
              label.words().stream()
                  .map(
                      w ->
                          new java.util.TreeMap<String, Object>(
                              Map.of("text", w.text(), "source", place(w.source()))))
                  .toList());
      }
    }
    if (type.size() == 1) {
      Map<String, Object> words = new LinkedHashMap<>();
      for (String constant : type.get(0).constants()) {
        var label = labels.label(change.enumName(), constant);
        if (label != null) words.put(constant, label.text());
      }
      if (!words.isEmpty()) row.put("labels", words);
    }
    var prior = change.prior();
    if (prior != null && prior.known()) {
      if (prior.created()) row.put("fromCreated", true);
      if (prior.partial()) row.put("fromPartial", true);
      if (prior.only() != null) row.put("from", prior.only());
      else if (!prior.not().isEmpty()) row.put("fromNot", prior.not());
      if (!prior.lines().isEmpty()) row.put("fromLines", prior.lines());
    }
    row.put("resolution", change.resolution().name());
    if (change.reason() != null) row.put("reason", change.reason());
    row.put("source", place(change.source()));
    return row;
  }

  private void read(ProjectInventory inventory) {
    for (Path file : inventory.javaFiles())
      try {
        CompilationUnit unit =
            JavaSources.parse(
                SafeProjectFiles.readUtf8Limited(
                    inventory.root(), file, SafeProjectFiles.MAX_SOURCE_FILE_BYTES));
        String path = inventory.root().relativize(file).toString().replace('\\', '/');
        String pkg = unit.getPackageDeclaration().map(p -> p.getNameAsString() + ".").orElse("");
        for (var declaration : unit.findAll(ClassOrInterfaceDeclaration.class)) {
          if (declaration.isLocalClassDeclaration()) continue;
          String qualified =
              declaration.getFullyQualifiedName().orElse(pkg + declaration.getNameAsString());
          var type = new Type(declaration, path, qualified);
          bySimple.computeIfAbsent(declaration.getNameAsString(), k -> new ArrayList<>()).add(type);
          byQualified.put(qualified, type);
        }
        project.add(unit, path);
        comparedFields(unit);
        for (var declaration : unit.findAll(EnumDeclaration.class)) {
          String qualified =
              declaration.getFullyQualifiedName().orElse(pkg + declaration.getNameAsString());
          enums
              .computeIfAbsent(declaration.getNameAsString(), k -> new ArrayList<>())
              .add(
                  new EnumType(
                      declaration.getNameAsString(),
                      qualified,
                      declaration.getEntries().stream().map(e -> e.getNameAsString()).toList()));
        }
      } catch (Exception ignored) {
        // A file that cannot be read or parsed proves no call; the other analyzers report it.
      }
    project.link();
  }

  record Call(
      int depth,
      String from,
      String to,
      String layer,
      String layerBasis,
      ResolutionStatus resolution,
      String reason,
      SourceLocation source) {
    Map<String, Object> json() {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("depth", depth);
      row.put("from", from);
      row.put("to", to);
      row.put("layer", layer);
      if (layerBasis != null) row.put("layerBasis", layerBasis);
      row.put("resolution", resolution.name());
      if (reason != null) row.put("reason", reason);
      Map<String, Object> where = new LinkedHashMap<>();
      where.put("file", source.file());
      where.put("line", source.line());
      row.put("source", where);
      return row;
    }
  }

  /** The handler's class, by qualified name, or by simple name in the handler's own file. */
  private Optional<Type> handlerType(GraphNode handler) {
    String name =
        handler
            .attributes()
            .getOrDefault("class", handler.attributes().getOrDefault("actionType", ""));
    if (name.isBlank()) return Optional.empty();
    if (byQualified.containsKey(name)) return Optional.of(byQualified.get(name));
    var candidates = bySimple.getOrDefault(name.substring(name.lastIndexOf('.') + 1), List.of());
    if (candidates.size() == 1) return Optional.of(candidates.get(0));
    String file = handler.source() == null ? "" : handler.source().file();
    var inFile = candidates.stream().filter(t -> t.file().equals(file)).toList();
    return inFile.size() == 1 ? Optional.of(inFile.get(0)) : Optional.empty();
  }

  private List<Call> trace(GraphNode handler, List<StateChange> changes) {
    var type = handlerType(handler);
    if (type.isEmpty()) return List.of();
    String method =
        handler.attributes().containsKey("class")
            ? handler.attributes().getOrDefault("method", "")
            : handler.attributes().getOrDefault("method", "execute");
    if (method.isBlank()) return List.of();
    var starts = type.get().declaration().getMethodsByName(method);
    Type owner = type.get();
    // A handler method the class inherits from a project class.
    for (var parent : superclasses(type.get())) {
      if (!starts.isEmpty()) break;
      owner = parent;
      starts = parent.declaration().getMethodsByName(method);
    }
    // Overloads in a handler: the one the handler points at, when its line says so.
    if (starts.size() > 1 && handler.source() != null) {
      var at =
          starts.stream()
              .filter(m -> m.getBegin().map(p -> p.line == handler.source().line()).orElse(false))
              .toList();
      if (at.size() == 1) starts = at;
    }
    List<Call> calls = new ArrayList<>();
    Set<String> seen = new HashSet<>(), written = new HashSet<>();
    // A task written in place inside the method (ADR 0179): only its own code runs on schedule.
    String taskLine = handler.attributes().get("taskLine");
    if (taskLine != null) {
      for (var start : starts)
        for (var task : start.findAll(Expression.class)) {
          if (task.getBegin().map(p -> !String.valueOf(p.line).equals(taskLine)).orElse(true))
            continue;
          Node region = BackgroundJobs.taskBody(task);
          if (region == null) continue;
          follow(
              owner, type.get(), start, region, 1, calls, seen, new HashSet<>(), changes, written);
          return calls;
        }
      return calls;
    }
    for (var start : starts)
      follow(owner, type.get(), start, 1, calls, seen, new HashSet<>(), changes, written);
    return calls;
  }

  /** Calls made by {@code method} (and the private helpers it calls in its own class). */
  private void follow(
      Type owner,
      Type receiver,
      MethodDeclaration method,
      int depth,
      List<Call> calls,
      Set<String> seen,
      Set<MethodDeclaration> helpers,
      List<StateChange> changes,
      Set<String> written) {
    if (method.getBody().isEmpty()) return;
    follow(
        owner,
        receiver,
        method,
        method.getBody().get(),
        depth,
        calls,
        seen,
        helpers,
        changes,
        written);
  }

  /**
   * Calls made by {@code region}, a part of {@code method}: its body, or a task inside it. {@code
   * receiver} is the class of the object the method runs on, a subclass when it is inherited.
   */
  private void follow(
      Type owner,
      Type receiver,
      MethodDeclaration method,
      Node region,
      int depth,
      List<Call> calls,
      Set<String> seen,
      Set<MethodDeclaration> helpers,
      List<StateChange> changes,
      Set<String> written) {
    if (!helpers.add(method)) return;
    // Past the listed depth only state writes are looked for, once per method.
    if (depth > MAX_DEPTH
        && !seen.add("deep\u0000" + owner.qualified() + "#" + method.getSignature().asString()))
      return;
    String from = owner.name() + "#" + method.getNameAsString();
    stateChanges(owner, method, region, depth - 1, from, changes, written);
    for (var call : region.findAll(MethodCallExpr.class)) {
      if (calls.size() >= MAX_CALLS) return;
      // A call to the class's own method, or one it inherits: its calls count as this method's.
      var scope = call.getScope().orElse(null);
      if (scope == null || scope instanceof ThisExpr || scope instanceof SuperExpr) {
        for (var own : project.own(call, receiver.qualified())) {
          var declaring = byQualified.get(own.type());
          if (declaring != null)
            follow(
                declaring, receiver, own.method(), depth, calls, seen, helpers, changes, written);
        }
        continue;
      }
      var resolved = project.resolve(call);
      if (resolved == null) continue; // a library's object, or a data object's own getter
      var source = new SourceLocation(owner.file(), call.getBegin().map(p -> p.line).orElse(1));
      if (resolved.lost() != null) {
        add(
            calls,
            seen,
            new Call(
                depth,
                from,
                scope + "#" + call.getNameAsString(),
                "CLASS",
                null,
                ResolutionStatus.UNRESOLVED,
                resolved.lost(),
                source));
        continue;
      }
      Type target = byQualified.get(resolved.type());
      if (target == null) continue;
      String to = target.name() + "#" + call.getNameAsString();
      List<Type> implementations =
          target.declaration().isInterface()
              ? resolved.implementations().stream()
                  .map(byQualified::get)
                  .filter(java.util.Objects::nonNull)
                  .toList()
              : List.of(target);
      String[] layer = layer(target, implementations);
      if (resolved.methods().isEmpty() && implementations.size() > 1
          || !target.declaration().isInterface()
              && resolved.methods().isEmpty()
              && resolved.implementations().size() > 1) {
        var names =
            resolved.implementations().stream()
                .map(n -> n.substring(n.lastIndexOf('.') + 1))
                .toList();
        add(
            calls,
            seen,
            new Call(
                depth,
                from,
                to,
                layer[0],
                layer[1],
                ResolutionStatus.AMBIGUOUS,
                names.size()
                    + " 個實作："
                    + String.join("、", names.subList(0, Math.min(5, names.size())))
                    + (names.size() > 5 ? "…" : ""),
                source));
        continue;
      }
      if (implementations.isEmpty() && resolved.methods().isEmpty()) {
        // An interface the framework implements (a Spring Data repository, a MyBatis mapper): the
        // call is proven, there is no project code behind it to follow.
        add(
            calls,
            seen,
            new Call(
                depth, from, to, layer[0], layer[1], ResolutionStatus.CONFIRMED, null, source));
        continue;
      }
      if (resolved.methods().isEmpty()) {
        add(
            calls,
            seen,
            new Call(
                depth,
                from,
                to,
                layer[0],
                layer[1],
                ResolutionStatus.UNRESOLVED,
                "找不到方法宣告（可能繼承自函式庫）",
                source));
        continue;
      }
      boolean deeper =
          depth >= MAX_DEPTH && resolved.methods().stream().anyMatch(m -> callsProject(m.method()));
      add(
          calls,
          seen,
          new Call(
              depth,
              from,
              to,
              layer[0],
              layer[1],
              ResolutionStatus.CONFIRMED,
              deeper ? "已達深度上限，之後的呼叫未追蹤" : null,
              source));
      if (depth < STATE_DEPTH) {
        Type body =
            target.declaration().isInterface() && implementations.size() == 1
                ? implementations.get(0)
                : target;
        for (var callee : resolved.methods()) {
          var declaring = byQualified.get(callee.type());
          if (declaring != null)
            follow(
                declaring,
                body,
                callee.method(),
                depth + 1,
                calls,
                seen,
                new HashSet<>(),
                changes,
                written);
        }
      }
    }
  }

  /**
   * Enum values the method writes to a field: {@code x.setStatus(Status.DONE)}, a builder's {@code
   * .status(DONE)}, or {@code x.status = DONE}. A value held in a variable of an enum type is
   * recorded as UNRESOLVED; a conditional between two constants records both as INFERRED.
   */
  private void stateChanges(
      Type owner,
      MethodDeclaration method,
      Node region,
      int depth,
      String in,
      List<StateChange> changes,
      Set<String> written) {
    var unit = owner.declaration().findCompilationUnit().orElse(null);
    for (var node : region.findAll(Node.class)) {
      String field = null;
      Expression value = null;
      if (node instanceof MethodCallExpr call && call.getArguments().size() == 1) {
        String name = call.getNameAsString();
        if (name.length() > 3 && name.startsWith("set") && Character.isUpperCase(name.charAt(3)))
          field = Character.toLowerCase(name.charAt(3)) + name.substring(4);
        else if (builderChain(call)) field = name;
        value = call.getArgument(0);
      } else if (node instanceof AssignExpr assign
          && assign.getOperator() == AssignExpr.Operator.ASSIGN) {
        if (assign.getTarget() instanceof FieldAccessExpr target) field = target.getNameAsString();
        value = assign.getValue();
      }
      if (field == null || value == null) continue;
      int line = node.getBegin().map(p -> p.line).orElse(1);
      var source = new SourceLocation(owner.file(), line);
      List<String[]> found = new ArrayList<>();
      ResolutionStatus status = ResolutionStatus.CONFIRMED;
      String reason = null;
      if (value instanceof ConditionalExpr conditional) {
        var a = constant(conditional.getThenExpr(), unit);
        var b = constant(conditional.getElseExpr(), unit);
        if (a != null && b != null && a[0].equals(b[0])) {
          found.add(a);
          found.add(b);
          status = ResolutionStatus.INFERRED;
          reason = "依條件 " + conditional.getCondition() + " 二選一";
        }
      } else {
        var c = constant(value, unit);
        if (c == null && STATE_FIELD.matcher(field).matches())
          c = textState(node, value, field, method, owner, unit);
        // Any other field the code branches on by a code-like word, written with such a word.
        else if (c == null && compared.contains(field) && codeWordLiteral(value, owner))
          c = textState(node, value, field, method, owner, unit);
        if (c != null) found.add(c);
        else if (value instanceof NameExpr variable) {
          String type = variableType(method, variable.getNameAsString());
          if (type != null && enums.getOrDefault(type, List.of()).size() == 1) {
            found.add(new String[] {type, null});
            status = ResolutionStatus.UNRESOLVED;
            reason = "值由變數 " + variable.getNameAsString() + " 決定";
          }
        }
      }
      Prior prior = Prior.NONE;
      if (!found.isEmpty()) {
        var type = enums.getOrDefault(found.get(0)[0], List.of());
        if (node instanceof MethodCallExpr call && builderChain(call))
          prior = new Prior(null, List.of(), true, List.of());
        else if (type.size() == 1 || textStates.containsKey(found.get(0)[0])) {
          Expression target =
              node instanceof MethodCallExpr call
                  ? call.getScope().orElse(null)
                  : ((FieldAccessExpr) ((AssignExpr) node).getTarget()).getScope();
          if (target != null)
            prior =
                prior(
                    node,
                    method,
                    target.toString(),
                    field,
                    type.size() == 1
                        ? type.get(0)
                        : new EnumType(
                            found.get(0)[0],
                            "text:" + found.get(0)[0],
                            List.copyOf(textStates.get(found.get(0)[0]))),
                    unit);
        }
      }
      for (var item : found)
        if (written.add(in + "\u0000" + field + "\u0000" + item[1] + "\u0000" + line))
          changes.add(
              new StateChange(depth, in, item[0], field, item[1], status, reason, source, prior));
    }
  }

  /**
   * The values the field can hold where the write runs, from status comparisons on the same object
   * (ADR 0169): an enclosing {@code if}'s branch, an earlier {@code if (...) throw/return} guard in
   * an enclosing block, or a {@code switch} on the status. Conditions on anything else are ignored.
   */
  private Prior prior(
      Node write,
      MethodDeclaration method,
      String scope,
      String field,
      EnumType type,
      CompilationUnit unit) {
    return prior(write, method, scope, field, type, unit, true);
  }

  /**
   * As above; with {@code callers}, a private method whose own conditions say nothing takes the
   * union of what its call sites in the same class say, when every call site says something (a
   * {@code switch (x.getState())} that dispatches to it), ADR 0176. The call sites read the state
   * on any object, since the argument names differ between methods.
   */
  private Prior prior(
      Node write,
      MethodDeclaration method,
      String scope,
      String field,
      EnumType type,
      CompilationUnit unit,
      boolean callers) {
    Set<String> only = null, not = new java.util.TreeSet<>();
    java.util.TreeSet<Integer> lines = new java.util.TreeSet<>();
    boolean partial = false;
    Node current = write;
    while (current != null && current != method) {
      Node parent = current.getParentNode().orElse(null);
      // Conditions outside a lambda or an anonymous class do not hold when its code runs.
      if (parent == null
          || parent instanceof com.github.javaparser.ast.expr.LambdaExpr
          || current instanceof MethodDeclaration) break;
      if (parent instanceof com.github.javaparser.ast.stmt.IfStmt branch
          && branch.getCondition() != current) {
        var test = comparison(branch.getCondition(), method, scope, field, type, unit);
        if (test != null) {
          boolean positive = branch.getThenStmt() == current ? test.equal() : !test.equal();
          if (positive) only = intersect(only, test.values());
          else not.addAll(test.values());
          lines.add(branch.getBegin().map(p -> p.line).orElse(1));
        }
      }
      Node switchNode =
          parent instanceof com.github.javaparser.ast.stmt.SwitchEntry e
              ? e.getParentNode().orElse(null)
              : null;
      Expression selector =
          switchNode instanceof com.github.javaparser.ast.stmt.SwitchStmt st
              ? st.getSelector()
              : switchNode instanceof com.github.javaparser.ast.expr.SwitchExpr se
                  ? se.getSelector()
                  : null;
      if (parent instanceof com.github.javaparser.ast.stmt.SwitchEntry entry
          && selector != null
          && read(selector, method, scope, field)
          && !entry.getLabels().isEmpty()) {
        var sw = switchNode;
        Set<String> labels = new java.util.TreeSet<>();
        for (var label : entry.getLabels()) {
          String constant =
              label instanceof NameExpr n
                  ? n.getNameAsString()
                  : label instanceof FieldAccessExpr f ? f.getNameAsString() : null;
          if (constant != null && type.constants().contains(constant)) labels.add(constant);
        }
        if (!labels.isEmpty()) {
          only = intersect(only, labels);
          lines.add(sw.getBegin().map(p -> p.line).orElse(1));
        }
      }
      if (parent instanceof com.github.javaparser.ast.stmt.BlockStmt block)
        for (var statement : block.getStatements()) {
          if (statement == current) break;
          if (statement instanceof com.github.javaparser.ast.stmt.IfStmt guard
              && guard.getElseStmt().isEmpty()
              && exits(guard.getThenStmt())) {
            var test = comparison(guard.getCondition(), method, scope, field, type, unit);
            if (test == null) continue;
            // Past `if (status == X) throw`, the status is not X; past `!=`, it is X.
            if (test.equal()) not.addAll(test.values());
            else only = intersect(only, test.values());
            lines.add(guard.getBegin().map(p -> p.line).orElse(1));
          }
        }
      current = parent;
    }
    if (only == null && not.isEmpty() && callers && method.isPrivate()) {
      var owner = method.findAncestor(ClassOrInterfaceDeclaration.class).orElse(null);
      List<MethodCallExpr> sites =
          owner == null
              ? List.of()
              : owner.findAll(MethodCallExpr.class).stream()
                  .filter(
                      c ->
                          c.getNameAsString().equals(method.getNameAsString())
                              && c.getArguments().size() == method.getParameters().size()
                              && (c.getScope().isEmpty() || c.getScope().get() instanceof ThisExpr)
                              && c.findAncestor(MethodDeclaration.class).orElse(null) != method)
                  .toList();
      Set<String> union = new java.util.TreeSet<>();
      int known = 0;
      for (var site : sites) {
        var caller = site.findAncestor(MethodDeclaration.class).orElse(null);
        var found =
            caller == null ? Prior.NONE : prior(site, caller, null, field, type, unit, false);
        if (found.only() == null) continue;
        known++;
        union.addAll(found.only());
        lines.addAll(found.lines());
      }
      // Some call sites say the state and others do not: keep what they say, marked as only part
      // of the ways in (ADR 0178).
      if (known > 0) {
        only = union;
        partial = known < sites.size();
      }
    }
    if (only != null) only.removeAll(not);
    // An enum keeps its declaration order; a text state has no declaration, so its values sort.
    boolean text = type.qualified().startsWith("text:");
    List<String> ordered =
        only == null
            ? null
            : text
                ? List.copyOf(new java.util.TreeSet<>(only))
                : type.constants().stream().filter(only::contains).toList();
    List<String> excluded =
        only != null
            ? List.of()
            : text ? List.copyOf(not) : type.constants().stream().filter(not::contains).toList();
    if (ordered == null && excluded.isEmpty()) return Prior.NONE;
    return new Prior(ordered, excluded, false, List.copyOf(lines), partial && ordered != null);
  }

  private record Test(Set<String> values, boolean equal) {}

  private static Set<String> intersect(Set<String> current, Set<String> values) {
    if (current == null) return new java.util.TreeSet<>(values);
    current.retainAll(values);
    return current;
  }

  /** A block that always leaves: a throw or return, alone or as its last statement. */
  private static boolean exits(com.github.javaparser.ast.stmt.Statement statement) {
    if (statement instanceof com.github.javaparser.ast.stmt.BlockStmt block)
      return !block.getStatements().isEmpty() && exits(block.getStatements().getLast().get());
    return statement instanceof com.github.javaparser.ast.stmt.ThrowStmt
        || statement instanceof com.github.javaparser.ast.stmt.ReturnStmt;
  }

  /**
   * {@code status == X}, {@code status != X}, {@code status.equals(X)}, and `||` / `&&` of them.
   */
  private Test comparison(
      Expression test,
      MethodDeclaration method,
      String scope,
      String field,
      EnumType type,
      CompilationUnit unit) {
    if (test instanceof com.github.javaparser.ast.expr.EnclosedExpr enclosed)
      return comparison(enclosed.getInner(), method, scope, field, type, unit);
    if (test instanceof com.github.javaparser.ast.expr.UnaryExpr unary
        && unary.getOperator()
            == com.github.javaparser.ast.expr.UnaryExpr.Operator.LOGICAL_COMPLEMENT) {
      var inner = comparison(unary.getExpression(), method, scope, field, type, unit);
      return inner == null ? null : new Test(inner.values(), !inner.equal());
    }
    if (test instanceof com.github.javaparser.ast.expr.BinaryExpr binary) {
      var op = binary.getOperator();
      if (op == com.github.javaparser.ast.expr.BinaryExpr.Operator.EQUALS
          || op == com.github.javaparser.ast.expr.BinaryExpr.Operator.NOT_EQUALS) {
        Expression other =
            read(binary.getLeft(), method, scope, field)
                ? binary.getRight()
                : read(binary.getRight(), method, scope, field) ? binary.getLeft() : null;
        var c = other == null ? null : stateConstant(other, unit, type);
        if (c == null || !c[0].equals(type.name())) return null;
        return new Test(
            Set.of(c[1]), op == com.github.javaparser.ast.expr.BinaryExpr.Operator.EQUALS);
      }
      boolean or = op == com.github.javaparser.ast.expr.BinaryExpr.Operator.OR,
          and = op == com.github.javaparser.ast.expr.BinaryExpr.Operator.AND;
      if (or || and) {
        var a = comparison(binary.getLeft(), method, scope, field, type, unit);
        var b = comparison(binary.getRight(), method, scope, field, type, unit);
        // a == X || a == Y is "one of"; a != X && a != Y is "none of"; mixed shapes say nothing.
        if (a == null || b == null || a.equal() != b.equal() || a.equal() != or) return null;
        Set<String> values = new java.util.TreeSet<>(a.values());
        values.addAll(b.values());
        return new Test(values, a.equal());
      }
    }
    if (test instanceof MethodCallExpr call
        && call.getNameAsString().equals("equals")
        && call.getArguments().size() == 1
        && call.getScope().isPresent()) {
      Expression other =
          read(call.getScope().get(), method, scope, field)
              ? call.getArgument(0)
              : read(call.getArgument(0), method, scope, field) ? call.getScope().get() : null;
      var c = other == null ? null : stateConstant(other, unit, type);
      if (c == null || !c[0].equals(type.name())) return null;
      return new Test(Set.of(c[1]), true);
    }
    return null;
  }

  /** {@code x.getStatus()}, {@code x.status}, or a local assigned once from one of them. */
  private static boolean read(
      Expression expression, MethodDeclaration method, String scope, String field) {
    String getter = "get" + Character.toUpperCase(field.charAt(0)) + field.substring(1);
    if (expression instanceof MethodCallExpr call)
      return call.getArguments().isEmpty()
          && call.getNameAsString().equals(getter)
          && call.getScope().map(s -> scope == null || s.toString().equals(scope)).orElse(false);
    if (expression instanceof FieldAccessExpr access)
      return access.getNameAsString().equals(field)
          && (scope == null || access.getScope().toString().equals(scope));
    if (expression instanceof NameExpr name) {
      var declarations =
          method.findAll(VariableDeclarator.class).stream()
              .filter(v -> v.getNameAsString().equals(name.getNameAsString()))
              .toList();
      boolean reassigned =
          method.findAll(AssignExpr.class).stream()
              .anyMatch(
                  a ->
                      a.getTarget() instanceof NameExpr t
                          && t.getNameAsString().equals(name.getNameAsString()));
      return declarations.size() == 1
          && !reassigned
          && declarations
              .get(0)
              .getInitializer()
              .map(i -> read(i, method, scope, field))
              .orElse(false);
    }
    return false;
  }

  /** {@code Type.builder()...name(x)}: the call is part of a builder chain. */
  private static boolean builderChain(MethodCallExpr call) {
    var scope = call.getScope().orElse(null);
    while (scope instanceof MethodCallExpr inner) {
      if (inner.getNameAsString().equals("builder") || inner.getNameAsString().equals("toBuilder"))
        return true;
      scope = inner.getScope().orElse(null);
    }
    return false;
  }

  /**
   * A state kept as text or a number (ADR 0172): `order.setStatus("PAID")`, `setStatus(2)` or a
   * `static final` constant holding such a literal, on a field named like a state. The state's name
   * is the written object's type and the field, `Order.status`, or the field alone when the type is
   * not declared nearby. Its values are every literal written to it across the project.
   */
  private String[] textState(
      Node write,
      Expression value,
      String field,
      MethodDeclaration method,
      Type owner,
      CompilationUnit unit) {
    String literal = textLiteral(value, owner);
    if (literal == null) return null;
    Expression target =
        write instanceof MethodCallExpr call
            ? call.getScope().orElse(null)
            : write instanceof AssignExpr assign && assign.getTarget() instanceof FieldAccessExpr f
                ? f.getScope()
                : null;
    String type = target instanceof NameExpr n ? variableType(method, n.getNameAsString()) : null;
    if (type == null && target instanceof NameExpr n) type = fieldType(owner, n.getNameAsString());
    String name = (type == null ? "" : type + ".") + field;
    textStates.computeIfAbsent(name, k -> new java.util.TreeSet<>()).add(literal);
    return new String[] {name, literal};
  }

  /** An enum constant, or for a text state a string or integer literal. */
  private String[] stateConstant(Expression expression, CompilationUnit unit, EnumType type) {
    if (!type.qualified().startsWith("text:")) return constant(expression, unit);
    if (expression instanceof com.github.javaparser.ast.expr.StringLiteralExpr s)
      return new String[] {type.name(), s.asString()};
    if (expression instanceof com.github.javaparser.ast.expr.IntegerLiteralExpr i)
      return new String[] {type.name(), i.getValue()};
    return null;
  }

  /** A word a program uses as a code: `PAID`, `paid`, `pending_review`. */
  private static final java.util.regex.Pattern CODE_WORD =
      java.util.regex.Pattern.compile("[A-Z][A-Z0-9_]*|[a-z][a-z0-9_]*");

  /** Fields the project compares with a code word: `"PAID".equals(o.getPayment())`, ADR 0180. */
  private final Set<String> compared = new HashSet<>();

  private void comparedFields(CompilationUnit unit) {
    for (var call : unit.findAll(MethodCallExpr.class)) {
      if (!Set.of("equals", "equalsIgnoreCase").contains(call.getNameAsString())
          || call.getArguments().size() != 1
          || call.getScope().isEmpty()) continue;
      Expression a = call.getScope().get(), b = call.getArgument(0);
      String field = codeWord(a) ? readField(b) : codeWord(b) ? readField(a) : null;
      if (field != null) compared.add(field);
    }
    for (var entry : unit.findAll(com.github.javaparser.ast.stmt.SwitchEntry.class)) {
      if (entry.getLabels().isEmpty() || !entry.getLabels().stream().allMatch(this::codeWord))
        continue;
      Node parent = entry.getParentNode().orElse(null);
      Expression selector =
          parent instanceof com.github.javaparser.ast.stmt.SwitchStmt st
              ? st.getSelector()
              : parent instanceof com.github.javaparser.ast.expr.SwitchExpr se
                  ? se.getSelector()
                  : null;
      String field = selector == null ? null : readField(selector);
      if (field != null) compared.add(field);
    }
  }

  /** A written value that is a code word, given as a string literal or a constant holding one. */
  private boolean codeWordLiteral(Expression value, Type owner) {
    if (value instanceof com.github.javaparser.ast.expr.IntegerLiteralExpr) return false;
    String word = textLiteral(value, owner);
    return word != null && CODE_WORD.matcher(word).matches();
  }

  private boolean codeWord(Expression e) {
    return e instanceof com.github.javaparser.ast.expr.StringLiteralExpr s
        && CODE_WORD.matcher(s.asString()).matches();
  }

  /** {@code o.getPayment()} or {@code o.payment}: the field read, else null. */
  private static String readField(Expression e) {
    if (e instanceof MethodCallExpr call
        && call.getArguments().isEmpty()
        && call.getScope().isPresent()) {
      String name = call.getNameAsString();
      if (name.length() > 3 && name.startsWith("get") && Character.isUpperCase(name.charAt(3)))
        return Character.toLowerCase(name.charAt(3)) + name.substring(4);
    }
    if (e instanceof FieldAccessExpr access
        && !(access.getScope() instanceof NameExpr n
            && Character.isUpperCase(n.getNameAsString().charAt(0))))
      return access.getNameAsString();
    return null;
  }

  /** States kept as text: name → every value written, for the `values` of each row. */
  private final Map<String, java.util.TreeSet<String>> textStates = new TreeMap<>();

  private String textLiteral(Expression value, Type owner) {
    if (value instanceof com.github.javaparser.ast.expr.StringLiteralExpr s) return s.asString();
    if (value instanceof com.github.javaparser.ast.expr.IntegerLiteralExpr i) return i.getValue();
    // A constant: `STATUS_PAID` in this class, or `Orders.STATUS_PAID` in another project class.
    String holder = null, name = null;
    if (value instanceof NameExpr n) {
      holder = owner.name();
      name = n.getNameAsString();
    } else if (value instanceof FieldAccessExpr f) {
      holder = f.getScope().toString();
      holder = holder.substring(holder.lastIndexOf('.') + 1);
      name = f.getNameAsString();
    }
    if (name == null) return null;
    for (var type : bySimple.getOrDefault(holder, List.of()))
      for (var declaration : type.declaration().getFields())
        if (declaration.isStatic() && declaration.isFinal())
          for (var variable : declaration.getVariables())
            if (variable.getNameAsString().equals(name) && variable.getInitializer().isPresent()) {
              var init = variable.getInitializer().get();
              if (init instanceof com.github.javaparser.ast.expr.StringLiteralExpr s)
                return s.asString();
              if (init instanceof com.github.javaparser.ast.expr.IntegerLiteralExpr i)
                return i.getValue();
            }
    return null;
  }

  /** {@code Status.DONE} or a statically imported {@code DONE}: [enum, constant], else null. */
  private String[] constant(Expression expression, CompilationUnit unit) {
    // `ROLE_USER.name()` stores the constant's own name: the same value (ADR 0178).
    if (expression instanceof MethodCallExpr call
        && call.getNameAsString().equals("name")
        && call.getArguments().isEmpty()
        && call.getScope().isPresent()) return constant(call.getScope().get(), unit);
    if (expression instanceof FieldAccessExpr access) {
      String type = access.getScope().toString();
      type = type.substring(type.lastIndexOf('.') + 1);
      var candidates = enums.getOrDefault(type, List.of());
      if (candidates.size() == 1
          && candidates.get(0).constants().contains(access.getNameAsString()))
        return new String[] {type, access.getNameAsString()};
      return null;
    }
    if (!(expression instanceof NameExpr name) || unit == null) return null;
    String constant = name.getNameAsString();
    for (var imported : unit.getImports()) {
      if (!imported.isStatic()) continue;
      String target = imported.getNameAsString();
      String type =
          imported.isAsterisk()
              ? target.substring(target.lastIndexOf('.') + 1)
              : target.endsWith("." + constant)
                  ? target.substring(0, target.length() - constant.length() - 1)
                  : null;
      if (type == null) continue;
      type = type.substring(type.lastIndexOf('.') + 1);
      var candidates = enums.getOrDefault(type, List.of());
      if (candidates.size() == 1 && candidates.get(0).constants().contains(constant))
        return new String[] {type, constant};
    }
    return null;
  }

  /** The declared simple type of a parameter or local variable of the method, else null. */
  private static String variableType(MethodDeclaration method, String name) {
    for (var parameter : method.getParameters())
      if (parameter.getNameAsString().equals(name)
          && parameter.getType() instanceof ClassOrInterfaceType type)
        return type.getNameAsString();
    for (var variable : method.findAll(VariableDeclarator.class))
      if (variable.getNameAsString().equals(name)
          && variable.getType() instanceof ClassOrInterfaceType type) return type.getNameAsString();
    return null;
  }

  private static void add(List<Call> calls, Set<String> seen, Call call) {
    if (call.depth() > MAX_DEPTH) return; // deeper calls are followed only for state writes
    if (seen.add(call.depth() + "\u0000" + call.from() + "\u0000" + call.to())) calls.add(call);
  }

  /** The simple type name of a field declared in the class (not a local variable or parameter). */
  private String fieldType(Type owner, String field) {
    List<Type> classes = new ArrayList<>(List.of(owner));
    classes.addAll(superclasses(owner));
    for (var type : classes)
      for (FieldDeclaration declaration : type.declaration().getFields())
        for (var variable : declaration.getVariables())
          if (variable.getNameAsString().equals(field)
              && variable.getType() instanceof ClassOrInterfaceType found)
            return found.getNameAsString();
    return null;
  }

  private boolean callsProject(MethodDeclaration method) {
    return method.getBody().stream()
        .flatMap(b -> b.findAll(MethodCallExpr.class).stream())
        .anyMatch(c -> project.resolve(c) != null);
  }

  /** The project classes a class inherits from, the nearest first. */
  private List<Type> superclasses(Type type) {
    return project.superclasses(type.qualified()).stream()
        .map(byQualified::get)
        .filter(java.util.Objects::nonNull)
        .toList();
  }

  /** The layer and what says so: an annotation, an extended framework interface, or the name. */
  private static String[] layer(Type type, List<Type> implementations) {
    List<Type> all = new ArrayList<>(List.of(type));
    all.addAll(implementations);
    for (var t : all) {
      if (annotated(t.declaration(), "Service")) return new String[] {"SERVICE", "@Service"};
      if (annotated(t.declaration(), "Repository")) return new String[] {"DAO", "@Repository"};
      if (annotated(t.declaration(), "Mapper")) return new String[] {"DAO", "@Mapper"};
    }
    if (type.declaration().getExtendedTypes().stream()
        .anyMatch(t -> t.getNameAsString().endsWith("Repository")))
      return new String[] {"DAO", "extends Repository"};
    String name = type.name();
    if (name.endsWith("Service") || name.endsWith("ServiceImpl"))
      return new String[] {"SERVICE", "名稱"};
    if (name.matches(".*(Dao|DAO|Repository|Mapper)(Impl)?$")) return new String[] {"DAO", "名稱"};
    return new String[] {"CLASS", null};
  }

  private static boolean annotated(Node declaration, String name) {
    return declaration instanceof ClassOrInterfaceDeclaration c
        && c.getAnnotations().stream().anyMatch(a -> a.getName().getIdentifier().equals(name));
  }

  /** A source place whose parts always come in the same order; {@code Map.of} does not keep one. */
  private static Map<String, Object> place(SourceLocation source) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("file", source.file());
    row.put("line", source.line());
    return row;
  }
}
