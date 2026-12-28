package io.screentrace.parser.backend;

import io.screentrace.core.ApplicationGraph.SourceLocation;
import io.screentrace.parser.backend.DatabaseModel.Basis;
import io.screentrace.parser.backend.DatabaseModel.Relation;
import io.screentrace.parser.backend.DatabaseModel.TableInfo;
import io.screentrace.parser.backend.DatabaseModel.TypeFact;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the table definitions in a {@code .sql} or {@code .ddl} file: CREATE TABLE, ALTER TABLE
 * ADD, CREATE VIEW, CREATE SEQUENCE, CREATE PROCEDURE and COMMENT ON. Statements that write rows,
 * alone or in a trigger, are kept aside: only the states they set are looked at later.
 */
final class DdlReader {
  private static final String NAME =
      "((?:[\\w$#]+|\"[^\"]+\"|`[^`]+`|\\[[^\\]]+])(?:\\s*\\.\\s*(?:[\\w$#]+|\"[^\"]+\"|`[^`]+`|\\[[^\\]]+]))*)";
  private static final Pattern TABLE =
      Pattern.compile(
          "(?is)^create\\s+(?:(?:global|local)\\s+)?(?:(?:temporary|temp|unlogged|cached|memory|column|external)\\s+)*"
              + "table\\s+(?:if\\s+not\\s+exists\\s+)?"
              + NAME
              + "\\s*\\((.*)\\)([^)]*)$");
  private static final Pattern OTHER =
      Pattern.compile(
          "(?is)^create\\s+(?:or\\s+replace\\s+)?(?:force\\s+)?(?:materialized\\s+)?(view|sequence|procedure|function|package)\\s+"
              + "(?:body\\s+)?(?:if\\s+not\\s+exists\\s+)?"
              + NAME
              + "(.*)$");
  private static final Pattern ALTER =
      Pattern.compile(
          "(?is)^alter\\s+table\\s+(?:only\\s+)?(?:if\\s+exists\\s+)?" + NAME + "\\s+add\\s+(.*)$");
  private static final Pattern ALTER_COLUMN =
      Pattern.compile(
          "(?is)^alter\\s+table\\s+(?:only\\s+)?(?:if\\s+exists\\s+)?"
              + NAME
              + "\\s+(?:alter|modify)\\s+(?:column\\s+)?\\(?\\s*"
              + "([\\w$#]+|\"[^\"]+\"|`[^`]+`|\\[[^\\]]+])\\s+(.*)$");
  private static final Pattern DEFAULT_FOR =
      Pattern.compile(
          "(?is)^(?:constraint\\s+\\S+\\s+)?default\\s+(.*?)\\s+for\\s+(\\S+)(?:\\s+with\\s+values)?$");
  private static final Pattern DEFAULT =
      Pattern.compile(
          "(?is)\\bdefault\\s+(?:on\\s+null\\s+)?(\\(*\\s*(?:N?'(?:[^']|'')*'|[-+]?[\\w.$]+(?:\\s*\\([^()]*\\))?))");
  private static final Pattern TRIGGER =
      Pattern.compile(
          "(?is)^create\\s+(?:or\\s+(?:replace|alter)\\s+)?(?:definer\\s*=\\s*\\S+\\s+)?trigger\\s+"
              + "(?:if\\s+not\\s+exists\\s+)?"
              + NAME
              + "\\s+(?:before|after|instead\\s+of|for)\\s+((?:insert|update|delete)\\b.*?)\\s+on\\s+"
              + NAME
              + "(.*)$");
  private static final Pattern WRITES =
      Pattern.compile("(?is)\\b(insert\\s+into|update\\s+(?!of\\b|on\\b)[\\w\"`\\[])");
  private static final int MAX_SCRIPT = 100_000;
  private static final int MAX_SCRIPTS = 5_000;
  private static final Pattern COMMENT =
      Pattern.compile("(?is)^comment\\s+on\\s+(table|column)\\s+" + NAME + "\\s+is\\s+N?'(.*)'$");
  private static final Pattern REFERENCES =
      Pattern.compile("(?is)\\breferences\\s+" + NAME + "\\s*(?:\\(([^)]*)\\))?");

  private DdlReader() {}

  static void read(String text, String file, DatabaseModel model) {
    DatabaseModel.Trigger open = null;
    for (var statement : statements(text)) {
      String sql = statement.text();
      Matcher trigger = TRIGGER.matcher(sql);
      if (trigger.matches()) {
        String[] name = name(trigger.group(3));
        var fired =
            new DatabaseModel.Trigger(
                name(trigger.group(1))[1],
                Pattern.compile("(?i)insert|update|delete")
                    .matcher(trigger.group(2))
                    .results()
                    .map(r -> r.group().toUpperCase(Locale.ROOT))
                    .toList(),
                name[0],
                name[1]);
        script(statement, trigger.start(4), fired, file, model);
        // Its body goes on to the END that closes it.
        open = trigger.group(4).matches("(?is).*\\bbegin\\b.*") ? fired : null;
        continue;
      }
      if (open != null) {
        if (sql.matches("(?is)^end\\b(?!\\s+(if|loop|case|while)\\b).*")) open = null;
        else script(statement, 0, open, file, model);
        continue;
      }
      if (sql.matches("(?is)^(insert\\s+into|update)\\b.*")) {
        script(statement, 0, null, file, model);
        continue;
      }
      Matcher matcher = TABLE.matcher(sql);
      if (matcher.matches()) {
        table(matcher, statement, file, model);
        continue;
      }
      matcher = OTHER.matcher(sql);
      if (matcher.matches()) {
        String kind = matcher.group(1).toUpperCase(Locale.ROOT);
        String[] name = name(matcher.group(2));
        if (kind.equals("PACKAGE")) continue; // its procedures are named where they are called
        var object = model.table(name[0], name[1]);
        object.kind = kind.equals("FUNCTION") ? "PROCEDURE" : kind;
        object.bases.add(Basis.DDL);
        object.definitions.add(new SourceLocation(file, statement.line()));
        continue;
      }
      matcher = ALTER.matcher(sql);
      if (matcher.matches()) {
        String[] name = name(matcher.group(1));
        var table = model.table(name[0], name[1]);
        String rest = matcher.group(2).strip();
        if (rest.startsWith("(") && rest.endsWith(")")) rest = rest.substring(1, rest.length() - 1);
        for (var item : items(rest))
          item(
              item.text().replaceFirst("(?i)^(add\\s+)?(column\\s+)?", ""),
              new SourceLocation(file, statement.line() + item.line()),
              table,
              model);
        continue;
      }
      matcher = ALTER_COLUMN.matcher(sql);
      if (matcher.matches()) {
        String[] name = name(matcher.group(1));
        defaults(
            model.table(name[0], name[1]).column(unquoted(matcher.group(2))),
            matcher.group(3),
            new SourceLocation(file, statement.line()));
        continue;
      }
      matcher = COMMENT.matcher(sql);
      if (matcher.matches()) {
        String comment = matcher.group(3).replace("''", "'");
        String target = matcher.group(2);
        if (matcher.group(1).equalsIgnoreCase("table")) {
          String[] name = name(target);
          model.table(name[0], name[1]).comment = comment;
        } else {
          int dot = target.lastIndexOf('.');
          if (dot < 0) continue;
          String[] name = name(target.substring(0, dot));
          model.table(name[0], name[1]).column(unquoted(target.substring(dot + 1))).comment =
              comment;
        }
      }
    }
  }

  private static void script(
      Piece statement, int from, DatabaseModel.Trigger trigger, String file, DatabaseModel model) {
    String text = statement.text();
    if (text.length() > MAX_SCRIPT || model.scripts.size() >= MAX_SCRIPTS) return;
    Matcher write = WRITES.matcher(text);
    if (!write.find(from)) return;
    int line = (int) text.substring(0, write.start()).chars().filter(c -> c == '\n').count();
    model.scripts.add(
        new DatabaseModel.Script(
            text.substring(write.start()),
            trigger,
            new SourceLocation(file, statement.line() + line)));
  }

  /** The DEFAULT of a column definition; one of a secret is not kept. */
  private static void defaults(
      DatabaseModel.ColumnInfo column, String definition, SourceLocation source) {
    String bare = definition.replaceAll("(?is)\\bcomment\\s+'(?:[^']|'')*'", " ");
    Matcher matcher = DEFAULT.matcher(bare);
    if (!matcher.find()) return;
    String value = matcher.group(1).replaceFirst("^[(\\s]+", "").strip();
    if (value.equalsIgnoreCase("null") || value.length() > 80) return;
    boolean text = value.matches("(?s)N?'.*'"), number = value.matches("[-+]?\\d+(\\.\\d+)?");
    if (text) value = value.substring(value.indexOf('\'') + 1, value.length() - 1);
    if (Secrets.named(column.name)) value = Secrets.HIDDEN;
    var found = new DatabaseModel.Default(value.replace("''", "'").strip(), text || number, source);
    if (!column.defaults.contains(found)) column.defaults.add(found);
  }

  private static void table(Matcher matcher, Piece statement, String file, DatabaseModel model) {
    String[] name = name(matcher.group(1));
    var table = model.table(name[0], name[1]);
    table.bases.add(Basis.DDL);
    table.definitions.add(new SourceLocation(file, statement.line()));
    Matcher comment = Pattern.compile("(?is)comment\\s*=?\\s*'([^']*)'").matcher(matcher.group(3));
    if (comment.find()) table.comment = comment.group(1);
    int offset =
        (int)
            statement.text().substring(0, matcher.start(2)).chars().filter(c -> c == '\n').count();
    for (var item : items(matcher.group(2)))
      item(
          item.text(),
          new SourceLocation(file, statement.line() + offset + item.line()),
          table,
          model);
  }

  private static final Pattern COLUMN =
      Pattern.compile("(?is)^([\\w$#]+|\"[^\"]+\"|`[^`]+`|\\[[^\\]]+])\\s+(.+)$");
  private static final Pattern TYPE =
      Pattern.compile(
          "(?is)^((?:double\\s+precision|character\\s+varying|(?:long\\s+)(?:raw|varchar)|national\\s+\\w+(?:\\s+varying)?"
              + "|timestamp(?:\\s*\\(\\d+\\))?\\s+with(?:out)?\\s+(?:local\\s+)?time\\s+zone|[\\w.\"\\[\\]]+)"
              + "(?:\\s*\\([^)]*\\))?(?:\\s+unsigned)?)(.*)$");

  /** One line of a CREATE TABLE: a column, or a key or constraint of the whole table. */
  private static void item(
      String text, SourceLocation source, TableInfo table, DatabaseModel model) {
    String item = text.strip();
    if (item.isEmpty()) return;
    Matcher named = DEFAULT_FOR.matcher(item);
    if (named.matches()) {
      defaults(table.column(unquoted(named.group(2))), "default " + named.group(1), source);
      return;
    }
    String constraint = item.replaceFirst("(?is)^constraint\\s+\\S+\\s+", "");
    Matcher key = Pattern.compile("(?is)^primary\\s+key[^(]*\\(([^)]*)\\).*").matcher(constraint);
    if (key.matches()) {
      for (String column : key.group(1).split(",")) {
        var info = table.column(unquoted(column.strip().split("\\s+")[0]));
        info.key = true;
        info.bases.add(Basis.DDL);
        info.source(source);
        info.inferred = false;
      }
      return;
    }
    Matcher foreign =
        Pattern.compile("(?is)^foreign\\s+key[^(]*\\(([^)]*)\\)\\s*(references.*)")
            .matcher(constraint);
    if (foreign.matches()) {
      reference(foreign.group(2), names(foreign.group(1)), source, table, model);
      return;
    }
    if (constraint.matches(
        "(?is)^(unique|check|index|key|fulltext|spatial|exclude|supplemental|partition|period|like)\\b.*"))
      return;
    Matcher column = COLUMN.matcher(item);
    if (!column.matches()) return;
    Matcher type = TYPE.matcher(column.group(2));
    if (!type.matches()) return;
    var info = table.column(unquoted(column.group(1)));
    info.types.add(
        new TypeFact(
            type.group(1)
                .replaceAll("\\s+", " ")
                .replaceAll("\\s*([(),])\\s*", "$1")
                .toUpperCase(Locale.ROOT),
            Basis.DDL,
            source));
    info.bases.add(Basis.DDL);
    info.source(source);
    info.inferred = false;
    String rest = type.group(2);
    if (rest.matches("(?is).*\\bprimary\\s+key\\b.*")) info.key = true;
    if (rest.matches("(?is).*\\bnot\\s+null\\b.*")) info.nullable = false;
    else if (info.nullable == null && !info.key) info.nullable = true;
    defaults(info, rest, source);
    Matcher comment = Pattern.compile("(?is)\\bcomment\\s+'((?:[^']|'')*)'").matcher(rest);
    if (comment.find()) info.comment = comment.group(1).replace("''", "'");
    if (REFERENCES.matcher(rest).find())
      reference(rest, unquoted(column.group(1)), source, table, model);
  }

  private static void reference(
      String text, String columns, SourceLocation source, TableInfo table, DatabaseModel model) {
    Matcher matcher = REFERENCES.matcher(text);
    if (!matcher.find()) return;
    String[] name = name(matcher.group(1));
    model.table(name[0], name[1]);
    table.relations.add(
        new Relation(
            columns,
            TableInfo.key(name[0], name[1]),
            matcher.group(2) == null ? "" : names(matcher.group(2)),
            Basis.DDL,
            source));
  }

  private static String names(String list) {
    List<String> result = new ArrayList<>();
    for (String name : list.split(",")) result.add(unquoted(name.strip()));
    return String.join(", ", result);
  }

  /** Schema and name of a possibly quoted, possibly qualified name. */
  static String[] name(String text) {
    String[] parts = text.split("\\s*\\.\\s*");
    List<String> schema = new ArrayList<>();
    for (int i = 0; i < parts.length - 1; i++)
      if (!parts[i].isBlank()) schema.add(unquoted(parts[i]));
    return new String[] {String.join(".", schema), unquoted(parts[parts.length - 1])};
  }

  static String unquoted(String name) {
    return name.strip().replaceAll("^[\"`\\[]|[\"`\\]]$", "");
  }

  private record Piece(String text, int line) {}

  /** The statements of a script with their lines; comments become spaces. */
  private static List<Piece> statements(String text) {
    List<Piece> result = new ArrayList<>();
    StringBuilder current = new StringBuilder();
    boolean begun = false;
    int line = 1, start = 1;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c == '-' && i + 1 < text.length() && text.charAt(i + 1) == '-') {
        while (i < text.length() && text.charAt(i) != '\n') i++;
        i--;
        continue;
      }
      if (c == '/' && i + 1 < text.length() && text.charAt(i + 1) == '*') {
        int end = text.indexOf("*/", i + 2);
        for (int j = i; j < (end < 0 ? text.length() : end); j++)
          if (text.charAt(j) == '\n') {
            line++;
            if (begun) current.append('\n');
          }
        i = end < 0 ? text.length() : end + 1;
        continue;
      }
      if (c == ';' || (c == '\n' && separator(text, i + 1))) {
        if (begun) result.add(new Piece(current.toString().strip(), start));
        current.setLength(0);
        begun = false;
        if (c == '\n') {
          line++;
          i++;
          while (i < text.length() && text.charAt(i) != '\n') i++;
          line++;
        }
        continue;
      }
      if (!begun && !Character.isWhitespace(c)) {
        begun = true;
        start = line;
      }
      if (c == '\'') {
        int end = i + 1;
        while (end < text.length() && text.charAt(end) != '\'') end++;
        for (int j = i; j <= Math.min(end, text.length() - 1); j++) {
          if (text.charAt(j) == '\n') line++;
          current.append(text.charAt(j));
        }
        i = end;
        continue;
      }
      if (c == '\n') line++;
      if (begun) current.append(c);
    }
    if (begun) result.add(new Piece(current.toString().strip(), start));
    return result;
  }

  /**
   * A line holding only {@code go} or {@code /} ends a statement in SQL Server and Oracle scripts.
   */
  private static boolean separator(String text, int from) {
    int end = from;
    while (end < text.length() && end < from + 8 && text.charAt(end) != '\n') end++;
    String line = text.substring(Math.min(from, text.length()), end).strip();
    return line.equalsIgnoreCase("go") || line.equals("/");
  }

  /** Splits at commas outside parentheses and quotes; {@code line} counts from the first one. */
  private static List<Piece> items(String text) {
    List<Piece> result = new ArrayList<>();
    int depth = 0, line = 0, from = 0, start = 0;
    boolean quoted = false, begun = false;
    for (int i = 0; i <= text.length(); i++) {
      char c = i < text.length() ? text.charAt(i) : ',';
      if (!begun && !Character.isWhitespace(c)) {
        begun = true;
        start = line;
      }
      if (c == '\n') line++;
      if (c == '\'') quoted = !quoted;
      if (quoted && i < text.length()) continue;
      if (c == '(') depth++;
      if (c == ')') depth--;
      if ((c == ',' && depth == 0) || i == text.length()) {
        result.add(new Piece(text.substring(from, i), start));
        from = i + 1;
        begun = false;
      }
    }
    return result;
  }
}
