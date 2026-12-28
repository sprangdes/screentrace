package io.screentrace.parser.backend;

import io.screentrace.core.ApplicationGraph.SourceLocation;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Text the source builds: the parts it writes literally and, between them, holes for what only the
 * running program knows. A hole may stand for a parameter, which a caller can fill in.
 */
record TextValue(List<Part> parts, Set<String> keys, boolean partial) {
  /** Marks a hole inside rendered text; the number between the marks is the hole's position. */
  static final char OPEN = '\uE000';

  static final char CLOSE = '\uE001';

  /** Longer texts are cut; no SQL or envelope written by hand comes near this. */
  private static final int MAX_PARTS = 2_000;

  /**
   * A literal (text is set) or a hole: the expression as written, the parameter it stands for (or
   * -1) and its declared type when known.
   */
  record Part(String text, String expression, int parameter, String type, SourceLocation source) {
    boolean hole() {
      return text == null;
    }
  }

  static final TextValue EMPTY = new TextValue(List.of(), Set.of(), false);

  static TextValue literal(String text, SourceLocation source) {
    return new TextValue(List.of(new Part(text, null, -1, null, source)), Set.of(), false);
  }

  static TextValue hole(String expression, int parameter, String type, SourceLocation source) {
    return new TextValue(
        List.of(new Part(null, expression, parameter, type, source)), Set.of(), false);
  }

  TextValue plus(TextValue other) {
    if (parts.isEmpty() && keys.isEmpty() && !partial) return other;
    List<Part> joined = new ArrayList<>(parts);
    for (var part : other.parts()) if (joined.size() < MAX_PARTS) joined.add(part);
    Set<String> names = new TreeSet<>(keys);
    names.addAll(other.keys());
    return new TextValue(List.copyOf(joined), names, partial || other.partial());
  }

  /** The same text, noting that some of it is only added under a condition. */
  TextValue conditional() {
    return partial ? this : new TextValue(parts, keys, true);
  }

  TextValue withKey(String key) {
    Set<String> names = new TreeSet<>(keys);
    names.add(key);
    return new TextValue(parts, names, partial);
  }

  boolean known() {
    return parts.stream().noneMatch(Part::hole);
  }

  boolean usesParameter() {
    return parts.stream().anyMatch(p -> p.hole() && p.parameter() >= 0);
  }

  /** Only holes, nothing written: the text comes from somewhere else entirely. */
  boolean nothingWritten() {
    return parts.stream().allMatch(p -> p.hole() || p.text().isBlank());
  }

  /** The text with each hole as a numbered mark. */
  String render() {
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < parts.size(); i++) {
      var part = parts.get(i);
      if (part.hole()) out.append(OPEN).append(i).append(CLOSE);
      else out.append(part.text());
    }
    return out.toString();
  }

  /** The text for people: each hole as {@code {expression}}. */
  String readable() {
    return fill(render());
  }

  /** Replaces the marks in a piece of rendered text by {@code {expression}}. */
  String fill(String rendered) {
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < rendered.length(); i++) {
      char c = rendered.charAt(i);
      if (c != OPEN) {
        out.append(c);
        continue;
      }
      int end = rendered.indexOf(CLOSE, i);
      if (end < 0) break;
      out.append('{').append(expression(rendered.substring(i + 1, end))).append('}');
      i = end;
    }
    return out.toString();
  }

  private String expression(String index) {
    String text = parts.get(Integer.parseInt(index)).expression();
    text = text.replaceAll("\\s+", " ");
    return text.length() > 60 ? text.substring(0, 60) + "…" : text;
  }

  Part part(String mark) {
    return parts.get(Integer.parseInt(mark.substring(1, mark.length() - 1)));
  }

  /** Where the first written part that is not blank stands, else the first part's place. */
  SourceLocation source() {
    for (var part : parts) if (!part.hole() && !part.text().isBlank()) return part.source();
    return parts.isEmpty() ? null : parts.get(0).source();
  }

  /** Where the character at a position of the rendered text is written. */
  SourceLocation sourceAt(int position) {
    int at = 0;
    for (int i = 0; i < parts.size(); i++) {
      var part = parts.get(i);
      at += part.hole() ? 2 + String.valueOf(i).length() : part.text().length();
      if (position < at) return part.source();
    }
    return source();
  }

  /** The text with parameter holes replaced by what a caller passes. */
  List<TextValue> bind(List<List<TextValue>> arguments) {
    List<TextValue> result = List.of(new TextValue(List.of(), keys, partial));
    for (var part : parts) {
      List<TextValue> options =
          part.hole() && part.parameter() >= 0 && part.parameter() < arguments.size()
              ? arguments.get(part.parameter())
              : List.of(new TextValue(List.of(part), Set.of(), false));
      if (options.isEmpty()) options = List.of(new TextValue(List.of(part), Set.of(), false));
      List<TextValue> next = new ArrayList<>();
      for (var prefix : result)
        for (var option : options)
          if (next.size() < TextFlow.MAX_ALTERNATIVES)
            next.add(new TextValue(prefix.parts(), prefix.keys(), prefix.partial()).join(option));
      result = next;
    }
    return result;
  }

  private TextValue join(TextValue other) {
    List<Part> joined = new ArrayList<>(parts);
    joined.addAll(other.parts());
    Set<String> names = new TreeSet<>(keys);
    names.addAll(other.keys());
    return new TextValue(
        joined.size() > MAX_PARTS ? joined.subList(0, MAX_PARTS) : List.copyOf(joined),
        names,
        partial || other.partial());
  }
}
