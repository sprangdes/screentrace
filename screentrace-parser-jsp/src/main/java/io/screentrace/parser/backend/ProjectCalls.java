package io.screentrace.parser.backend;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.ConditionalExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import io.screentrace.parser.backend.JavaProject.TypeInfo;
import java.util.List;

/**
 * Where a call in the project's Java goes: through fields (inherited ones too), local objects,
 * parameters, static methods, getters and the class's own or inherited methods. A call that leads
 * to something the project does not hold is told apart from a call to a library.
 */
public final class ProjectCalls {
  /** A method that runs, with the class that declares it. */
  public record Target(String type, MethodDeclaration method) {}

  /**
   * What a call reaches: the project type it is made on (qualified), the methods that may run, and
   * the project classes that implement the type. {@code lost} says why a call cannot be followed.
   */
  public record Resolved(
      String type,
      boolean field,
      List<Target> methods,
      List<String> implementations,
      String lost) {}

  private final JavaProject project = new JavaProject();

  public void add(CompilationUnit unit, String file) {
    project.add(unit, file);
  }

  /** Call once after the last {@link #add}. */
  public void link() {
    project.link();
  }

  /** The project classes a class inherits from, the nearest first. */
  public List<String> superclasses(String type) {
    var info = project.qualified(type);
    return info == null
        ? List.of()
        : project.ancestors(info).stream()
            .filter(t -> !t.isInterface())
            .map(TypeInfo::qualified)
            .toList();
  }

  /** The class's own method a call without a receiver runs, seen from the object it is made on. */
  public List<Target> own(MethodCallExpr call, String receiver) {
    var declaring = project.enclosing(call);
    var self = receiver == null ? null : project.qualified(receiver);
    if (declaring == null) return List.of();
    int count = call.getArguments().size();
    boolean parent = call.getScope().orElse(null) instanceof SuperExpr;
    if (parent) {
      var up = project.superclass(declaring);
      return up == null ? List.of() : targets(up, call.getNameAsString(), count);
    }
    if (self != null
        && !self.qualified().equals(declaring.qualified())
        && inherits(self, declaring)) {
      var found = targets(self, call.getNameAsString(), count);
      if (!found.isEmpty()) return found;
    }
    for (var t = declaring; t != null; t = project.qualified(t.outer())) {
      var found = targets(t, call.getNameAsString(), count);
      if (!found.isEmpty()) return found;
    }
    return List.of();
  }

  private boolean inherits(TypeInfo type, TypeInfo ancestor) {
    return project.ancestors(type).stream()
        .anyMatch(t -> t.qualified().equals(ancestor.qualified()));
  }

  private List<Target> targets(TypeInfo type, String name, int count) {
    return project.methods(type, name, count).stream()
        .filter(m -> m.method().getBody().isPresent())
        .map(m -> new Target(m.owner().qualified(), m.method()))
        .toList();
  }

  /** Null for a call on a library's object. */
  public Resolved resolve(MethodCallExpr call) {
    var scope = call.getScope().orElse(null);
    if (scope == null || scope instanceof ThisExpr || scope instanceof SuperExpr) return null;
    var holder = project.holder(scope, 0);
    if (holder == null) {
      String reason = lost(project, scope);
      return reason == null ? null : new Resolved(null, false, List.of(), List.of(), reason);
    }
    if (!(holder.node() instanceof ClassOrInterfaceDeclaration)) return null;
    int count = call.getArguments().size();
    var implementations =
        holder.isInterface() || holder.isAbstract()
            ? project.implementations(holder)
            : List.<TypeInfo>of();
    var methods = targets(holder, call.getNameAsString(), count);
    if (methods.isEmpty() && implementations.size() == 1)
      methods = targets(implementations.get(0), call.getNameAsString(), count);
    boolean field = field(scope);
    if (!field && !worthListing(call, holder, methods)) return null;
    return new Resolved(
        holder.qualified(),
        field,
        methods,
        implementations.stream().map(TypeInfo::qualified).toList(),
        null);
  }

  /** A field of the class or of a class it extends: a collaborator, not a value passed around. */
  private boolean field(Expression scope) {
    String name =
        scope instanceof NameExpr n
            ? n.getNameAsString()
            : scope.isFieldAccessExpr() && scope.asFieldAccessExpr().getScope() instanceof ThisExpr
                ? scope.asFieldAccessExpr().getNameAsString()
                : null;
    if (name == null || scope instanceof NameExpr && JavaProject.local(scope, name) != null)
      return false;
    var owner = project.enclosing(scope);
    return owner != null && project.field(owner, name) != null;
  }

  /**
   * On a local object, a parameter or a class: not the getters and setters of data objects, nor
   * small text helpers, which say nothing about what the program does.
   */
  private boolean worthListing(MethodCallExpr call, TypeInfo holder, List<Target> methods) {
    if (methods.isEmpty())
      return holder.isInterface() && !holder.name().matches(".*(Form|Dto|DTO|VO|Vo)");
    for (var target : methods) {
      var body = target.method().getBody().orElseThrow();
      if (body.getStatements().size() <= 1
          && body.findAll(MethodCallExpr.class).isEmpty()
          && body.findAll(ConditionalExpr.class).isEmpty()
          && body.findAll(BinaryExpr.class).stream().noneMatch(ProjectCalls::arithmetic)) continue;
      if (!holder.name().matches(".*(Utils?|Helper|Constants?|Tools?|Config|Properties)"))
        return true;
      // A helper counts when it goes on into the program.
      for (var inner : body.findAll(MethodCallExpr.class)) {
        var next = inner.getScope().map(s -> project.holder(s, 0)).orElse(null);
        if (next != null
            && !next.qualified().equals(holder.qualified())
            && field(inner.getScope().get())) return true;
      }
    }
    return false;
  }

  static boolean arithmetic(BinaryExpr e) {
    return switch (e.getOperator()) {
      case MULTIPLY, DIVIDE, MINUS, REMAINDER -> true;
      default -> false;
    };
  }

  /**
   * Why the object a call is made on cannot be known: a name nothing in the project declares, in a
   * class that inherits from a library. Null when nothing is wrong (a library type, a class name).
   */
  static String lost(JavaProject project, Expression scope) {
    String written = scope.toString();
    if (!written.matches("(this\\.)?[a-z_]\\w*")) return null;
    if (project.holder(scope, 0) != null || !project.typeOf(scope).name().isEmpty()) return null;
    if (!written.startsWith("this.")
        && (JavaProject.local(scope, written) != null || lambda(scope, written))) return null;
    var owner = project.enclosing(scope);
    if (owner == null || project.libraryAncestors(owner).isEmpty()) return null;
    return "找不到 " + written.replaceFirst("^this\\.", "") + " 的宣告（可能在外部套件的父類別）";
  }

  private static boolean lambda(Node at, String name) {
    for (Node n = at; n != null; n = n.getParentNode().orElse(null))
      if (n instanceof LambdaExpr l
          && l.getParameters().stream().anyMatch(p -> p.getNameAsString().equals(name)))
        return true;
    return false;
  }
}
