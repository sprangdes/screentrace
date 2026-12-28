package io.screentrace.parser.backend;

import io.screentrace.core.ApplicationGraph.SourceLocation;
import io.screentrace.scanner.ProjectScanner.ProjectInventory;
import io.screentrace.scanner.SafeProjectFiles;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the project's message files say for a key. Traditional Chinese texts come first, then the
 * file without a language; a key with different texts in equal files has no single answer.
 */
final class MessageFiles {
  record Message(String text, SourceLocation source) {}

  private record Entry(int rank, Message message) {}

  private static final Pattern LANGUAGE =
      Pattern.compile("_([a-z]{2,3})(?:_([A-Z]{2}|Hant|Hans))?\\.properties$");
  private final Map<String, List<Entry>> entries = new TreeMap<>();

  static MessageFiles read(ProjectInventory inventory) {
    var result = new MessageFiles();
    for (Path file : inventory.files()) {
      String relative = inventory.root().relativize(file).toString().replace('\\', '/');
      if (!relative.endsWith(".properties") || ConfigFiles.testSource(relative)) continue;
      try {
        String text =
            SafeProjectFiles.readUtf8Limited(
                inventory.root(), file, SafeProjectFiles.MAX_XML_FILE_BYTES);
        Properties values = new Properties();
        values.load(new StringReader(text));
        int rank = rank(relative);
        for (String key : new TreeSet<>(values.stringPropertyNames()))
          result
              .entries
              .computeIfAbsent(key, k -> new ArrayList<>())
              .add(
                  new Entry(
                      rank,
                      new Message(
                          values.getProperty(key).strip(),
                          new SourceLocation(relative, ConfigFiles.line(text, key)))));
      } catch (Exception ignored) {
        // The key stays without a text, and is shown as the key.
      }
    }
    return result;
  }

  private static int rank(String file) {
    Matcher language = LANGUAGE.matcher(file);
    if (!language.find()) return 1;
    if (!language.group(1).equals("zh")) return 3;
    return "CN".equals(language.group(2)) || "Hans".equals(language.group(2)) ? 2 : 0;
  }

  /** The one text the best matching files give the key, or null. */
  Message get(String key) {
    var found = entries.getOrDefault(key, List.of());
    int best = found.stream().mapToInt(Entry::rank).min().orElse(0);
    var texts = found.stream().filter(e -> e.rank() == best).map(Entry::message).toList();
    if (texts.isEmpty() || texts.stream().map(Message::text).distinct().count() > 1) return null;
    var message = texts.get(0);
    if (message.text().isEmpty()) return null;
    // "password.required" names a message, "db.password" a secret: only a sentence is a message.
    if (Secrets.named(key) && !message.text().matches("(?s).*(\\p{IsHan}|\\s).*")) return null;
    return message;
  }
}
