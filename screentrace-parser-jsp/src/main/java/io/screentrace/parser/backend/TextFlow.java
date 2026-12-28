package io.screentrace.parser.backend;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.InitializerDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.CharLiteralExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.IntegerLiteralExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.LongLiteralExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.SwitchExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.expr.VariableDeclarationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.BreakStmt;
import com.github.javaparser.ast.stmt.ContinueStmt;
import com.github.javaparser.ast.stmt.DoStmt;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.stmt.ExpressionStmt;
import com.github.javaparser.ast.stmt.ForEachStmt;
import com.github.javaparser.ast.stmt.ForStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.LabeledStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.SynchronizedStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import com.github.javaparser.ast.stmt.TryStmt;
import com.github.javaparser.ast.stmt.WhileStmt;
import io.screentrace.core.ApplicationGraph.SourceLocation;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Follows the text a method builds, statement by statement, without running it: literals,
 * constants, concatenation, {@code StringBuilder}, {@code String.format}, helper methods that
 * return text, and settings read by a literal key. Branches keep each alternative; a part only
 * added under a condition is kept and marked. A listener sees every call with the texts of its
 * arguments at that point.
 */
final class TextFlow {
  static final int MAX_ALTERNATIVES = 8;
  private static final int MAX_DEPTH = 5;

  interface Listener {
    /** A method call, an object creation, or a {@code super(...)}/{@code this(...)} call. */
    void call(Node call, State state);
  }

  /** What each local variable (and assigned field, as {@code this.x}) holds at one point. */
  final class State {
    private final Map<String, List<TextValue>> values;
    private final CallableDeclaration<?> callable;
    private final int depth;

    State(Map<String, List<TextValue>> values, CallableDeclaration<?> callable, int depth) {
      this.values = values;
      this.callable = callable;
      this.depth = depth;
    }

    State copy() {
      return new State(new LinkedHashMap<>(values), callable, depth);
    }

    /** The texts the expression can hold here. */
    List<TextValue> text(Expression expression) {
      return eval(expression, this);
    }

    CallableDeclaration<?> callable() {
      return callable;
    }
  }

  private final JavaProject project;
  private final ConfigFiles config;

  /** Values Spring XML injects, by "qualified type#property". */
  private final Map<String, List<TextValue>> injected = new HashMap<>();

  private final Map<VariableDeclarator, List<TextValue>> fields = new IdentityHashMap<>();
  private final Set<VariableDeclarator> openFields = new HashSet<>();
  private final Map<CallableDeclaration<?>, List<TextValue>> returns = new IdentityHashMap<>();

  TextFlow(JavaProject project, ConfigFiles config) {
    this.project = project;
    this.config = config;
  }

  void inject(String type, String property, List<TextValue> values) {
    injected.merge(
        type + "#" + property,
        values,
        (a, b) -> {
          List<TextValue> all = new ArrayList<>(a);
          all.addAll(b);
          return limit(all);
        });
  }

  /** Follows one callable from its start and reports its calls. */
  void follow(CallableDeclaration<?> callable, Listener listener) {
    BlockStmt body =
        callable instanceof MethodDeclaration m
            ? m.getBody().orElse(null)
            : callable instanceof ConstructorDeclaration c ? c.getBody() : null;
    if (body == null) return;
    var state = new State(new LinkedHashMap<>(), callable, 0);
    parameters(callable, state);
    exec(body, state, listener);
  }

  /** Follows a field initializer or a static block, which belong to no method. */
  void follow(BodyDeclaration<?> member, Listener listener) {
    var state = new State(new LinkedHashMap<>(), null, 0);
    if (member instanceof InitializerDeclaration block) exec(block.getBody(), state, listener);
    else if (member instanceof FieldDeclaration field)
      for (var variable : field.getVariables())
        variable.getInitializer().ifPresent(value -> visit(value, state, listener));
  }

  /** The text of an expression on its own, knowing only constants. */
  List<TextValue> textOf(Expression expression) {
    return eval(expression, new State(new LinkedHashMap<>(), null, 0));
  }

  private void parameters(CallableDeclaration<?> callable, State state) {
    for (int i = 0; i < callable.getParameters().size(); i++) {
      var p = callable.getParameter(i);
      state.values.put(
          p.getNameAsString(),
          List.of(TextValue.hole(p.getNameAsString(), i, p.getTypeAsString(), project.source(p))));
    }
  }

  // ---- statements

  /** Runs a statement; returns true when control never passes it (return, throw, break). */
  private boolean exec(Statement statement, State state, Listener listener) {
    if (statement == null) return false;
    if (statement instanceof BlockStmt block) {
      for (var s : block.getStatements()) if (exec(s, state, listener)) return true;
      return false;
    }
    if (statement instanceof ExpressionStmt s) {
      visit(s.getExpression(), state, listener);
      return false;
    }
    if (statement instanceof IfStmt s) {
      visit(s.getCondition(), state, listener);
      State yes = state.copy(), no = state.copy();
      boolean yesEnds = exec(s.getThenStmt(), yes, listener);
      boolean noEnds = exec(s.getElseStmt().orElse(null), no, listener);
      if (yesEnds && noEnds) return true;
      if (yesEnds) replace(state, no);
      else if (noEnds) replace(state, yes);
      else merge(state, yes, no);
      return false;
    }
    if (statement instanceof ReturnStmt s) {
      s.getExpression().ifPresent(e -> visit(e, state, listener));
      return true;
    }
    if (statement instanceof ThrowStmt s) {
      visit(s.getExpression(), state, listener);
      return true;
    }
    if (statement instanceof BreakStmt || statement instanceof ContinueStmt) return true;
    if (statement instanceof TryStmt s) {
      for (var resource : s.getResources()) visit(resource, state, listener);
      State before = state.copy();
      boolean ends = exec(s.getTryBlock(), state, listener);
      for (var clause : s.getCatchClauses()) exec(clause.getBody(), before.copy(), listener);
      s.getFinallyBlock().ifPresent(block -> exec(block, state.copy(), listener));
      return ends && s.getCatchClauses().isEmpty();
    }
    if (statement instanceof ForEachStmt s) {
      visit(s.getIterable(), state, listener);
      State body = state.copy();
      for (var v : s.getVariable().getVariables())
        body.values.put(v.getNameAsString(), unknown(v, v.getNameAsString(), v.getTypeAsString()));
      exec(s.getBody(), body, listener);
      merge(state, body, state.copy());
      return false;
    }
    if (statement instanceof ForStmt s) {
      for (var init : s.getInitialization()) visit(init, state, listener);
      s.getCompare().ifPresent(e -> visit(e, state, listener));
      State body = state.copy();
      exec(s.getBody(), body, listener);
      for (var update : s.getUpdate()) visit(update, body, listener);
      merge(state, body, state.copy());
      return false;
    }
    if (statement instanceof WhileStmt s) {
      visit(s.getCondition(), state, listener);
      State body = state.copy();
      exec(s.getBody(), body, listener);
      merge(state, body, state.copy());
      return false;
    }
    if (statement instanceof DoStmt s) {
      exec(s.getBody(), state, listener);
      visit(s.getCondition(), state, listener);
      return false;
    }
    if (statement instanceof SwitchStmt s) {
      visit(s.getSelector(), state, listener);
      State before = state.copy(), all = null;
      for (var entry : s.getEntries()) {
        State branch = before.copy();
        for (var inner : entry.getStatements()) if (exec(inner, branch, listener)) break;
        if (all == null) all = branch;
        else {
          State joined = all.copy();
          merge(joined, all, branch);
          all = joined;
        }
      }
      if (all != null) merge(state, all, before);
      return false;
    }
    if (statement instanceof SynchronizedStmt s) {
      visit(s.getExpression(), state, listener);
      return exec(s.getBody(), state, listener);
    }
    if (statement instanceof LabeledStmt s) return exec(s.getStatement(), state, listener);
    if (statement instanceof ExplicitConstructorInvocationStmt s) {
      for (var argument : s.getArguments()) visit(argument, state, listener);
      if (listener != null) listener.call(s, state);
    }
    return false;
  }

  private static void replace(State target, State from) {
    target.values.clear();
    target.values.putAll(from.values);
  }

  private static void merge(State target, State a, State b) {
    Map<String, List<TextValue>> result = new LinkedHashMap<>();
    for (var entry : a.values.entrySet()) {
      var other = b.values.get(entry.getKey());
      result.put(entry.getKey(), other == null ? entry.getValue() : join(entry.getValue(), other));
    }
    for (var entry : b.values.entrySet()) result.putIfAbsent(entry.getKey(), entry.getValue());
    target.values.clear();
    target.values.putAll(result);
  }

  /** The alternatives of two branches; text one branch only appends to stays one alternative. */
  private static List<TextValue> join(List<TextValue> a, List<TextValue> b) {
    if (a.equals(b)) return a;
    List<TextValue> result = new ArrayList<>();
    Set<Integer> used = new HashSet<>();
    for (var left : a) {
      TextValue kept = left;
      for (int i = 0; i < b.size(); i++) {
        var right = b.get(i);
        if (used.contains(i)) continue;
        if (left.parts().equals(right.parts())) {
          kept = left.partial() ? left : right;
          used.add(i);
          break;
        }
        if (!left.parts().isEmpty() && starts(right, left)) {
          kept = right.conditional();
          used.add(i);
          break;
        }
        if (!right.parts().isEmpty() && starts(left, right)) {
          kept = left.conditional();
          used.add(i);
          break;
        }
      }
      result.add(kept);
    }
    for (int i = 0; i < b.size(); i++) if (!used.contains(i)) result.add(b.get(i));
    return limit(result);
  }

  private static boolean starts(TextValue whole, TextValue prefix) {
    int size = prefix.parts().size();
    return whole.parts().size() >= size && whole.parts().subList(0, size).equals(prefix.parts());
  }

  /** Keeps at most the first alternatives; the last kept one is marked as only a part. */
  private static List<TextValue> limit(List<TextValue> values) {
    List<TextValue> distinct = new ArrayList<>(new java.util.LinkedHashSet<>(values));
    if (distinct.size() <= MAX_ALTERNATIVES) return List.copyOf(distinct);
    List<TextValue> kept = new ArrayList<>(distinct.subList(0, MAX_ALTERNATIVES));
    // Text built on a shared start: one value holding every ending says more than dropping some.
    int shared = 0;
    var first = distinct.get(0).parts();
    while (shared < first.size()) {
      int at = shared;
      if (!distinct.stream()
          .allMatch(v -> v.parts().size() > at && v.parts().get(at).equals(first.get(at)))) break;
      shared++;
    }
    if (shared > 0) {
      TextValue all =
          new TextValue(List.copyOf(first.subList(0, shared)), distinct.get(0).keys(), true);
      for (var v : distinct)
        all = all.plus(new TextValue(v.parts().subList(shared, v.parts().size()), v.keys(), true));
      return List.of(all);
    }
    kept.set(MAX_ALTERNATIVES - 1, kept.get(MAX_ALTERNATIVES - 1).conditional());
    return List.copyOf(kept);
  }

  // ---- expressions, in evaluation order

  private void visit(Expression expression, State state, Listener listener) {
    if (expression instanceof VariableDeclarationExpr e) {
      for (var v : e.getVariables()) {
        v.getInitializer().ifPresent(value -> visit(value, state, listener));
        state.values.put(
            v.getNameAsString(),
            v.getInitializer().isPresent()
                ? eval(v.getInitializer().get(), state)
                : List.of(TextValue.EMPTY));
      }
      return;
    }
    if (expression instanceof AssignExpr e) {
      visit(e.getValue(), state, listener);
      String name = variable(e.getTarget());
      if (name == null) return;
      var value = eval(e.getValue(), state);
      if (e.getOperator() == AssignExpr.Operator.ASSIGN) state.values.put(name, value);
      else if (e.getOperator() == AssignExpr.Operator.PLUS)
        state.values.put(name, cross(eval(e.getTarget(), state), value));
      else state.values.put(name, unknown(e, e.toString(), null));
      return;
    }
    if (expression instanceof LambdaExpr e) {
      State inner = state.copy();
      for (var p : e.getParameters())
        inner.values.put(p.getNameAsString(), unknown(p, p.getNameAsString(), null));
      if (e.getBody() instanceof ExpressionStmt body) visit(body.getExpression(), inner, listener);
      else exec(e.getBody(), inner, listener);
      return;
    }
    if (expression instanceof ConditionalExpr e) {
      visit(e.getCondition(), state, listener);
      visit(e.getThenExpr(), state.copy(), listener);
      visit(e.getElseExpr(), state.copy(), listener);
      return;
    }
    if (expression instanceof SwitchExpr e) {
      visit(e.getSelector(), state, listener);
      for (var entry : e.getEntries()) {
        State branch = state.copy();
        for (var s : entry.getStatements()) if (exec(s, branch, listener)) break;
      }
      return;
    }
    if (expression instanceof MethodCallExpr e) {
      e.getScope().ifPresent(scope -> visit(scope, state, listener));
      for (var argument : e.getArguments()) visit(argument, state, listener);
      mutate(e, state);
      if (listener != null) listener.call(e, state);
      return;
    }
    if (expression instanceof ObjectCreationExpr e) {
      for (var argument : e.getArguments()) visit(argument, state, listener);
      if (listener != null) listener.call(e, state);
      if (e.getAnonymousClassBody().isPresent())
        for (var member : e.getAnonymousClassBody().get())
          if (member instanceof MethodDeclaration m && m.getBody().isPresent()) {
            State inner = state.copy();
            for (var p : m.getParameters())
              inner.values.put(
                  p.getNameAsString(), unknown(p, p.getNameAsString(), p.getTypeAsString()));
            exec(m.getBody().get(), inner, listener);
          }
      return;
    }
    for (var child : expression.getChildNodes())
      if (child instanceof Expression inner) visit(inner, state, listener);
  }

  private static String variable(Expression target) {
    if (target instanceof NameExpr n) return n.getNameAsString();
    if (target instanceof FieldAccessExpr f && f.getScope() instanceof ThisExpr)
      return "this." + f.getNameAsString();
    return null;
  }

  /** {@code sb.append(x)} and the like change what the variable holds. */
  private void mutate(MethodCallExpr call, State state) {
    // Only the outermost call of a chain: `sb.append(a).append(b)` is one change.
    if (call.getParentNode().orElse(null) instanceof MethodCallExpr outer
        && outer.getScope().orElse(null) == call
        && builderCall(outer)) return;
    Expression root = call;
    while (root instanceof MethodCallExpr inner && inner.getScope().isPresent())
      root = inner.getScope().get();
    String name = root == call ? null : variable(root);
    if (name != null && builderCall(call) && holdsText(root, state, name)) {
      state.values.put(name, eval(call, state));
      return;
    }
    // A builder handed to another method may get more text there.
    for (var argument : call.getArguments())
      if (argument instanceof NameExpr n
          && state.values.containsKey(n.getNameAsString())
          && project.typeOf(n).simple().matches("StringBuilder|StringBuffer")
          && !builderCall(call)
          && !call.getNameAsString().matches("toString|print|println|write|valueOf|debug|info"))
        state.values.put(
            n.getNameAsString(),
            cross(state.values.get(n.getNameAsString()), helperText(call, n, state)));
  }

  /** What a project method appends to a builder it is given, or one hole when that is unknown. */
  private List<TextValue> helperText(MethodCallExpr call, NameExpr builder, State state) {
    int index = call.getArguments().indexOf(builder);
    if (state.depth < MAX_DEPTH) {
      var targets = targets(call);
      if (targets.size() == 1 && targets.get(0).method().getBody().isPresent()) {
        var method = targets.get(0).method();
        var inner = new State(new LinkedHashMap<>(), method, state.depth + 1);
        parameters(method, inner);
        if (index < method.getParameters().size()) {
          inner.values.put(method.getParameter(index).getNameAsString(), List.of(TextValue.EMPTY));
          exec(method.getBody().get(), inner, null);
          var added = inner.values.get(method.getParameter(index).getNameAsString());
          List<List<TextValue>> arguments = new ArrayList<>();
          for (var argument : call.getArguments()) arguments.add(eval(argument, state));
          List<TextValue> bound = new ArrayList<>();
          for (var value : added == null ? List.<TextValue>of() : added)
            bound.addAll(value.bind(arguments));
          if (!bound.isEmpty()) return limit(bound);
        }
      }
    }
    return unknown(call, call.toString(), null);
  }

  private static boolean builderCall(MethodCallExpr call) {
    return call.getNameAsString()
        .matches("append|insert|setLength|delete|deleteCharAt|replace|reverse|appendCodePoint");
  }

  private boolean holdsText(Expression root, State state, String name) {
    var type = project.typeOf(root).simple();
    if (type.matches("StringBuilder|StringBuffer|StringWriter|StrBuilder")) return true;
    return type.isEmpty() && state.values.containsKey(name);
  }

  // ---- values

  private List<TextValue> unknown(Node at, String expression, String type) {
    return List.of(TextValue.hole(expression, -1, type, project.source(at)));
  }

  private List<TextValue> eval(Expression e, State state) {
    SourceLocation at = project.source(e);
    if (e instanceof StringLiteralExpr s) return List.of(TextValue.literal(s.asString(), at));
    if (e instanceof TextBlockLiteralExpr s) return List.of(TextValue.literal(s.asString(), at));
    if (e instanceof CharLiteralExpr s)
      return List.of(TextValue.literal(String.valueOf(s.asChar()), at));
    if (e instanceof IntegerLiteralExpr s) return List.of(TextValue.literal(s.getValue(), at));
    if (e instanceof LongLiteralExpr s)
      return List.of(TextValue.literal(s.getValue().replaceAll("[lL]$", ""), at));
    if (e instanceof EnclosedExpr s) return eval(s.getInner(), state);
    if (e instanceof CastExpr s) return eval(s.getExpression(), state);
    if (e instanceof AssignExpr s) return eval(s.getValue(), state);
    if (e instanceof BinaryExpr s && s.getOperator() == BinaryExpr.Operator.PLUS)
      return cross(eval(s.getLeft(), state), eval(s.getRight(), state));
    if (e instanceof ConditionalExpr s) {
      List<TextValue> both = new ArrayList<>(eval(s.getThenExpr(), state));
      both.addAll(eval(s.getElseExpr(), state));
      return limit(both);
    }
    if (e instanceof NameExpr s) {
      String name = s.getNameAsString();
      if (state.values.containsKey(name)) return state.values.get(name);
      if (state.values.containsKey("this." + name)) return state.values.get("this." + name);
      var imported = staticImport(s);
      var field = imported != null ? imported : project.field(project.enclosing(e), name);
      return field == null ? unknown(e, name, null) : field(field, e, state.depth);
    }
    if (e instanceof FieldAccessExpr s) {
      if (s.getScope() instanceof ThisExpr
          && state.values.containsKey("this." + s.getNameAsString()))
        return state.values.get("this." + s.getNameAsString());
      var holder = project.holder(s.getScope(), 0);
      var field = holder == null ? null : project.field(holder, s.getNameAsString());
      return field == null ? unknown(e, s.toString(), null) : field(field, e, state.depth);
    }
    if (e instanceof ObjectCreationExpr s) return created(s, state);
    if (e instanceof MethodCallExpr s) return call(s, state);
    return unknown(e, e.toString(), project.typeOf(e).simple());
  }

  private JavaProject.FieldRef staticImport(NameExpr name) {
    var unit = name.findCompilationUnit().orElse(null);
    if (unit == null) return null;
    for (var imported : unit.getImports()) {
      if (!imported.isStatic()) continue;
      String target = imported.getNameAsString();
      String type =
          imported.isAsterisk()
              ? target
              : target.endsWith("." + name.getNameAsString())
                  ? target.substring(0, target.lastIndexOf('.'))
                  : null;
      var info = type == null ? null : project.qualified(type);
      var field = info == null ? null : project.field(info, name.getNameAsString());
      if (field != null) return field;
    }
    return null;
  }

  /** Objects that are their text: builders, URLs, HTTP request objects. */
  private List<TextValue> created(ObjectCreationExpr e, State state) {
    String type = e.getType().getNameAsString();
    if (type.matches("StringBuilder|StringBuffer|StringWriter|StrBuilder")) {
      if (e.getArguments().isEmpty()) return List.of(TextValue.EMPTY);
      var value = eval(e.getArgument(0), state);
      // `new StringBuilder(256)` is an empty builder with room.
      return e.getArgument(0) instanceof IntegerLiteralExpr ? List.of(TextValue.EMPTY) : value;
    }
    if (type.matches(
            "String|URL|URI|HttpGet|HttpPost|HttpPut|HttpDelete|HttpPatch|GetMethod|PostMethod|"
                + "PutMethod|DeleteMethod|StringEntity|StringRequestEntity|StringReader|"
                + "InputSource|StreamSource|EndpointReference|ByteArrayInputStream|"
                + "ByteArrayEntity|HttpEntity")
        && !e.getArguments().isEmpty()) return eval(e.getArgument(0), state);
    return unknown(e, e.toString(), type);
  }

  private List<TextValue> call(MethodCallExpr e, State state) {
    String name = e.getNameAsString();
    Expression scope = e.getScope().orElse(null);
    int count = e.getArguments().size();
    if (scope != null) {
      if (count == 0
          && name.matches(
              "toString|trim|strip|intern|toUpperCase|toLowerCase|getBytes|toURL|toURI|"
                  + "stripIndent|toExternalForm|build|normalize")) return eval(scope, state);
      if (name.equals("getBytes")) return eval(scope, state);
      if ((name.equals("append") || name.equals("concat")) && count >= 1)
        return cross(eval(scope, state), eval(e.getArgument(0), state));
      if (name.equals("insert") && count == 2) {
        var front = e.getArgument(0);
        return front instanceof IntegerLiteralExpr zero && zero.getValue().equals("0")
            ? cross(eval(e.getArgument(1), state), eval(scope, state))
            : cross(eval(scope, state), eval(e.getArgument(1), state));
      }
      if (name.equals("setLength") || (name.equals("delete") && count == 2)) {
        boolean cleared =
            e.getArgument(0) instanceof IntegerLiteralExpr zero && zero.getValue().equals("0");
        return cleared ? List.of(TextValue.EMPTY) : eval(scope, state);
      }
      if (name.equals("deleteCharAt")) return eval(scope, state);
      if ((name.equals("replace") || name.equals("replaceAll")) && count == 2)
        return replaced(e, scope, state);
      if (name.equals("format") && count >= 1 && scope.toString().equals("String"))
        return formatted(e, state);
      if (name.equals("format") && scope.toString().equals("MessageFormat") && count >= 1)
        return formatted(e, state);
      if (name.equals("valueOf") && count == 1 && scope.toString().equals("String"))
        return eval(e.getArgument(0), state);
      if (name.equals("create") && count == 1 && scope.toString().endsWith("URI"))
        return eval(e.getArgument(0), state);
      if (name.equals("formatted")) return eval(scope, state);
      if (name.matches("target|resource|path|fromHttpUrl|fromUriString") && count == 1) {
        // Jersey and Spring URI builders: `client.target(base).path("orders")`.
        var part = eval(e.getArgument(0), state);
        if (!name.equals("path")) return part;
        List<TextValue> joined = new ArrayList<>();
        for (var base : eval(scope, state))
          for (var tail : part) {
            boolean slash =
                base.render().endsWith("/")
                    || tail.render().startsWith("/")
                    || base.parts().isEmpty();
            joined.add(
                (slash ? base : base.plus(TextValue.literal("/", project.source(e)))).plus(tail));
          }
        return limit(joined);
      }
    }
    var fromSettings = setting(e, state);
    if (fromSettings != null) return fromSettings;
    var targets = targets(e);
    if (targets.size() == 1 && state.depth < MAX_DEPTH) {
      var method = targets.get(0).method();
      if (method.getBody().isPresent()
          && method
              .getTypeAsString()
              .matches("(java\\.lang\\.)?(String|StringBuffer|StringBuilder)|URL|URI")) {
        var templates = returned(method, state.depth);
        if (!templates.isEmpty()) {
          List<List<TextValue>> arguments = new ArrayList<>();
          for (var argument : e.getArguments()) arguments.add(eval(argument, state));
          List<TextValue> result = new ArrayList<>();
          for (var template : templates) result.addAll(template.bind(arguments));
          // A getter of an unknown value says less than the call itself.
          if (!result.stream().allMatch(TextValue::nothingWritten)) return limit(result);
        }
      }
    }
    return unknown(
        e, e.toString(), targets.isEmpty() ? null : targets.get(0).method().getTypeAsString());
  }

  /** {@code props.getProperty("ws.url")} or a project helper given a key the settings hold. */
  private List<TextValue> setting(MethodCallExpr e, State state) {
    if (e.getArguments().isEmpty() || e.getArguments().size() > 3) return null;
    if (!e.getNameAsString()
        .matches("(?i).*(get|prop|config|setting|param|value|string|read|load).*")) return null;
    for (var argument : e.getArguments()) {
      if (!(argument.isStringLiteralExpr()
          || argument.isNameExpr()
          || argument.isFieldAccessExpr())) continue;
      var keys = eval(argument, state);
      if (keys.size() != 1 || !keys.get(0).known()) continue;
      String key = keys.get(0).render();
      if (key.length() < 3 || !config.has(key)) continue;
      return configured(key);
    }
    return null;
  }

  private List<TextValue> configured(String key) {
    List<TextValue> result = new ArrayList<>();
    for (var setting : config.get(key))
      for (var value : config.expand(key, setting.value(), setting.source()))
        result.add(TextValue.literal(value.value(), value.source()).withKey(key));
    return limit(result);
  }

  List<JavaProject.MethodRef> targets(MethodCallExpr e) {
    var scope = e.getScope().orElse(null);
    if (scope == null) {
      for (var t = project.enclosing(e); t != null; t = project.qualified(t.outer())) {
        var found = project.methods(t, e.getNameAsString(), e.getArguments().size());
        if (!found.isEmpty()) return found;
      }
      return List.of();
    }
    var holder = project.holder(scope, 0);
    return holder == null
        ? List.of()
        : project.methods(holder, e.getNameAsString(), e.getArguments().size());
  }

  /** The texts a method returns, with its parameters as holes. */
  private List<TextValue> returned(MethodDeclaration method, int depth) {
    var known = returns.get(method);
    if (known != null) return known;
    returns.put(method, List.of()); // a recursive method adds nothing to itself
    List<TextValue> result = new ArrayList<>();
    var state = new State(new LinkedHashMap<>(), method, depth + 1);
    parameters(method, state);
    execReturning(method.getBody().get(), state, result);
    var limited = limit(result);
    returns.put(method, limited);
    return limited;
  }

  /** Runs a body like {@link #exec} and reads the text of each return where it stands. */
  private boolean execReturning(Statement statement, State state, List<TextValue> result) {
    if (statement instanceof ReturnStmt s) {
      s.getExpression().ifPresent(e -> result.addAll(eval(e, state)));
      return true;
    }
    if (statement instanceof BlockStmt block) {
      for (var s : block.getStatements()) if (execReturning(s, state, result)) return true;
      return false;
    }
    if (statement instanceof IfStmt s) {
      State yes = state.copy(), no = state.copy();
      boolean yesEnds = execReturning(s.getThenStmt(), yes, result);
      boolean noEnds =
          s.getElseStmt().isPresent() && execReturning(s.getElseStmt().get(), no, result);
      if (yesEnds && noEnds) return true;
      if (yesEnds) replace(state, no);
      else if (noEnds) replace(state, yes);
      else merge(state, yes, no);
      return false;
    }
    if (statement instanceof TryStmt s) {
      for (var resource : s.getResources()) visit(resource, state, null);
      State before = state.copy();
      boolean ends = execReturning(s.getTryBlock(), state, result);
      for (var clause : s.getCatchClauses()) execReturning(clause.getBody(), before.copy(), result);
      return ends;
    }
    if (statement instanceof SwitchStmt s) {
      State before = state.copy();
      for (var entry : s.getEntries()) {
        State branch = before.copy();
        for (var inner : entry.getStatements()) if (execReturning(inner, branch, result)) break;
        merge(state, state.copy(), branch);
      }
      return false;
    }
    if (statement instanceof SynchronizedStmt s) return execReturning(s.getBody(), state, result);
    return exec(statement, state, null);
  }

  private List<TextValue> replaced(MethodCallExpr e, Expression scope, State state) {
    var from = eval(e.getArgument(0), state);
    var to = eval(e.getArgument(1), state);
    var values = eval(scope, state);
    if (from.size() != 1 || !from.get(0).known()) return values;
    String search = from.get(0).render();
    if (e.getNameAsString().equals("replaceAll") && !search.matches("[\\w $#@:-]*")) return values;
    if (search.isEmpty()) return values;
    List<TextValue> result = new ArrayList<>();
    for (var value : values)
      for (var with : to) {
        TextValue text = new TextValue(List.of(), value.keys(), value.partial());
        for (var part : value.parts()) {
          if (part.hole() || !part.text().contains(search)) {
            text = text.plus(new TextValue(List.of(part), Set.of(), false));
            continue;
          }
          String[] pieces = part.text().split(java.util.regex.Pattern.quote(search), -1);
          for (int i = 0; i < pieces.length; i++) {
            if (i > 0) text = text.plus(with);
            if (!pieces[i].isEmpty()) text = text.plus(TextValue.literal(pieces[i], part.source()));
          }
        }
        result.add(text);
      }
    return limit(result);
  }

  /** {@code String.format} and {@code MessageFormat.format}: each argument in its place. */
  private List<TextValue> formatted(MethodCallExpr e, State state) {
    boolean message = e.getScope().map(s -> s.toString().equals("MessageFormat")).orElse(false);
    var pattern =
        java.util.regex.Pattern.compile(
            message ? "\\{(\\d+)[^}]*}" : "%(?:(\\d+)\\$)?[-#+ 0,(]*\\d*(?:\\.\\d+)?[a-zA-Z%]");
    List<TextValue> result = new ArrayList<>();
    for (var format : eval(e.getArgument(0), state)) {
      List<TextValue> texts = List.of(new TextValue(List.of(), format.keys(), format.partial()));
      int next = 1;
      for (var part : format.parts()) {
        if (part.hole()) {
          texts = cross(texts, List.of(new TextValue(List.of(part), Set.of(), false)));
          continue;
        }
        var matcher = pattern.matcher(part.text());
        int from = 0;
        while (matcher.find()) {
          texts = add(texts, part.text().substring(from, matcher.start()), part.source());
          from = matcher.end();
          if (matcher.group().endsWith("%") && !message) {
            texts = add(texts, "%", part.source());
            continue;
          }
          int index =
              message
                  ? Integer.parseInt(matcher.group(1)) + 1
                  : matcher.group(1) != null ? Integer.parseInt(matcher.group(1)) : next++;
          texts =
              cross(
                  texts,
                  index < e.getArguments().size()
                      ? eval(e.getArgument(index), state)
                      : unknown(e, matcher.group(), null));
        }
        texts = add(texts, part.text().substring(from), part.source());
      }
      result.addAll(texts);
    }
    return limit(result);
  }

  private static List<TextValue> add(List<TextValue> texts, String text, SourceLocation source) {
    return text.isEmpty() ? texts : cross(texts, List.of(TextValue.literal(text, source)));
  }

  static List<TextValue> cross(List<TextValue> left, List<TextValue> right) {
    List<TextValue> result = new ArrayList<>();
    for (var a : left) for (var b : right) result.add(a.plus(b));
    return limit(result);
  }

  /** What a field holds: its constant, the setting {@code @Value} or Spring XML gives it. */
  private List<TextValue> field(JavaProject.FieldRef field, Expression use, int depth) {
    var variable = field.variable();
    var known = fields.get(variable);
    if (known != null) return known;
    if (!openFields.add(variable)) return unknown(use, use.toString(), variable.getTypeAsString());
    List<TextValue> value = null;
    try {
      var annotation = JavaProject.annotation(field.declaration(), "Value");
      var member = annotation == null ? null : JavaProject.member(annotation, "value");
      if (member != null) {
        List<TextValue> found = new ArrayList<>();
        for (var text : eval(member, new State(Map.of(), null, depth + 1))) {
          if (!text.known()) continue;
          String key = ConfigFiles.placeholderKey(text.render());
          for (var setting : config.expand(key, text.render(), project.source(variable))) {
            if (ConfigFiles.placeholderKey(setting.value()) != null) continue;
            var literal = TextValue.literal(setting.value(), setting.source());
            found.add(key == null ? literal : literal.withKey(key.replaceFirst(":.*", "")));
          }
        }
        if (!found.isEmpty()) value = limit(found);
      }
      if (value == null)
        value = injected.get(field.owner().qualified() + "#" + variable.getNameAsString());
      boolean constant =
          field.declaration().isFinal() || (field.owner().isInterface()) || !assigned(field);
      if (value == null && constant && variable.getInitializer().isPresent())
        value =
            eval(
                variable.getInitializer().get(), new State(new LinkedHashMap<>(), null, depth + 1));
    } finally {
      openFields.remove(variable);
    }
    if (value == null || value.isEmpty())
      value =
          List.of(
              TextValue.hole(
                  variable.getNameAsString(),
                  -1,
                  variable.getTypeAsString(),
                  project.source(variable)));
    fields.put(variable, value);
    return value;
  }

  /** True when code in the field's own file gives it another value. */
  private boolean assigned(JavaProject.FieldRef field) {
    String name = field.variable().getNameAsString();
    for (var assign : field.owner().unit().findAll(AssignExpr.class)) {
      var target = assign.getTarget();
      if ((target instanceof NameExpr n && n.getNameAsString().equals(name))
          || (target instanceof FieldAccessExpr f && f.getNameAsString().equals(name))) return true;
    }
    return false;
  }
}
