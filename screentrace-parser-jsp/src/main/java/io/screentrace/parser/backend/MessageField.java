package io.screentrace.parser.backend;

import io.screentrace.core.ApplicationGraph.SourceLocation;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One field of a request or a response, with the fields inside it. */
final class MessageField {
  final String name;
  String type = "";
  boolean repeated;
  boolean attribute;

  /** Where outside the body it is sent: {@code query} or {@code form}; empty for the body. */
  String place = "";

  /** Null when the source does not say. */
  Boolean required;

  /** A value the program always sends, or the values a definition allows. */
  String value;

  /** What the program puts there, as written. */
  String expression;

  SourceLocation source;
  final List<MessageField> children = new ArrayList<>();

  MessageField(String name) {
    this.name = name;
  }

  MessageField(String name, String type, SourceLocation source) {
    this.name = name;
    this.type = type == null ? "" : type;
    this.source = source;
  }

  int size() {
    return 1 + children.stream().mapToInt(MessageField::size).sum();
  }

  Map<String, Object> json() {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("name", name);
    if (!type.isEmpty()) row.put("type", type);
    if (repeated) row.put("repeated", true);
    if (attribute) row.put("attribute", true);
    if (!place.isEmpty()) row.put("in", place);
    if (required != null) row.put("required", required);
    if (value != null) row.put("value", Secrets.named(name) ? Secrets.HIDDEN : value);
    if (expression != null)
      row.put(
          "expression",
          expression.length() > 120 ? expression.substring(0, 120) + "…" : expression);
    if (source != null) row.put("source", place(source));
    if (!children.isEmpty())
      row.put("children", children.stream().map(MessageField::json).toList());
    return row;
  }

  /** A source place whose parts always come in the same order; {@code Map.of} does not keep one. */
  private static Map<String, Object> place(SourceLocation source) {
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("file", source.file());
    row.put("line", source.line());
    return row;
  }
}
