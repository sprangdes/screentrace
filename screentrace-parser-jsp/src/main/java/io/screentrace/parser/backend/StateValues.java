package io.screentrace.parser.backend;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.body.EnumDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import io.screentrace.parser.backend.JavaProject.TypeInfo;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The values a state column can be given when the statement takes them from variables (ADR 0206):
 * enum constants, the cases of a {@code switch} whose other values are refused, what was set on the
 * object the value is read from, and what callers pass. The value a row must have before the write
 * is followed together with it, so each new value keeps the old one its own branch chose.
 */
final class StateValues {
  private static final int MAX_DEPTH = 8;
  private static final int MAX_WRITES = 200;

  /**
   * A value being followed: an expression, or a parameter of the member, then what is still to be
   * called on it ({@code name}, {@code getStatus}), first call first. Known text has only that.
   */
  record Term(String literal, Expression at, int parameter, List<String> then) {
    static Term text(String literal) {
      return new Term(literal, null, -1, List.of());
    }

    static Term of(Expression at) {
      return new Term(null, at, -1, List.of());
    }

    static Term parameter(int index) {
      return new Term(null, null, index, List.of());
    }
  }

  /**
   * One value written. {@code value} is null when nothing shows it; {@code reason} is set when the
   * value is only one that the variable could hold. {@code values} are all constants of its enum.
   */
  record Write(
      Node member,
      String value,
      List<String> before,
      boolean beforePartial,
      String reason,
      List<String> values) {}

  /** A value a term can have; {@code when} is the variable and constant that go with it. */
  private record Found(String value, String[] when, String reason, List<String> values) {}

  private final JavaProject project;
  private final Calls calls;
  private final Map<String, Set<String>> anywhere = new java.util.TreeMap<>();

  StateValues(JavaProject project, Calls calls) {
    this.project = project;
    this.calls = calls;
  }

  /** Every write the statement can make, or an empty list when its value cannot be followed. */
  List<Write> writes(Node member, Term value, List<Term> before) {
    Set<Write> result = new LinkedHashSet<>();
    follow(member, value, before, new ArrayList<>(), result);
    return List.copyOf(result);
  }

  private void follow(
      Node member, Term value, List<Term> before, List<Node> seen, Set<Write> result) {
    if (result.size() >= MAX_WRITES) return;
    var found = found(value, member, null, 0);
    var callers =
        seen.size() < MAX_DEPTH && !seen.contains(member)
            ? calls.callers(member)
            : List.<Calls.Caller>of();
    if (found == null) {
      // The value is this member's parameter, so each call decides it.
      List<Node> path = new ArrayList<>(seen);
      path.add(member);
      for (var caller : callers)
        follow(
            caller.member(),
            bind(value, member, caller.call()),
            before.stream().map(b -> bind(b, member, caller.call())).toList(),
            path,
            result);
      if (callers.isEmpty()) {
        var all = domain(value, member);
        if (all == null) result.add(new Write(member, null, List.of(), false, null, List.of()));
        else for (var item : all) add(member, item, before, result);
      }
      return;
    }
    for (var item : found) {
      boolean outside =
          before.stream().anyMatch(b -> found(b, member, item.when(), 0) == null)
              && !callers.isEmpty();
      if (!outside) {
        add(member, item, before, result);
        continue;
      }
      List<Node> path = new ArrayList<>(seen);
      path.add(member);
      for (var caller : callers) {
        List<Term> bound = new ArrayList<>();
        for (var term : before) {
          var known = found(term, member, item.when(), 0);
          if (known == null) bound.add(bind(term, member, caller.call()));
          else for (var k : known) if (k.value() != null) bound.add(Term.text(k.value()));
        }
        Set<Write> further = new LinkedHashSet<>();
        follow(caller.member(), Term.text(item.value()), bound, path, further);
        for (var write : further)
          result.add(
              new Write(
                  item.value() == null ? member : write.member(),
                  item.value(),
                  write.before(),
                  write.beforePartial(),
                  item.reason(),
                  item.values()));
      }
    }
  }

  private void add(Node member, Found item, List<Term> before, Set<Write> result) {
    Set<String> prior = new LinkedHashSet<>();
    boolean partial = false;
    for (var term : before) {
      var known = found(term, member, item.when(), 0);
      if (known == null) partial = true;
      else
        for (var k : known)
          if (k.value() == null || k.reason() != null) partial = true;
          else prior.add(k.value());
    }
    result.add(
        new Write(
            member,
            item.value(),
            List.copyOf(prior),
            partial && !prior.isEmpty(),
            item.reason(),
            item.values()));
  }

  // ---- the values of one term

  /**
   * What the term can be, or null when it is a parameter of the member. {@code when} names a
   * variable and the constant it holds, which leaves out the branches of other constants.
   */
  private List<Found> found(Term term, Node member, String[] when, int depth) {
    if (term.at() == null && term.parameter() < 0)
      return List.of(new Found(term.literal(), null, null, List.of()));
    if (depth > MAX_DEPTH) return unknown();
    if (term.parameter() >= 0) return null;
    Expression e = term.at();
    var then = term.then();
    if (e.isEnclosedExpr())
      return found(with(term, e.asEnclosedExpr().getInner()), member, when, depth);
    if (e.isCastExpr())
      return found(with(term, e.asCastExpr().getExpression()), member, when, depth);
    if (e.isStringLiteralExpr() || e.isIntegerLiteralExpr() || e.isCharLiteralExpr())
      return then.stream().allMatch(StateValues::same)
          ? List.of(new Found(literal(e), null, null, List.of()))
          : unknown();
    if (e.isConditionalExpr()) {
      var choice = e.asConditionalExpr();
      var labels = labels(choice.getCondition(), when);
      List<Found> both = new ArrayList<>();
      for (var side : List.of(choice.getThenExpr(), choice.getElseExpr())) {
        if (labels != null && labels.contains(when[1]) != (side == choice.getThenExpr())) continue;
        var found = found(with(term, side), member, when, depth + 1);
        if (found == null) return null;
        both.addAll(found);
      }
      return both;
    }
    var constant = constant(e);
    if (constant != null)
      return List.of(new Found(text(constant, then), null, null, all(constant, then)));
    if (e.isFieldAccessExpr() || e instanceof NameExpr n && local(n) == null) {
      String text = then.stream().allMatch(StateValues::same) ? calls.constant(e) : null;
      if (text != null) return List.of(new Found(text, null, null, List.of()));
    }
    if (e instanceof MethodCallExpr call) {
      var scope = call.getScope().orElse(null);
      String name = call.getNameAsString();
      if (scope != null && call.getArguments().isEmpty()) {
        List<String> more = new ArrayList<>(List.of(name));
        more.addAll(then);
        return found(new Term(null, scope, -1, more), member, when, depth);
      }
      if (name.equals("valueOf") && call.getArguments().size() == 1 && scope != null) {
        if (scope.toString().matches("String|Integer|Long"))
          return found(with(term, call.getArgument(0)), member, when, depth + 1);
        return anyOf(project.holder(scope, 0), e, then);
      }
      return anyOf(project.typeOf(e).info(), e, then);
    }
    if (e instanceof ObjectCreationExpr created
        && !then.isEmpty()
        && property(then.get(0)) != null) {
      var type = project.typeOf(e).info();
      var given = type == null ? null : constructed(created, type, property(then.get(0)));
      return given == null
          ? unknown()
          : found(new Term(null, given, -1, then.subList(1, then.size())), member, when, depth + 1);
    }
    if (!(e instanceof NameExpr name)) return anyOf(project.typeOf(e).info(), e, then);
    var declared = local(name);
    if (declared == null) return anyOf(project.typeOf(name).info(), name, then);
    var type = project.typeOf(name).info();
    if (type != null && !(type.node() instanceof EnumDeclaration) && !then.isEmpty())
      return declared instanceof Parameter p && index(p, member) >= 0
          ? property(name, member, then, when, depth, null)
          : property(name, member, then, when, depth, type);
    var cases = cases(name, member);
    if (cases != null && when == null) {
      List<Found> result = new ArrayList<>();
      for (String label : cases) {
        var entry = type == null ? null : constant(type, label);
        result.add(
            new Found(
                entry == null ? label : text(entry, then),
                new String[] {name.getNameAsString(), label},
                null,
                entry == null ? List.of() : all(entry, then)));
      }
      return result;
    }
    if (when != null && when[0].equals(name.getNameAsString())) {
      var entry = type == null ? null : constant(type, when[1]);
      return List.of(new Found(entry == null ? when[1] : text(entry, then), when, null, List.of()));
    }
    if (declared instanceof Parameter p && index(p, member) >= 0) return null;
    return assigned(name, declared, term, member, when, depth);
  }

  /** What a local variable is given, leaving out what other branches give it. */
  private List<Found> assigned(
      NameExpr name, Node declared, Term term, Node member, String[] when, int depth) {
    List<Expression> given = new ArrayList<>(), general = new ArrayList<>();
    if (declared instanceof VariableDeclarator v)
      v.getInitializer().filter(i -> !i.isNullLiteralExpr()).ifPresent(general::add);
    for (var assign : member.findAll(AssignExpr.class)) {
      if (!assign.getTarget().toString().equals(name.getNameAsString())) continue;
      var labels = when == null ? null : branch(assign, when);
      if (labels == null) general.add(assign.getValue());
      else if (labels.contains(when[1])) given.add(assign.getValue());
    }
    List<Found> result = new ArrayList<>();
    for (var value : given.isEmpty() ? general : given) {
      var found = found(with(term, value), member, when, depth + 1);
      // A parameter kept in a variable; when other values are given too, say only what is known.
      if (found == null && (given.isEmpty() ? general : given).size() == 1) return null;
      if (found == null) result.addAll(unknown());
      else result.addAll(found);
    }
    return result.isEmpty() ? unknown() : result;
  }

  /**
   * {@code log.getStatus()}: what this member sets on the object, or gives its constructor. With no
   * {@code made} type the object is a parameter: null, unless this member sets it itself.
   */
  private List<Found> property(
      NameExpr object, Node member, List<String> then, String[] when, int depth, TypeInfo made) {
    String property = property(then.get(0));
    if (property == null) return unknown();
    var rest = then.subList(1, then.size());
    List<Expression> given = new ArrayList<>();
    for (var call : member.findAll(MethodCallExpr.class))
      if (call.getArguments().size() == 1
          && call.getNameAsString().equalsIgnoreCase("set" + property)
          && call.getScope().map(Object::toString).orElse("").equals(object.getNameAsString()))
        given.add(call.getArgument(0));
    if (given.isEmpty() && made == null) return null;
    if (given.isEmpty())
      for (var created : creations(object, member)) {
        var argument = constructed(created, made, property);
        if (argument != null) given.add(argument);
      }
    List<Found> result = new ArrayList<>();
    for (var value : given) {
      var found = found(new Term(null, value, -1, rest), member, when, depth + 1);
      if (found == null && given.size() == 1) return null;
      if (found == null) result.addAll(unknown());
      else result.addAll(found);
    }
    return result.isEmpty() ? unknown() : result;
  }

  /**
   * What the project sets the property to anywhere, for an object that cannot be followed to the
   * place that made it. These are values it can have, not the ones this statement writes.
   */
  List<Write> anywhere(Node member, Term term) {
    if (!(term.at() instanceof MethodCallExpr call)
        || !call.getArguments().isEmpty()
        || call.getScope().isEmpty()) return List.of();
    var type = project.typeOf(call.getScope().get()).info();
    String property = property(call.getNameAsString());
    if (type == null || property == null) return List.of();
    List<Write> result = new ArrayList<>();
    var values =
        anywhere.computeIfAbsent(type.qualified() + "#" + property, k -> set(type, property));
    for (String value : values)
      result.add(
          new Write(member, value, List.of(), false, "由 " + call + " 決定，列出專案裡設給它的值", List.of()));
    return result;
  }

  private Set<String> set(TypeInfo type, String property) {
    Set<String> values = new java.util.TreeSet<>();
    for (var unit : project.units()) {
      for (var call : unit.findAll(MethodCallExpr.class)) {
        boolean setter = call.getNameAsString().equals("set" + property);
        boolean built =
            call.getNameAsString().equalsIgnoreCase(property)
                && call.toString().startsWith(type.name() + ".builder()");
        if (call.getArguments().size() != 1 || call.getScope().isEmpty() || !setter && !built)
          continue;
        if (setter && project.typeOf(call.getScope().get()).info() != type) continue;
        values(call.getArgument(0), values);
      }
      for (var created : unit.findAll(ObjectCreationExpr.class)) {
        if (project.typeOf(created).info() != type) continue;
        var given = constructed(created, type, property);
        if (given != null) values(given, values);
      }
    }
    return values;
  }

  private void values(Expression given, Set<String> values) {
    var member = project.callable(given);
    if (member == null) return;
    var found = found(Term.of(given), member, null, 0);
    if (found != null)
      for (var item : found)
        if (item.value() != null && !item.value().isBlank()) values.add(item.value());
  }

  private static List<ObjectCreationExpr> creations(NameExpr object, Node member) {
    List<ObjectCreationExpr> result = new ArrayList<>();
    if (JavaProject.local(object, object.getNameAsString()) instanceof VariableDeclarator v
        && v.getInitializer().orElse(null) instanceof ObjectCreationExpr created)
      result.add(created);
    for (var assign : member.findAll(AssignExpr.class))
      if (assign.getTarget().toString().equals(object.getNameAsString())
          && assign.getValue() instanceof ObjectCreationExpr created) result.add(created);
    return result;
  }

  /** The value a constructor or the field itself gives the property. */
  private Expression constructed(ObjectCreationExpr created, TypeInfo type, String property) {
    var field =
        project.field(type, Character.toLowerCase(property.charAt(0)) + property.substring(1));
    if (field == null) return null;
    String name = field.variable().getNameAsString();
    for (var constructor : type.node().findAll(ConstructorDeclaration.class)) {
      if (constructor.getParameters().size() != created.getArguments().size()) continue;
      for (var assign : constructor.findAll(AssignExpr.class)) {
        if (!assign.getTarget().toString().matches("(this\\.)?" + name)) continue;
        for (int i = 0; i < constructor.getParameters().size(); i++)
          if (constructor.getParameter(i).getNameAsString().equals(assign.getValue().toString()))
            return created.getArgument(i);
        return assign.getValue();
      }
    }
    return field.variable().getInitializer().orElse(null);
  }

  private static String property(String getter) {
    return getter.matches("get[A-Z]\\w*") ? getter.substring(3) : null;
  }

  // ---- branches

  /**
   * The constants a variable can still hold after a {@code switch} on it that refuses the others,
   * or after {@code if (x != A && x != B) throw …}; null when nothing narrows it.
   */
  private static List<String> cases(NameExpr use, Node member) {
    String name = use.getNameAsString();
    for (var choice : member.findAll(SwitchStmt.class)) {
      if (!before(choice, use) || !selects(choice.getSelector(), name)) continue;
      Set<String> labels = new LinkedHashSet<>();
      boolean refused = false;
      List<String> waiting = new ArrayList<>();
      for (var entry : choice.getEntries()) {
        var own = entry.getLabels().stream().map(StateValues::label).toList();
        if (entry.getStatements().isEmpty() && !own.isEmpty()) {
          waiting.addAll(own);
          continue;
        }
        boolean leaves =
            !entry.getStatements().isEmpty() && leaves(entry.getStatements().getLast().get());
        if (own.isEmpty()) refused = leaves;
        else if (!leaves) {
          labels.addAll(waiting);
          labels.addAll(own);
        }
        waiting.clear();
      }
      if (refused && !labels.isEmpty()) return List.copyOf(labels);
    }
    for (var test : member.findAll(IfStmt.class)) {
      if (!before(test, use) || !leaves(test.getThenStmt())) continue;
      var allowed = equal(test.getCondition(), name, false);
      if (allowed != null) return allowed;
    }
    return null;
  }

  /** Whether the statement always runs before the use: it stands in a block around it. */
  private static boolean before(Statement statement, Node use) {
    var block = statement.getParentNode().orElse(null);
    if (!(block instanceof BlockStmt)) return false;
    var end = statement.getEnd().orElse(null);
    var begin = use.getBegin().orElse(null);
    if (end == null || begin == null || !end.isBefore(begin)) return false;
    for (Node n = use; n != null; n = n.getParentNode().orElse(null)) if (n == block) return true;
    return false;
  }

  /** The constants under which a node runs, going by the variable; null when it does not matter. */
  private static List<String> branch(Node node, String[] when) {
    for (Node n = node; n != null && !(n instanceof CallableDeclaration); ) {
      Node parent = n.getParentNode().orElse(null);
      if (parent instanceof SwitchEntry entry
          && entry.getParentNode().orElse(null) instanceof SwitchStmt choice
          && selects(choice.getSelector(), when[0])) {
        List<String> labels = new ArrayList<>();
        for (var each : choice.getEntries()) {
          labels.addAll(each.getLabels().stream().map(StateValues::label).toList());
          if (each == entry) return labels;
          if (!each.getStatements().isEmpty()) labels.clear();
        }
      }
      if (parent instanceof IfStmt test && test.getThenStmt() == n) {
        var labels = labels(test.getCondition(), when);
        if (labels != null) return labels;
      }
      n = parent;
    }
    return null;
  }

  private static List<String> labels(Expression condition, String[] when) {
    return when == null ? null : equal(condition, when[0], true);
  }

  /** {@code x == A || x == B}, or with {@code equal} false {@code x != A && x != B}. */
  private static List<String> equal(Expression condition, String name, boolean equal) {
    if (condition.isEnclosedExpr())
      return equal(condition.asEnclosedExpr().getInner(), name, equal);
    if (condition.isUnaryExpr() && condition.asUnaryExpr().getOperator().asString().equals("!"))
      return equal(condition.asUnaryExpr().getExpression(), name, !equal);
    if (condition instanceof BinaryExpr both) {
      String operator = both.getOperator().asString();
      if (operator.equals(equal ? "||" : "&&")) {
        var left = equal(both.getLeft(), name, equal);
        var right = equal(both.getRight(), name, equal);
        if (left == null || right == null) return null;
        List<String> all = new ArrayList<>(left);
        all.addAll(right);
        return all;
      }
      if (!operator.equals(equal ? "==" : "!=")) return null;
      if (selects(both.getLeft(), name) && constantLike(both.getRight()))
        return List.of(label(both.getRight()));
      if (selects(both.getRight(), name) && constantLike(both.getLeft()))
        return List.of(label(both.getLeft()));
      return null;
    }
    if (equal
        && condition instanceof MethodCallExpr call
        && call.getNameAsString().equals("equals")
        && call.getArguments().size() == 1
        && call.getScope().isPresent()) {
      if (selects(call.getScope().get(), name) && constantLike(call.getArgument(0)))
        return List.of(label(call.getArgument(0)));
      if (selects(call.getArgument(0), name) && constantLike(call.getScope().get()))
        return List.of(label(call.getScope().get()));
    }
    return null;
  }

  private static boolean constantLike(Expression e) {
    return e.isStringLiteralExpr() || label(e).matches("[A-Z][A-Z0-9_]*") && !e.isMethodCallExpr();
  }

  private static boolean selects(Expression e, String name) {
    if (e.isEnclosedExpr()) return selects(e.asEnclosedExpr().getInner(), name);
    return e.toString().equals(name);
  }

  private static String label(Expression e) {
    return e.isStringLiteralExpr()
        ? e.asStringLiteralExpr().asString()
        : e.toString().replaceFirst("^.*\\.", "");
  }

  private static boolean leaves(Statement statement) {
    if (statement instanceof BlockStmt block)
      return block.getStatements().isNonEmpty() && leaves(block.getStatements().getLast().get());
    return statement.isThrowStmt() || statement.isReturnStmt();
  }

  // ---- enums

  private EnumConstantDeclaration constant(Expression e) {
    if (e instanceof NameExpr name
        && JavaProject.local(name, name.getNameAsString()) == null
        && project.field(project.enclosing(name), name.getNameAsString()) == null) {
      // A statically imported constant.
      for (var imported : e.findCompilationUnit().orElseThrow().getImports()) {
        if (!imported.isStatic()) continue;
        String full = imported.getNameAsString();
        if (!imported.isAsterisk() && !full.endsWith("." + name)) continue;
        var type =
            project.qualified(
                imported.isAsterisk() ? full : full.substring(0, full.lastIndexOf('.')));
        var found = type == null ? null : constant(type, name.getNameAsString());
        if (found != null) return found;
      }
      return null;
    }
    if (!e.isFieldAccessExpr()) return null;
    var type = project.holder(e.asFieldAccessExpr().getScope(), 0);
    return type == null ? null : constant(type, e.asFieldAccessExpr().getNameAsString());
  }

  private static EnumConstantDeclaration constant(TypeInfo type, String name) {
    if (!(type.node() instanceof EnumDeclaration all)) return null;
    for (var entry : all.getEntries()) if (entry.getNameAsString().equals(name)) return entry;
    return null;
  }

  /** The text a constant gives after the calls: its name, or what its constructor was given. */
  private String text(EnumConstantDeclaration entry, List<String> then) {
    var steps = then.stream().filter(s -> !same(s)).toList();
    if (steps.isEmpty() || steps.equals(List.of("name"))) return entry.getNameAsString();
    if (steps.size() > 1 || !(entry.getParentNode().orElse(null) instanceof EnumDeclaration owner))
      return null;
    for (var method : owner.getMethodsByName(steps.get(0))) {
      var returned = method.findFirst(com.github.javaparser.ast.stmt.ReturnStmt.class).orElse(null);
      var value = returned == null ? null : returned.getExpression().orElse(null);
      if (value == null) continue;
      String field = value.toString().replaceFirst("^this\\.", "");
      for (var constructor : owner.getConstructors()) {
        if (constructor.getParameters().size() != entry.getArguments().size()) continue;
        for (var assign : constructor.findAll(AssignExpr.class))
          if (assign.getTarget().toString().replaceFirst("^this\\.", "").equals(field))
            for (int i = 0; i < constructor.getParameters().size(); i++)
              if (constructor.getParameter(i).getNameAsString().equals(assign.getValue().toString())
                  && entry.getArgument(i).isLiteralExpr()) return literal(entry.getArgument(i));
      }
    }
    return null;
  }

  private List<String> all(EnumConstantDeclaration entry, List<String> then) {
    if (!(entry.getParentNode().orElse(null) instanceof EnumDeclaration owner)) return List.of();
    var values = owner.getEntries().stream().map(e -> text(e, then)).toList();
    return values.contains(null) ? List.of() : values;
  }

  /** Every constant, when the source shows only which enum the value belongs to. */
  private List<Found> anyOf(TypeInfo type, Expression by, List<String> then) {
    return type == null || !(type.node() instanceof EnumDeclaration)
        ? unknown()
        : every(type, by.toString(), then);
  }

  private List<Found> every(TypeInfo type, String by, List<String> then) {
    List<Found> result = new ArrayList<>();
    for (var entry : ((EnumDeclaration) type.node()).getEntries()) {
      String value = text(entry, then);
      if (value == null) return unknown();
      result.add(
          new Found(value, null, "由 " + by + " 決定，列出 " + type.name() + " 的所有值", all(entry, then)));
    }
    return result.isEmpty() ? unknown() : result;
  }

  /** The constants of a parameter's own enum, for a member nothing calls. */
  private List<Found> domain(Term term, Node member) {
    int index = parameter(term, member);
    if (index < 0 || !(member instanceof CallableDeclaration<?> callable)) return null;
    var parameter = callable.getParameter(index);
    var type = project.type(parameter.getType(), parameter).info();
    if (type == null || !(type.node() instanceof EnumDeclaration)) return null;
    var then = new ArrayList<String>();
    for (Expression e = term.at(); e instanceof MethodCallExpr c && c.getScope().isPresent(); ) {
      then.add(0, c.getNameAsString());
      e = c.getScope().get();
    }
    then.addAll(term.then());
    return every(type, parameter.getNameAsString(), then);
  }

  // ---- calls

  /** The term as the caller passes it. */
  private Term bind(Term term, Node member, MethodCallExpr call) {
    if (term.at() == null && term.parameter() < 0) return term;
    int index = parameter(term, member);
    if (index < 0 || index >= call.getArguments().size()) return Term.text(null);
    List<String> then = new ArrayList<>();
    Expression root = root(term.at());
    for (Expression e = root == null ? null : term.at(); e != root; ) {
      if (e.isEnclosedExpr()) e = e.asEnclosedExpr().getInner();
      else if (e.isCastExpr()) e = e.asCastExpr().getExpression();
      else if (e instanceof MethodCallExpr c && c.getNameAsString().equals("valueOf"))
        e = c.getArgument(0);
      else {
        then.add(0, ((MethodCallExpr) e).getNameAsString());
        e = ((MethodCallExpr) e).getScope().get();
      }
    }
    then.addAll(term.then());
    // A parameter first kept in a variable of its own.
    if (root instanceof NameExpr name
        && JavaProject.local(name, name.getNameAsString()) instanceof VariableDeclarator v
        && v.getInitializer().isPresent())
      return bind(new Term(null, v.getInitializer().get(), -1, then), member, call);
    return new Term(null, call.getArgument(index), -1, then);
  }

  private int parameter(Term term, Node member) {
    if (term.parameter() >= 0) return term.parameter();
    if (!(root(term.at()) instanceof NameExpr name)) return -1;
    var declared = JavaProject.local(name, name.getNameAsString());
    if (declared instanceof Parameter p) return index(p, member);
    if (declared instanceof VariableDeclarator v && v.getInitializer().isPresent())
      return parameter(Term.of(v.getInitializer().get()), member);
    return -1;
  }

  private static Expression root(Expression e) {
    for (int i = 0; e != null && i < 20; i++) {
      if (e.isEnclosedExpr()) e = e.asEnclosedExpr().getInner();
      else if (e.isCastExpr()) e = e.asCastExpr().getExpression();
      else if (e instanceof MethodCallExpr c
          && c.getNameAsString().equals("valueOf")
          && c.getArguments().size() == 1
          && c.getScope().map(Object::toString).orElse("").equals("String")) e = c.getArgument(0);
      else if (e instanceof MethodCallExpr c
          && c.getArguments().isEmpty()
          && c.getScope().isPresent()) e = c.getScope().get();
      else return e;
    }
    return e;
  }

  private static int index(Parameter p, Node member) {
    if (!(member instanceof CallableDeclaration<?> callable)) return -1;
    for (int i = 0; i < callable.getParameters().size(); i++)
      if (callable.getParameter(i) == p) return i;
    return -1;
  }

  private static Node local(NameExpr name) {
    return JavaProject.local(name, name.getNameAsString());
  }

  private static Term with(Term term, Expression at) {
    return new Term(null, at, -1, term.then());
  }

  private static List<Found> unknown() {
    return List.of(new Found(null, null, null, List.of()));
  }

  private static boolean same(String call) {
    return call.matches("toString|trim|strip|intern");
  }

  private static String literal(Expression e) {
    if (e.isStringLiteralExpr()) return e.asStringLiteralExpr().asString();
    return e.isCharLiteralExpr() ? String.valueOf(e.asCharLiteralExpr().asChar()) : e.toString();
  }
}
