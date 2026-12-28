package io.screentrace.parser.backend;

import io.screentrace.core.ApplicationGraph.SourceLocation;
import io.screentrace.scanner.ProjectScanner.ProjectInventory;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** The project's XML documents, read once, and the Spring beans they declare. */
final class XmlFiles {
  record Document(String file, LineXml.Element root) {}

  /** A bean: its class, the properties it is given, and the beans those refer to. */
  record Bean(
      String id,
      String type,
      LineXml.Element element,
      Map<String, String> values,
      Map<String, String> references,
      Map<String, SourceLocation> places,
      SourceLocation source) {
    /** The line a property is set on. */
    SourceLocation place(String property) {
      return places.getOrDefault(property, source);
    }

    /** The first of the properties that has a value. */
    String value(String... names) {
      for (String name : names) if (values.containsKey(name)) return values.get(name);
      return null;
    }
  }

  final List<Document> documents = new ArrayList<>();
  final List<Bean> beans = new ArrayList<>();
  private final Map<String, Bean> byId = new LinkedHashMap<>();
  int unreadable;

  static XmlFiles read(ProjectInventory inventory) {
    var result = new XmlFiles();
    for (Path file : inventory.files()) {
      String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
      if (!name.matches(".*\\.(xml|wsdl|xsd)")) continue;
      String relative = inventory.root().relativize(file).toString().replace('\\', '/');
      if (ConfigFiles.testSource(relative)) continue;
      try {
        var document = new Document(relative, LineXml.read(inventory, file));
        result.documents.add(document);
        if (document.root().local.equals("beans")) result.beans(document);
      } catch (Exception ignored) {
        result.unreadable++; // reported once, with the number of files
      }
    }
    return result;
  }

  private void beans(Document document) {
    document
        .root()
        .walk(
            element -> {
              if (!element.local.equals("bean")) return;
              Map<String, String> values = new LinkedHashMap<>(),
                  references = new LinkedHashMap<>();
              Map<String, SourceLocation> places = new LinkedHashMap<>();
              for (var attribute : element.attributes.entrySet()) {
                // The p: and c: shorthands.
                String key = attribute.getKey();
                if (!key.matches("[pc]:.+")) continue;
                String property = key.substring(2);
                if (property.endsWith("-ref"))
                  references.put(
                      property.substring(0, property.length() - 4), attribute.getValue());
                else values.put(property, attribute.getValue());
              }
              for (var child : element.children()) {
                if (!child.local.matches("property|constructor-arg")) continue;
                String property =
                    child.local.equals("property")
                        ? child.get("name")
                        : child.get("name").isEmpty()
                            ? "arg" + child.get("index")
                            : child.get("name");
                places.put(property, new SourceLocation(document.file(), child.line));
                if (!child.get("value").isEmpty()) values.put(property, child.get("value"));
                if (!child.get("ref").isEmpty()) references.put(property, child.get("ref"));
                for (var inner : child.children()) {
                  if (inner.local.equals("value")) values.put(property, inner.text());
                  if (inner.local.equals("ref"))
                    references.put(
                        property,
                        inner.get("bean").isEmpty() ? inner.get("local") : inner.get("bean"));
                }
              }
              String id = element.get("id").isEmpty() ? element.get("name") : element.get("id");
              var bean =
                  new Bean(
                      id,
                      element.get("class"),
                      element,
                      values,
                      references,
                      places,
                      new SourceLocation(document.file(), element.line));
              beans.add(bean);
              if (!id.isEmpty()) byId.putIfAbsent(id, bean);
            });
  }

  Bean bean(String id) {
    return byId.get(id);
  }

  /** The beans reachable from one through its references, itself first. */
  List<Bean> connected(Bean start) {
    Set<Bean> seen = new LinkedHashSet<>(List.of(start));
    List<Bean> open = new ArrayList<>(List.of(start));
    for (int i = 0; i < open.size() && i < 50; i++)
      for (String id : open.get(i).references().values()) {
        var next = byId.get(id);
        if (next != null && seen.add(next)) open.add(next);
      }
    return List.copyOf(seen);
  }
}
