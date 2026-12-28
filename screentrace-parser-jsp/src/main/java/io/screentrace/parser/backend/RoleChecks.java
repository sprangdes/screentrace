package io.screentrace.parser.backend;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AssignExpr;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.UnaryExpr;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * What a role test in the code is for (ADR 0202, ADR 0206). {@code if (!isStaff() && !owns(id))
 * throw …} does not ask for the staff role: a customer who owns the record passes too. The
 * condition that refuses is followed through the boolean methods it calls down to the role tests,
 * and what must hold to go on decides: the role alone, the role or something else, or, where
 * nothing refuses, only a difference in what is done. Nothing is evaluated.
 */
final class RoleChecks {
  private static final int MAX_DEPTH = 6;
  private static final int MAX_OTHERS = 4;

  private sealed interface Formula {}

  private record Role(String text) implements Formula {}

  private record Other(Expression at, String text) implements Formula {}

  /** A method that tests roles in a way that cannot be written as one condition. */
  private record Unclear(List<Role> roles) implements Formula {}

  private record Not(Formula inner) implements Formula {}

  private record And(List<Formula> parts) implements Formula {}

  private record Or(List<Formula> parts) implements Formula {}

  private record Constant(boolean value) implements Formula {}

  private final JavaProject project;
  private final Predicate<MethodCallExpr> role;
  private final Map<MethodDeclaration, Formula> methods = new IdentityHashMap<>();
  private final Set<MethodDeclaration> open = Collections.newSetFromMap(new IdentityHashMap<>());
  private final List<ServerRules.Found> found = new ArrayList<>();

  private RoleChecks(JavaProject project, Predicate<MethodCallExpr> role) {
    this.project = project;
    this.role = role;
  }

  static List<ServerRules.Found> read(JavaProject project, Predicate<MethodCallExpr> role) {
    var checks = new RoleChecks(project, role);
    for (var unit : project.units()) checks.unit(unit);
    return checks.found;
  }

  private void unit(Node unit) {
    Set<Node> used = Collections.newSetFromMap(new IdentityHashMap<>());
    for (var branch : unit.findAll(IfStmt.class)) {
      var condition = build(branch.getCondition(), 0);
      if (!mentions(condition)) continue;
      used.add(branch.getCondition());
      Formula needed = needed(branch, condition);
      if (needed == null) {
        // Inside a method that only answers yes or no, its callers say what the answer is for.
        if (!answers(branch)) row(branch, "CHOICE", roles(condition), List.of());
        continue;
      }
      for (var part : parts(needed)) required(branch, part);
    }
    for (var call : unit.findAll(MethodCallExpr.class)) {
      if (!mentions(build(call, 0)) || inside(call, used) || answers(call)) continue;
      if (variableTested(call)) continue;
      row(call, "CHOICE", roles(build(call, 0)), List.of());
    }
  }

  /** What must hold to get past the branch, or null when neither side refuses. */
  private Formula needed(IfStmt branch, Formula condition) {
    if (refuses(branch.getThenStmt())) return simplify(new Not(condition));
    var other = branch.getElseStmt().orElse(null);
    if (other != null) return refuses(other) ? simplify(condition) : null;
    // `if (allowed) return …; throw …`
    if (leaves(branch.getThenStmt())
        && branch.getParentNode().orElse(null) instanceof BlockStmt b) {
      int next = b.getStatements().indexOf(branch) + 1;
      for (int i = next; i < b.getStatements().size(); i++)
        if (!b.getStatement(i).isExpressionStmt())
          return refuses(b.getStatement(i)) ? simplify(condition) : null;
    }
    return null;
  }

  private void required(IfStmt branch, Formula part) {
    if (!mentions(part)) return;
    List<Formula> ways = part instanceof Or or ? or.parts() : List.of(part);
    List<String> roles = new ArrayList<>(), others = new ArrayList<>();
    boolean unclear = false;
    for (var way : ways) {
      unclear |= way instanceof Unclear || way instanceof Not n && n.inner() instanceof Unclear;
      (mentions(way) ? roles : others).add(text(way, ways.size() > 1));
    }
    if (unclear) row(branch, "UNKNOWN", roles(part), List.of());
    else row(branch, others.isEmpty() ? "REQUIRED" : "ALTERNATIVE", roles, others);
  }

  private void row(Node at, String effect, List<String> roles, List<String> others) {
    var member = project.callable(at);
    if (member == null || roles.isEmpty()) return;
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("basis", "CODE");
    row.put("effect", effect);
    row.put("rule", String.join(" || ", roles));
    if (!others.isEmpty()) row.put("or", others.subList(0, Math.min(MAX_OTHERS, others.size())));
    row.put("in", project.label(member));
    var source = project.source(at);
    Map<String, Object> place = new LinkedHashMap<>();
    place.put("file", source.file());
    place.put("line", source.line());
    row.put("source", place);
    var item = new ServerRules.Found(member, row);
    if (!found.contains(item)) found.add(item);
  }

  // ---- conditions

  private Formula build(Expression e, int depth) {
    if (e.isEnclosedExpr()) return build(e.asEnclosedExpr().getInner(), depth);
    if (e.isBooleanLiteralExpr()) return new Constant(e.asBooleanLiteralExpr().getValue());
    if (e instanceof UnaryExpr u && u.getOperator() == UnaryExpr.Operator.LOGICAL_COMPLEMENT)
      return new Not(build(u.getExpression(), depth));
    if (e instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.AND)
      return new And(List.of(build(b.getLeft(), depth), build(b.getRight(), depth)));
    if (e instanceof BinaryExpr b && b.getOperator() == BinaryExpr.Operator.OR)
      return new Or(List.of(build(b.getLeft(), depth), build(b.getRight(), depth)));
    if (e.isConditionalExpr()) {
      var c = e.asConditionalExpr();
      return choose(
          build(c.getCondition(), depth),
          build(c.getThenExpr(), depth),
          build(c.getElseExpr(), depth));
    }
    if (e instanceof NameExpr name
        && depth < MAX_DEPTH
        && JavaProject.local(name, name.getNameAsString()) instanceof VariableDeclarator local
        && local.getInitializer().isPresent()
        && once(local)) {
      var value = build(local.getInitializer().get(), depth + 1);
      if (mentions(value)) return value;
    }
    if (e instanceof MethodCallExpr call) {
      if (role.test(call)) return new Role(ServerRules.text(call));
      if (depth < MAX_DEPTH) {
        var method = target(call);
        if (method != null && method.getTypeAsString().matches("(?i)boolean")) {
          var body = body(method, depth + 1);
          if (body != null && mentions(body)) return body;
        }
      }
    }
    return new Other(e, ServerRules.text(e));
  }

  /** A yes-or-no method as the condition under which it answers yes. */
  private Formula body(MethodDeclaration method, int depth) {
    if (methods.containsKey(method)) return methods.get(method);
    if (!open.add(method)) return null;
    Formula result = null;
    var block = method.getBody().orElse(null);
    if (block != null) {
      result = statements(block.getStatements(), depth);
      if (result == null) {
        List<Role> roles = new ArrayList<>();
        for (var call : block.findAll(MethodCallExpr.class)) collect(build(call, depth), roles);
        if (!roles.isEmpty()) result = new Unclear(roles.stream().distinct().toList());
      } else result = simplify(result);
    }
    open.remove(method);
    methods.put(method, result);
    return result;
  }

  private Formula statements(List<Statement> list, int depth) {
    for (int i = 0; i < list.size(); i++) {
      var statement = list.get(i);
      var rest = list.subList(i + 1, list.size());
      if (statement instanceof ReturnStmt r)
        return r.getExpression().map(e -> build(e, depth)).orElse(null);
      if (statement.isThrowStmt()) return new Constant(false);
      if (statement instanceof IfStmt branch) {
        var yes = statements(together(branch.getThenStmt(), rest), depth);
        var no =
            statements(
                branch.getElseStmt().map(s -> together(s, rest)).orElse(new ArrayList<>(rest)),
                depth);
        return yes == null || no == null
            ? null
            : choose(build(branch.getCondition(), depth), yes, no);
      }
      if (statement.isForEachStmt() || statement.isForStmt()) {
        // `for (String role : roles) if (request.isUserInRole(role)) return true;`
        Statement body =
            statement.isForEachStmt()
                ? statement.asForEachStmt().getBody()
                : statement.asForStmt().getBody();
        while (body instanceof BlockStmt b && b.getStatements().size() == 1)
          body = b.getStatement(0);
        if (!(body instanceof IfStmt test) || test.getElseStmt().isPresent()) return null;
        var answer = statements(together(test.getThenStmt(), List.of()), depth);
        var after = statements(rest, depth);
        if (!(answer instanceof Constant) || after == null) return null;
        return choose(build(test.getCondition(), depth), answer, after);
      }
      if (!statement.isExpressionStmt() && !statement.isEmptyStmt()) return null;
    }
    return null;
  }

  private static List<Statement> together(Statement first, List<Statement> rest) {
    List<Statement> result = new ArrayList<>();
    if (first instanceof BlockStmt block) result.addAll(block.getStatements());
    else result.add(first);
    result.addAll(rest);
    return result;
  }

  private static Formula choose(Formula condition, Formula yes, Formula no) {
    return new Or(
        List.of(new And(List.of(condition, yes)), new And(List.of(new Not(condition), no))));
  }

  /** Not only in front of single tests, no constants, and no brackets that say nothing. */
  private static Formula simplify(Formula f) {
    if (f instanceof Not n) {
      var inner = n.inner();
      if (inner instanceof Not twice) return simplify(twice.inner());
      if (inner instanceof Constant c) return new Constant(!c.value());
      if (inner instanceof And a)
        return simplify(new Or(a.parts().stream().map(p -> (Formula) new Not(p)).toList()));
      if (inner instanceof Or o)
        return simplify(new And(o.parts().stream().map(p -> (Formula) new Not(p)).toList()));
      return f;
    }
    if (f instanceof And || f instanceof Or) {
      boolean all = f instanceof And;
      Set<Formula> parts = new LinkedHashSet<>();
      for (var part : all ? ((And) f).parts() : ((Or) f).parts()) {
        var p = simplify(part);
        if (p instanceof Constant c) {
          if (c.value() != all) return c;
          continue;
        }
        if (all && p instanceof And inner) parts.addAll(inner.parts());
        else if (!all && p instanceof Or inner) parts.addAll(inner.parts());
        else parts.add(p);
      }
      // `a || (!a && b)`, what `if (a) return true; return b;` comes to, is `a || b`.
      List<Formula> result = new ArrayList<>();
      for (var part : parts) result.add(all ? part : without(part, parts));
      if (result.isEmpty()) return new Constant(all);
      if (result.size() == 1) return result.get(0);
      return all ? new And(result) : new Or(result);
    }
    return f;
  }

  private static Formula without(Formula part, Set<Formula> others) {
    if (!(part instanceof And and)) return part;
    Set<Formula> known = new LinkedHashSet<>();
    for (var other : others)
      if (other != part) {
        known.add(simplify(new Not(other)));
        if (simplify(new Not(other)) instanceof And several) known.addAll(several.parts());
      }
    var left = and.parts().stream().filter(p -> !known.contains(p)).toList();
    return left.isEmpty() ? part : left.size() == 1 ? left.get(0) : new And(left);
  }

  private static List<Formula> parts(Formula f) {
    return f instanceof And and ? and.parts() : List.of(f);
  }

  private static boolean mentions(Formula f) {
    List<Role> roles = new ArrayList<>();
    collect(f, roles);
    return !roles.isEmpty();
  }

  private static void collect(Formula f, List<Role> roles) {
    if (f instanceof Role r) roles.add(r);
    else if (f instanceof Unclear u) roles.addAll(u.roles());
    else if (f instanceof Not n) collect(n.inner(), roles);
    else if (f instanceof And a) a.parts().forEach(p -> collect(p, roles));
    else if (f instanceof Or o) o.parts().forEach(p -> collect(p, roles));
  }

  private static List<String> roles(Formula f) {
    List<Role> roles = new ArrayList<>();
    collect(f, roles);
    return roles.stream().map(Role::text).distinct().toList();
  }

  private static String text(Formula f, boolean inner) {
    if (f instanceof Role r) return r.text();
    if (f instanceof Other o) return o.text();
    if (f instanceof Constant c) return String.valueOf(c.value());
    if (f instanceof Unclear u)
      return String.join(" || ", u.roles().stream().map(Role::text).toList());
    if (f instanceof Not n) {
      if (n.inner() instanceof Other o) return ServerRules.not(o.at());
      return "!" + text(n.inner(), true);
    }
    boolean all = f instanceof And;
    String joined =
        String.join(
            all ? " && " : " || ",
            (all ? ((And) f).parts() : ((Or) f).parts()).stream().map(p -> text(p, true)).toList());
    return inner ? "(" + joined + ")" : joined;
  }

  // ---- where a test stands

  private MethodDeclaration target(MethodCallExpr call) {
    int count = call.getArguments().size();
    var scope = call.getScope().orElse(null);
    var type =
        scope == null || scope.isThisExpr() || scope.isSuperExpr()
            ? project.enclosing(call)
            : project.holder(scope, 0);
    if (type == null) return null;
    for (var at = type; at != null; at = scope == null ? project.qualified(at.outer()) : null) {
      var direct = bodies(at, call.getNameAsString(), count);
      if (direct.size() == 1) return direct.get(0);
      if (direct.isEmpty() && at.isAbstract()) {
        var implementations = project.implementations(at);
        if (implementations.size() == 1) {
          var only = bodies(implementations.get(0), call.getNameAsString(), count);
          if (only.size() == 1) return only.get(0);
        }
      }
    }
    return null;
  }

  private List<MethodDeclaration> bodies(JavaProject.TypeInfo type, String name, int count) {
    return project.methods(type, name, count).stream()
        .map(JavaProject.MethodRef::method)
        .filter(m -> m.getBody().isPresent())
        .toList();
  }

  /** Whether the statement belongs to a method that only answers yes or no. */
  private boolean answers(Node at) {
    CallableDeclaration<?> member = project.callable(at);
    return member instanceof MethodDeclaration method
        && method.getTypeAsString().matches("(?i)boolean")
        && !method.getNameAsString().equals("preHandle");
  }

  private static boolean inside(Node node, Set<Node> conditions) {
    for (Node n = node; n != null; n = n.getParentNode().orElse(null))
      if (conditions.contains(n)) return true;
    return false;
  }

  /**
   * {@code boolean staff = isStaff(); … if (!staff) throw …}: said where the variable is tested.
   */
  private static boolean variableTested(MethodCallExpr call) {
    var variable = call.findAncestor(VariableDeclarator.class).orElse(null);
    var block = call.findAncestor(BlockStmt.class).orElse(null);
    return variable != null
        && block != null
        && block.findAll(IfStmt.class).stream()
            .anyMatch(
                i ->
                    i.getCondition().findAll(NameExpr.class).stream()
                        .anyMatch(n -> n.getNameAsString().equals(variable.getNameAsString())));
  }

  private static boolean once(VariableDeclarator local) {
    var member = local.findAncestor(CallableDeclaration.class).orElse(null);
    return member != null
        && ((Node) member)
            .findAll(AssignExpr.class).stream()
                .noneMatch(a -> a.getTarget().toString().equals(local.getNameAsString()));
  }

  /** Throws, answers "forbidden", or goes back with nothing done. */
  private static boolean refuses(Statement statement) {
    Statement last = last(statement);
    if (last == null) return false;
    if (last.isThrowStmt()) return true;
    if (!(last instanceof ReturnStmt returned)) return false;
    var member = last.findAncestor(CallableDeclaration.class).orElse(null);
    boolean yesNo =
        member instanceof MethodDeclaration m && m.getTypeAsString().matches("(?i)boolean");
    if (yesNo) return false;
    var value = returned.getExpression().orElse(null);
    if (value == null || value.isNullLiteralExpr()) return true;
    return statement
        .toString()
        .matches(
            "(?is).*(sendError|FORBIDDEN|UNAUTHORIZED|\\b40[13]\\b|denied|forbidden|noPermission"
                + "|no_?auth|/login|rejectValue|ActionErrors?\\b|ActionMessages?\\b|addActionError).*");
  }

  private static boolean leaves(Statement statement) {
    var last = last(statement);
    return last != null && (last.isReturnStmt() || last.isThrowStmt());
  }

  private static Statement last(Statement statement) {
    if (!(statement instanceof BlockStmt block)) return statement;
    return block.getStatements().isEmpty()
        ? null
        : last(block.getStatement(block.getStatements().size() - 1));
  }
}
