package io.screentrace.parser.backend;

import com.github.javaparser.ast.Node;
import io.screentrace.core.ApplicationGraph.ResolutionStatus;
import io.screentrace.core.ApplicationGraph.SourceLocation;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** The tables, columns and connections found so far, whatever they were found in. */
final class DatabaseModel {
  /** What says a fact, strongest first. */
  enum Basis {
    DDL,
    ORM,
    MAPPER,
    SQL,
    JDBC
  }

  record TypeFact(String type, Basis basis, SourceLocation source) {}

  /** A column's DEFAULT; {@code literal} when it is a fixed text or number. */
  record Default(String value, boolean literal, SourceLocation source) {}

  static final class ColumnInfo {
    final String name;
    final List<TypeFact> types = new ArrayList<>();
    final Set<Basis> bases = new TreeSet<>();
    final Set<String> roles = new TreeSet<>();
    final List<SourceLocation> sources = new ArrayList<>();
    boolean key;
    Boolean nullable;
    String comment;
    String property;

    /** What a row gets when an INSERT leaves the column out; scripts may disagree. */
    final List<Default> defaults = new ArrayList<>();

    /** Set only by a guess: which of several tables owns the column. */
    boolean inferred = true;

    ColumnInfo(String name) {
      this.name = name;
    }

    void source(SourceLocation source) {
      if (source != null && !sources.contains(source)) sources.add(source);
    }
  }

  /** A link between two tables: a foreign key, a mapped association, or a join in SQL. */
  record Relation(
      String columns, String table, String otherColumns, Basis basis, SourceLocation source) {}

  /** One place that uses a table. */
  static final class Usage {
    final Set<String> access = new TreeSet<>();
    Node member;
    String in = "";
    String via = "";
    SourceLocation source;
    String sql;
    final Set<String> read = new TreeSet<>();
    final Set<String> written = new TreeSet<>();
    final Set<String> filtered = new TreeSet<>();
    ResolutionStatus resolution = ResolutionStatus.CONFIRMED;
    final Set<String> notes = new LinkedHashSet<>();
    String dataSource;
  }

  static final class TableInfo {
    String schema;
    String name;
    String kind = "TABLE";
    final Set<Basis> bases = new TreeSet<>();
    final Map<String, ColumnInfo> columns = new TreeMap<>();
    final List<Relation> relations = new ArrayList<>();
    final List<Usage> usages = new ArrayList<>();
    final List<SourceLocation> definitions = new ArrayList<>();
    final Set<String> notes = new LinkedHashSet<>();
    String comment;
    String entity;
    String link = "";
    boolean dynamic;

    ColumnInfo column(String column) {
      return columns.computeIfAbsent(column.toUpperCase(Locale.ROOT), k -> new ColumnInfo(column));
    }

    String key() {
      return key(schema, name);
    }

    static String key(String schema, String name) {
      return schema.toUpperCase(Locale.ROOT) + "." + name.toUpperCase(Locale.ROOT);
    }

    String label() {
      return schema.isEmpty() ? name : schema + "." + name;
    }
  }

  /** A configured database connection; user names and passwords are never kept. */
  record DataSource(
      String name,
      String kind,
      String target,
      String product,
      String driver,
      SourceLocation source) {}

  /**
   * A value the program gives a column that holds a state: the method that decides the value, the
   * one that writes it, and the values the same statement requires before.
   */
  record StateWrite(
      TableInfo table,
      String column,
      String value,
      String expression,
      List<String> before,
      boolean created,
      boolean beforePartial,
      String reason,
      List<String> values,
      Node decidedBy,
      String in,
      SourceLocation source) {}

  final List<StateWrite> stateWrites = new ArrayList<>();

  /** A statement of a SQL file that writes rows; a trigger's also has what sets it off. */
  record Script(String text, Trigger trigger, SourceLocation source) {}

  record Trigger(String name, List<String> events, String schema, String table) {}

  final List<Script> scripts = new ArrayList<>();

  /** A state a SQL file sets: a value, or a column it is copied from. */
  record ScriptWrite(
      TableInfo table,
      String column,
      String value,
      String copied,
      String how,
      SourceLocation source) {}

  final List<ScriptWrite> scriptWrites = new ArrayList<>();

  final Map<String, TableInfo> tables = new TreeMap<>();
  final List<DataSource> dataSources = new ArrayList<>();

  /** SQL whose text or table the source does not show. */
  final List<Usage> unresolved = new ArrayList<>();

  TableInfo table(String schema, String name) {
    return tables.computeIfAbsent(
        TableInfo.key(schema, name),
        k -> {
          var table = new TableInfo();
          table.schema = schema;
          table.name = name;
          return table;
        });
  }

  /**
   * A table some SQL names without its schema is the one table of that name that has a schema, when
   * there is exactly one. The SQL alone does not prove it, so the table says so.
   */
  void joinUnqualified() {
    for (var plain : List.copyOf(tables.values())) {
      if (!plain.schema.isEmpty() || plain.dynamic) continue;
      var qualified =
          tables.values().stream()
              .filter(
                  t ->
                      !t.schema.isEmpty()
                          && !t.dynamic
                          && t.kind.equals(plain.kind)
                          && t.name.equalsIgnoreCase(plain.name))
              .toList();
      if (qualified.size() != 1) continue;
      var target = qualified.get(0);
      target.notes.add("部分 SQL 沒有寫 schema，依名稱視為同一張表（推測）");
      target.bases.addAll(plain.bases);
      target.relations.addAll(plain.relations);
      target.definitions.addAll(plain.definitions);
      if (target.comment == null) target.comment = plain.comment;
      if (target.entity == null) target.entity = plain.entity;
      for (var usage : plain.usages) {
        if (usage.resolution == ResolutionStatus.CONFIRMED)
          usage.resolution = ResolutionStatus.INFERRED;
        target.usages.add(usage);
      }
      for (var column : plain.columns.values()) {
        var merged = target.column(column.name);
        merged.types.addAll(column.types);
        merged.bases.addAll(column.bases);
        merged.roles.addAll(column.roles);
        column.sources.forEach(merged::source);
        merged.key |= column.key;
        if (merged.nullable == null) merged.nullable = column.nullable;
        if (merged.comment == null) merged.comment = column.comment;
        for (var value : column.defaults)
          if (!merged.defaults.contains(value)) merged.defaults.add(value);
        if (merged.property == null) merged.property = column.property;
        merged.inferred &= column.inferred;
      }
      tables.remove(plain.key());
      for (var other : tables.values())
        other.relations.replaceAll(
            r ->
                r.table().equals(plain.key())
                    ? new Relation(
                        r.columns(), target.key(), r.otherColumns(), r.basis(), r.source())
                    : r);
    }
  }

  /** The table under its final name, once names with and without a schema were joined. */
  TableInfo current(TableInfo table) {
    var same = tables.get(table.key());
    if (same != null) return same;
    var named = tables.values().stream().filter(t -> t.name.equalsIgnoreCase(table.name)).toList();
    return named.size() == 1 ? named.get(0) : table;
  }

  static final Comparator<SourceLocation> BY_PLACE =
      Comparator.comparing(SourceLocation::file).thenComparingInt(SourceLocation::line);
}
