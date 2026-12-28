package io.screentrace.parser.backend;

import io.screentrace.core.ApplicationGraph.SourceLocation;
import io.screentrace.scanner.ProjectScanner.ProjectInventory;
import io.screentrace.scanner.SafeProjectFiles;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Settings the project keeps in {@code .properties}, {@code .yml} and simple XML files, by key.
 * Values whose key names a secret are never kept.
 */
final class ConfigFiles {
  record Setting(String key, String value, SourceLocation source) {}

  private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^:}]+)(?::([^}]*))?}");
  private final Map<String, List<Setting>> settings = new TreeMap<>();

  static ConfigFiles read(ProjectInventory inventory) {
    var result = new ConfigFiles();
    for (Path file : inventory.files()) {
      String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
      String relative = inventory.root().relativize(file).toString().replace('\\', '/');
      if (testSource(relative)) continue;
      try {
        if (name.endsWith(".properties")) {
          String text =
              SafeProjectFiles.readUtf8Limited(
                  inventory.root(), file, SafeProjectFiles.MAX_XML_FILE_BYTES);
          Properties values = new Properties();
          values.load(new StringReader(text));
          for (String key : new TreeSet<>(values.stringPropertyNames()))
            result.add(key, values.getProperty(key), relative, line(text, key));
        } else if (name.matches("(application|bootstrap)[^/]*\\.ya?ml")) {
          String text =
              SafeProjectFiles.readUtf8Limited(
                  inventory.root(), file, SafeProjectFiles.MAX_XML_FILE_BYTES);
          var options = new LoaderOptions();
          options.setMaxAliasesForCollections(50);
          for (Object document : new Yaml(new SafeConstructor(options)).loadAll(text))
            result.flatten("", document, relative, text);
        }
      } catch (Exception ignored) {
        // A setting file that cannot be read gives no value; what needed it stays unresolved.
      }
    }
    return result;
  }

  /**
   * Files under a test folder describe tests, not the running application. Projects name these
   * folders freely: {@code src/test}, {@code src/runtime-test}, {@code src/integrationTest}, {@code
   * src/it}.
   */
  static boolean testSource(String relative) {
    return relative.matches("(?:.*/)?src/(?:it|e2e|(?i:[\\w.-]*test[\\w.-]*))/.*")
        || relative.matches("(?:tests?|it|e2e)/.*")
        || relative.matches("(?:.*/)?src/(?!main/)(?i:[\\w.-]*(?:integration|e2e)[\\w.-]*)/.*");
  }

  private void flatten(String prefix, Object value, String file, String text) {
    if (value instanceof Map<?, ?> map) {
      for (var entry : map.entrySet())
        flatten(
            prefix.isEmpty() ? String.valueOf(entry.getKey()) : prefix + "." + entry.getKey(),
            entry.getValue(),
            file,
            text);
    } else if (value != null && !(value instanceof Iterable<?>)) {
      String last = prefix.substring(prefix.lastIndexOf('.') + 1);
      add(prefix, String.valueOf(value), file, line(text, last));
    }
  }

  void add(String key, String value, String file, int line) {
    if (value == null || Secrets.named(key)) return;
    settings
        .computeIfAbsent(key, k -> new ArrayList<>())
        .add(new Setting(key, value.trim(), new SourceLocation(file, line)));
  }

  static int line(String text, String key) {
    Matcher matcher =
        Pattern.compile(
                "(?m)^[ \\t]*[\"']?"
                    + Pattern.quote(key).replace(" ", "\\ ")
                    + "[\"']?[ \\t]*[=: ]")
            .matcher(text);
    if (!matcher.find()) return 1;
    return (int) text.substring(0, matcher.start()).chars().filter(c -> c == '\n').count() + 1;
  }

  boolean has(String key) {
    return settings.containsKey(key);
  }

  List<Setting> get(String key) {
    return settings.getOrDefault(key, List.of());
  }

  Map<String, List<Setting>> all() {
    return settings;
  }

  /** The key of a value that is one placeholder, {@code ${ws.url}}; otherwise null. */
  static String placeholderKey(String value) {
    Matcher matcher = PLACEHOLDER.matcher(value == null ? "" : value.trim());
    return matcher.matches() ? matcher.group(1).trim() : null;
  }

  /**
   * Every value the text can take once its placeholders are filled in from the settings, each with
   * where it was read. A placeholder no file sets keeps its default, or stays as written.
   */
  List<Setting> expand(String key, String value, SourceLocation source) {
    List<Setting> result = List.of(new Setting(key, value, source));
    for (int round = 0; round < 4; round++) {
      List<Setting> next = new ArrayList<>();
      boolean changed = false;
      for (Setting item : result) {
        Matcher matcher = PLACEHOLDER.matcher(item.value());
        if (!matcher.find()) {
          next.add(item);
          continue;
        }
        var values = get(matcher.group(1).trim());
        if (values.isEmpty()) {
          if (matcher.group(2) == null) {
            next.add(item);
            continue;
          }
          changed = true;
          next.add(
              new Setting(
                  matcher.group(1).trim(),
                  replace(item.value(), matcher, matcher.group(2)),
                  item.source()));
          continue;
        }
        changed = true;
        for (Setting v : values)
          if (next.size() < 8)
            next.add(new Setting(v.key(), replace(item.value(), matcher, v.value()), v.source()));
      }
      result = next;
      if (!changed) break;
    }
    return result.stream().distinct().toList();
  }

  private static String replace(String text, Matcher matcher, String value) {
    return text.substring(0, matcher.start()) + value + text.substring(matcher.end());
  }
}
