package io.screentrace.parser.backend;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.ArrayInitializerExpr;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import io.screentrace.core.ApplicationGraph.SourceLocation;
import io.screentrace.parser.backend.DatabaseModel.Basis;
import io.screentrace.parser.backend.DatabaseModel.ColumnInfo;
import io.screentrace.parser.backend.DatabaseModel.Relation;
import io.screentrace.parser.backend.DatabaseModel.TableInfo;
import io.screentrace.parser.backend.DatabaseModel.TypeFact;
import io.screentrace.parser.backend.JavaProject.TypeInfo;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Object mappings and mapper files: JPA and Hibernate annotations, {@code hbm.xml}, and the SQL in
 * MyBatis and iBATIS mapper XML.
 */
final class MappingReader {
  /**
   * A class mapped to a table: which column each property is, and which class an association leads
   * to.
   */
  static final class Entity {
    final String type;
    final String name;
    TableInfo table;
    final Map<String, String> columns = new LinkedHashMap<>();
    final Map<String, String> associations = new LinkedHashMap<>();
    final Map<String, String> queries = new LinkedHashMap<>();

    Entity(String type, String name) {
      this.type = type;
      this.name = name;
    }
  }

  /** One SQL statement of a mapper file, by the ID the program calls it with. */
  record Mapped(String id, String sql, Map<String, String[]> results, SourceLocation source) {}

  private final JavaProject project;
  private final DatabaseModel model;
  private final boolean snakeCase;
  final Map<String, Entity> entities = new TreeMap<>();
  final Map<String, List<Mapped>> mapped = new TreeMap<>();

  /** Named HQL or SQL queries: name to text; native ones start with "sql:". */
  final Map<String, TextValue> namedQueries = new TreeMap<>();

  MappingReader(JavaProject project, DatabaseModel model, boolean snakeCase) {
    this.project = project;
    this.model = model;
    this.snakeCase = snakeCase;
  }

  void read(XmlFiles xml) {
    for (var type : project.types())
      if (type.node() instanceof ClassOrInterfaceDeclaration c
          && JavaProject.annotation(c, "Entity") != null) entity(type, c);
    for (var document : xml.documents)
      if (document.root().local.equals("hibernate-mapping")) hibernate(document);
    for (var entity : List.copyOf(entities.values())) relations(entity);
    for (var document : xml.documents)
      if (document.root().local.matches("mapper|sqlMap")) mapper(document);
  }

  Entity entity(String name) {
    if (entities.containsKey(name)) return entities.get(name);
    String simple = name.substring(name.lastIndexOf('.') + 1);
    var found =
        entities.values().stream()
            .filter(
                e ->
                    e.name.equals(simple) || e.type.endsWith("." + simple) || e.type.equals(simple))
            .toList();
    return found.size() == 1 ? found.get(0) : null;
  }

  // ---- JPA

  private void entity(TypeInfo type, ClassOrInterfaceDeclaration declaration) {
    String given = text(JavaProject.member(JavaProject.annotation(declaration, "Entity"), "name"));
    var entity = new Entity(type.qualified(), given == null ? type.name() : given);
    var annotation = JavaProject.annotation(declaration, "Table");
    if (annotation == null) annotation = inheritedTable(type);
    String name = annotation == null ? null : text(JavaProject.member(annotation, "name"));
    String schema = annotation == null ? null : text(JavaProject.member(annotation, "schema"));
    boolean written = name != null;
    if (name == null) name = defaultName(entity.name, true);
    entity.table = model.table(schema == null ? "" : schema, name);
    entity.table.bases.add(Basis.ORM);
    entity.table.entity = type.qualified();
    entity.table.definitions.add(project.source(declaration));
    if (!written) entity.table.notes.add("程式沒有寫表名，依 ORM 預設命名規則推得（推測）");
    entities.put(type.qualified(), entity);
    List<TypeInfo> all = new ArrayList<>(List.of(type));
    all.addAll(project.ancestors(type));
    for (var t : all) {
      boolean mappedSuper =
          t == type
              || (t.node() instanceof ClassOrInterfaceDeclaration c
                  && (JavaProject.annotation(c, "MappedSuperclass") != null
                      || JavaProject.annotation(c, "Entity") != null));
      if (mappedSuper) properties(entity, t, "");
    }
    for (var a : declaration.getAnnotations()) named(a);
  }

  private AnnotationExpr inheritedTable(TypeInfo type) {
    // SINGLE_TABLE inheritance: the subclass lives in its parent's table.
    for (var parent : project.ancestors(type))
      if (parent.node() instanceof ClassOrInterfaceDeclaration c
          && JavaProject.annotation(c, "Entity") != null) return JavaProject.annotation(c, "Table");
    return null;
  }

  private void properties(Entity entity, TypeInfo type, String prefix) {
    boolean onGetters =
        type.node().getMethods().stream()
            .anyMatch(
                m ->
                    JavaProject.annotation(m, "Id") != null
                        || JavaProject.annotation(m, "Column") != null);
    if (onGetters) {
      for (MethodDeclaration method : type.node().getMethods()) {
        String name = method.getNameAsString();
        if (!method.getParameters().isEmpty() || !name.matches("(get|is)[A-Z].*")) continue;
        String property = name.replaceFirst("^(get|is)", "");
        property = Character.toLowerCase(property.charAt(0)) + property.substring(1);
        property(
            entity,
            type,
            property,
            method.getType(),
            method.getAnnotations(),
            project.source(method),
            prefix);
      }
      return;
    }
    for (var field : type.node().getFields()) {
      if (field.isStatic() || field.isTransient()) continue;
      for (var variable : field.getVariables())
        property(
            entity,
            type,
            variable.getNameAsString(),
            variable.getType(),
            field.getAnnotations(),
            project.source(variable),
            prefix);
    }
  }

  private void property(
      Entity entity,
      TypeInfo type,
      String property,
      Type declared,
      List<AnnotationExpr> annotations,
      SourceLocation source,
      String prefix) {
    Map<String, AnnotationExpr> by = new HashMap<>();
    for (var a : annotations) by.put(a.getName().getIdentifier(), a);
    if (by.containsKey("Transient")) return;
    if (by.containsKey("Embedded") || by.containsKey("EmbeddedId")) {
      var embedded = project.type(declared, type.node()).info();
      if (embedded != null && prefix.length() < 60)
        properties(entity, embedded, prefix + property + ".");
      return;
    }
    boolean many =
        by.containsKey("OneToMany")
            || by.containsKey("ManyToMany")
            || by.containsKey("ElementCollection");
    boolean one = by.containsKey("ManyToOne") || by.containsKey("OneToOne");
    if (many || one) {
      Type target = declared;
      if (many
          && declared instanceof ClassOrInterfaceType c
          && c.getTypeArguments().isPresent()
          && !c.getTypeArguments().get().isEmpty())
        target = c.getTypeArguments().get().get(c.getTypeArguments().get().size() - 1);
      var info = project.type(target, type.node()).info();
      if (info != null) entity.associations.put(property, info.qualified());
      var association =
          by.get(
              one
                  ? (by.containsKey("ManyToOne") ? "ManyToOne" : "OneToOne")
                  : by.containsKey("OneToMany") ? "OneToMany" : "ManyToMany");
      if (association != null && JavaProject.member(association, "mappedBy") != null) return;
      if (by.containsKey("JoinTable")) {
        joinTable(entity, by.get("JoinTable"), info, source);
        return;
      }
      if (!one) {
        // A one-to-many with its own join column: the column is in the other table.
        String column =
            by.containsKey("JoinColumn")
                ? text(JavaProject.member(by.get("JoinColumn"), "name"))
                : null;
        if (column != null) entity.columns.put(property, "\u0000" + column);
        return;
      }
      String column =
          by.containsKey("JoinColumn")
              ? text(JavaProject.member(by.get("JoinColumn"), "name"))
              : null;
      boolean written = column != null;
      if (column == null) column = defaultName(property, false) + "_id";
      column(entity, column, property, null, written, source);
      entity.columns.put(property, column);
      return;
    }
    if (declared.toString().matches("(Set|List|Collection|Map)<.*")) return;
    var annotation = by.get("Column");
    String column = annotation == null ? null : text(JavaProject.member(annotation, "name"));
    boolean written = column != null;
    if (column == null) column = defaultName(property, false);
    entity.columns.put(prefix + property, column);
    String java = declared.asString();
    String length = annotation == null ? null : value(JavaProject.member(annotation, "length"));
    var info =
        column(
            entity,
            column,
            prefix + property,
            java + (length == null ? "" : "(" + length + ")"),
            written,
            source);
    if (by.containsKey("Id")) info.key = true;
    if (annotation != null && "false".equals(value(JavaProject.member(annotation, "nullable"))))
      info.nullable = false;
  }

  private ColumnInfo column(
      Entity entity,
      String column,
      String property,
      String type,
      boolean written,
      SourceLocation source) {
    var info = entity.table.column(column);
    info.bases.add(Basis.ORM);
    info.source(source);
    info.property = entity.name + "." + property;
    if (written) info.inferred = false;
    if (type != null) info.types.add(new TypeFact(type, Basis.ORM, source));
    return info;
  }

  private void joinTable(
      Entity entity, AnnotationExpr annotation, TypeInfo target, SourceLocation source) {
    String name = text(JavaProject.member(annotation, "name"));
    if (name == null) return;
    var table = model.table(schemaOf(annotation), name);
    table.bases.add(Basis.ORM);
    table.definitions.add(source);
    for (String member : List.of("joinColumns", "inverseJoinColumns")) {
      var columns = JavaProject.member(annotation, member);
      if (columns == null) continue;
      for (var column : columns.findAll(AnnotationExpr.class)) {
        String columnName = text(JavaProject.member(column, "name"));
        if (columnName == null) continue;
        var info = table.column(columnName);
        info.bases.add(Basis.ORM);
        info.inferred = false;
        info.source(source);
        var other =
            member.equals("joinColumns") ? entity.type : target == null ? null : target.qualified();
        if (other != null) pending.add(new Pending(table, columnName, other, source));
      }
    }
  }

  private static String schemaOf(AnnotationExpr annotation) {
    String schema = text(JavaProject.member(annotation, "schema"));
    return schema == null ? "" : schema;
  }

  /** A link to an entity that may not have been read yet. */
  private record Pending(TableInfo table, String column, String entity, SourceLocation source) {}

  private final List<Pending> pending = new ArrayList<>();

  private void relations(Entity entity) {
    for (var association : entity.associations.entrySet()) {
      String column = entity.columns.get(association.getKey());
      var target = entities.get(association.getValue());
      if (column == null || target == null) continue;
      if (column.startsWith("\u0000")) {
        String own = column.substring(1);
        entity.columns.remove(association.getKey());
        var info = target.table.column(own);
        info.bases.add(Basis.ORM);
        info.inferred = false;
        target.table.relations.add(
            new Relation(
                own,
                entity.table.key(),
                key(entity.table),
                Basis.ORM,
                entity.table.definitions.get(0)));
        continue;
      }
      var info = entity.table.column(column);
      entity.table.relations.add(
          new Relation(
              column,
              target.table.key(),
              key(target.table),
              Basis.ORM,
              info.sources.isEmpty() ? entity.table.definitions.get(0) : info.sources.get(0)));
    }
    for (var link : List.copyOf(pending)) {
      var target = entities.get(link.entity());
      if (target == null) continue;
      pending.remove(link);
      link.table()
          .relations
          .add(
              new Relation(
                  link.column(), target.table.key(), key(target.table), Basis.ORM, link.source()));
    }
  }

  private static String key(TableInfo table) {
    var keys = table.columns.values().stream().filter(c -> c.key).map(c -> c.name).toList();
    return keys.size() == 1 ? keys.get(0) : "";
  }

  private void named(AnnotationExpr annotation) {
    for (var a : annotation.findAll(AnnotationExpr.class)) {
      String kind = a.getName().getIdentifier();
      if (!kind.matches("Named(Native)?Query")) continue;
      String name = text(JavaProject.member(a, "name"));
      var query = JavaProject.member(a, "query");
      if (name == null || query == null) continue;
      String sql = text(query);
      if (sql != null)
        namedQueries.put(
            name,
            TextValue.literal(
                (kind.equals("NamedNativeQuery") ? "" : "\u0000") + sql, project.source(a)));
    }
  }

  /** The name a mapping gives when the source writes none. */
  private String defaultName(String name, boolean table) {
    String snake = name.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    if (table) {
      if (model.tables.containsKey(TableInfo.key("", name))) return name;
      if (model.tables.containsKey(TableInfo.key("", snake))) return snake;
    }
    return snakeCase ? snake : name;
  }

  /** The text of a string literal or a concatenation of them, else null. */
  static String text(Expression expression) {
    if (expression == null) return null;
    if (expression.isStringLiteralExpr()) return expression.asStringLiteralExpr().asString();
    if (expression.isTextBlockLiteralExpr()) return expression.asTextBlockLiteralExpr().asString();
    if (expression.isEnclosedExpr()) return text(expression.asEnclosedExpr().getInner());
    if (expression.isBinaryExpr()) {
      String left = text(expression.asBinaryExpr().getLeft()),
          right = text(expression.asBinaryExpr().getRight());
      return left == null || right == null ? null : left + right;
    }
    if (expression instanceof ArrayInitializerExpr array) {
      StringBuilder out = new StringBuilder();
      for (var item : array.getValues()) {
        String part = text(item);
        if (part == null) return null;
        out.append(part).append(' ');
      }
      return out.toString().strip();
    }
    if (expression instanceof ClassExpr) return null;
    return null;
  }

  private static String value(Expression expression) {
    return expression == null ? null : expression.toString();
  }

  // ---- hbm.xml

  private void hibernate(XmlFiles.Document document) {
    String pkg = document.root().get("package");
    String schema = document.root().get("schema");
    for (String kind : List.of("class", "subclass", "joined-subclass", "union-subclass"))
      for (var element : document.root().all(kind)) {
        String type = element.get("name");
        if (type.isEmpty()) continue;
        if (!type.contains(".") && !pkg.isEmpty()) type = pkg + "." + type;
        String name = element.get("table");
        LineXml.Element holder = element;
        while (name.isEmpty() && holder.parent != null && holder.parent.local.matches(".*class")) {
          holder = holder.parent;
          name = holder.get("table");
        }
        boolean written = !name.isEmpty();
        String simple = type.substring(type.lastIndexOf('.') + 1);
        if (!written) name = simple;
        var entity = new Entity(type, simple);
        entity.table =
            model.table(
                element.get("schema").isEmpty() ? schema : element.get("schema"),
                name.replace("`", ""));
        entity.table.bases.add(Basis.ORM);
        entity.table.entity = type;
        entity.table.definitions.add(new SourceLocation(document.file(), element.line));
        if (!written) entity.table.notes.add("設定沒有寫表名，依 ORM 預設命名規則推得（推測）");
        entities.put(type, entity);
        members(entity, element, document.file(), pkg, "");
      }
    for (String kind : List.of("query", "sql-query"))
      for (var element : document.root().all(kind))
        if (!element.get("name").isEmpty() && !element.text().isBlank())
          namedQueries.put(
              element.get("name"),
              TextValue.literal(
                  (kind.equals("query") ? "\u0000" : "") + element.text(),
                  new SourceLocation(document.file(), element.line)));
  }

  private void members(
      Entity entity, LineXml.Element parent, String file, String pkg, String prefix) {
    for (var element : parent.children()) {
      String property = prefix + element.get("name");
      if (element.local.matches("component|composite-id|properties|composite-element")) {
        members(
            entity, element, file, pkg, element.get("name").isEmpty() ? prefix : property + ".");
        continue;
      }
      if (!element.local.matches(
          "id|property|version|timestamp|many-to-one|key-property|key-many-to-one|discriminator"))
        continue;
      var column = element.child("column");
      String name = column == null ? element.get("column") : column.get("name");
      boolean written = !name.isEmpty();
      if (!written) name = element.get("name");
      if (name.isEmpty()) continue;
      name = name.replace("`", "");
      var source = new SourceLocation(file, (column == null ? element : column).line);
      String type = column == null ? "" : column.get("sql-type");
      if (type.isEmpty()) type = element.get("type");
      String length = column == null ? element.get("length") : column.get("length");
      if (!type.isEmpty() && !length.isEmpty() && !type.contains("(")) type += "(" + length + ")";
      boolean association = element.local.contains("many-to-one");
      var info =
          column(
              entity, name, property, type.isEmpty() || association ? null : type, written, source);
      entity.columns.put(property, name);
      if (element.local.equals("id") || element.local.startsWith("key-")) info.key = true;
      String required = column == null ? element.get("not-null") : column.get("not-null");
      if (required.equals("true")) info.nullable = false;
      if (association && !element.get("class").isEmpty()) {
        String target = element.get("class");
        entity.associations.put(
            property, target.contains(".") || pkg.isEmpty() ? target : pkg + "." + target);
      }
    }
  }

  // ---- MyBatis and iBATIS

  private void mapper(XmlFiles.Document document) {
    String namespace = document.root().get("namespace");
    Map<String, LineXml.Element> fragments = new HashMap<>();
    for (var sql : document.root().children("sql")) {
      fragments.put(sql.get("id"), sql);
      if (!namespace.isEmpty()) fragments.put(namespace + "." + sql.get("id"), sql);
    }
    Map<String, Map<String, String[]>> results = new HashMap<>();
    for (var map : document.root().children("resultMap")) {
      Map<String, String[]> columns = new LinkedHashMap<>();
      map.walk(
          e -> {
            if (e.local.matches("id|result|arg|idArg") && !e.get("column").isEmpty())
              columns.put(
                  e.get("column").toUpperCase(Locale.ROOT),
                  new String[] {
                    e.get("column"), e.get("jdbcType"), e.get("property"), String.valueOf(e.line)
                  });
          });
      results.put(map.get("id"), columns);
    }
    for (var statement : document.root().children()) {
      if (!statement.local.matches("select|insert|update|delete|statement|procedure")) continue;
      StringBuilder text = new StringBuilder();
      flatten(statement, fragments, text, 0);
      String id = statement.get("id");
      String map = statement.get("resultMap");
      var columns = results.getOrDefault(map.substring(map.lastIndexOf('.') + 1), Map.of());
      var item =
          new Mapped(
              namespace.isEmpty() ? id : namespace + "." + id,
              text.toString(),
              columns,
              new SourceLocation(document.file(), statement.line));
      mapped.computeIfAbsent(item.id(), k -> new ArrayList<>()).add(item);
      // iBATIS without statement namespaces is called by the bare ID.
      if (document.root().local.equals("sqlMap") && !namespace.isEmpty())
        mapped.computeIfAbsent(id, k -> new ArrayList<>()).add(item);
    }
  }

  /** The SQL with every dynamic part included: what the statement can become at most. */
  private static void flatten(
      LineXml.Element element,
      Map<String, LineXml.Element> fragments,
      StringBuilder out,
      int depth) {
    if (depth > 20) return;
    for (Object item : element.content) {
      if (item instanceof String text) {
        out.append(text);
        continue;
      }
      var child = (LineXml.Element) item;
      if (child.local.equals("selectKey")) continue;
      if (child.local.equals("include")) {
        var fragment = fragments.get(child.get("refid"));
        if (fragment == null) {
          String id = child.get("refid");
          fragment = fragments.get(id.substring(id.lastIndexOf('.') + 1));
        }
        out.append(' ');
        if (fragment != null) flatten(fragment, fragments, out, depth + 1);
        out.append(' ');
        continue;
      }
      if (child.local.equals("bind")) continue;
      StringBuilder inner = new StringBuilder();
      flatten(child, fragments, inner, depth + 1);
      String text = inner.toString();
      String prefix =
          switch (child.local) {
            case "where" -> "WHERE";
            case "set" -> "SET";
            case "trim" -> child.get("prefix");
            default -> child.get("prepend");
          };
      if (!prefix.isBlank()) {
        // The framework drops a leading AND after WHERE and a trailing comma after SET.
        if (prefix.strip().equalsIgnoreCase("where"))
          text = text.replaceFirst("(?is)^\\s*(and|or)\\b", " ");
        if (prefix.strip().equalsIgnoreCase("set")) text = text.replaceFirst("(?s),\\s*$", " ");
        text = " " + prefix + " " + text;
      }
      if (child.local.equals("foreach") || child.local.equals("iterate"))
        text = " " + child.get("open") + " " + text + " " + child.get("close") + " ";
      out.append(' ').append(text).append(' ');
    }
  }

  /** SQL in MyBatis annotations and Spring Data's {@code @Query}, on the methods that run it. */
  record AnnotatedSql(MethodDeclaration method, TypeInfo type, String sql, boolean entities) {}

  List<AnnotatedSql> annotated() {
    List<AnnotatedSql> result = new ArrayList<>();
    for (var type : project.types())
      for (var method : type.node().getMethods())
        for (var a : method.getAnnotations()) {
          String name = a.getName().getIdentifier();
          boolean query = name.equals("Query");
          if (!query && !name.matches("Select|Insert|Update|Delete|SqlQuery|SqlUpdate|NativeQuery"))
            continue;
          String sql = text(JavaProject.member(a, "value"));
          if (sql == null) continue;
          sql =
              sql.replaceAll(
                  "(?is)</?(script|if|where|set|foreach|choose|when|otherwise|trim)\\b[^>]*>", " ");
          boolean nativeQuery =
              !query || "true".equals(value(JavaProject.member(a, "nativeQuery")));
          result.add(new AnnotatedSql(method, type, sql, !nativeQuery));
        }
    return result;
  }
}
