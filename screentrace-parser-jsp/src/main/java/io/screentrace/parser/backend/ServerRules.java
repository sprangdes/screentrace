package io.screentrace.parser.backend;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.EnumConstantDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.stmt.BlockStmt;
import com.github.javaparser.ast.stmt.CatchClause;
import com.github.javaparser.ast.stmt.IfStmt;
import com.github.javaparser.ast.stmt.ReturnStmt;
import com.github.javaparser.ast.stmt.Statement;
import com.github.javaparser.ast.stmt.SwitchEntry;
import com.github.javaparser.ast.stmt.SwitchStmt;
import com.github.javaparser.ast.stmt.ThrowStmt;
import io.screentrace.core.ApplicationGraph.SourceLocation;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The checks and access rules server code states itself (ADR 0202): under which condition a method
 * refuses to go on, with the message it gives, and which roles its annotations, its code and the
 * security configuration ask for. Conditions are shown as written; nothing is evaluated.
 */
final class ServerRules {
  /** A row found inside a member; whoever reaches the member is subject to it. */
  record Found(Node member, Map<String, Object> json) {}

  /** A rule for URLs, in the order the configuration lists them. */
  record UrlRule(Pattern path, String method, Map<String, Object> json) {}

  private static final int MAX_CONDITIONS = 4;
  private static final Pattern MATCHER =
      Pattern.compile(
          "antMatchers|mvcMatchers|requestMatchers|regexMatchers|antMatcher|anyRequest|"
              + "securityMatcher|pathMatchers");
  private static final Pattern GRANT =
      Pattern.compile(
          "hasRole|hasAnyRole|hasAuthority|hasAnyAuthority|hasAnyRoles|access|permitAll|denyAll|"
              + "authenticated|fullyAuthenticated|anonymous|rememberMe|hasIpAddress");

  final List<Found> checks = new ArrayList<>();
  final List<Found> access = new ArrayList<>();
  final List<UrlRule> urls = new ArrayList<>();
  private final JavaProject project;
  private final TextFlow flow;
  private final MessageFiles messages;

  private ServerRules(JavaProject project, TextFlow flow, MessageFiles messages) {
    this.project = project;
    this.flow = flow;
    this.messages = messages;
  }

  static ServerRules read(JavaProject project, TextFlow flow, MessageFiles messages, XmlFiles xml) {
    var rules = new ServerRules(project, flow, messages);
    for (var document : xml.documents) rules.configured(document);
    for (var unit : project.units()) {
      for (var thrown : unit.findAll(ThrowStmt.class)) rules.thrown(thrown);
      for (var call : unit.findAll(MethodCallExpr.class)) rules.call(call);
      for (var returned : unit.findAll(ReturnStmt.class)) rules.returned(returned);
    }
    for (var type : project.types()) rules.annotated(type);
    rules.javaUrls();
    return rules;
  }

  // ---- checks

  private void thrown(ThrowStmt statement) {
    if (!(statement.getExpression() instanceof ObjectCreationExpr exception)) return;
    var conditions = conditions(statement);
    if (conditions == null) return;
    check(statement, "THROW", conditions, exception.getType().getNameAsString(), null, exception);
  }

  private void call(MethodCallExpr call) {
    String name = call.getNameAsString();
    var arguments = call.getArguments();
    if (name.equals("orElseThrow") && arguments.size() == 1 && call.getScope().isPresent()) {
      var created = arguments.get(0).findFirst(ObjectCreationExpr.class);
      if (created.isEmpty() || !(arguments.get(0) instanceof LambdaExpr)) return;
      List<String> conditions = new ArrayList<>(List.of("沒有 " + text(call.getScope().get())));
      check(
          call,
          "THROW",
          conditions,
          created.get().getType().getNameAsString(),
          null,
          created.get());
      return;
    }
    if (name.matches("isUserInRole|hasRole|hasAnyRole|hasAuthority|hasAnyAuthority")
        && !arguments.isEmpty()
        && !GRANT.matcher(before(call)).matches()
        && !MATCHER.matcher(before(call)).matches()) {
      Map<String, Object> row = new LinkedHashMap<>();
      row.put("basis", "CODE");
      row.put("rule", text(call));
      add(access, call, row);
      return;
    }
    Expression field = null;
    if (name.equals("rejectValue") && arguments.size() >= 2) field = arguments.get(0);
    else if (name.equals("add")
        && arguments.size() == 2
        && arguments.get(1) instanceof ObjectCreationExpr message
        && message.getType().getNameAsString().matches("ActionMessage|ActionError"))
      field = arguments.get(0);
    else if (name.equals("addFieldError") && arguments.size() == 2) field = arguments.get(0);
    else if (name.equals("addError")
        && arguments.size() == 1
        && arguments.get(0) instanceof ObjectCreationExpr error
        && error.getType().getNameAsString().matches("FieldError|ObjectError")) {
      if (error.getArguments().size() < 2) return;
      if (error.getType().getNameAsString().equals("FieldError")) field = error.getArgument(1);
    } else if (!(name.equals("reject") && !arguments.isEmpty()
        || name.equals("addActionError") && arguments.size() == 1)) return;
    // Spring's own Validator classes are already validation rules with their fields.
    var conditions = conditions(call);
    if (conditions == null) return;
    check(call, "REJECT", conditions, null, field, call);
  }

  /** {@code if (…) return "請輸入…";}: a method that answers with what is wrong. */
  private void returned(ReturnStmt statement) {
    var value = statement.getExpression().orElse(null);
    if (value == null || !value.isStringLiteralExpr()) return;
    if (!value.asStringLiteralExpr().asString().matches("(?s).*\\p{IsHan}.*")) return;
    var conditions = conditions(statement);
    if (conditions == null || conditions.isEmpty()) return;
    check(statement, "RETURN", conditions, null, null, value);
  }

  private void check(
      Node at,
      String kind,
      List<String> conditions,
      String type,
      Expression field,
      Expression said) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("kind", kind);
    if (!conditions.isEmpty()) row.put("when", conditions);
    if (type != null) row.put("type", type);
    if (field != null)
      row.put(
          "field",
          field.isStringLiteralExpr() ? field.asStringLiteralExpr().asString() : text(field));
    var message = message(said, field);
    if (message != null) {
      row.put("message", message.text());
      if (message.source() != null) row.put("messageSource", place(message.source()));
    } else {
      String key = key(said, field);
      if (key != null) row.put("messageKey", key);
    }
    add(checks, at, row);
  }

  private void add(List<Found> list, Node at, Map<String, Object> row) {
    var member = project.callable(at);
    if (member == null) return;
    row.put("in", project.label(member));
    row.put("source", place(project.source(at)));
    list.add(new Found(member, row));
  }

  /**
   * What must hold for control to get here, the outermost first: the conditions around the
   * statement and the ones an earlier {@code if} left the method on. Null inside a catch clause,
   * where only an error is passed on.
   */
  private static List<String> conditions(Node at) {
    List<String> result = new ArrayList<>();
    Node inner = at;
    for (Node n = at.getParentNode().orElse(null); n != null; n = n.getParentNode().orElse(null)) {
      if (n instanceof CatchClause) return null;
      if (n instanceof com.github.javaparser.ast.body.CallableDeclaration<?>) break;
      if (n instanceof IfStmt branch && inner != branch.getCondition())
        result.add(
            0,
            inner == branch.getThenStmt()
                ? text(branch.getCondition())
                : not(branch.getCondition()));
      if (n instanceof SwitchEntry entry
          && entry.getParentNode().orElse(null) instanceof SwitchStmt chosen)
        result.add(
            0,
            text(chosen.getSelector())
                + (entry.getLabels().isEmpty()
                    ? " 不是列出的值"
                    : " = "
                        + String.join(
                            " / ", entry.getLabels().stream().map(ServerRules::text).toList())));
      if (n instanceof BlockStmt block) {
        List<String> earlier = new ArrayList<>();
        for (Statement statement : block.getStatements()) {
          if (statement == inner) break;
          if (statement instanceof IfStmt guard
              && guard.getElseStmt().isEmpty()
              && (inner instanceof ThrowStmt || inner instanceof ReturnStmt)
              && inner == at
              && leaves(guard.getThenStmt())) earlier.add(not(guard.getCondition()));
        }
        result.addAll(0, earlier);
      }
      inner = n;
    }
    // The conditions nearest to the check say the most.
    return result.size() > MAX_CONDITIONS
        ? new ArrayList<>(result.subList(result.size() - MAX_CONDITIONS, result.size()))
        : result;
  }

  private static boolean leaves(Statement statement) {
    if (statement instanceof BlockStmt block)
      return !block.getStatements().isEmpty()
          && leaves(block.getStatement(block.getStatements().size() - 1));
    return statement.isReturnStmt()
        || statement.isThrowStmt()
        || statement.isContinueStmt()
        || statement.isBreakStmt();
  }

  private static String not(Expression condition) {
    String text = text(condition);
    return condition.isMethodCallExpr() || condition.isNameExpr() || condition.isFieldAccessExpr()
        ? "!" + text
        : "!(" + text + ")";
  }

  /** The expression on one line, without comments. */
  static String text(Expression expression) {
    var copy = expression.clone();
    for (var comment : copy.getAllContainedComments()) comment.remove();
    copy.removeComment();
    return copy.toString().replaceAll("\\s+", " ");
  }

  /** The text people see: written in the call, or in the message file under its key. */
  private MessageFiles.Message message(Expression said, Expression field) {
    MessageFiles.Message byKey = null, written = null;
    for (var argument : arguments(said)) {
      if (argument == field) continue;
      if (argument instanceof ObjectCreationExpr nested) {
        var inner = message(nested, null);
        if (inner != null) return inner;
        continue;
      }
      var constant = constant(argument);
      if (constant != null) return constant;
      for (var value : flow.textOf(argument)) {
        if (value.nothingWritten()) continue;
        String text = value.readable().strip();
        if (value.known() && messages.get(text) != null) {
          if (byKey == null) byKey = messages.get(text);
        } else if (written == null && text.matches("(?s).*(\\p{IsHan}|\\s).*"))
          written = new MessageFiles.Message(text.replaceAll("\\s+", " "), value.source());
      }
    }
    return byKey != null ? byKey : written;
  }

  private String key(Expression said, Expression field) {
    for (var argument : arguments(said)) {
      if (argument == field) continue;
      if (argument instanceof ObjectCreationExpr nested) return key(nested, null);
      for (var value : flow.textOf(argument))
        if (value.known() && !value.render().isBlank()) return value.render().strip();
      if (argument.isFieldAccessExpr() || argument.isNameExpr()) {
        String name = argument.toString();
        if (name.matches("(?:\\w+\\.)*[A-Z][A-Z0-9_]+")) return name;
      }
    }
    return null;
  }

  private static List<Expression> arguments(Expression said) {
    if (said instanceof ObjectCreationExpr created) return created.getArguments();
    if (said instanceof MethodCallExpr call) return call.getArguments();
    return List.of(said);
  }

  /** {@code ErrorCode.NOT_PAID}, an enum constant built with its message. */
  private MessageFiles.Message constant(Expression argument) {
    if (!(argument instanceof FieldAccessExpr access)) return null;
    var type = project.holder(access.getScope(), 0);
    if (type == null
        || !(type.node() instanceof com.github.javaparser.ast.body.EnumDeclaration values))
      return null;
    for (EnumConstantDeclaration entry : values.getEntries())
      if (entry.getNameAsString().equals(access.getNameAsString()))
        for (var value : entry.getArguments())
          if (value.isStringLiteralExpr()) {
            String text = value.asStringLiteralExpr().asString();
            if (messages.get(text) != null) return messages.get(text);
            if (text.matches("(?s).*(\\p{IsHan}|\\s).*"))
              return new MessageFiles.Message(text, project.source(value));
          }
    return null;
  }

  // ---- access

  private void annotated(JavaProject.TypeInfo type) {
    for (var method : type.node().getMethods()) {
      var own = rules(method);
      // A method's own rule replaces the class's.
      for (var rule : own.isEmpty() ? inherited(type) : own) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("basis", "METHOD");
        row.put("rule", rule(rule));
        row.put("in", project.label(method));
        row.put("source", place(project.source(rule)));
        access.add(new Found(method, row));
      }
    }
  }

  private List<AnnotationExpr> inherited(JavaProject.TypeInfo type) {
    List<JavaProject.TypeInfo> order = new ArrayList<>(List.of(type));
    order.addAll(project.ancestors(type));
    for (var t : order)
      if (t.node() instanceof ClassOrInterfaceDeclaration c) {
        var found = rules(c);
        if (!found.isEmpty()) return found;
      }
    return List.of();
  }

  private static List<AnnotationExpr> rules(NodeWithAnnotations<?> node) {
    return node.getAnnotations().stream()
        .filter(
            a ->
                a.getName()
                    .getIdentifier()
                    .matches("PreAuthorize|PostAuthorize|Secured|RolesAllowed|PermitAll|DenyAll"))
        .toList();
  }

  private String rule(AnnotationExpr annotation) {
    String name = annotation.getName().getIdentifier();
    if (name.equals("PermitAll")) return "permitAll";
    if (name.equals("DenyAll")) return "denyAll";
    var value = JavaProject.member(annotation, "value");
    if (value == null) return "@" + name;
    List<String> texts = new ArrayList<>();
    var values =
        value.isArrayInitializerExpr()
            ? value.asArrayInitializerExpr().getValues()
            : List.of(value);
    for (var item : values) {
      var text = flow.textOf(item);
      texts.add(text.size() == 1 ? text.get(0).readable() : text(item));
    }
    String joined = String.join(", ", texts);
    return name.endsWith("Authorize") ? joined : "hasAnyRole(" + joined + ")";
  }

  private void configured(XmlFiles.Document document) {
    for (var element : document.root().all("intercept-url")) {
      String pattern = element.get("pattern"), access = element.get("access");
      if (!pattern.startsWith("/") || access.isBlank()) continue;
      url(
          ant(pattern),
          element.get("method"),
          pattern,
          access.trim(),
          new SourceLocation(document.file(), element.line));
    }
    for (var constraint : document.root().all("security-constraint")) {
      var allowed = constraint.all("auth-constraint");
      if (allowed.isEmpty()) continue;
      List<String> roles = new ArrayList<>();
      for (var role : allowed.get(0).all("role-name")) roles.add(role.text().strip());
      for (var pattern : constraint.all("url-pattern"))
        url(
            servlet(pattern.text().strip()),
            constraint.all("http-method").size() == 1
                ? constraint.all("http-method").get(0).text().strip()
                : "",
            pattern.text().strip(),
            roles.isEmpty() ? "denyAll" : "hasAnyRole(" + String.join(", ", roles) + ")",
            new SourceLocation(document.file(), pattern.line));
    }
    if (document.root().local.equals("struts-config"))
      for (var action : document.root().all("action"))
        if (!action.get("roles").isBlank() && !action.get("path").isBlank())
          url(
              Pattern.compile(".*" + Pattern.quote(action.get("path")) + "(?:\\.\\w+)?"),
              "",
              action.get("path"),
              "hasAnyRole(" + action.get("roles").trim() + ")",
              new SourceLocation(document.file(), action.line));
  }

  private void url(Pattern path, String method, String shown, String rule, SourceLocation source) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("basis", "URL");
    row.put("rule", rule);
    row.put("path", method == null || method.isBlank() ? shown : method + " " + shown);
    row.put("source", place(source));
    urls.add(new UrlRule(path, method == null || method.isBlank() ? null : method, row));
  }

  private static String before(MethodCallExpr call) {
    return call.getScope().orElse(null) instanceof MethodCallExpr scope
        ? scope.getNameAsString()
        : "";
  }

  /**
   * {@code .antMatchers("/admin/**").hasRole("ADMIN")} in Java configuration. The calls of one
   * chain are nested the last outermost, so each class is read once and in written order.
   */
  private void javaUrls() {
    record Grant(MethodCallExpr matcher, MethodCallExpr grant) {}
    for (var type : project.types()) {
      List<Grant> grants = new ArrayList<>();
      for (var call : type.node().findAll(MethodCallExpr.class))
        if (GRANT.matcher(call.getNameAsString()).matches()
            && call.getScope().orElse(null) instanceof MethodCallExpr matcher
            && MATCHER.matcher(matcher.getNameAsString()).matches()
            && project.enclosing(call) == type) grants.add(new Grant(matcher, call));
      grants.sort(
          java.util.Comparator.comparing(
              (Grant g) -> g.grant().getName().getBegin().orElseThrow()));
      for (var grant : grants) {
        String method = null;
        List<String> paths = new ArrayList<>();
        boolean known = true;
        for (var argument : grant.matcher().getArguments()) {
          if (argument.toString().matches("(?:HttpMethod\\.)?(GET|POST|PUT|DELETE|PATCH)")) {
            method = argument.toString().replaceFirst("^HttpMethod\\.", "");
            continue;
          }
          for (var inner :
              argument instanceof MethodCallExpr nested
                      && nested.getNameAsString().matches("antMatcher|mvcMatcher|pattern")
                  ? nested.getArguments()
                  : List.of(argument)) {
            var text = flow.textOf(inner);
            if (text.size() == 1 && text.get(0).known()) paths.add(text.get(0).render());
            else known = false;
          }
        }
        String rule =
            grant.grant().getNameAsString()
                + (grant.grant().getArguments().isEmpty()
                    ? ""
                    : "("
                        + String.join(
                            ", ",
                            grant.grant().getArguments().stream().map(ServerRules::text).toList())
                        + ")");
        var source = project.source(grant.grant().getName());
        if (grant.matcher().getNameAsString().equals("anyRequest"))
          url(Pattern.compile("(?s).*"), null, "其他所有網址", rule, source);
        else if (!known || paths.isEmpty()) continue;
        else
          for (String path : paths)
            url(
                grant.matcher().getNameAsString().startsWith("regex") ? regex(path) : ant(path),
                method,
                path,
                rule,
                source);
      }
    }
  }

  private static Pattern regex(String text) {
    try {
      return Pattern.compile(text);
    } catch (java.util.regex.PatternSyntaxException invalid) {
      return Pattern.compile("(?!)");
    }
  }

  /** The first rule whose pattern takes the endpoint's path, as the framework picks it. */
  Map<String, Object> rule(String path, String method) {
    for (var rule : urls)
      if ((rule.method() == null || rule.method().equals(method))
          && rule.path().matcher(path).matches()) return rule.json();
    return null;
  }

  /** Spring's Ant patterns; a path variable in the mapping stands for one segment. */
  private static Pattern ant(String pattern) {
    StringBuilder regex = new StringBuilder();
    for (int i = 0; i < pattern.length(); i++) {
      char c = pattern.charAt(i);
      if (pattern.startsWith("/**", i) && i + 3 == pattern.length()) {
        regex.append("(?:/.*)?");
        i += 2;
      } else if (pattern.startsWith("**", i)) {
        regex.append(".*");
        i++;
      } else if (c == '*') regex.append("[^/]*");
      else if (c == '?') regex.append("[^/]");
      else if (c == '{' && pattern.indexOf('}', i) > 0) {
        regex.append("[^/]+");
        i = pattern.indexOf('}', i);
      } else regex.append(Pattern.quote(String.valueOf(c)));
    }
    return Pattern.compile(regex.toString());
  }

  /** The servlet specification's patterns: a prefix, an extension or one path. */
  private static Pattern servlet(String pattern) {
    if (pattern.endsWith("/*"))
      return Pattern.compile(
          Pattern.quote(pattern.substring(0, pattern.length() - 2)) + "(?:/.*)?");
    if (pattern.startsWith("*."))
      return Pattern.compile(".*" + Pattern.quote(pattern.substring(1)));
    return Pattern.compile(pattern.equals("/") ? "(?s).*" : Pattern.quote(pattern));
  }

  private static Map<String, Object> place(SourceLocation source) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("file", source.file());
    row.put("line", source.line());
    return row;
  }
}
