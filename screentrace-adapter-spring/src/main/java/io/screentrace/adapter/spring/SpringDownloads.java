package io.screentrace.adapter.spring;

import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.expr.*;
import io.screentrace.core.ApplicationGraph;
import io.screentrace.core.ApplicationGraph.*;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Handlers whose reply is a file the browser saves (ADR 0194): the source sets a {@code
 * Content-Disposition: attachment} header, itself or in a helper it calls. The page then stays
 * where it is. The file name is the written one; a name only known at run time stays empty.
 */
final class SpringDownloads {
  static final String DOWNLOAD = "download";
  private static final int MAX_DEPTH = 3;
  private static final Pattern NAMED =
      Pattern.compile(
          "filename\\*?\\s*=\\s*(?:UTF-8'')?\"?([^\";\\u2026]+)", Pattern.CASE_INSENSITIVE);

  private SpringDownloads() {}

  static ApplicationGraph enrich(ApplicationGraph graph, SpringThrownMessages sources) {
    List<GraphNode> nodes = new ArrayList<>();
    for (var node : graph.nodes()) {
      var method = node.type() == NodeType.HANDLER ? sources.handler(node) : null;
      String name = method == null ? null : attachment(method, Map.of(), sources, 0);
      if (name == null) {
        nodes.add(node);
        continue;
      }
      Map<String, String> attributes = new TreeMap<>(node.attributes());
      attributes.put(DOWNLOAD, name);
      nodes.add(
          new GraphNode(
              node.id(),
              node.type(),
              node.name(),
              attributes,
              node.source(),
              node.confidence(),
              node.evidence()));
    }
    return new ApplicationGraph(
        graph.application(),
        nodes,
        graph.relationships(),
        graph.diagnostics(),
        graph.apiContracts(),
        graph.schemaVersion(),
        graph.behaviors(),
        graph.validationRules());
  }

  /** The file name, "" when unknown, or null when the method does not send an attachment. */
  private static String attachment(
      MethodDeclaration method,
      Map<String, String> bound,
      SpringThrownMessages sources,
      int depth) {
    for (var call : method.findAll(MethodCallExpr.class)) {
      String name = call.getNameAsString();
      if (name.equals("setContentDispositionFormData") && call.getArguments().size() == 2)
        return Objects.requireNonNullElse(text(call.getArgument(1), bound), "");
      if (Set.of("setHeader", "addHeader", "header", "add", "set").contains(name)
          && call.getArguments().size() == 2
          && call.getArgument(0)
              .toString()
              .matches("(?i)\"content-disposition\"|(?:\\w+\\.)?CONTENT_DISPOSITION")) {
        String value = text(call.getArgument(1), bound);
        if (value == null || !value.toLowerCase(Locale.ROOT).contains("attachment")) continue;
        var written = NAMED.matcher(value);
        return written.find() ? written.group(1).strip() : "";
      }
      if (depth >= MAX_DEPTH) continue;
      var target = sources.resolve(call, method);
      if (target == null || target == method) continue;
      Map<String, String> arguments = new HashMap<>();
      for (int i = 0; i < target.getParameters().size(); i++) {
        String value = text(call.getArgument(i), bound);
        if (value != null) arguments.put(target.getParameter(i).getNameAsString(), value);
      }
      String found = attachment(target, arguments, sources, depth + 1);
      if (found != null) return found;
    }
    return null;
  }

  /** Written text, following arguments; encoding a name does not change which file it names. */
  private static String text(Expression expression, Map<String, String> bound) {
    while (expression.isEnclosedExpr()) expression = expression.asEnclosedExpr().getInner();
    if (expression.isStringLiteralExpr()) return expression.asStringLiteralExpr().asString();
    if (expression.isNameExpr()) return bound.get(expression.asNameExpr().getNameAsString());
    if (expression.isMethodCallExpr()) {
      var call = expression.asMethodCallExpr();
      if (call.getNameAsString().equals("encode") && !call.getArguments().isEmpty())
        return text(call.getArgument(0), bound);
      if (Set.of("replace", "replaceAll", "trim").contains(call.getNameAsString())
          && call.getScope().isPresent()) return text(call.getScope().get(), bound);
      return null;
    }
    if (expression.isBinaryExpr()
        && expression.asBinaryExpr().getOperator() == BinaryExpr.Operator.PLUS) {
      String left = text(expression.asBinaryExpr().getLeft(), bound),
          right = text(expression.asBinaryExpr().getRight(), bound);
      return left == null && right == null
          ? null
          : (left == null ? "…" : left) + (right == null ? "…" : right);
    }
    return null;
  }
}
