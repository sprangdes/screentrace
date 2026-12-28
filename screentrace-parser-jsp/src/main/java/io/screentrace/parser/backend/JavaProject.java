package io.screentrace.parser.backend;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.CastExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.EnclosedExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MemberValuePair;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.NormalAnnotationExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.SingleMemberAnnotationExpr;
import com.github.javaparser.ast.expr.SuperExpr;
import com.github.javaparser.ast.expr.ThisExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import io.screentrace.core.ApplicationGraph.SourceLocation;
import io.screentrace.parser.jsp.JavaSources;
import io.screentrace.scanner.ProjectScanner.ProjectInventory;
import io.screentrace.scanner.SafeProjectFiles;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The project's Java types and what the source says about them: supertypes, fields (inherited ones
 * included), and the declared type of an expression. A name is resolved only the way the language
 * does, by nesting, import and package; a name that could come from a library stays unresolved.
 */
final class JavaProject {
  /** A type declared in the project's source. */
  record TypeInfo(
      TypeDeclaration<?> node, CompilationUnit unit, String file, String qualified, String outer) {
    String name() {
      return node.getNameAsString();
    }

    boolean isInterface() {
      return node instanceof ClassOrInterfaceDeclaration c && c.isInterface();
    }

    boolean isAbstract() {
      return node instanceof ClassOrInterfaceDeclaration c && (c.isInterface() || c.isAbstract());
    }

    String packageName() {
      return unit.getPackageDeclaration().map(p -> p.getNameAsString()).orElse("");
    }
  }

  /** The type of an expression: its name as written, and the project type when it is one. */
  record TypeRef(String name, TypeInfo info, Type syntax) {
    static final TypeRef UNKNOWN = new TypeRef("", null, null);

    String simple() {
      return name.substring(name.lastIndexOf('.') + 1);
    }
  }

  record FieldRef(TypeInfo owner, FieldDeclaration declaration, VariableDeclarator variable) {}

  record MethodRef(TypeInfo owner, MethodDeclaration method) {}

  private final Map<String, TypeInfo> byQualified = new TreeMap<>();
  private final Map<String, List<TypeInfo>> bySimple = new TreeMap<>();
  private final Map<String, List<TypeInfo>> children = new HashMap<>();
  private final Map<Node, TypeInfo> byNode = new IdentityHashMap<>();
  private final List<CompilationUnit> units = new ArrayList<>();
  private final Map<CompilationUnit, String> files = new IdentityHashMap<>();
  private int unreadable;

  static JavaProject read(ProjectInventory inventory) {
    var project = new JavaProject();
    for (Path file : inventory.javaFiles()) {
      String relative = inventory.root().relativize(file).toString().replace('\\', '/');
      if (ConfigFiles.testSource(relative)) continue;
      try {
        project.add(
            JavaSources.parse(
                SafeProjectFiles.readUtf8Limited(
                    inventory.root(), file, SafeProjectFiles.MAX_SOURCE_FILE_BYTES)),
            relative);
      } catch (Exception ignored) {
        // Counted, and reported once as a diagnostic: what this file does is missing from the
        // result.
        project.unreadable++;
      }
    }
    return project;
  }

  void add(CompilationUnit unit, String file) {
    units.add(unit);
    files.put(unit, file);
    String pkg = unit.getPackageDeclaration().map(p -> p.getNameAsString() + ".").orElse("");
    for (var type : unit.findAll(TypeDeclaration.class)) {
      TypeDeclaration<?> declaration = type;
      String qualified = nested(declaration, pkg);
      var info =
          new TypeInfo(
              declaration,
              unit,
              file,
              qualified,
              qualified.contains(".") ? qualified.substring(0, qualified.lastIndexOf('.')) : "");
      byNode.put(declaration, info);
      if (declaration instanceof ClassOrInterfaceDeclaration c && c.isLocalClassDeclaration())
        continue;
      byQualified.putIfAbsent(qualified, info);
      bySimple.computeIfAbsent(info.name(), k -> new ArrayList<>()).add(info);
    }
  }

  private static String nested(TypeDeclaration<?> type, String pkg) {
    String name = type.getNameAsString();
    Node parent = type.getParentNode().orElse(null);
    while (parent != null) {
      if (parent instanceof TypeDeclaration<?> outer) name = outer.getNameAsString() + "." + name;
      parent = parent.getParentNode().orElse(null);
    }
    return pkg + name;
  }

  /** Links supertypes; call once after every unit was added. */
  void link() {
    for (var list : bySimple.values()) list.sort(Comparator.comparing(TypeInfo::qualified));
    for (var type : byQualified.values())
      for (var parent : directSupertypes(type))
        children.computeIfAbsent(parent.qualified(), k -> new ArrayList<>()).add(type);
  }

  int unreadable() {
    return unreadable;
  }

  Iterable<TypeInfo> types() {
    return byQualified.values();
  }

  List<CompilationUnit> units() {
    return units;
  }

  String file(Node node) {
    return node.findCompilationUnit().map(files::get).orElse("");
  }

  SourceLocation source(Node node) {
    return new SourceLocation(file(node), line(node));
  }

  static int line(Node node) {
    return node.getBegin().map(p -> p.line).orElse(1);
  }

  TypeInfo qualified(String name) {
    return byQualified.get(name);
  }

  List<TypeInfo> simple(String name) {
    return bySimple.getOrDefault(name, List.of());
  }

  /** The project type that declares the node, the innermost one. */
  TypeInfo enclosing(Node node) {
    for (Node n = node; n != null; n = n.getParentNode().orElse(null))
      if (byNode.containsKey(n)) return byNode.get(n);
    return null;
  }

  /** The type a name stands for in the unit, or null when it is not provably a project type. */
  TypeInfo resolve(String name, CompilationUnit unit, TypeInfo owner) {
    if (name == null || name.isEmpty()) return null;
    if (byQualified.containsKey(name) && name.contains(".")) return byQualified.get(name);
    String first = name.contains(".") ? name.substring(0, name.indexOf('.')) : name;
    String rest = name.substring(first.length());
    // A type nested in the class, in one of its supertypes, or in an outer class.
    for (TypeInfo t = owner; t != null; t = byQualified.get(t.outer())) {
      if (t.name().equals(first) && rest.isEmpty()) return t;
      var nested = byQualified.get(t.qualified() + "." + name);
      if (nested != null) return nested;
    }
    for (var parent : owner == null ? List.<TypeInfo>of() : ancestors(owner)) {
      var nested = byQualified.get(parent.qualified() + "." + name);
      if (nested != null) return nested;
    }
    if (unit == null) return null;
    for (var imported : unit.getImports())
      if (!imported.isAsterisk()
          && !imported.isStatic()
          && imported.getNameAsString().endsWith("." + first))
        return byQualified.get(imported.getNameAsString() + rest);
    String pkg = unit.getPackageDeclaration().map(p -> p.getNameAsString() + ".").orElse("");
    if (byQualified.containsKey(pkg + name)) return byQualified.get(pkg + name);
    List<TypeInfo> wildcard = new ArrayList<>();
    for (var imported : unit.getImports())
      if (imported.isAsterisk() && !imported.isStatic()) {
        var found = byQualified.get(imported.getNameAsString() + "." + name);
        if (found != null) wildcard.add(found);
      }
    return wildcard.size() == 1 ? wildcard.get(0) : null;
  }

  /** True when the simple name is imported from the package (or its wildcard). */
  static boolean imported(CompilationUnit unit, String simple, String packagePrefix) {
    if (unit == null) return false;
    for (var imported : unit.getImports()) {
      String name = imported.getNameAsString();
      if (!name.startsWith(packagePrefix)) continue;
      if (imported.isAsterisk() || name.endsWith("." + simple)) return true;
    }
    return false;
  }

  List<TypeInfo> directSupertypes(TypeInfo type) {
    List<TypeInfo> result = new ArrayList<>();
    if (type.node() instanceof ClassOrInterfaceDeclaration c) {
      for (var t : c.getExtendedTypes()) addType(result, t, type);
      for (var t : c.getImplementedTypes()) addType(result, t, type);
    } else if (type.node() instanceof com.github.javaparser.ast.body.EnumDeclaration e)
      for (var t : e.getImplementedTypes()) addType(result, t, type);
    return result;
  }

  private void addType(List<TypeInfo> result, ClassOrInterfaceType type, TypeInfo owner) {
    var found = resolve(type.getNameWithScope(), owner.unit(), outerOf(owner));
    if (found != null && found != owner) result.add(found);
  }

  /** Names in an extends clause are looked up from outside the class itself. */
  private TypeInfo outerOf(TypeInfo type) {
    return byQualified.get(type.outer());
  }

  TypeInfo superclass(TypeInfo type) {
    if (!(type.node() instanceof ClassOrInterfaceDeclaration c)
        || c.isInterface()
        || c.getExtendedTypes().isEmpty()) return null;
    return resolve(c.getExtendedTypes().get(0).getNameWithScope(), type.unit(), outerOf(type));
  }

  /** Every project supertype, nearest first. */
  List<TypeInfo> ancestors(TypeInfo type) {
    List<TypeInfo> result = new ArrayList<>();
    Set<String> seen = new HashSet<>(Set.of(type.qualified()));
    List<TypeInfo> level = List.of(type);
    while (!level.isEmpty() && result.size() < 200) {
      List<TypeInfo> next = new ArrayList<>();
      for (var t : level)
        if (t.node() instanceof ClassOrInterfaceDeclaration c) {
          for (var list : List.of(c.getExtendedTypes(), c.getImplementedTypes()))
            for (var parent : list) {
              // Nested names of ancestors are not consulted here, which would not terminate.
              var found = resolveShallow(parent.getNameWithScope(), t);
              if (found != null && seen.add(found.qualified())) next.add(found);
            }
        }
      result.addAll(next);
      level = next;
    }
    return result;
  }

  private TypeInfo resolveShallow(String name, TypeInfo from) {
    if (byQualified.containsKey(name) && name.contains(".")) return byQualified.get(name);
    String first = name.contains(".") ? name.substring(0, name.indexOf('.')) : name;
    for (TypeInfo t = outerOf(from); t != null; t = outerOf(t)) {
      var nested = byQualified.get(t.qualified() + "." + name);
      if (nested != null) return nested;
    }
    for (var imported : from.unit().getImports())
      if (!imported.isAsterisk()
          && !imported.isStatic()
          && imported.getNameAsString().endsWith("." + first))
        return byQualified.get(imported.getNameAsString() + name.substring(first.length()));
    String pkg = from.packageName();
    var same = byQualified.get(pkg.isEmpty() ? name : pkg + "." + name);
    if (same != null) return same;
    TypeInfo only = null;
    for (var imported : from.unit().getImports())
      if (imported.isAsterisk() && !imported.isStatic()) {
        var found = byQualified.get(imported.getNameAsString() + "." + name);
        if (found != null && only != null) return null;
        if (found != null) only = found;
      }
    return only;
  }

  /**
   * The names of every library type the class extends or implements, directly or through others.
   */
  Set<String> libraryAncestors(TypeInfo type) {
    Set<String> result = new HashSet<>();
    List<TypeInfo> all = new ArrayList<>(ancestors(type));
    all.add(0, type);
    for (var t : all)
      if (t.node() instanceof ClassOrInterfaceDeclaration c)
        for (var list : List.of(c.getExtendedTypes(), c.getImplementedTypes()))
          for (var parent : list)
            if (resolveShallow(parent.getNameWithScope(), t) == null)
              result.add(parent.getNameAsString());
    return result;
  }

  /** Concrete project classes below the type, in name order. */
  List<TypeInfo> implementations(TypeInfo type) {
    List<TypeInfo> result = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    List<TypeInfo> open = new ArrayList<>(children.getOrDefault(type.qualified(), List.of()));
    while (!open.isEmpty()) {
      var next = open.remove(0);
      if (!seen.add(next.qualified())) continue;
      if (!next.isAbstract()) result.add(next);
      open.addAll(children.getOrDefault(next.qualified(), List.of()));
    }
    result.sort(Comparator.comparing(TypeInfo::qualified));
    return result;
  }

  /** The method a call on the type runs: declared there or inherited, matched by name and arity. */
  List<MethodRef> methods(TypeInfo type, String name, int arguments) {
    List<TypeInfo> order = new ArrayList<>(List.of(type));
    order.addAll(ancestors(type));
    List<MethodRef> abstractOnes = new ArrayList<>();
    for (var t : order) {
      List<MethodRef> found = new ArrayList<>();
      for (var method : t.node().getMethodsByName(name))
        if (accepts(method, arguments)) found.add(new MethodRef(t, method));
      if (found.isEmpty()) continue;
      if (found.stream().anyMatch(m -> m.method().getBody().isPresent())) return found;
      if (abstractOnes.isEmpty()) abstractOnes = found;
    }
    return abstractOnes;
  }

  static boolean accepts(CallableDeclaration<?> callable, int arguments) {
    int count = callable.getParameters().size();
    if (count == arguments) return true;
    return count > 0 && callable.getParameter(count - 1).isVarArgs() && arguments >= count - 1;
  }

  FieldRef field(TypeInfo type, String name) {
    for (TypeInfo outer = type; outer != null; outer = byQualified.get(outer.outer())) {
      List<TypeInfo> order = new ArrayList<>(List.of(outer));
      order.addAll(ancestors(outer));
      for (var t : order)
        for (FieldDeclaration declaration : t.node().getFields())
          for (var variable : declaration.getVariables())
            if (variable.getNameAsString().equals(name))
              return new FieldRef(t, declaration, variable);
    }
    return null;
  }

  // ---- declared types

  /** The callable whose body holds the node; a lambda or an anonymous class belongs to it. */
  CallableDeclaration<?> callable(Node node) {
    CallableDeclaration<?> found = null;
    for (Node n = node; n != null; n = n.getParentNode().orElse(null)) {
      if (n instanceof CallableDeclaration<?> c) found = c;
      if (byNode.containsKey(n)) return found;
    }
    return found;
  }

  TypeRef type(Type syntax, Node at) {
    Type element = syntax.getElementType();
    if (!(element instanceof ClassOrInterfaceType type))
      return new TypeRef(element.asString(), null, syntax);
    var owner = enclosing(at);
    String name = type.getNameWithScope();
    return new TypeRef(name, resolve(name, at.findCompilationUnit().orElse(null), owner), syntax);
  }

  TypeRef typeOf(Expression expression) {
    return typeOf(expression, 0);
  }

  private TypeRef typeOf(Expression expression, int depth) {
    if (expression == null || depth > 12) return TypeRef.UNKNOWN;
    if (expression instanceof EnclosedExpr e) return typeOf(e.getInner(), depth + 1);
    if (expression instanceof CastExpr e) return type(e.getType(), e);
    if (expression instanceof ObjectCreationExpr e) return type(e.getType(), e);
    if (expression.isStringLiteralExpr() || expression.isTextBlockLiteralExpr())
      return new TypeRef("String", null, null);
    if (expression instanceof ThisExpr) {
      var owner = enclosing(expression);
      return owner == null ? TypeRef.UNKNOWN : new TypeRef(owner.name(), owner, null);
    }
    if (expression instanceof SuperExpr) {
      var owner = enclosing(expression);
      var parent = owner == null ? null : superclass(owner);
      return parent == null ? TypeRef.UNKNOWN : new TypeRef(parent.name(), parent, null);
    }
    if (expression instanceof NameExpr e) {
      var local = local(e, e.getNameAsString());
      if (local != null) return declared(local, depth);
      var field = field(enclosing(e), e.getNameAsString());
      if (field != null) return type(field.variable().getType(), field.variable());
      return TypeRef.UNKNOWN;
    }
    if (expression instanceof FieldAccessExpr e) {
      var holder = holder(e.getScope(), depth);
      var field = holder == null ? null : field(holder, e.getNameAsString());
      return field == null ? TypeRef.UNKNOWN : type(field.variable().getType(), field.variable());
    }
    if (expression instanceof MethodCallExpr e) {
      for (var argument : e.getArguments())
        if (argument instanceof ClassExpr literal && e.getNameAsString().matches("getBean|getPort"))
          return type(literal.getType(), e);
      TypeInfo holder =
          e.getScope().isEmpty() ? enclosing(e) : holder(e.getScope().get(), depth + 1);
      for (TypeInfo t = holder;
          t != null;
          t = e.getScope().isEmpty() ? qualified(t.outer()) : null) {
        var found = methods(t, e.getNameAsString(), e.getArguments().size());
        if (!found.isEmpty()) return type(found.get(0).method().getType(), found.get(0).method());
      }
    }
    return TypeRef.UNKNOWN;
  }

  private TypeRef declared(Node declaration, int depth) {
    if (declaration instanceof Parameter p)
      return p.getType().isUnknownType() ? TypeRef.UNKNOWN : type(p.getType(), p);
    if (declaration instanceof VariableDeclarator v)
      return v.getType().isVarType()
          ? typeOf(v.getInitializer().orElse(null), depth + 1)
          : type(v.getType(), v);
    return TypeRef.UNKNOWN;
  }

  /** The project type a member is read from: an expression's type, or a type named directly. */
  TypeInfo holder(Expression scope, int depth) {
    var ref = typeOf(scope, depth + 1);
    if (ref.info() != null) return ref.info();
    if (!ref.name().isEmpty()) return null;
    if (scope instanceof NameExpr || scope instanceof FieldAccessExpr)
      return resolve(scope.toString(), scope.findCompilationUnit().orElse(null), enclosing(scope));
    return null;
  }

  /** The parameter or local variable a name refers to at the node, the innermost declaration. */
  static Node local(Node at, String name) {
    Node inner = at;
    for (Node n = at.getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
      if (n instanceof com.github.javaparser.ast.stmt.BlockStmt block) {
        Node found = null;
        for (var statement : block.getStatements()) {
          if (statement == inner) break;
          if (statement.isExpressionStmt()
              && statement.asExpressionStmt().getExpression().isVariableDeclarationExpr())
            for (var v :
                statement
                    .asExpressionStmt()
                    .getExpression()
                    .asVariableDeclarationExpr()
                    .getVariables()) if (v.getNameAsString().equals(name)) found = v;
        }
        if (found != null) return found;
      }
      if (n instanceof com.github.javaparser.ast.stmt.SwitchEntry entry)
        for (var statement : entry.getStatements())
          if (statement.isExpressionStmt()
              && statement.asExpressionStmt().getExpression().isVariableDeclarationExpr())
            for (var v :
                statement
                    .asExpressionStmt()
                    .getExpression()
                    .asVariableDeclarationExpr()
                    .getVariables()) if (v.getNameAsString().equals(name)) return v;
      if (n instanceof com.github.javaparser.ast.expr.VariableDeclarationExpr declared)
        for (var v : declared.getVariables())
          if (v.getNameAsString().equals(name) && v != inner) return v;
      if (n instanceof com.github.javaparser.ast.stmt.ForStmt loop)
        for (var init : loop.getInitialization())
          if (init.isVariableDeclarationExpr())
            for (var v : init.asVariableDeclarationExpr().getVariables())
              if (v.getNameAsString().equals(name)) return v;
      if (n instanceof com.github.javaparser.ast.stmt.ForEachStmt loop)
        for (var v : loop.getVariable().getVariables())
          if (v.getNameAsString().equals(name)) return v;
      if (n instanceof com.github.javaparser.ast.stmt.TryStmt attempt)
        for (var resource : attempt.getResources())
          if (resource.isVariableDeclarationExpr())
            for (var v : resource.asVariableDeclarationExpr().getVariables())
              if (v.getNameAsString().equals(name) && v != inner) return v;
      if (n instanceof com.github.javaparser.ast.stmt.CatchClause clause
          && clause.getParameter().getNameAsString().equals(name)) return clause.getParameter();
      if (n instanceof com.github.javaparser.ast.expr.LambdaExpr lambda)
        for (var p : lambda.getParameters()) if (p.getNameAsString().equals(name)) return p;
      if (n instanceof CallableDeclaration<?> callable) {
        for (var p : callable.getParameters()) if (p.getNameAsString().equals(name)) return p;
        // Outside the callable only an anonymous class can still see locals.
        Node holder = callable.getParentNode().orElse(null);
        if (!(holder instanceof ObjectCreationExpr)) return null;
      }
      if (n instanceof FieldDeclaration) return null;
      inner = n;
    }
    return null;
  }

  // ---- annotations

  static AnnotationExpr annotation(NodeWithAnnotations<?> node, String name) {
    for (var a : node.getAnnotations()) if (a.getName().getIdentifier().equals(name)) return a;
    return null;
  }

  /** The expression an annotation gives a member, or null. */
  static Expression member(AnnotationExpr annotation, String member) {
    if (annotation instanceof SingleMemberAnnotationExpr single)
      return member.equals("value") ? single.getMemberValue() : null;
    if (annotation instanceof NormalAnnotationExpr normal)
      for (MemberValuePair pair : normal.getPairs())
        if (pair.getNameAsString().equals(member)) return pair.getValue();
    return null;
  }

  /** A readable name for a method: {@code OwnerDao#find}; a constructor is {@code OwnerDao#new}. */
  String label(CallableDeclaration<?> callable) {
    var owner = enclosing(callable);
    String type = owner == null ? "" : owner.name();
    return type
        + "#"
        + (callable instanceof ConstructorDeclaration ? "new" : callable.getNameAsString());
  }
}
