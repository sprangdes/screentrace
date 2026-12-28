package io.screentrace.parser.backend;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.BinaryExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.expr.TextBlockLiteralExpr;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import io.screentrace.core.ApplicationGraph.ResolutionStatus;
import io.screentrace.core.ApplicationGraph.SourceLocation;
import io.screentrace.parser.backend.Calls.Effect;
import io.screentrace.parser.backend.Calls.Kind;
import io.screentrace.parser.backend.DatabaseModel.Basis;
import io.screentrace.parser.backend.DatabaseModel.DataSource;
import io.screentrace.parser.backend.DatabaseModel.Relation;
import io.screentrace.parser.backend.DatabaseModel.TableInfo;
import io.screentrace.parser.backend.DatabaseModel.TypeFact;
import io.screentrace.parser.backend.DatabaseModel.Usage;
import io.screentrace.scanner.ProjectScanner.ProjectInventory;
import io.screentrace.scanner.SafeProjectFiles;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Works out the database from the source: tables, columns, links, connections, and who reads or
 * writes what. SQL in Java, JSP, mapper files and settings, object mappings and DDL files each add
 * what they prove; nothing connects to a database, and what no source says stays unsaid.
 */
final class DatabaseSchema {
  private static final int SQL_LIMIT = 2_000;

  private final ProjectInventory inventory;
  private final JavaProject project;
  private final ConfigFiles config;
  private final XmlFiles xml;
  private final Calls calls;
  private final List<Effect> effects;
  private final DatabaseModel model = new DatabaseModel();
  private final MappingReader mappings;
  private final StateValues states;

  /** Statements each member runs, for matching the columns it reads back and the values it sets. */
  private final Map<Node, List<Ran>> ran = new IdentityHashMap<>();

  /** An INSERT that names its columns: those left out take their default. */
  private record Insert(
      TableInfo table, Set<String> written, Node member, String in, SourceLocation source) {}

  private final List<Insert> inserts = new ArrayList<>();

  private record Ran(Effect effect, SqlText.Statement statement, List<TableInfo> tables) {}

  private DatabaseSchema(
      ProjectInventory inventory,
      JavaProject project,
      ConfigFiles config,
      XmlFiles xml,
      Calls calls,
      List<Effect> effects) {
    this.inventory = inventory;
    this.project = project;
    this.config = config;
    this.xml = xml;
    this.calls = calls;
    this.effects = effects;
    states = new StateValues(project, calls);
    mappings = new MappingReader(project, model, inventory.technologies().contains("Spring Boot"));
  }

  static DatabaseModel read(
      ProjectInventory inventory,
      JavaProject project,
      ConfigFiles config,
      XmlFiles xml,
      Calls calls,
      List<Effect> effects,
      JspSources pages) {
    var schema = new DatabaseSchema(inventory, project, config, xml, calls, effects);
    schema.definitions();
    schema.mappings.read(xml);
    schema.dataSources();
    schema.statements();
    schema.mappedStatements();
    schema.repositories();
    for (var tag : pages.tags) {
      var usage = new Usage();
      usage.in = tag.page();
      usage.source = tag.source();
      schema.sql(TextValue.literal(tag.sql(), tag.source()), false, usage);
    }
    schema.namedQueries();
    schema.settings();
    schema.remainingLiterals();
    schema.model.joinUnqualified();
    schema.scripts();
    schema.defaults();
    schema.placeColumns();
    schema.connect();
    return schema.model;
  }

  private void definitions() {
    for (Path file : inventory.files()) {
      String relative = inventory.root().relativize(file).toString().replace('\\', '/');
      if (!relative.toLowerCase(Locale.ROOT).matches(".*\\.(sql|ddl)")
          || ConfigFiles.testSource(relative)) continue;
      try {
        DdlReader.read(
            SafeProjectFiles.readUtf8Limited(
                inventory.root(), file, SafeProjectFiles.MAX_SOURCE_FILE_BYTES),
            relative,
            model);
      } catch (Exception ignored) {
        // An unreadable script defines nothing; SQL in the program still names its tables.
      }
    }
  }

  // ---- SQL in Java

  private void statements() {
    for (var effect : effects) {
      switch (effect.kind()) {
        case SQL, ENTITY_QUERY -> {
          boolean entities = effect.kind() == Kind.ENTITY_QUERY;
          for (var text : effect.text("sql")) {
            var usage = usage(effect);
            if (text.source() != null && !text.nothingWritten()) usage.source = text.source();
            var used = sql(text, entities, usage);
            if (used != null) stateWrites(effect, used, usage);
            if (used != null)
              ran.computeIfAbsent(effect.member(), k -> new ArrayList<>())
                  .add(new Ran(effect, used.statement(), used.tables()));
          }
        }
        case PROCEDURE -> {
          for (var text : effect.text("name")) {
            var usage = usage(effect);
            usage.access.add("CALL");
            if (!text.known()) {
              unresolved(text, usage, "預存程序的名稱要到執行時才知道");
              continue;
            }
            String prefix = first(effect.text("schema"));
            String catalog = first(effect.text("catalog"));
            String full =
                (prefix.isEmpty() ? "" : prefix + ".")
                    + (catalog.isEmpty() ? "" : catalog + ".")
                    + text.render().strip();
            var name = DdlReader.name(full);
            var table = model.table(name[0], name[1]);
            table.kind = "PROCEDURE";
            table.bases.add(Basis.SQL);
            table.usages.add(usage);
          }
        }
        case INSERT_TABLE -> {
          for (var text : effect.text("name")) {
            var usage = usage(effect);
            usage.access.add("INSERT");
            if (!text.known()) {
              unresolved(text, usage, "資料表的名稱要到執行時才知道");
              continue;
            }
            var name = DdlReader.name(text.render().strip());
            var table =
                model.table(name[0].isEmpty() ? first(effect.text("schema")) : name[0], name[1]);
            table.bases.add(Basis.SQL);
            table.usages.add(usage);
          }
        }
        case ENTITY -> {
          var entity = mappings.entity(effect.facts().get("type"));
          if (entity == null) continue;
          var usage = usage(effect);
          for (String access : effect.facts().get("access").split(",")) usage.access.add(access);
          entity.table.usages.add(usage);
        }
        default -> {
          // Requests to other servers are the external services' part.
        }
      }
    }
    for (var entry : ran.entrySet()) columnsReadBack(entry.getKey(), entry.getValue());
  }

  /** Columns that hold where something stands, going by their names. */
  private static final Pattern STATE_COLUMN =
      Pattern.compile("(?i)(.*_)?(\\w*status|\\w*state|sts|stat|stage|phase|\\w*flag|yn)");

  private void stateWrites(Effect effect, Used used, Usage usage) {
    var statement = used.statement();
    if (!statement.verb.matches("UPDATE|INSERT|MERGE")) return;
    boolean created = statement.verb.equals("INSERT");
    if (created && !statement.dynamic) inserts(effect, used, usage);
    for (var column : statement.columns) {
      if (!column.role().equals("WRITE")
          || column.table() < 0
          || used.tables().get(column.table()) == null
          || !STATE_COLUMN.matcher(column.name()).matches()) continue;
      List<String> before = new ArrayList<>();
      for (var entry : statement.literals.entrySet())
        if (!entry.getKey().role().equals("WRITE")
            && entry.getKey().name().equalsIgnoreCase(column.name())) before.add(entry.getValue());
      List<Calls.Given> given = new ArrayList<>();
      String literal = statement.literals.get(column);
      if (literal == null && followed(effect, used, column, before, usage)) continue;
      if (literal != null)
        given.add(new Calls.Given(effect.member(), TextValue.literal(literal, usage.source)));
      for (var parameter : statement.parameters.entrySet())
        if (parameter.getValue().equals(column))
          given.addAll(calls.given(effect.member(), value(effect, parameter.getKey())));
      for (var item : given)
        model.stateWrites.add(
            new DatabaseModel.StateWrite(
                used.tables().get(column.table()),
                column.name(),
                item.value().known() ? item.value().render().strip() : null,
                item.value().known()
                    ? null
                    : item.value().readable().replaceAll("^\\{(.*)}$", "$1"),
                before,
                created,
                false,
                null,
                List.of(),
                item.member(),
                label(effect.member()),
                usage.source));
    }
  }

  private void inserts(Effect effect, Used used, Usage usage) {
    var written = new HashSet<String>();
    int target = -1;
    for (var column : used.statement().columns)
      if (column.role().equals("WRITE") && column.table() >= 0) {
        target = column.table();
        if (!"DEFAULT".equalsIgnoreCase(used.statement().copied.get(column)))
          written.add(column.name().toUpperCase(Locale.ROOT));
      }
    if (target < 0 || used.tables().get(target) == null) return;
    inserts.add(
        new Insert(
            used.tables().get(target),
            written,
            effect.member(),
            label(effect.member()),
            usage.source));
  }

  /** A state column an INSERT leaves out starts with the default its definition gives (0207). */
  private void defaults() {
    for (var insert : inserts) {
      var table = model.current(insert.table());
      for (var column : table.columns.values()) {
        if (!STATE_COLUMN.matcher(column.name).matches()
            || insert.written().contains(column.name.toUpperCase(Locale.ROOT))) continue;
        for (var value : column.defaults)
          if (value.literal())
            model.stateWrites.add(
                new DatabaseModel.StateWrite(
                    table,
                    column.name,
                    value.value(),
                    null,
                    List.of(),
                    true,
                    false,
                    "INSERT 沒有寫這個欄位，採用建表檔的預設值（" + place(value.source()) + "）",
                    List.of(),
                    insert.member(),
                    insert.in(),
                    insert.source()));
      }
    }
  }

  private static String place(SourceLocation source) {
    return source.file().replaceFirst(".*/", "") + ":" + source.line();
  }

  /** States that SQL files set themselves: data they load or move, and what triggers write. */
  private void scripts() {
    for (var script : model.scripts) {
      var trigger = script.trigger();
      var statement = SqlText.parse(script.text(), false);
      if (!statement.valid() || !statement.verb.matches("INSERT|UPDATE")) continue;
      for (var column : statement.columns) {
        if (!column.role().equals("WRITE")
            || column.table() < 0
            || !STATE_COLUMN.matcher(column.name()).matches()) continue;
        var named = statement.tables.get(column.table());
        var table = known(named.schema(), named.name());
        String value = statement.literals.get(column), copied = statement.copied.get(column);
        if (copied != null && copied.matches("(?i)null|default|sys\\w*|current_\\w+"))
          copied = null;
        if (table == null || value == null && copied == null) continue;
        if (copied != null && !copied.contains(".") && statement.tables.size() == 2)
          copied = statement.tables.get(1 - column.table()).name() + "." + copied;
        model.scriptWrites.add(
            new DatabaseModel.ScriptWrite(
                table,
                column.name(),
                value,
                copied,
                trigger == null ? statement.verb : "觸發程序 " + trigger.name(),
                script.source()));
        if (trigger == null || value == null) continue;
        // Whoever makes the change that sets the trigger off makes this write too.
        var watched = known(trigger.schema(), trigger.table());
        if (watched == null) continue;
        for (var usage : List.copyOf(watched.usages))
          if (usage.member != null && usage.access.stream().anyMatch(trigger.events()::contains))
            model.stateWrites.add(
                new DatabaseModel.StateWrite(
                    table,
                    column.name(),
                    value,
                    null,
                    List.of(),
                    statement.verb.equals("INSERT"),
                    false,
                    "由觸發程序 " + trigger.name() + " 寫入（" + place(script.source()) + "）",
                    List.of(),
                    usage.member,
                    usage.in,
                    usage.source));
      }
    }
  }

  /** A table already found; a script's data does not bring in new ones. */
  private TableInfo known(String schema, String name) {
    var found = model.tables.get(TableInfo.key(schema, name));
    if (found != null) return found;
    var named = model.tables.values().stream().filter(t -> t.name.equalsIgnoreCase(name)).toList();
    return named.size() == 1 ? named.get(0) : null;
  }

  /** The values a variable can bring, each with the value the row must have had (ADR 0206). */
  private boolean followed(
      Effect effect, Used used, SqlText.Column column, List<String> literals, Usage usage) {
    var statement = used.statement();
    StateValues.Term value = null;
    List<StateValues.Term> before = new ArrayList<>();
    for (var parameter : statement.parameters.entrySet()) {
      if (parameter.getValue().equals(column)) value = term(effect, parameter.getKey());
      else if (statement.equal.contains(parameter.getKey())
          && !parameter.getValue().role().equals("WRITE")
          && parameter.getValue().name().equalsIgnoreCase(column.name())) {
        var term = term(effect, parameter.getKey());
        before.add(term == null ? StateValues.Term.text(null) : term);
      }
    }
    if (value == null) return false;
    var writes = states.writes(effect.member(), value, before);
    if (writes.stream().allMatch(w -> w.value() == null))
      writes = states.anywhere(effect.member(), value);
    if (writes.isEmpty()) return false;
    for (var write : writes) {
      List<String> prior = new ArrayList<>(literals);
      prior.addAll(write.before());
      model.stateWrites.add(
          new DatabaseModel.StateWrite(
              used.tables().get(column.table()),
              column.name(),
              write.value(),
              write.value() == null ? expression(value(effect, position(statement, column))) : null,
              prior,
              statement.verb.equals("INSERT"),
              write.beforePartial(),
              write.reason(),
              write.values(),
              write.member(),
              label(effect.member()),
              usage.source));
    }
    return true;
  }

  private static int position(SqlText.Statement statement, SqlText.Column column) {
    for (var parameter : statement.parameters.entrySet())
      if (parameter.getValue().equals(column)) return parameter.getKey();
    return -1;
  }

  private static String expression(List<TextValue> texts) {
    return texts.isEmpty() ? "" : texts.get(0).readable().replaceAll("^\\{(.*)}$", "$1");
  }

  /** The argument behind the statement's n-th parameter, as written in the program. */
  private StateValues.Term term(Effect effect, int position) {
    var texts = value(effect, position);
    if (texts.size() != 1 || texts.get(0).parts().size() != 1) return null;
    var text = texts.get(0);
    if (text.known()) return StateValues.Term.text(text.render().strip());
    var part = text.parts().get(0);
    if (part.parameter() >= 0) return StateValues.Term.parameter(part.parameter());
    com.github.javaparser.ast.expr.Expression found = null;
    for (var item : effect.member().findAll(com.github.javaparser.ast.expr.Expression.class))
      if (item.toString().equals(part.expression())
          && (found == null || JavaProject.line(item) == part.source().line())) found = item;
    return found == null ? null : StateValues.Term.of(found);
  }

  /** What the program passes for the statement's n-th parameter. */
  private List<TextValue> value(Effect effect, int position) {
    var passed = effect.text("value" + position);
    if (!passed.isEmpty()) return passed;
    String variable = effect.facts().get("variable");
    for (var setter : calls.facts(effect.member()).setters)
      if (setter.position() == position && setter.variable().equals(variable))
        return setter.value();
    return List.of();
  }

  private static String first(List<TextValue> texts) {
    return texts.isEmpty() || !texts.get(0).known() ? "" : texts.get(0).render().strip();
  }

  private Usage usage(Effect effect) {
    var usage = usage(effect.member(), project.source(effect.node()));
    if (!effect.through().isEmpty())
      usage.via = String.join(" → ", effect.through().stream().map(this::label).toList());
    return usage;
  }

  private Usage usage(Node member, SourceLocation source) {
    var usage = new Usage();
    usage.member = member;
    usage.in = label(member);
    usage.source = source;
    return usage;
  }

  private String label(Node member) {
    if (member instanceof CallableDeclaration<?> callable) {
      String label = project.label(callable);
      return label.endsWith("#jspPage") ? project.file(member) : label;
    }
    var owner = project.enclosing(member);
    return owner == null ? project.file(member) : owner.name();
  }

  private void unresolved(TextValue text, Usage usage, String reason) {
    usage.resolution = ResolutionStatus.UNRESOLVED;
    usage.notes.add(reason);
    usage.sql = SqlText.shown(text, SQL_LIMIT);
    model.unresolved.add(usage);
  }

  private record Used(SqlText.Statement statement, List<TableInfo> tables) {}

  /** Records what one SQL text uses; null when it names no table. */
  private Used sql(TextValue text, boolean entities, Usage base) {
    String rendered = text.render();
    var statement = SqlText.parse(rendered, entities);
    if (!statement.valid()) {
      if (statement.verb.isEmpty() && text.known()) return null; // not SQL after all
      if (statement.verb.isEmpty()) unresolved(text, base, "SQL 的內容要到執行時才知道");
      else if (!text.known()) unresolved(text, base, "SQL 用到的資料表要到執行時才知道");
      return null;
    }
    List<TableInfo> tables = new ArrayList<>();
    List<MappingReader.Entity> mapped = new ArrayList<>();
    String shown = SqlText.shown(text, SQL_LIMIT);
    for (var named : statement.tables) {
      MappingReader.Entity entity = entities ? entity(named, mapped) : null;
      mapped.add(entity);
      if (entities && entity == null) {
        var usage = copy(base);
        unresolved(text, usage, "找不到實體 " + named.name() + " 對應的資料表");
        tables.add(null);
        continue;
      }
      TableInfo table;
      if (entity != null) table = entity.table;
      else {
        table = model.table(text.fill(named.schema()), text.fill(named.name()));
        table.bases.add(Basis.SQL);
        if (named.dynamic()) {
          table.dynamic = true;
          table.notes.add("表名的一部分要到執行時才知道");
        }
        if (!named.link().isEmpty()) table.link = named.link();
      }
      tables.add(table);
      var usage = copy(base);
      usage.access.addAll(named.access());
      if (usage.access.size() > 1) usage.access.remove("MERGE");
      if (usage.access.remove("MERGE")) usage.access.add("UPDATE");
      usage.sql = shown;
      if (named.access().contains("CALL")) table.kind = "PROCEDURE";
      if (statement.dynamic) usage.notes.add("SQL 有一部分在執行時才組成，可能還有其他條件或欄位");
      else if (text.partial()) usage.notes.add("SQL 有依條件才加上的部分，這裡列出全部");
      if (statement.star.contains(statement.tables.indexOf(named)))
        usage.notes.add("用 SELECT *，讀了哪些欄位無法確定");
      if (named.dynamic()) usage.resolution = ResolutionStatus.UNRESOLVED;
      table.usages.add(usage);
    }
    for (var column : statement.columns) column(column, tables, mapped, base);
    for (var join : statement.joins) {
      var left = tables.get(join.left());
      var right = tables.get(join.right());
      if (left == null || right == null || left == right) continue;
      left.relations.add(
          new Relation(
              property(mapped.get(join.left()), join.leftColumn()),
              right.key(),
              property(mapped.get(join.right()), join.rightColumn()),
              Basis.SQL,
              base.source));
    }
    for (String sequence : statement.sequences) {
      var name = DdlReader.name(sequence);
      var object = model.table(name[0], name[1]);
      object.kind = "SEQUENCE";
      object.bases.add(Basis.SQL);
      var usage = copy(base);
      usage.access.add("NEXT");
      usage.sql = shown;
      object.usages.add(usage);
    }
    return new Used(statement, tables);
  }

  private static Usage copy(Usage from) {
    var usage = new Usage();
    usage.member = from.member;
    usage.in = from.in;
    usage.via = from.via;
    usage.source = from.source;
    usage.resolution = from.resolution;
    usage.notes.addAll(from.notes);
    return usage;
  }

  private MappingReader.Entity entity(SqlText.Table named, List<MappingReader.Entity> before) {
    if (named.schema().startsWith("\u0000")) {
      // An association path: `join o.pets p`.
      int root = Integer.parseInt(named.schema().substring(1));
      var owner = root >= 0 && root < before.size() ? before.get(root) : null;
      String target = owner == null ? null : owner.associations.get(named.name());
      return target == null ? null : mappings.entity(target);
    }
    return mappings.entity(
        named.schema().isEmpty() ? named.name() : named.schema() + "." + named.name());
  }

  private static String property(MappingReader.Entity entity, String name) {
    if (entity == null) return name;
    return entity.columns.getOrDefault(name, name);
  }

  /** Columns several tables could own, placed once every table's columns are known. */
  private record Open(String name, String role, List<TableInfo> candidates, Usage usage) {}

  private final List<Open> open = new ArrayList<>();

  private void column(
      SqlText.Column column,
      List<TableInfo> tables,
      List<MappingReader.Entity> mapped,
      Usage base) {
    if (column.table() < 0) {
      List<TableInfo> candidates = new ArrayList<>();
      for (int index : column.candidates())
        if (tables.get(index) != null && !candidates.contains(tables.get(index)))
          candidates.add(tables.get(index));
      if (!candidates.isEmpty()) open.add(new Open(column.name(), column.role(), candidates, base));
      return;
    }
    var table = tables.get(column.table());
    if (table == null) return;
    var entity = mapped.get(column.table());
    if (entity != null && !entity.columns.containsKey(column.name())) return;
    place(table, property(entity, column.name()), column.role(), base, false);
  }

  private void place(TableInfo table, String name, String role, Usage base, boolean inferred) {
    var info = table.column(name);
    info.bases.add(Basis.SQL);
    info.roles.add(role);
    info.source(base.source);
    if (!inferred && base.resolution != ResolutionStatus.INFERRED) info.inferred = false;
    for (var usage : table.usages)
      if (usage.source == base.source && usage.in.equals(base.in))
        (switch (role) {
              case "WRITE" -> usage.written;
              case "FILTER", "JOIN" -> usage.filtered;
              default -> usage.read;
            })
            .add(info.name);
  }

  /** An unqualified column belongs to the one candidate table known to have it. */
  private void placeColumns() {
    for (var item : open) {
      List<TableInfo> owners = new ArrayList<>();
      List<TableInfo> candidates =
          item.candidates().stream().map(t -> model.tables.getOrDefault(t.key(), t)).toList();
      for (var table : candidates)
        if (table.columns.containsKey(item.name().toUpperCase(Locale.ROOT))) owners.add(table);
      boolean complete =
          candidates.stream()
              .allMatch(t -> t.bases.contains(Basis.DDL) || t.bases.contains(Basis.ORM));
      if (candidates.size() == 1) {
        place(candidates.get(0), item.name(), item.role(), item.usage(), false);
        continue;
      }
      if (owners.size() == 1) {
        place(owners.get(0), item.name(), item.role(), item.usage(), !complete);
        continue;
      }
      String names = String.join("、", candidates.stream().map(TableInfo::label).toList());
      for (var table : candidates)
        for (var usage : table.usages)
          if (usage.source == item.usage().source && usage.in.equals(item.usage().in))
            usage.notes.add("欄位 " + item.name() + " 沒有寫是哪張表的（可能是 " + names + "）");
    }
  }

  // ---- column types the Java code shows

  private static final Map<String, String> JAVA_TYPES =
      Map.ofEntries(
          Map.entry("Int", "int"),
          Map.entry("Long", "long"),
          Map.entry("Short", "short"),
          Map.entry("Double", "double"),
          Map.entry("Float", "float"),
          Map.entry("Boolean", "boolean"),
          Map.entry("Byte", "byte"),
          Map.entry("Bytes", "byte[]"));

  private void columnsReadBack(Node member, List<Ran> statements) {
    List<Calls.Named> reads = new ArrayList<>(calls.facts(member).columnReads);
    for (var run : statements) {
      for (var through : run.effect().through())
        for (var read : calls.facts(through).columnReads)
          if (!reads.contains(read)) reads.add(read);
      String readers = run.effect().facts().get("readers");
      if (readers == null) continue;
      for (String reader : readers.split(",")) {
        var type = project.qualified(reader);
        if (type == null) continue;
        for (var method : type.node().getMethods())
          for (var read : calls.facts(method).columnReads)
            if (!reads.contains(read)) reads.add(read);
      }
    }
    for (var read : reads) {
      Set<TableInfo> owners = new LinkedHashSet<>();
      String column = read.name();
      boolean fromStar = false, known = false;
      for (var run : statements) {
        var result = run.statement().results.get(read.name().toUpperCase(Locale.ROOT));
        if (result != null) {
          known = true;
          if (result.table() >= 0 && run.tables().get(result.table()) != null) {
            owners.add(run.tables().get(result.table()));
            column = result.name();
          }
        }
      }
      if (!known)
        for (var run : statements)
          if (run.statement().star.size() == 1 && run.statement().verb.equals("SELECT")) {
            // The only table read with *: a column no select list names comes from it.
            var table = run.tables().get(run.statement().star.iterator().next());
            if (table != null) owners.add(table);
            fromStar = true;
          }
      if (owners.size() != 1) continue;
      var info = owners.iterator().next().column(column);
      info.bases.add(Basis.JDBC);
      info.source(read.source());
      if (fromStar) info.roles.add("READ");
      if (!read.type().equals("Object"))
        info.types.add(
            new TypeFact(
                JAVA_TYPES.getOrDefault(read.type(), read.type()), Basis.JDBC, read.source()));
    }
    for (var setter : calls.facts(member).setters) {
      var targets =
          statements.stream()
              .filter(r -> setter.variable().equals(r.effect().facts().get("variable")))
              .toList();
      if (targets.size() != 1) continue;
      var run = targets.get(0);
      var column = run.statement().parameters.get(setter.position());
      if (column == null || column.table() < 0 || run.tables().get(column.table()) == null)
        continue;
      if (setter.type().matches("Object|Null")) continue;
      var info = run.tables().get(column.table()).column(column.name());
      info.bases.add(Basis.JDBC);
      info.types.add(
          new TypeFact(
              JAVA_TYPES.getOrDefault(setter.type(), setter.type()), Basis.JDBC, setter.source()));
    }
  }

  // ---- mapper files, annotations, repositories

  private final Set<String> usedMapped = new HashSet<>();

  private void mappedStatements() {
    for (var effect : effects)
      if (effect.kind() == Kind.MAPPED)
        for (var text : effect.text("id")) {
          if (!text.known()) continue;
          String id = text.render();
          for (var item : mappings.mapped.getOrDefault(id, List.of())) {
            usedMapped.add(item.id());
            mapped(item, usage(effect));
          }
          var named = mappings.namedQueries.get(id);
          if (named != null) {
            usedMapped.add("query:" + id);
            query(named, usage(effect));
          }
        }
    // MyBatis: a mapper interface's method runs the statement of the same name.
    for (var type : project.types()) {
      if (!type.isInterface()) continue;
      for (var method : type.node().getMethods())
        for (var item :
            mappings.mapped.getOrDefault(
                type.qualified() + "." + method.getNameAsString(), List.of())) {
          usedMapped.add(item.id());
          mapped(item, usage(method, item.source()));
          mapperValues(item, method);
        }
    }
    for (var annotated : mappings.annotated()) {
      var source = project.source(annotated.method());
      sql(
          TextValue.literal(annotated.sql(), source),
          annotated.entities(),
          usage(annotated.method(), source));
    }
    for (var list : mappings.mapped.entrySet())
      for (var item : list.getValue()) {
        if (!list.getKey().equals(item.id()) || !usedMapped.add(item.id())) continue;
        var usage = new Usage();
        usage.in = item.id();
        usage.resolution = ResolutionStatus.INFERRED;
        usage.notes.add("找不到呼叫這段 SQL 的程式");
        mapped(item, usage);
      }
  }

  /** State values given to a mapper method: {@code #{status}} is its parameter of that name. */
  private void mapperValues(
      MappingReader.Mapped item, com.github.javaparser.ast.body.MethodDeclaration method) {
    var statement = SqlText.parse(item.sql(), false);
    if (!statement.valid() || !statement.verb.matches("UPDATE|INSERT")) return;
    Map<String, List<TextValue>> texts = new LinkedHashMap<>();
    for (var parameter : statement.parameterNames.entrySet())
      for (int i = 0; i < method.getParameters().size(); i++) {
        var declared = method.getParameter(i);
        var annotation = JavaProject.annotation(declared, "Param");
        String name =
            annotation == null
                ? declared.getNameAsString()
                : MappingReader.text(JavaProject.member(annotation, "value"));
        if (parameter.getValue().equals(name))
          texts.put(
              "value" + parameter.getKey(),
              List.of(
                  TextValue.hole(name, i, declared.getTypeAsString(), project.source(declared))));
      }
    var usage = usage(method, item.source());
    List<TableInfo> tables = new ArrayList<>();
    for (var named : statement.tables) tables.add(model.table(named.schema(), named.name()));
    stateWrites(
        new Effect(Kind.MAPPED, texts, Map.of(), method, method, List.of()),
        new Used(statement, tables),
        usage);
  }

  private void mapped(MappingReader.Mapped item, Usage usage) {
    usage.source = item.source();
    usage.via = usage.via.isEmpty() ? item.id() : usage.via + " → " + item.id();
    var used = sql(TextValue.literal(item.sql(), item.source()), false, usage);
    if (used == null) return;
    for (var result : item.results().entrySet()) {
      var column = used.statement().results.get(result.getKey());
      TableInfo table =
          column != null && column.table() >= 0
              ? used.tables().get(column.table())
              : column == null && used.statement().star.size() == 1
                  ? used.tables().get(used.statement().star.iterator().next())
                  : null;
      if (table == null) continue;
      var info = table.column(column == null ? result.getValue()[0] : column.name());
      var source = new SourceLocation(item.source().file(), Integer.parseInt(result.getValue()[3]));
      info.bases.add(Basis.MAPPER);
      info.source(source);
      if (info.property == null) info.property = result.getValue()[2];
      if (!result.getValue()[1].isEmpty())
        info.types.add(new TypeFact(result.getValue()[1], Basis.MAPPER, source));
    }
  }

  /** A named query's text; HQL ones are marked by a leading NUL. */
  private void query(TextValue query, Usage usage) {
    String text = query.render();
    boolean entities = text.startsWith("\u0000");
    var source = query.source();
    usage.source = source;
    sql(TextValue.literal(entities ? text.substring(1) : text, source), entities, usage);
  }

  private void namedQueries() {
    for (var entry : mappings.namedQueries.entrySet()) {
      if (usedMapped.contains("query:" + entry.getKey())) continue;
      var usage = new Usage();
      usage.in = entry.getKey();
      usage.resolution = ResolutionStatus.INFERRED;
      usage.notes.add("找不到呼叫這段 SQL 的程式");
      query(entry.getValue(), usage);
    }
  }

  /** Spring Data repositories: the method's name says what it does to its entity's table. */
  private void repositories() {
    for (var call : calls.typedCalls) {
      if (!(call.type().node() instanceof ClassOrInterfaceDeclaration declaration)
          || !declaration.isInterface()) continue;
      ClassOrInterfaceType repository = null;
      for (var parent : declaration.getExtendedTypes())
        if (parent.getNameAsString().endsWith("Repository")
            && parent.getTypeArguments().isPresent()) repository = parent;
      if (repository == null || repository.getTypeArguments().get().isEmpty()) continue;
      String name = call.call().getNameAsString();
      boolean ownQuery =
          declaration.getMethodsByName(name).stream()
              .anyMatch(
                  m ->
                      m.getAnnotations().stream()
                          .anyMatch(a -> a.getName().getIdentifier().endsWith("Query")));
      if (ownQuery) continue; // its SQL is read where it is written
      var domain = project.type(repository.getTypeArguments().get().get(0), declaration).info();
      var entity = domain == null ? null : mappings.entity(domain.qualified());
      if (entity == null) continue;
      var usage = usage(call.member(), project.source(call.call()));
      usage.via = call.type().name() + "#" + name;
      if (name.matches("(save|insert|persist).*")) {
        usage.access.add("INSERT");
        if (name.startsWith("save")) usage.access.add("UPDATE");
      } else if (name.matches("(delete|remove).*")) usage.access.add("DELETE");
      else if (name.matches("(find|get|read|query|search|stream|count|exists).*"))
        usage.access.add("SELECT");
      else continue;
      // findByLastNameAndCity: the conditions are in the name.
      var by =
          Pattern.compile(
                  "^(?:find|get|read|query|search|stream|count|exists|delete|remove)\\w*?By(.+)$")
              .matcher(name);
      if (by.matches())
        for (String part :
            by.group(1).replaceFirst("OrderBy.*", "").split("And(?=[A-Z])|Or(?=[A-Z])")) {
          String property =
              part.replaceFirst(
                  "(IgnoreCase|IsNotNull|IsNull|NotNull|Containing|Contains|StartingWith|StartsWith|EndingWith|EndsWith|GreaterThanEqual|LessThanEqual|GreaterThan|LessThan|Between|NotLike|Like|NotIn|In|Not|After|Before|True|False)$",
                  "");
          if (property.isEmpty()) continue;
          property = Character.toLowerCase(property.charAt(0)) + property.substring(1);
          String column = entity.columns.get(property);
          if (column != null) usage.filtered.add(column);
        }
      entity.table.usages.add(usage);
    }
  }

  // ---- SQL nothing was seen to run

  /** SQL kept in settings or Spring XML and never matched to the code that runs it. */
  private void settings() {
    for (var list : config.all().values())
      for (var setting : list) {
        if (!SqlText.certain(setting.value()) || calls.used(setting.source())) continue;
        kept(setting.key(), setting.value(), setting.source());
      }
    for (var document : xml.documents) {
      if (document.root().local.matches("mapper|sqlMap|hibernate-mapping")) continue;
      document
          .root()
          .walk(
              element -> {
                var source = new SourceLocation(document.file(), element.line);
                List<String> texts = new ArrayList<>(element.attributes.values());
                texts.add(element.text());
                if (calls.used(source)) return;
                for (String text : texts)
                  if (text.length() > 12 && SqlText.certain(text))
                    kept(
                        element.get("name").isEmpty() ? element.local : element.get("name"),
                        text,
                        source);
              });
    }
  }

  private void kept(String name, String text, SourceLocation source) {
    var usage = new Usage();
    usage.in = name;
    usage.source = source;
    usage.resolution = ResolutionStatus.INFERRED;
    usage.notes.add("這段文字看起來是 SQL，但找不到執行它的程式");
    sql(TextValue.literal(text, source), false, usage);
  }

  /** String literals that are clearly SQL and that no database call was seen to receive. */
  private void remainingLiterals() {
    Set<Node> done = new HashSet<>();
    var flow = new TextFlow(project, config);
    for (var unit : project.units())
      for (var literal : unit.findAll(Expression.class)) {
        if (!(literal instanceof StringLiteralExpr || literal instanceof TextBlockLiteralExpr))
          continue;
        String start =
            literal instanceof StringLiteralExpr s
                ? s.asString()
                : ((TextBlockLiteralExpr) literal).asString();
        if (start.length() < 6 || !SqlText.starts(start)) continue;
        if (calls.used(project.source(literal))) continue;
        if (literal.findAncestor(com.github.javaparser.ast.expr.AnnotationExpr.class).isPresent())
          continue;
        Expression whole = literal;
        while (whole.getParentNode().orElse(null) instanceof BinaryExpr b
            && b.getOperator() == BinaryExpr.Operator.PLUS) whole = b;
        if (!done.add(whole)) continue;
        var member = member(whole);
        for (var text : flow.textOf(whole)) {
          if (!SqlText.certain(text.render())) continue;
          var usage = usage(member == null ? whole : member, project.source(literal));
          usage.resolution = ResolutionStatus.INFERRED;
          usage.notes.add("看起來是 SQL，但找不到執行它的地方");
          sql(text, false, usage);
        }
      }
  }

  private Node member(Node node) {
    var callable = project.callable(node);
    if (callable != null) return callable;
    return node.findAncestor(com.github.javaparser.ast.body.FieldDeclaration.class).orElse(null);
  }

  // ---- connections

  private static final Pattern JNDI =
      Pattern.compile(
          "(?:java:/?(?:comp/env/|jboss/)?(?:datasources/)?)?(?:jdbc/|datasources/)[\\w./$-]+|java:/[\\w-]+(?:DS|Ds)");

  private final Map<String, String> beanSources = new HashMap<>();

  private void dataSources() {
    Map<String, DataSource> found = new TreeMap<>();
    for (var bean : xml.beans) {
      String type = bean.type().substring(bean.type().lastIndexOf('.') + 1);
      if (type.equals("JndiObjectFactoryBean") || type.equals("JndiTemplate")) {
        String name = bean.value("jndiName");
        if (name == null) continue;
        for (var value : config.expand(null, name, bean.source()))
          if (JNDI.matcher(value.value()).matches()
              || bean.id().toLowerCase(Locale.ROOT).contains("datasource")) {
            add(found, jndi(value.value(), bean.source()));
            beanSources.put(bean.id(), jndi(value.value(), bean.source()).name());
          }
      } else if (type.contains("DataSource")
          && !type.matches(".*(Transaction|Proxy|Initializer).*")) {
        String url = bean.value("url", "jdbcUrl", "URL", "driverUrl", "serverName");
        if (url == null) continue;
        for (var value : config.expand(null, url, bean.source())) {
          var source =
              jdbc(
                  bean.id(),
                  value.value(),
                  bean.value("driverClassName", "driverClass"),
                  bean.source());
          add(found, source);
          beanSources.put(bean.id(), source.name());
        }
      }
    }
    for (var document : xml.documents)
      document
          .root()
          .walk(
              e -> {
                var source = new SourceLocation(document.file(), e.line);
                if (e.local.equals("jndi-lookup") && !e.get("jndi-name").isEmpty()) {
                  var item = jndi(e.get("jndi-name"), source);
                  if (JNDI.matcher(e.get("jndi-name")).matches()
                      || e.get("id").toLowerCase(Locale.ROOT).contains("datasource")) {
                    add(found, item);
                    beanSources.put(e.get("id"), item.name());
                  }
                } else if (e.local.equals("resource-ref")
                    && e.child("res-ref-name") != null
                    && (e.child("res-type") == null
                        || e.child("res-type").text().contains("DataSource")))
                  add(found, jndi(e.child("res-ref-name").text(), source));
                else if (e.local.equals("Resource") && e.get("type").contains("DataSource"))
                  add(
                      found,
                      e.get("url").isEmpty()
                          ? jndi(e.get("name"), source)
                          : jdbc(e.get("name"), e.get("url"), e.get("driverClassName"), source));
                else if (e.local.matches("(jta-|non-jta-)?data-?source")
                    && JNDI.matcher(e.text()).matches()) add(found, jndi(e.text(), source));
                else if (e.local.matches("property|set-property")) {
                  String name = e.get("name").isEmpty() ? e.get("property") : e.get("name");
                  String value = e.get("value").isEmpty() ? e.text() : e.get("value");
                  if (value.startsWith("jdbc:") && !e.parent.local.equals("bean"))
                    add(found, jdbc(name, value, null, source));
                  if (name.matches("(hibernate\\.)?connection\\.datasource"))
                    add(found, jndi(value, source));
                }
              });
    for (var list : config.all().values())
      for (var setting : list) {
        if (setting.value().startsWith("jdbc:")) {
          boolean known =
              found.values().stream()
                  .anyMatch(d -> d.target().equals(Secrets.url(setting.value())));
          if (!known) add(found, jdbc(setting.key(), setting.value(), null, setting.source()));
        } else if (setting.key().matches("(?i).*jndi-?name")
            && JNDI.matcher(setting.value()).matches())
          add(found, jndi(setting.value(), setting.source()));
      }
    for (var unit : project.units())
      for (var literal : unit.findAll(StringLiteralExpr.class)) {
        String text = literal.asString();
        if (JNDI.matcher(text).matches()) add(found, jndi(text, project.source(literal)));
        else if (text.startsWith("jdbc:") && text.length() > 10)
          add(found, jdbc("", text, null, project.source(literal)));
      }
    model.dataSources.addAll(found.values());
  }

  private static void add(Map<String, DataSource> found, DataSource source) {
    found.putIfAbsent(source.name() + "\u0000" + source.target(), source);
  }

  private static DataSource jndi(String name, SourceLocation source) {
    String short_ = name.strip().replaceFirst("^java:/?(comp/env/)?", "");
    return new DataSource(short_, "JNDI", "", "", "", source);
  }

  private static DataSource jdbc(String name, String url, String driver, SourceLocation source) {
    String target = Secrets.url(url);
    String product = target.replaceFirst("^jdbc:", "").replaceFirst(":.*", "");
    return new DataSource(
        name == null || name.isEmpty() ? target : name,
        "JDBC",
        target,
        product,
        driver == null ? "" : driver,
        source);
  }

  /** Names each usage's connection when the project has one, or its class is wired to one. */
  private void connect() {
    Set<String> names = new LinkedHashSet<>();
    for (var source : model.dataSources) names.add(source.name());
    if (names.isEmpty()) return;
    String only = names.size() == 1 ? names.iterator().next() : null;
    Map<String, String> byType = new HashMap<>();
    for (var table : model.tables.values())
      for (var usage : table.usages) {
        if (only != null) {
          usage.dataSource = only;
          continue;
        }
        var owner = usage.member == null ? null : project.enclosing(usage.member);
        if (owner != null)
          usage.dataSource =
              byType.computeIfAbsent(owner.qualified(), k -> sourceOf(owner)).isEmpty()
                  ? null
                  : byType.get(owner.qualified());
      }
  }

  private String sourceOf(JavaProject.TypeInfo type) {
    Set<String> names = new LinkedHashSet<>();
    List<JavaProject.TypeInfo> types = new ArrayList<>(List.of(type));
    types.addAll(project.ancestors(type));
    for (var t : types)
      for (var literal : t.node().findAll(StringLiteralExpr.class)) {
        String text = literal.asString();
        if (JNDI.matcher(text).matches()) names.add(jndi(text, null).name());
        else if (beanSources.containsKey(text)) names.add(beanSources.get(text));
      }
    for (var bean : xml.beans)
      if (bean.type().equals(type.qualified()))
        for (var other : xml.connected(bean))
          if (beanSources.containsKey(other.id())) names.add(beanSources.get(other.id()));
    return names.size() == 1 ? names.iterator().next() : "";
  }
}
