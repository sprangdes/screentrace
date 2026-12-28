package io.screentrace.parser.backend;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Reads the tables, columns and joins a SQL text names. It understands the statement's structure
 * (subqueries, aliases, {@code WITH}, {@code MERGE}, old and new join syntax) but no single
 * dialect, and it reports only what is written: a name the program completes at run time is marked
 * dynamic, and a column that several tables could own keeps every candidate.
 */
final class SqlText {
  /** A table the statement names. {@code dynamic}: part of the name is only known at run time. */
  record Table(String schema, String name, String link, boolean dynamic, Set<String> access) {}

  /**
   * A column with the index of its table, or -1 with the tables it could belong to. Roles: READ,
   * WRITE, FILTER, JOIN.
   */
  record Column(int table, String name, String role, List<Integer> candidates) {}

  record Join(int left, String leftColumn, int right, String rightColumn) {}

  /** One read SQL statement. */
  static final class Statement {
    String verb = "";
    final List<Table> tables = new ArrayList<>();
    final Set<Column> columns = new LinkedHashSet<>();
    final Set<Join> joins = new LinkedHashSet<>();

    /** Tables read with {@code *}: which columns come back is not written. */
    final Set<Integer> star = new LinkedHashSet<>();

    final Set<String> sequences = new LinkedHashSet<>();

    /** Column each {@code ?} is compared with or written to, by its position from 1. */
    final Map<Integer, Column> parameters = new LinkedHashMap<>();

    /** The {@code :name} or {@code #{name}} of a parameter that has one, by its position. */
    final Map<Integer, String> parameterNames = new LinkedHashMap<>();

    /** Parameters a column must equal, or be one of, for the row to match. */
    final java.util.Set<Integer> equal = new java.util.TreeSet<>();

    /** Literals written to a column, or compared with it by {@code =}. */
    final Map<Column, String> literals = new LinkedHashMap<>();

    /** Columns an INSERT fills with a column of its query or of a trigger's row, as written. */
    final Map<Column, String> copied = new LinkedHashMap<>();

    /** Names the select list gives its results: result name to column. */
    final Map<String, Column> results = new LinkedHashMap<>();

    /** Holes outside values: a table list, a column list or a condition added at run time. */
    boolean dynamic;

    boolean valid() {
      return !verb.isEmpty() && (!tables.isEmpty() || !sequences.isEmpty());
    }
  }

  private enum Kind {
    WORD,
    QUOTED,
    HOLE,
    STRING,
    NUMBER,
    PARAMETER,
    SYMBOL
  }

  private record Token(Kind kind, String text, boolean dynamic) {
    boolean is(String word) {
      return kind == Kind.WORD && !dynamic && text.equalsIgnoreCase(word);
    }

    boolean symbol(String value) {
      return kind == Kind.SYMBOL && text.equals(value);
    }

    boolean name() {
      return kind == Kind.QUOTED || kind == Kind.WORD;
    }

    String upper() {
      return text.toUpperCase(Locale.ROOT);
    }
  }

  /** A source in a FROM list: its alias and table index, or -1 for a subquery. */
  private record Source(String alias, int table) {}

  private static final class Scope {
    final Scope outer;
    final List<Source> sources = new ArrayList<>();
    boolean opaque; // a source whose columns are unknown: a subquery, a function, a hole

    Scope(Scope outer) {
      this.outer = outer;
    }

    Source find(String alias) {
      for (Scope s = this; s != null; s = s.outer)
        for (var source : s.sources) if (source.alias().equalsIgnoreCase(alias)) return source;
      return null;
    }
  }

  private static Set<String> words(String text) {
    return Set.of(text.split(" "));
  }

  /** Words that are never a column, an alias or a table. */
  private static final Set<String> RESERVED =
      words(
          "SELECT FROM WHERE GROUP BY HAVING ORDER UNION ALL INTERSECT EXCEPT MINUS AND OR NOT IN"
              + " IS NULL LIKE BETWEEN EXISTS CASE WHEN THEN ELSE END AS ON USING JOIN INNER LEFT"
              + " RIGHT FULL OUTER CROSS NATURAL DISTINCT UNIQUE ASC DESC SET VALUES INTO INSERT"
              + " UPDATE DELETE MERGE WITH LIMIT OFFSET FETCH FIRST NEXT ROWS ROW ONLY FOR NOWAIT"
              + " ESCAPE ANY SOME OVER PARTITION CONNECT START PRIOR LEVEL ROWNUM ROWID SYSDATE"
              + " SYSTIMESTAMP CURRENT_DATE CURRENT_TIMESTAMP CURRENT_TIME LOCALTIMESTAMP USER TRUE"
              + " FALSE NULLS LAST TOP PERCENT TIES MATCHED RETURNING DEFAULT INTERVAL SEPARATOR"
              + " COLLATE SIBLINGS NOCYCLE CONNECT_BY_ISLEAF RECURSIVE LATERAL WINDOW RANGE"
              + " UNBOUNDED PRECEDING FOLLOWING CURRENT WITHIN KEEP DENSE_RANK_ OF UR ILIKE SIMILAR"
              + " REGEXP RLIKE BINARY DATE TIME TIMESTAMP GO MEMBER ELEMENTS KEY VALUE_ FETCHED");

  private static final Set<String> FROM_END =
      words(
          "WHERE GROUP HAVING ORDER UNION INTERSECT EXCEPT MINUS LIMIT OFFSET FETCH FOR CONNECT"
              + " START WINDOW RETURNING SET VALUES WHEN");

  private static final Set<String> JOIN_WORDS =
      words("INNER LEFT RIGHT FULL OUTER CROSS NATURAL JOIN LATERAL STRAIGHT_JOIN APPLY");

  private static final Set<String> SET_OPERATORS = words("UNION INTERSECT EXCEPT MINUS");

  /** Units and keywords inside EXTRACT, TRIM and similar calls. */
  private static final Set<String> CALL_WORDS =
      words(
          "YEAR MONTH DAY HOUR MINUTE SECOND QUARTER WEEK DAYS MONTHS YEARS HOURS MINUTES SECONDS"
              + " BOTH LEADING TRAILING VARCHAR VARCHAR2 NVARCHAR NVARCHAR2 CHAR NCHAR NUMBER"
              + " NUMERIC DECIMAL INT INTEGER BIGINT SMALLINT FLOAT DOUBLE PRECISION CLOB SIGNED"
              + " UNSIGNED DATETIME BIT");

  private final List<Token> tokens;
  private final int[] close;
  private final Statement out = new Statement();
  private final Set<String> commonTables = new HashSet<>();
  private final boolean entities;
  private int parameter;
  private final Map<Integer, Integer> parameterAt = new HashMap<>();

  private SqlText(List<Token> tokens, boolean entities) {
    this.tokens = tokens;
    this.entities = entities;
    close = new int[tokens.size()];
    var open = new java.util.ArrayDeque<Integer>();
    for (int i = 0; i < tokens.size(); i++) {
      close[i] = -1;
      if (tokens.get(i).symbol("(")) open.push(i);
      else if (tokens.get(i).symbol(")") && !open.isEmpty()) close[open.pop()] = i;
      if (tokens.get(i).kind() == Kind.PARAMETER && tokens.get(i).text().equals("?"))
        parameterAt.put(i, ++parameter);
      String name =
          at(i).text().replaceAll("^(#\\{?|:)|[#}]$", "").replaceAll("[,:.].*", "").strip();
      if (!name.isEmpty() && !name.equals("?")) out.parameterNames.put(parameter, name);
    }
    while (!open.isEmpty()) close[open.pop()] = tokens.size();
  }

  /** Reads one SQL statement; {@code entities} reads HQL or JPQL, where FROM may come first. */
  static Statement parse(String sql, boolean entities) {
    var reader = new SqlText(tokenize(sql), entities);
    reader.statement(0, reader.tokens.size());
    return reader.out;
  }

  /** The text starts like SQL, whatever follows. */
  static boolean starts(String sql) {
    return sql.stripLeading()
        .matches(
            "(?is)^[({\\s]*(select|insert|update|delete|merge|with|truncate|replace\\s+into|upsert|"
                + "\\?\\s*=\\s*call|call|exec|execute|begin|declare)\\b.*");
  }

  /**
   * Text that is SQL and not an English sentence or a label: the clauses SQL needs, in one letter
   * case, naming something that can be a table.
   */
  static boolean certain(String sql) {
    String text = sql.strip();
    if (text.length() > 100_000) return false;
    if (!text.matches(
        "(?is)^\\(*\\s*(select\\b.+?\\bfrom\\s+[\\w\"\\[`(\uE000].*"
            + "|insert\\s+into\\s+[\\w\"\\[`.\uE000]+.*(\\(|\\bselect\\b).*"
            + "|update\\s+[\\w\"\\[`.\uE000]+(\\s+\\w+)?\\s+set\\s+.*=.*"
            + "|delete\\s+from\\s+[\\w\"\\[`.\uE000]+(\\s+where\\b.*|\\s*)"
            + "|merge\\s+into\\s+.*\\busing\\b.*|truncate\\s+table\\s+\\S+"
            + "|with\\s+\\w+.*\\bas\\s*\\(\\s*select\\b.*"
            + "|\\{\\s*(\\?\\s*=\\s*)?call\\s+.*\\})$")) return false;
    var words =
        java.util.regex.Pattern.compile(
                "(?i)\\b(select|from|insert|into|update|set|delete|where)\\b")
            .matcher(text);
    boolean upper = false, lower = false;
    while (words.find()) {
      String word = words.group();
      if (word.equals(word.toUpperCase(Locale.ROOT))) upper = true;
      else if (word.equals(word.toLowerCase(Locale.ROOT))) lower = true;
      else return false;
    }
    if (upper && lower) return false;
    var parsed = parse(text, false);
    return parsed.valid()
        && parsed.tables.stream()
            .noneMatch(
                t -> t.name().matches("(?i)the|your|this|these|a|an|my|our|list|above|below"));
  }

  // ---- tokens

  private static List<Token> tokenize(String sql) {
    List<Token> result = new ArrayList<>();
    int i = 0, n = sql.length();
    while (i < n) {
      char c = sql.charAt(i);
      if (Character.isWhitespace(c) || c == '\u00A0' || c == '\u3000') {
        i++;
        continue;
      }
      if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
        int end = sql.indexOf('\n', i);
        i = end < 0 ? n : end;
        continue;
      }
      if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
        int end = sql.indexOf("*/", i + 2);
        i = end < 0 ? n : end + 2;
        continue;
      }
      if (c == '\'') {
        int end = i + 1;
        while (end < n) {
          if (sql.charAt(end) == '\'') {
            if (end + 1 < n && sql.charAt(end + 1) == '\'') end++;
            else break;
          }
          end++;
        }
        result.add(new Token(Kind.STRING, sql.substring(i, Math.min(n, end + 1)), false));
        i = end + 1;
        continue;
      }
      if (c == '"' || c == '`' || (c == '[' && bracketName(sql, i))) {
        char stop = c == '[' ? ']' : c;
        int end = sql.indexOf(stop, i + 1);
        if (end < 0) end = n;
        String text = sql.substring(i + 1, end);
        result.add(new Token(Kind.QUOTED, text, text.indexOf(TextValue.OPEN) >= 0));
        i = end + 1;
        continue;
      }
      if (c == '?') {
        result.add(new Token(Kind.PARAMETER, "?", false));
        i++;
        // JPA positional parameters: ?1
        while (i < n && Character.isDigit(sql.charAt(i))) i++;
        continue;
      }
      if (c == ':' && i + 1 < n && Character.isJavaIdentifierStart(sql.charAt(i + 1))) {
        int end = i + 1;
        while (end < n
            && (Character.isJavaIdentifierPart(sql.charAt(end)) || sql.charAt(end) == '.')) end++;
        result.add(new Token(Kind.PARAMETER, sql.substring(i, end), false));
        i = end;
        continue;
      }
      // MyBatis #{name}, iBATIS #name#
      if (c == '#' && i + 1 < n && sql.charAt(i + 1) == '{') {
        int end = sql.indexOf('}', i);
        if (end < 0) end = n - 1;
        result.add(new Token(Kind.PARAMETER, sql.substring(i, end + 1), false));
        i = end + 1;
        continue;
      }
      if (c == '#') {
        var matcher =
            java.util.regex.Pattern.compile("#[\\w.\\[\\]:,]+#").matcher(sql).region(i, n);
        if (matcher.lookingAt()) {
          result.add(new Token(Kind.PARAMETER, matcher.group(), false));
          i = matcher.end();
          continue;
        }
      }
      if (nameStart(sql, i)) {
        int end = i;
        boolean dynamic = false, written = false;
        while (end < n) {
          char d = sql.charAt(end);
          int hole = holeEnd(sql, end);
          if (hole > 0) {
            dynamic = true;
            end = hole;
          } else if (Character.isLetterOrDigit(d) || d == '_' || d == '$' || d == '#') {
            written = true;
            end++;
          } else break;
        }
        String text = sql.substring(i, end);
        if (!written) result.add(new Token(Kind.HOLE, text, true));
        else if (Character.isDigit(text.charAt(0)))
          result.add(new Token(dynamic ? Kind.WORD : Kind.NUMBER, text, dynamic));
        else result.add(new Token(Kind.WORD, text, dynamic));
        i = end;
        continue;
      }
      if (i + 1 < n
          && Set.of("<>", "!=", ">=", "<=", "||", ":=", "->").contains(sql.substring(i, i + 2))) {
        result.add(new Token(Kind.SYMBOL, sql.substring(i, i + 2), false));
        i += 2;
        continue;
      }
      result.add(new Token(Kind.SYMBOL, String.valueOf(c), false));
      i++;
    }
    return result;
  }

  /** {@code [Order Details]} is a name; {@code a[1]} is not. */
  private static boolean bracketName(String sql, int at) {
    return sql.substring(at).matches("(?s)^\\[[\\p{L}_][^\\]\\n]*].*")
        && (at == 0 || !Character.isLetterOrDigit(sql.charAt(at - 1)));
  }

  private static boolean nameStart(String sql, int at) {
    char c = sql.charAt(at);
    return Character.isLetterOrDigit(c) || c == '_' || c == '#' || holeEnd(sql, at) > 0;
  }

  /**
   * The end of a run-time part at the position: a hole, MyBatis {@code ${x}}, iBATIS {@code $x$}.
   */
  private static int holeEnd(String sql, int at) {
    char c = sql.charAt(at);
    if (c == TextValue.OPEN) {
      int end = sql.indexOf(TextValue.CLOSE, at);
      return end < 0 ? -1 : end + 1;
    }
    if (c == '$' && at + 1 < sql.length()) {
      if (sql.charAt(at + 1) == '{') {
        int end = sql.indexOf('}', at);
        return end < 0 ? -1 : end + 1;
      }
      var matcher =
          java.util.regex.Pattern.compile("\\$[A-Za-z][\\w.\\[\\]]*\\$")
              .matcher(sql)
              .region(at, sql.length());
      if (matcher.lookingAt()) return matcher.end();
    }
    return -1;
  }

  // ---- statements

  private Token at(int i) {
    return i >= 0 && i < tokens.size() ? tokens.get(i) : new Token(Kind.SYMBOL, "", false);
  }

  private void statement(int from, int to) {
    int i = from;
    while (i < to && (at(i).symbol("(") || at(i).symbol(";") || at(i).symbol("{"))) i++;
    if (i >= to) return;
    var first = at(i);
    if (first.is("WITH")) {
      i = commonTables(i + 1, to);
      statement(i, to);
      return;
    }
    if (first.symbol("?") || first.kind() == Kind.PARAMETER) {
      // {? = call NAME(?, ?)}
      while (i < to && !at(i).is("CALL")) i++;
      first = at(i);
    }
    if (first.is("SELECT") || (entities && first.is("FROM"))) {
      out.verb = "SELECT";
      query(i, to, null);
    } else if (first.is("INSERT") || first.is("REPLACE") || first.is("UPSERT")) {
      out.verb = "INSERT";
      insert(i + 1, to);
    } else if (first.is("UPDATE")) {
      out.verb = "UPDATE";
      update(i + 1, to);
    } else if (first.is("DELETE")) {
      out.verb = "DELETE";
      delete(i + 1, to);
    } else if (first.is("MERGE")) {
      out.verb = "MERGE";
      merge(i + 1, to);
    } else if (first.is("TRUNCATE")) {
      out.verb = "DELETE";
      if (at(i + 1).is("TABLE")) i++;
      table(i + 1, to, new Scope(null), "DELETE");
    } else if (first.is("CALL") || first.is("EXEC") || first.is("EXECUTE")) {
      out.verb = "CALL";
      procedure(i + 1, to);
    } else if (first.is("BEGIN") || first.is("DECLARE")) {
      // A PL/SQL block: `begin PKG.PROC(?); end;`
      while (i < to && !at(i).is("BEGIN")) i++;
      out.verb = "CALL";
      procedure(i + 1, to);
    }
  }

  private int commonTables(int i, int to) {
    if (at(i).is("RECURSIVE")) i++;
    while (i < to && at(i).name()) {
      commonTables.add(at(i).upper());
      i++;
      if (at(i).symbol("(")) i = close[i] + 1;
      if (at(i).is("AS")) i++;
      if (at(i).symbol("(")) {
        subquery(i, null);
        i = close[i] + 1;
      }
      if (at(i).symbol(",")) i++;
      else break;
    }
    return i;
  }

  private void procedure(int i, int to) {
    var name = chain(i, to);
    if (name == null) return;
    out.tables.add(
        new Table(
            String.join(".", name.names().subList(0, name.names().size() - 1)),
            name.last(),
            "",
            name.dynamic(),
            new LinkedHashSet<>(Set.of("CALL"))));
  }

  /** A query in parentheses, if there is one at the position. */
  private boolean subquery(int open, Scope outer) {
    int inner = open + 1;
    while (at(inner).symbol("(")) inner++;
    int end = Math.min(close[open] < 0 ? tokens.size() : close[open], tokens.size());
    if (at(inner).is("WITH")) {
      int next = commonTables(inner + 1, end);
      query(next, end, outer);
      return true;
    }
    if (!at(inner).is("SELECT") && !(entities && at(inner).is("FROM"))) return false;
    query(open + 1, end, outer);
    return true;
  }

  /** SELECT ... FROM ... and everything after it, with its UNION parts. */
  private void query(int from, int to, Scope outer) {
    int i = from;
    while (at(i).symbol("(") && i < to) {
      // (select ...) union (select ...)
      if (!subquery(i, outer)) return;
      i = close[i] + 1;
      if (!SET_OPERATORS.contains(at(i).upper())) {
        if (i < to) expression(i, to, new Scope(outer), "READ");
        return;
      }
      i++;
      if (at(i).is("ALL")) i++;
    }
    int end = to;
    for (int j = i; j < to; j = next(j))
      if (at(j).kind() == Kind.WORD && SET_OPERATORS.contains(at(j).upper())) {
        end = j;
        int rest = j + 1;
        if (at(rest).is("ALL") || at(rest).is("DISTINCT")) rest++;
        if (rest < to) query(rest, to, outer);
        break;
      }
    var scope = new Scope(outer);
    int list = i;
    if (at(list).is("SELECT")) list++;
    int fromAt = -1;
    for (int j = list; j < end; j = next(j))
      if (at(j).is("FROM")) {
        fromAt = j;
        break;
      }
    int fromEnd = end;
    if (fromAt >= 0) {
      for (int j = fromAt + 1; j < end; j = next(j))
        if (at(j).kind() == Kind.WORD
            && FROM_END.contains(at(j).upper())
            && !(entities && at(j).is("FETCH") && at(j - 1).is("JOIN"))) {
          fromEnd = j;
          break;
        }
      sources(fromAt + 1, fromEnd, scope, "SELECT");
    }
    selectList(list, fromAt < 0 ? end : fromAt, scope);
    if (fromEnd < end) clauses(fromEnd, end, scope);
  }

  private void clauses(int from, int to, Scope scope) {
    String role = "READ";
    int start = from;
    for (int j = from; j < to; j = next(j)) {
      var token = at(j);
      if (token.kind() != Kind.WORD || token.dynamic()) continue;
      String word = token.upper();
      if (!words("WHERE GROUP HAVING ORDER CONNECT START LIMIT OFFSET FETCH FOR WINDOW")
          .contains(word)) continue;
      expression(start, j, scope, role);
      role = word.equals("WHERE") || word.equals("HAVING") ? "FILTER" : "READ";
      start = j + 1;
      if (word.equals("FOR")) return; // FOR UPDATE OF ...
    }
    expression(start, to, scope, role);
  }

  /** The next token at the same depth. */
  private int next(int i) {
    return at(i).symbol("(") ? Math.max(i + 1, Math.min(close[i], tokens.size()) + 1) : i + 1;
  }

  private void selectList(int from, int to, Scope scope) {
    int start = from;
    for (int j = from; j <= to; j = j < to ? next(j) : j + 1) {
      if (j < to && !at(j).symbol(",")) continue;
      if (j > start) selectItem(start, Math.min(j, to), scope);
      start = j + 1;
    }
  }

  private void selectItem(int from, int to, Scope scope) {
    while (from < to && (at(from).is("DISTINCT") || at(from).is("ALL") || at(from).is("TOP"))) {
      if (at(from).is("TOP")) from++;
      from++;
    }
    if (from >= to) return;
    if (at(from).symbol("*")) {
      for (var source : scope.sources) if (source.table() >= 0) out.star.add(source.table());
      return;
    }
    if (at(from).kind() == Kind.HOLE) out.dynamic = true;
    var before = new HashSet<>(out.columns);
    expression(from, to, scope, "READ");
    // The name the result has: the last word, whether it is an alias or the column itself.
    var last = at(to - 1);
    if (last.name() && !last.dynamic() && !RESERVED.contains(last.upper())) {
      var chain = chain(from, to);
      Column column = null;
      if (chain != null
          && (chain.end() == to || at(chain.end()).is("AS") || chain.end() == to - 1)) {
        for (var c : out.columns) if (c.name().equalsIgnoreCase(chain.last())) column = c;
      } else if (to - from > 1) {
        var added = new ArrayList<>(out.columns);
        added.removeAll(before);
        if (added.size() == 1) column = null; // an expression over one column is not that column
      }
      if (column != null) out.results.putIfAbsent(last.upper(), column);
      else
        out.results.putIfAbsent(last.upper(), new Column(-1, last.text(), "EXPRESSION", List.of()));
    }
  }

  /** The FROM list: tables, joins, subqueries. */
  private void sources(int from, int to, Scope scope, String access) {
    List<int[]> conditions = new ArrayList<>();
    int i = from;
    while (i < to) {
      var token = at(i);
      if (token.symbol(",")
          || (token.kind() == Kind.WORD && JOIN_WORDS.contains(token.upper()))
          || (entities && (token.is("FETCH") || token.is("IN")))) {
        i++;
        continue;
      }
      if (token.is("ON")) {
        int end = i + 1;
        while (end < to
            && !at(end).symbol(",")
            && !(at(end).kind() == Kind.WORD
                && JOIN_WORDS.contains(at(end).upper())
                && !at(end + 1).symbol("("))) end = next(end);
        conditions.add(new int[] {i + 1, Math.min(end, to)});
        i = end;
        continue;
      }
      if (token.is("USING") && at(i + 1).symbol("(")) {
        for (int j = i + 2; j < close[i + 1]; j++) if (at(j).name()) shared(at(j).text(), scope);
        i = close[i + 1] + 1;
        continue;
      }
      if (token.symbol("(")) {
        int end = Math.min(close[i], to);
        // A derived table does not see the other sources of its own FROM list.
        if (subquery(i, scope.outer)) {
          i = end + 1;
          if (at(i).is("AS")) i++;
          scope.opaque = true;
          if (i < to && alias(i)) scope.sources.add(new Source(at(i++).text(), -1));
        } else {
          sources(i + 1, end, scope, access);
          i = end + 1;
        }
        continue;
      }
      if (token.kind() == Kind.HOLE) {
        // The whole table name comes from the program, unless it follows a complete source.
        boolean named = i == from || at(i - 1).symbol(",") || at(i - 1).is("JOIN");
        out.dynamic = true;
        scope.opaque = true;
        i = named ? table(i, to, scope, access) : i + 1;
        continue;
      }
      if (token.name()) {
        i = table(i, to, scope, access);
        continue;
      }
      i++;
    }
    for (var condition : conditions) expression(condition[0], condition[1], scope, "JOIN");
  }

  private void shared(String column, Scope scope) {
    List<Integer> tables = new ArrayList<>();
    for (var source : scope.sources) if (source.table() >= 0) tables.add(source.table());
    for (int t : tables) out.columns.add(new Column(t, column, "JOIN", List.of()));
    for (int k = 1; k < tables.size(); k++)
      out.joins.add(new Join(tables.get(0), column, tables.get(k), column));
  }

  private boolean alias(int i) {
    var token = at(i);
    return token.name()
        && !token.dynamic()
        && (token.kind() == Kind.QUOTED
            || (!RESERVED.contains(token.upper())
                && !JOIN_WORDS.contains(token.upper())
                && !FROM_END.contains(token.upper())));
  }

  /** Reads a table name with its alias; returns the position after them. */
  private int table(int i, int to, Scope scope, String access) {
    var name = chain(i, to);
    if (name == null) return i + 1;
    int next = name.end();
    if (at(next).symbol("(") && !access.equals("INSERT")) {
      // A table function: unnest(...), table(...).
      expression(next + 1, Math.min(close[next], to), scope, "READ");
      next = close[next] + 1;
      if (at(next).is("AS")) next++;
      scope.opaque = true;
      if (next < to && alias(next)) scope.sources.add(new Source(at(next++).text(), -1));
      return next;
    }
    String link = "";
    if (at(next).symbol("@") && at(next + 1).name()) {
      link = at(next + 1).text();
      next += 2;
    }
    if (at(next).is("PARTITION") && at(next + 1).symbol("(")) next = close[next + 1] + 1;
    int index;
    String last = name.last();
    boolean association =
        entities && name.names().size() > 1 && scope.find(name.names().get(0)) != null;
    if (name.names().size() == 1 && commonTables.contains(last.toUpperCase(Locale.ROOT))) {
      index = -1;
      scope.opaque = true;
    } else if (last.equalsIgnoreCase("DUAL") || last.startsWith("#") || last.isEmpty()) index = -1;
    else {
      String schema =
          association
              ? "\u0000" + scope.find(name.names().get(0)).table()
              : String.join(
                  ".",
                  name.names().subList(0, name.names().size() - 1).stream()
                      .filter(s -> !s.isEmpty())
                      .toList());
      index = add(schema, last, link, name.dynamic(), access);
    }
    if (at(next).is("AS")) next++;
    String alias = last;
    if (next < to && alias(next) && !(access.equals("INSERT") && at(next).is("SELECT")))
      alias = at(next++).text();
    scope.sources.add(new Source(alias, index));
    if (!alias.equals(last)) scope.sources.add(new Source(last, index));
    // SQL Server hints: WITH (NOLOCK)
    if (at(next).is("WITH") && at(next + 1).symbol("(")) next = close[next + 1] + 1;
    else if (at(next).symbol("(") && at(next + 1).text().matches("(?i)nolock|readpast|updlock"))
      next = close[next] + 1;
    return next;
  }

  private int add(String schema, String name, String link, boolean dynamic, String access) {
    for (int i = 0; i < out.tables.size(); i++) {
      var t = out.tables.get(i);
      if (t.name().equalsIgnoreCase(name) && t.schema().equalsIgnoreCase(schema)) {
        t.access().add(access);
        return i;
      }
    }
    out.tables.add(new Table(schema, name, link, dynamic, new LinkedHashSet<>(Set.of(access))));
    return out.tables.size() - 1;
  }

  private void insert(int i, int to) {
    if (at(i).is("INTO")) i++;
    var scope = new Scope(null);
    i = table(i, to, scope, "INSERT");
    int target = scope.sources.isEmpty() ? -1 : scope.sources.get(0).table();
    List<Column> columns = new ArrayList<>();
    if (at(i).symbol("(") && !at(i + 1).is("SELECT")) {
      for (int j = i + 1; j < Math.min(close[i], to); j++) {
        if (at(j).kind() == Kind.HOLE) out.dynamic = true;
        if (at(j).name() && !at(j).dynamic() && target >= 0) {
          var column = new Column(target, at(j).text(), "WRITE", List.of());
          columns.add(column);
          out.columns.add(column);
        }
      }
      i = close[i] + 1;
    }
    if (at(i).is("VALUES") || at(i).is("VALUE")) {
      int open = i + 1;
      if (!at(open).symbol("(")) return;
      int item = 0;
      int end = Math.min(close[open], to);
      for (int j = open + 1; j < end; j = next(j)) {
        if (at(j).symbol(",")) item++;
        else if (parameterAt.containsKey(j) && item < columns.size())
          out.parameters.put(parameterAt.get(j), columns.get(item));
        else if (literal(j) && item < columns.size())
          out.literals.put(columns.get(item), unquoted(j));
        else if (at(j).symbol("(") && item < columns.size()) {
          // to_date(?, 'YYYY/MM/DD') still writes the column at this position.
          for (int k = j; k < Math.min(close[j], to); k++)
            if (parameterAt.containsKey(k))
              out.parameters.put(parameterAt.get(k), columns.get(item));
          subquery(j, null);
        } else if (!sequence(j) && item < columns.size()) copied(j, end, columns.get(item));
      }
      return;
    }
    if (at(i).is("SELECT")) selected(i + 1, to, columns);
    if (i < to) statementPart(i, to);
  }

  /** What each item of {@code INSERT INTO t (...) SELECT ...} gives the column at its place. */
  private void selected(int from, int to, List<Column> columns) {
    int item = 0;
    for (int j = from; j < to && !at(j).is("FROM") && item < columns.size(); j = next(j)) {
      boolean first = j == from || at(j - 1).symbol(",");
      int after = next(j);
      boolean alone =
          after >= to || at(after).symbol(",") || at(after).is("FROM") || at(after).is("AS");
      if (at(j).symbol(",")) item++;
      else if (first && alone && parameterAt.containsKey(j))
        out.parameters.put(parameterAt.get(j), columns.get(item));
      else if (first && alone && literal(j)) out.literals.put(columns.get(item), unquoted(j));
      else if (first) copied(j, to, columns.get(item));
    }
  }

  private void copied(int i, int to, Column column) {
    int from = at(i).symbol(":") ? i + 1 : i;
    if (!at(from).name() || at(from).dynamic()) return;
    var chain = chain(from, to);
    if (chain == null || at(chain.end()).symbol("(")) return;
    var end = at(chain.end());
    if (chain.end() < to && !end.symbol(",") && !end.symbol(")") && !end.is("FROM")) return;
    out.copied.putIfAbsent(column, String.join(".", chain.names()));
  }

  /** A query that follows INSERT INTO. */
  private void statementPart(int i, int to) {
    if (at(i).is("WITH")) i = commonTables(i + 1, to);
    if (at(i).is("SELECT") || at(i).symbol("(")) query(i, to, null);
  }

  private void update(int i, int to) {
    var scope = new Scope(null);
    int set = i;
    while (set < to && !at(set).is("SET")) set = next(set);
    sources(i, set, scope, "UPDATE");
    int end = to, from = -1;
    for (int j = set + 1; j < to; j = next(j)) {
      if (at(j).is("FROM") && from < 0) from = j;
      if (at(j).is("WHERE")) {
        end = j;
        break;
      }
    }
    if (from >= 0) sources(from + 1, end, scope, "SELECT");
    int target = scope.sources.isEmpty() ? -1 : scope.sources.get(0).table();
    assignments(set + 1, from >= 0 ? from : end, scope, target);
    if (end < to) clauses(end, to, scope);
  }

  private void assignments(int from, int to, Scope scope, int target) {
    int i = from;
    while (i < to) {
      if (at(i).symbol(",")) {
        i++;
        continue;
      }
      List<Column> written = new ArrayList<>();
      if (at(i).symbol("(")) {
        for (int j = i + 1; j < close[i] && j < to; j++)
          if (at(j).name() && target >= 0)
            written.add(new Column(target, at(j).text(), "WRITE", List.of()));
        i = close[i] + 1;
      } else {
        var chain = chain(i, to);
        if (chain == null) {
          if (at(i).kind() == Kind.HOLE) out.dynamic = true;
          i++;
          continue;
        }
        int table = target;
        if (chain.names().size() > 1) {
          var source = scope.find(chain.names().get(chain.names().size() - 2));
          if (source != null) table = source.table();
        }
        if (table >= 0 && !chain.dynamic())
          written.add(new Column(table, chain.last(), "WRITE", List.of()));
        i = chain.end();
      }
      out.columns.addAll(written);
      int end = i;
      while (end < to && !at(end).symbol(",")) end = next(end);
      if (written.size() == 1 && end == i + 2 && literal(i + 1))
        out.literals.put(written.get(0), unquoted(i + 1));
      if (written.size() == 1)
        for (int j = i; j < end; j++)
          if (parameterAt.containsKey(j)) out.parameters.put(parameterAt.get(j), written.get(0));
      expression(i, end, scope, "READ");
      i = end;
    }
  }

  private void delete(int i, int to) {
    var scope = new Scope(null);
    int from = -1, where = to;
    for (int j = i; j < to; j = next(j)) {
      if (at(j).is("FROM") && from < 0) from = j;
      if (at(j).is("WHERE")) {
        where = j;
        break;
      }
    }
    if (from > i) {
      // DELETE a FROM table_a a JOIN ...
      sources(from + 1, where, scope, "SELECT");
      var source = scope.find(at(i).text());
      if (source != null && source.table() >= 0) {
        var access = out.tables.get(source.table()).access();
        access.clear();
        access.add("DELETE");
      }
    } else table(from < 0 ? i : from + 1, where, scope, "DELETE");
    if (where < to) clauses(where, to, scope);
  }

  private void merge(int i, int to) {
    if (at(i).is("INTO")) i++;
    var scope = new Scope(null);
    i = table(i, to, scope, "MERGE");
    int target = scope.sources.isEmpty() ? -1 : scope.sources.get(0).table();
    if (at(i).is("USING")) {
      int on = i + 1;
      while (on < to && !at(on).is("ON")) on = next(on);
      sources(i + 1, on, scope, "SELECT");
      i = on + 1;
    }
    int when = i;
    while (when < to && !at(when).is("WHEN")) when = next(when);
    expression(i, when, scope, "JOIN");
    for (int j = when; j < to; j = next(j)) {
      if (at(j).is("UPDATE") && at(j + 1).is("SET")) {
        int end = j + 2;
        while (end < to && !at(end).is("WHEN") && !at(end).is("WHERE")) end = next(end);
        assignments(j + 2, end, scope, target);
        if (target >= 0) out.tables.get(target).access().add("UPDATE");
      }
      if (at(j).is("INSERT")) {
        List<Column> columns = new ArrayList<>();
        int k = j + 1;
        if (at(k).symbol("(")) {
          for (int c = k + 1; c < close[k] && c < to; c++) {
            if (!at(c).name() || at(c + 1).symbol(".") || target < 0) continue;
            columns.add(new Column(target, at(c).text(), "WRITE", List.of()));
          }
          out.columns.addAll(columns);
          k = close[k] + 1;
        }
        if (at(k).is("VALUES") && at(k + 1).symbol("("))
          expression(k + 2, Math.min(close[k + 1], to), scope, "READ");
        if (target >= 0) out.tables.get(target).access().add("INSERT");
      }
    }
  }

  // ---- expressions

  private record Chain(List<String> names, int end, boolean dynamic) {
    String last() {
      return names.get(names.size() - 1);
    }
  }

  /** {@code a.b.c} at the position, or null when no name starts there. */
  private Chain chain(int i, int to) {
    if (i >= to || !(at(i).name() || at(i).kind() == Kind.HOLE)) return null;
    List<String> names = new ArrayList<>(List.of(at(i).text()));
    boolean dynamic = at(i).dynamic();
    int next = i + 1;
    while (next + 1 < to + 1 && at(next).symbol(".")) {
      if (at(next + 1).symbol(".")) {
        // SQL Server: database..table
        names.add("");
        next++;
        continue;
      }
      if (!at(next + 1).name() && at(next + 1).kind() != Kind.HOLE) break;
      names.add(at(next + 1).text());
      dynamic |= at(next + 1).dynamic();
      next += 2;
    }
    return new Chain(names, next, dynamic);
  }

  private boolean literal(int i) {
    var token = at(i);
    return (token.kind() == Kind.STRING || token.kind() == Kind.NUMBER)
        && token.text().indexOf(TextValue.OPEN) < 0;
  }

  private String unquoted(int i) {
    return at(i).text().replaceAll("^'|'$", "").replace("''", "'");
  }

  private boolean sequence(int i) {
    if (i > 0 && at(i - 1).symbol(".")) return false; // the middle of a longer name
    var chain = chain(i, tokens.size());
    if (chain == null || chain.names().size() < 2 || !chain.last().matches("(?i)nextval|currval"))
      return false;
    out.sequences.add(String.join(".", chain.names().subList(0, chain.names().size() - 1)));
    return true;
  }

  /** {@code = ?} or one of {@code IN (?, ?)}. */
  private boolean equal(int i) {
    if (at(i - 1).symbol("=")) return true;
    int j = i - 1;
    while (j > 0 && (at(j).symbol(",") || at(j).kind() == Kind.PARAMETER)) j--;
    return j > 1 && at(j).symbol("(") && at(j - 1).is("IN") && !at(j - 2).is("NOT");
  }

  private void expression(int from, int to, Scope scope, String role) {
    Column previous = null; // the column on the left of the operator being read
    boolean between = false;
    boolean operand = false; // the last token ended a value, so a name now is an alias
    for (int i = from; i < to; i++) {
      var token = at(i);
      if (token.symbol("(")) {
        if (subquery(i, scope)) {
          i = Math.min(close[i], to);
          operand = true;
          continue;
        }
        operand = false;
        continue;
      }
      if (token.symbol(")")) {
        // Oracle's old outer join mark: a.id = b.id (+)
        operand = true;
        continue;
      }
      if (token.kind() == Kind.PARAMETER || token.kind() == Kind.HOLE) {
        if (previous != null && parameterAt.containsKey(i))
          out.parameters.putIfAbsent(parameterAt.get(i), previous);
        if (previous != null && parameterAt.containsKey(i) && equal(i))
          out.equal.add(parameterAt.get(i));
        if (token.kind() == Kind.HOLE && !value(i)) out.dynamic = true;
        operand = token.kind() == Kind.PARAMETER;
        continue;
      }
      if (token.kind() == Kind.STRING || token.kind() == Kind.NUMBER) {
        if (previous != null && literal(i) && at(i - 1).symbol("="))
          out.literals.putIfAbsent(previous, unquoted(i));
        operand = true;
        continue;
      }
      if (token.kind() == Kind.SYMBOL) {
        operand = false;
        continue;
      }
      if (token.kind() == Kind.WORD
          && !token.dynamic()
          && RESERVED.contains(token.upper())
          && !at(i + 1).symbol(".")) {
        if (token.is("BETWEEN")) between = true;
        else if (token.is("AND") && between) between = false;
        else if (token.is("AND") || token.is("OR") || token.is("WHEN") || token.is("THEN"))
          previous = null;
        if (token.is("AS")) {
          i++; // an alias or a type name
          operand = true;
          continue;
        }
        operand =
            token.is("END")
                || token.is("NULL")
                || token.upper().matches("SYSDATE|ROWNUM|LEVEL|USER");
        continue;
      }
      var chain = chain(i, to);
      if (chain == null) continue;
      int last = chain.end() - 1;
      if (sequence(i)) {
        i = last;
        operand = true;
        continue;
      }
      if (at(chain.end()).symbol("(") && chain.end() < to) {
        // A function; Oracle's `COL (+)` is a column.
        boolean outerJoin = at(chain.end() + 1).symbol("+") && at(chain.end() + 2).symbol(")");
        if (!outerJoin) {
          i = last;
          operand = false;
          continue;
        }
      }
      if (operand
          || (chain.names().size() == 1
              && token.kind() == Kind.WORD
              && CALL_WORDS.contains(token.upper())
              && (at(i - 1).symbol("(") || at(i + 1).is("FROM") || at(i - 1).is("AS")))) {
        i = last;
        operand = true;
        continue;
      }
      if (chain.dynamic()) {
        out.dynamic = true;
        i = last;
        operand = true;
        previous = null;
        continue;
      }
      if (at(chain.end()).symbol(".") && at(chain.end() + 1).symbol("*")) {
        var source = scope.find(chain.last());
        if (source != null && source.table() >= 0) out.star.add(source.table());
        i = chain.end() + 1;
        operand = true;
        continue;
      }
      Column column = column(chain, scope, role);
      if (column != null) {
        out.columns.add(column);
        int equals = previousOperator(i, from);
        if (previous != null
            && equals >= 0
            && previous.table() >= 0
            && column.table() >= 0
            && previous.table() != column.table())
          out.joins.add(new Join(previous.table(), previous.name(), column.table(), column.name()));
        previous = column;
      }
      i = last;
      operand = true;
    }
  }

  /** The position of an equals sign right before the token (over an outer join mark), or -1. */
  private int previousOperator(int i, int from) {
    int j = i - 1;
    if (j > from && at(j).symbol("=")) return j;
    return -1;
  }

  /** A hole that stands for a value: after an operator, a comma, a parenthesis or a keyword. */
  private boolean value(int i) {
    var before = at(i - 1);
    return before.kind() == Kind.SYMBOL && !before.symbol(")")
        || before.is("LIKE")
        || before.is("BETWEEN")
        || before.is("AND") && at(i - 2).kind() != Kind.WORD
        || before.is("THEN")
        || before.is("ELSE")
        || before.is("LIMIT")
        || before.is("OFFSET")
        || before.is("TOP")
        || before.is("FIRST");
  }

  private Column column(Chain chain, Scope scope, String role) {
    String name = chain.last();
    if (chain.names().size() > 1) {
      String qualifier = chain.names().get(chain.names().size() - 2);
      var source = scope.find(qualifier);
      // HQL: o.address.city names the property address of o.
      if (entities && (source == null || chain.names().size() > 2)) {
        var root = scope.find(chain.names().get(0));
        if (root != null && root.table() >= 0)
          return new Column(root.table(), chain.names().get(1), role, List.of());
      }
      if (source == null) return null; // an outer query the text does not show
      return source.table() < 0 ? null : new Column(source.table(), name, role, List.of());
    }
    if (entities && scope.find(name) != null) return null; // `select o from Owner o`
    // An unqualified column belongs to the only table in the FROM list; otherwise it could be any.
    List<Integer> tables = new ArrayList<>();
    for (var source : scope.sources)
      if (source.table() >= 0 && !tables.contains(source.table())) tables.add(source.table());
    if (tables.size() == 1 && !scope.opaque && scope.outer == null)
      return new Column(tables.get(0), name, role, List.of());
    for (Scope s = scope.outer; s != null; s = s.outer)
      for (var source : s.sources)
        if (source.table() >= 0 && !tables.contains(source.table())) tables.add(source.table());
    return tables.isEmpty() ? null : new Column(-1, name, role, List.copyOf(tables));
  }

  // ---- text for people

  /**
   * The statement on one line with literal values hidden: a string longer than three characters or
   * a number longer than four digits could be somebody's data.
   */
  static String shown(TextValue text, int limit) {
    String sql =
        text.fill(
            text.render()
                .replaceAll("(?s)/\\*.*?\\*/", " ")
                .replaceAll("'(?:[^'\uE000]|''){4,}'", "'…'")
                .replaceAll("(?<![\\w.])\\d{5,}(?![\\w.])", "…"));
    sql = sql.replaceAll("\\s+", " ").trim();
    return sql.length() > limit ? sql.substring(0, limit) + "…" : sql;
  }
}
