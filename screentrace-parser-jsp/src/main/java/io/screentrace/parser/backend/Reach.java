package io.screentrace.parser.backend;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import io.screentrace.core.ApplicationGraph;
import io.screentrace.core.ApplicationGraph.GraphNode;
import io.screentrace.core.ApplicationGraph.NodeType;
import io.screentrace.core.ApplicationGraph.ResolutionStatus;
import io.screentrace.core.ApplicationGraph.SourceLocation;
import io.screentrace.parser.backend.JavaProject.MethodRef;
import io.screentrace.parser.backend.JavaProject.TypeInfo;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Which handlers and JSP pages reach a method, and through which calls. Unlike the call list the
 * report shows for a handler (ADR 0156), it also follows locally created objects, static calls,
 * inherited methods and fields, and methods a base class calls on its subclass. An interface with
 * several implementations leads to each of them, marked AMBIGUOUS.
 */
final class Reach {
  /** A way from a handler or a page to the method: the methods in between, and how sure it is. */
  record Path(String from, List<String> steps, ResolutionStatus resolution) {}

  /** A call that leads somewhere the source does not show, so what it uses may be missing. */
  record Lost(String in, String call, String reason, SourceLocation source, TypeInfo type) {}

  private record Step(CallableDeclaration<?> target, TypeInfo receiver, boolean ambiguous) {}

  private record Visit(
      CallableDeclaration<?> callable, TypeInfo receiver, List<String> steps, boolean ambiguous) {}

  private static final int MAX_METHODS = 6_000;
  private static final int MAX_STEPS = 24;

  private final JavaProject project;
  private final Map<Node, Map<String, Path>> reached = new IdentityHashMap<>();
  private final Map<String, List<Step>> steps = new HashMap<>();
  private final Map<String, List<Lost>> lost = new HashMap<>();
  private final Map<String, Map<String, Lost>> lostBy = new TreeMap<>();

  private Reach(JavaProject project) {
    this.project = project;
  }

  static Reach read(JavaProject project, ApplicationGraph graph, JspSources pages) {
    var reach = new Reach(project);
    for (var node : graph.nodes()) {
      if (node.type() == NodeType.HANDLER)
        for (var start : reach.starts(node)) reach.follow(node.id(), start.method(), start.owner());
      if (node.type() == NodeType.SCREEN)
        for (var page : pages.of(node)) {
          var owner = project.enclosing(page);
          reach.follow(node.id(), page, owner);
        }
    }
    return reach;
  }

  /** The ways into a member, by handler or screen ID; empty when nothing found leads there. */
  List<Path> to(Node member) {
    return List.copyOf(reached.getOrDefault(member, Map.of()).values());
  }

  /** Calls below a handler or page that could not be followed. */
  List<Lost> lost(String from) {
    return List.copyOf(lostBy.getOrDefault(from, Map.of()).values());
  }

  private List<MethodRef> starts(GraphNode handler) {
    var attributes = handler.attributes();
    String name = attributes.getOrDefault("class", attributes.getOrDefault("actionType", ""));
    if (name.isBlank()) return List.of();
    var type = project.qualified(name);
    if (type == null) {
      var candidates = project.simple(name.substring(name.lastIndexOf('.') + 1));
      String file = handler.source() == null ? "" : handler.source().file();
      var inFile = candidates.stream().filter(t -> t.file().equals(file)).toList();
      if (inFile.size() == 1) type = inFile.get(0);
      else if (candidates.size() == 1 && !name.contains(".")) type = candidates.get(0);
    }
    if (type == null) return List.of();
    String method =
        attributes.getOrDefault("method", attributes.containsKey("class") ? "" : "execute");
    if (method.isBlank()) return List.of();
    List<TypeInfo> order = new ArrayList<>(List.of(type));
    order.addAll(project.ancestors(type));
    for (var t : order) {
      var found = t.node().getMethodsByName(method);
      if (found.isEmpty()) continue;
      if (found.size() > 1 && handler.source() != null) {
        var at =
            found.stream().filter(m -> JavaProject.line(m) == handler.source().line()).toList();
        if (at.size() == 1) found = at;
      }
      TypeInfo receiver = type;
      return found.stream().map(m -> new MethodRef(receiver, m)).toList();
    }
    return List.of();
  }

  private void follow(String from, CallableDeclaration<?> start, TypeInfo receiver) {
    var open = new ArrayDeque<Visit>();
    Map<String, Boolean> seen = new HashMap<>();
    open.add(new Visit(start, receiver, List.of(project.label(start)), false));
    int visited = 0;
    while (!open.isEmpty() && visited++ < MAX_METHODS) {
      var visit = open.poll();
      var known = reached.computeIfAbsent(visit.callable(), k -> new TreeMap<>());
      var path =
          new Path(
              from,
              visit.steps(),
              visit.ambiguous() ? ResolutionStatus.AMBIGUOUS : ResolutionStatus.CONFIRMED);
      // The shortest way first; a proven way replaces an ambiguous one.
      known.merge(
          from,
          path,
          (a, b) ->
              a.resolution() == ResolutionStatus.AMBIGUOUS
                      && b.resolution() == ResolutionStatus.CONFIRMED
                  ? b
                  : a);
      if (visit.steps().size() >= MAX_STEPS) continue;
      var following = steps(visit.callable(), visit.receiver());
      for (var item : lost.getOrDefault(key(visit.callable(), visit.receiver()), List.of()))
        lostBy
            .computeIfAbsent(from, k -> new TreeMap<>())
            .putIfAbsent(item.in() + "|" + item.call(), item);
      for (var step : following) {
        boolean ambiguous = visit.ambiguous() || step.ambiguous();
        String key = key(step.target(), step.receiver());
        // Seen on a proven way: nothing new. Seen only ambiguously: a proven way is worth another
        // look.
        var before = seen.get(key);
        if (before != null && (!before || ambiguous)) continue;
        seen.put(key, ambiguous);
        List<String> next = new ArrayList<>(visit.steps());
        next.add(project.label(step.target()));
        open.add(new Visit(step.target(), step.receiver(), List.copyOf(next), ambiguous));
      }
    }
  }

  private String key(CallableDeclaration<?> callable, TypeInfo receiver) {
    return System.identityHashCode(callable)
        + "|"
        + project.file(callable)
        + ":"
        + JavaProject.line(callable)
        + "|"
        + (receiver == null ? "" : receiver.qualified());
  }

  private List<Step> steps(CallableDeclaration<?> callable, TypeInfo receiver) {
    String key = key(callable, receiver);
    var known = steps.get(key);
    if (known != null) return known;
    known = find(callable, receiver);
    steps.put(key, known);
    lost.put(key, notFollowed(callable));
    return known;
  }

  private List<Step> find(CallableDeclaration<?> callable, TypeInfo receiver) {
    List<Step> result = new ArrayList<>();
    for (var call : callable.findAll(MethodCallExpr.class))
      result.addAll(targets(call, call.getScope().orElse(null), receiver));
    for (var created : callable.findAll(ObjectCreationExpr.class)) {
      var type = project.type(created.getType(), created).info();
      if (type == null) continue;
      for (var constructor : type.node().getConstructors())
        if (JavaProject.accepts(constructor, created.getArguments().size()))
          result.add(new Step(constructor, type, false));
    }
    return result;
  }

  /**
   * Calls on something no declaration in the project explains (a field of a base class kept in a
   * jar), and calls to an interface nothing in the project implements.
   */
  private List<Lost> notFollowed(CallableDeclaration<?> callable) {
    List<Lost> result = new ArrayList<>();
    for (var call : callable.findAll(MethodCallExpr.class)) {
      var scope = call.getScope().orElse(null);
      if (scope == null || scope instanceof SuperExpr || scope instanceof ThisExpr) continue;
      String written = scope.toString();
      String shown = written + "." + call.getNameAsString() + "()";
      var type = project.typeOf(scope);
      if (type.info() != null) {
        if (!type.info().isInterface()) continue;
        var methods =
            project.methods(type.info(), call.getNameAsString(), call.getArguments().size());
        if (methods.isEmpty()
            || methods.stream().anyMatch(m -> m.method().getBody().isPresent())
            || !project.implementations(type.info()).isEmpty()) continue;
        result.add(
            new Lost(
                project.label(callable),
                shown,
                "專案裡找不到 " + type.info().name() + " 的實作",
                project.source(call),
                type.info()));
        continue;
      }
      String reason = ProjectCalls.lost(project, scope);
      if (reason != null)
        result.add(new Lost(project.label(callable), shown, reason, project.source(call), null));
    }
    return result;
  }

  private List<Step> targets(MethodCallExpr call, Expression scope, TypeInfo receiver) {
    String name = call.getNameAsString();
    int count = call.getArguments().size();
    var declaring = project.enclosing(call);
    if (scope == null || scope instanceof ThisExpr) {
      // The object is the one the outer call was made on: a subclass's method may answer.
      TypeInfo self =
          receiver != null && declaring != null && inherits(receiver, declaring)
              ? receiver
              : declaring;
      for (var t = self; t != null; t = project.qualified(t.outer())) {
        var found = project.methods(t, name, count);
        if (!found.isEmpty()) return found(found, t, call);
        if (t == self && self != declaring && declaring != null) {
          found = project.methods(declaring, name, count);
          if (!found.isEmpty()) return found(found, declaring, call);
        }
      }
      return List.of();
    }
    if (scope instanceof SuperExpr) {
      var parent = declaring == null ? null : project.superclass(declaring);
      return parent == null
          ? List.of()
          : project.methods(parent, name, count).stream()
              .map(m -> new Step(m.method(), receiver == null ? parent : receiver, false))
              .toList();
    }
    var holder = project.holder(scope, 0);
    if (holder == null) return List.of();
    return found(project.methods(holder, name, count), holder, call);
  }

  private boolean inherits(TypeInfo type, TypeInfo ancestor) {
    return type.qualified().equals(ancestor.qualified())
        || project.ancestors(type).stream()
            .anyMatch(t -> t.qualified().equals(ancestor.qualified()));
  }

  /** The declared method, and what runs when it has no body of its own. */
  private List<Step> found(List<MethodRef> methods, TypeInfo holder, MethodCallExpr call) {
    List<Step> result = new ArrayList<>();
    boolean body = false;
    for (var method : methods) {
      result.add(new Step(method.method(), holder, false));
      body |= method.method().getBody().isPresent();
    }
    if (body || methods.isEmpty()) return result;
    var implementations = project.implementations(holder);
    List<Step> bodies = new ArrayList<>();
    for (var implementation : implementations)
      for (var method :
          project.methods(implementation, call.getNameAsString(), call.getArguments().size()))
        if (method.method().getBody().isPresent())
          bodies.add(new Step(method.method(), implementation, implementations.size() > 1));
    result.addAll(bodies);
    return result;
  }
}
