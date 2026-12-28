package io.screentrace.parser.backend;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the shape of an XML or JSON message the program puts together by hand. What is written is
 * the structure; each place a value goes keeps the expression that fills it.
 */
final class MessageText {
  private static final Pattern TAG =
      Pattern.compile(
          "(?s)<!--.*?-->|<\\?.*?\\?>|<!\\[CDATA\\[(.*?)]]>|<(/?)([\\p{L}_][\\w:.-]*)((?:[^<>\"']|\"[^\"]*\"|'[^']*')*?)(/?)>");
  private static final Pattern ATTRIBUTE =
      Pattern.compile("(?s)([\\p{L}_][\\w:.-]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')");

  private static final Pattern PLACEHOLDER =
      Pattern.compile("[$#]!?\\{[^}]+}|\\{\\{?[\\w.]+}?}|%\\w|@\\w+@|#\\w+#|\\$\\w+|\\?");

  private MessageText() {}

  static boolean xml(String text) {
    return text.stripLeading().matches("(?s)^(<\\?xml|<[\\p{L}_][\\w:.-]*[\\s>/]).*");
  }

  static boolean json(String text) {
    return text.stripLeading().matches("(?s)^[{\\[]\\s*(\"|\\{|\\[).*");
  }

  /** The top-level elements of an XML text. */
  static List<MessageField> readXml(TextValue text) {
    return readXml(text, text.render(), 0, 0);
  }

  private static List<MessageField> readXml(TextValue text, String xml, int start, int depth) {
    List<MessageField> roots = new ArrayList<>();
    if (depth > 3) return roots;
    var open = new ArrayDeque<MessageField>();
    Matcher matcher = TAG.matcher(xml);
    int from = 0;
    while (matcher.find()) {
      if (!open.isEmpty()) value(open.peek(), text, xml.substring(from, matcher.start()));
      from = matcher.end();
      if (matcher.group(1) != null) {
        // XML inside CDATA is a message of its own, common in older services.
        String inner = matcher.group(1);
        if (open.isEmpty()) continue;
        if (xml(inner))
          open.peek().children.addAll(readXml(text, inner, start + matcher.start(1), depth + 1));
        else value(open.peek(), text, inner);
        continue;
      }
      if (matcher.group(3) == null) continue;
      String name = local(matcher.group(3));
      if (matcher.group(2).equals("/")) {
        // A close tag without its open one, or crossed ones: close as far as the name.
        if (open.stream().anyMatch(f -> f.name.equals(name)))
          while (!open.pop().name.equals(name)) {
            // Elements the text leaves open end here.
          }
        continue;
      }
      var field = new MessageField(name);
      field.source = text.sourceAt(start + matcher.start());
      Matcher attributes = ATTRIBUTE.matcher(matcher.group(4));
      while (attributes.find()) {
        String key = attributes.group(1);
        if (key.startsWith("xmlns") || key.matches("(xsi|soap\\w*|SOAP-ENV|env):.*")) continue;
        var attribute = new MessageField(local(key));
        attribute.attribute = true;
        attribute.source = field.source;
        value(
            attribute,
            text,
            attributes.group(2) == null ? attributes.group(3) : attributes.group(2));
        field.children.add(attribute);
      }
      add(open.isEmpty() ? roots : open.peek().children, field);
      if (!matcher.group(5).equals("/")) open.push(field);
    }
    return roots;
  }

  /** The same element again next to its twin is a list, not a second field. */
  private static void add(List<MessageField> siblings, MessageField field) {
    for (var other : siblings)
      if (!other.attribute && other.name.equals(field.name)) other.repeated = true;
    siblings.add(field);
  }

  /** Removes the twins once reading is done. */
  static List<MessageField> distinct(List<MessageField> fields) {
    List<MessageField> result = new ArrayList<>();
    for (var field : fields) {
      if (result.stream()
          .anyMatch(f -> f.name.equals(field.name) && f.attribute == field.attribute)) continue;
      var children = distinct(field.children);
      field.children.clear();
      field.children.addAll(children);
      result.add(field);
    }
    return result;
  }

  private static void value(MessageField field, TextValue text, String raw) {
    String written = raw.strip();
    if (written.isEmpty()) return;
    if (written.indexOf(TextValue.OPEN) >= 0) {
      field.expression = text.fill(written).replaceAll("^\\{(.*)}$", "$1");
      Matcher hole = Pattern.compile(TextValue.OPEN + "\\d+" + TextValue.CLOSE).matcher(written);
      if (hole.matches()) {
        String type = text.part(written).type();
        if (type != null && !type.isEmpty() && field.type.isEmpty()) field.type = type;
      }
    } else if (PLACEHOLDER.matcher(written).matches()) {
      // A template's own mark for a value filled in later.
      field.expression = written;
    } else if (field.children.isEmpty() || field.attribute)
      field.value = shown(field.name, written);
  }

  /**
   * A fixed value short enough to be a code or a type; anything longer could be somebody's data.
   */
  private static String shown(String name, String value) {
    return Secrets.named(name) || Secrets.account(name)
        ? Secrets.HIDDEN
        : value.length() > 40 ? null : value;
  }

  static String local(String name) {
    return name.substring(name.indexOf(':') + 1);
  }

  /** The attribute of the first element with the local name, for a namespace declaration. */
  static String namespace(String xml, String elementName) {
    Matcher matcher =
        Pattern.compile("(?s)<([\\w.-]+:)?" + Pattern.quote(elementName) + "\\b([^>]*)>")
            .matcher(xml);
    if (!matcher.find()) return "";
    String prefix = matcher.group(1) == null ? "" : matcher.group(1).replace(":", "");
    String declaration = prefix.isEmpty() ? "xmlns" : "xmlns:" + prefix;
    Matcher value =
        Pattern.compile("(?s)\\b" + Pattern.quote(declaration) + "\\s*=\\s*[\"']([^\"']+)[\"']")
            .matcher(xml);
    return value.find() && value.group(1).indexOf(TextValue.OPEN) < 0 ? value.group(1) : "";
  }

  // ---- JSON

  /** The members of a JSON object text; a list's items are read from its first one. */
  static List<MessageField> readJson(TextValue text) {
    var reader = new Json(text, text.render());
    reader.space();
    var root = new MessageField("");
    reader.value(root, 0);
    return root.children;
  }

  private static final class Json {
    private final TextValue text;
    private final String json;
    private int at;

    Json(TextValue text, String json) {
      this.text = text;
      this.json = json;
    }

    void space() {
      while (at < json.length() && Character.isWhitespace(json.charAt(at))) at++;
    }

    void value(MessageField field, int depth) {
      space();
      if (at >= json.length() || depth > 20) {
        at = json.length();
        return;
      }
      char c = json.charAt(at);
      if (c == '{') {
        at++;
        while (at < json.length()) {
          space();
          if (at < json.length() && json.charAt(at) == '}') {
            at++;
            return;
          }
          int start = at;
          String name = string();
          space();
          if (name == null || at >= json.length() || json.charAt(at) != ':') {
            // A member the program builds as a whole, or text that is not JSON after all.
            at = Math.max(at, start + 1);
            continue;
          }
          at++;
          var child = new MessageField(name);
          child.source = text.sourceAt(start);
          value(child, depth + 1);
          if (name.indexOf(TextValue.OPEN) < 0) field.children.add(child);
          space();
          if (at < json.length() && json.charAt(at) == ',') at++;
        }
        return;
      }
      if (c == '[') {
        at++;
        field.repeated = true;
        boolean first = true;
        while (at < json.length()) {
          space();
          if (at < json.length() && json.charAt(at) == ']') {
            at++;
            return;
          }
          int before = at;
          value(first ? field : new MessageField(""), depth + 1);
          first = false;
          space();
          if (at < json.length() && json.charAt(at) == ',') at++;
          else if (at == before) at++;
        }
        return;
      }
      if (c == '"') {
        String value = string();
        if (value != null) MessageText.value(field, text, value);
        if (field.type.isEmpty()) field.type = "string";
        return;
      }
      int start = at;
      while (at < json.length() && ",}]".indexOf(json.charAt(at)) < 0) at++;
      String raw = json.substring(start, at).strip();
      MessageText.value(field, text, raw);
      if (field.type.isEmpty() && raw.matches("-?\\d+(\\.\\d+)?")) field.type = "number";
      if (field.type.isEmpty() && raw.matches("true|false")) field.type = "boolean";
    }

    private String string() {
      if (at >= json.length() || json.charAt(at) != '"') return null;
      int end = at + 1;
      while (end < json.length() && json.charAt(end) != '"')
        end += json.charAt(end) == '\\' ? 2 : 1;
      String value = json.substring(Math.min(at + 1, json.length()), Math.min(end, json.length()));
      at = Math.min(end + 1, json.length());
      return value;
    }
  }
}
