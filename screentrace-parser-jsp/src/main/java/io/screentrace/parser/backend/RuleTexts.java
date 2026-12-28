package io.screentrace.parser.backend;

import com.github.javaparser.ast.expr.AnnotationExpr;
import io.screentrace.core.ApplicationGraph.AnalysisEvidence;
import io.screentrace.core.ApplicationGraph.ResolutionStatus;
import io.screentrace.core.ApplicationGraph.ValidationRule;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * Completes the validation rules with what a reader needs and the rule only names (ADR 0202): the
 * number behind a constant used as a limit, and the text behind a message key.
 */
final class RuleTexts {
  static final String TEXT = "messageText";
  private static final Pattern CONSTANT = Pattern.compile("(?:\\w+\\.)*[A-Z][A-Za-z0-9_]*");
  private static final Pattern PLACE = Pattern.compile("\\{([\\w.\\-]+)}");
  private final TextFlow flow;
  private final MessageFiles messages;
  private final Map<String, AnnotationExpr> annotations = new HashMap<>();

  RuleTexts(JavaProject project, TextFlow flow, MessageFiles messages) {
    this.flow = flow;
    this.messages = messages;
    for (var unit : project.units())
      for (var annotation : unit.findAll(AnnotationExpr.class)) {
        var source = project.source(annotation);
        annotations.putIfAbsent(
            source.file() + ":" + source.line() + ":" + annotation.getName().getIdentifier(),
            annotation);
      }
  }

  List<ValidationRule> complete(List<ValidationRule> rules) {
    return rules.stream().map(this::complete).toList();
  }

  private ValidationRule complete(ValidationRule rule) {
    Map<String, String> parameters = new TreeMap<>(rule.parameters());
    List<AnalysisEvidence> evidence = new ArrayList<>(rule.evidence());
    var annotation = annotation(rule);
    if (annotation != null)
      for (var entry : rule.parameters().entrySet()) {
        if (!CONSTANT.matcher(entry.getValue()).matches()) continue;
        var member = JavaProject.member(annotation, entry.getKey());
        if (member == null || member.isLiteralExpr() || member.isClassExpr()) continue;
        var texts = flow.textOf(member);
        if (texts.size() != 1 || !texts.get(0).known()) continue;
        parameters.put(entry.getKey(), texts.get(0).render());
        if (texts.get(0).source() != null)
          evidence.add(
              new AnalysisEvidence(
                  texts.get(0).source(), "RuleTexts", ResolutionStatus.CONFIRMED, null));
      }
    var message = message(rule, parameters);
    if (message != null) {
      parameters.put(TEXT, filled(message.text(), parameters));
      evidence.add(
          new AnalysisEvidence(message.source(), "RuleTexts", ResolutionStatus.CONFIRMED, null));
    } else if (rule.message() != null && PLACE.matcher(rule.message()).find()) {
      String text = filled(rule.message(), parameters);
      if (!text.equals(rule.message())) parameters.put(TEXT, text);
    }
    if (parameters.equals(rule.parameters())) return rule;
    return new ValidationRule(
        rule.id(),
        rule.kind(),
        rule.fields(),
        rule.message(),
        rule.layer(),
        parameters,
        evidence.stream().distinct().sorted().toList());
  }

  private AnnotationExpr annotation(ValidationRule rule) {
    String name = rule.parameters().get("constraint");
    if (name == null) return null;
    for (var item : rule.evidence()) {
      if (item.source() == null) continue;
      var found = annotations.get(item.source().file() + ":" + item.source().line() + ":" + name);
      if (found != null) return found;
    }
    return null;
  }

  /** The rule names its message by key: {@code {order.name}}, a Struts key or a reject code. */
  private MessageFiles.Message message(ValidationRule rule, Map<String, String> parameters) {
    List<String> keys = new ArrayList<>();
    if (rule.message() != null) {
      var only = PLACE.matcher(rule.message().strip());
      if (only.matches()) keys.add(only.group(1));
      else return null;
    } else
      for (String name : List.of("messageKey", "messageCode", "msg"))
        if (parameters.containsKey(name)) {
          keys.add(parameters.get(name));
          // Spring also looks up "code.object.field" and "code.field".
          for (String field : rule.fields())
            if (!field.contains(":")) keys.add(parameters.get(name) + "." + field);
        }
    for (String key : keys) {
      var message = messages.get(key);
      if (message != null) return message;
    }
    return null;
  }

  /** Puts the rule's own limits where the message leaves room for them, {@code {max}}. */
  private String filled(String text, Map<String, String> parameters) {
    // An argument may itself name a limit: "{0} 不可超過 {1} 個字", {1} = {maxlength}.
    String once = replaced(text, parameters);
    return once.equals(text) ? text : replaced(once, parameters);
  }

  private String replaced(String text, Map<String, String> parameters) {
    return PLACE
        .matcher(text)
        .replaceAll(
            m -> {
              String value = parameters.get(m.group(1));
              if (value == null) {
                var argument = messages.get(m.group(1));
                value = argument == null ? null : argument.text();
              }
              return java.util.regex.Matcher.quoteReplacement(value == null ? m.group() : value);
            });
  }
}
