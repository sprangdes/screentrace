package io.screentrace.parser.backend;

import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import io.screentrace.core.ApplicationGraph.GraphNode;
import io.screentrace.core.ApplicationGraph.SourceLocation;
import io.screentrace.parser.jsp.JavaSources;
import io.screentrace.scanner.ProjectScanner.ProjectInventory;
import io.screentrace.scanner.SafeProjectFiles;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Java written inside JSP pages. Each page's scriptlets become one method on the lines they stand
 * on, read like any other source and never compiled or run; a page whose scriptlets do not form
 * complete Java gives nothing. JSTL's {@code <sql:query>} is read as well.
 */
final class JspSources {
  /** SQL written in a JSTL tag of a page. */
  record TagSql(String page, String sql, SourceLocation source) {}

  private static final Pattern PART =
      Pattern.compile("(?s)<%--.*?--%>|<%@(.*?)%>|<%!(.*?)%>|<%=(.*?)%>|<%(?![@!=-])(.*?)%>");
  private static final Pattern IMPORT =
      Pattern.compile("(?s)\\bimport\\s*=\\s*[\"']([^\"']+)[\"']");
  private static final Pattern TAG =
      Pattern.compile("(?is)<sql:(query|update)\\b([^>]*?)(/>|>(.*?)</sql:\\1>)");

  private final Map<String, CallableDeclaration<?>> pages = new LinkedHashMap<>();
  final List<TagSql> tags = new ArrayList<>();
  int unreadable;

  static JspSources read(ProjectInventory inventory, JavaProject project) {
    var result = new JspSources();
    List<Path> files = new ArrayList<>(inventory.jspFiles());
    files.addAll(inventory.jspFragmentFiles());
    int number = 0;
    for (Path file : files) {
      String relative = inventory.root().relativize(file).toString().replace('\\', '/');
      if (ConfigFiles.testSource(relative)) continue;
      String text;
      try {
        text =
            SafeProjectFiles.readUtf8Limited(
                inventory.root(), file, SafeProjectFiles.MAX_JSP_FILE_BYTES);
      } catch (Exception ignored) {
        continue; // the JSP parser reports files it cannot read
      }
      result.tags(text, relative);
      if (!text.contains("<%")) continue;
      String java = java(text, "JspPage" + ++number);
      if (java == null) continue;
      try {
        var unit = JavaSources.parse(java);
        project.add(unit, relative);
        unit.findFirst(MethodDeclaration.class, m -> m.getNameAsString().equals("jspPage"))
            .ifPresent(m -> result.pages.put(relative, m));
      } catch (Exception ignored) {
        result.unreadable++; // reported once, with the number of pages
      }
    }
    return result;
  }

  /** The page's own method, for the screen that shows it. */
  List<CallableDeclaration<?>> of(GraphNode screen) {
    String file = screen.source() == null ? "" : screen.source().file();
    String view = screen.attributes().getOrDefault("view", "");
    List<CallableDeclaration<?>> result = new ArrayList<>();
    for (var page : pages.entrySet())
      if (page.getKey().equals(file)
          || (!view.isBlank() && page.getKey().endsWith(view.startsWith("/") ? view : "/" + view)))
        result.add(page.getValue());
    return result;
  }

  private void tags(String text, String file) {
    Matcher matcher = TAG.matcher(text);
    while (matcher.find()) {
      Matcher attribute =
          Pattern.compile("(?is)\\bsql\\s*=\\s*(\"([^\"]*)\"|'([^']*)')").matcher(matcher.group(2));
      String sql =
          attribute.find()
              ? (attribute.group(2) != null ? attribute.group(2) : attribute.group(3))
              : matcher.group(4) == null
                  ? ""
                  : matcher.group(4).replaceAll("(?is)<sql:\\w+[^>]*/?>|</sql:\\w+>", " ");
      int line =
          (int) text.substring(0, matcher.start()).chars().filter(c -> c == '\n').count() + 1;
      if (!sql.isBlank()) tags.add(new TagSql(file, sql, new SourceLocation(file, line)));
    }
  }

  /** The page's Java as one class; every line keeps its number. Null when the page has none. */
  private static String java(String text, String name) {
    StringBuilder imports = new StringBuilder(), members = new StringBuilder();
    // One output line per source line: the scriptlets, or nothing.
    StringBuilder body = new StringBuilder();
    Matcher matcher = PART.matcher(text);
    int at = 0;
    boolean any = false;
    while (matcher.find()) {
      newlines(body, text, at, matcher.start());
      at = matcher.end();
      if (matcher.group(1) != null) {
        Matcher imported = IMPORT.matcher(matcher.group(1));
        while (imported.find())
          for (String type : imported.group(1).split(","))
            if (type.strip().matches("[\\w.*]+"))
              imports.append("import ").append(type.strip()).append("; ");
        newlines(body, text, matcher.start(), matcher.end());
      } else if (matcher.group(2) != null) {
        any = true;
        members.append(matcher.group(2).replaceAll("//[^\\n]*", "").replaceAll("\\s+", " "));
        newlines(body, text, matcher.start(), matcher.end());
      } else if (matcher.group(3) != null) {
        body.append(" jspOut.print(").append(matcher.group(3).strip()).append("); ");
        newlines(body, text, matcher.start(), matcher.end());
        body.append(' ');
      } else if (matcher.group(4) != null) {
        any = true;
        body.append(' ').append(matcher.group(4)).append(' ');
      } else newlines(body, text, matcher.start(), matcher.end());
    }
    if (!any) return null;
    return imports
        + "class "
        + name
        + " { "
        + members
        + " void jspPage(javax.servlet.http.HttpServletRequest request,"
        + " javax.servlet.http.HttpServletResponse response, javax.servlet.http.HttpSession"
        + " session, javax.servlet.ServletContext application, javax.servlet.jsp.JspWriter out,"
        + " javax.servlet.jsp.JspWriter jspOut) throws Exception { "
        + body
        + "\n} }";
  }

  private static void newlines(StringBuilder out, String text, int from, int to) {
    for (int i = from; i < to; i++) if (text.charAt(i) == '\n') out.append('\n');
  }
}
