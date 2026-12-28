package io.screentrace.parser.backend;

import io.screentrace.scanner.ProjectScanner.ProjectInventory;
import io.screentrace.scanner.SafeProjectFiles;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import javax.xml.XMLConstants;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.Locator;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/**
 * A small XML tree that keeps every element's line, read with no DTD, external entity or network
 * access. An external DOCTYPE is blanked as in {@link SafeProjectFiles}; an internal one is
 * rejected.
 */
final class LineXml {
  /** One element: its namespace, names, attributes, children (elements and text) and line. */
  static final class Element {
    final String namespace;
    final String local;
    final String name;
    final int line;
    final Element parent;
    final Map<String, String> attributes = new LinkedHashMap<>();
    final Map<String, String> prefixes = new LinkedHashMap<>();

    /** Child elements and text runs ({@code String}), in document order. */
    final List<Object> content = new ArrayList<>();

    Element(String namespace, String local, String name, int line, Element parent) {
      this.namespace = namespace == null ? "" : namespace;
      this.local = local;
      this.name = name;
      this.line = line;
      this.parent = parent;
    }

    String get(String attribute) {
      return attributes.getOrDefault(attribute, "");
    }

    List<Element> children() {
      List<Element> result = new ArrayList<>();
      for (Object item : content) if (item instanceof Element child) result.add(child);
      return result;
    }

    List<Element> children(String localName) {
      return children().stream().filter(c -> c.local.equals(localName)).toList();
    }

    Element child(String localName) {
      var found = children(localName);
      return found.isEmpty() ? null : found.get(0);
    }

    /** All descendants with the local name, in document order. */
    List<Element> all(String localName) {
      List<Element> result = new ArrayList<>();
      walk(
          e -> {
            if (e.local.equals(localName)) result.add(e);
          });
      return result;
    }

    void walk(Consumer<Element> visitor) {
      visitor.accept(this);
      for (Element child : children()) child.walk(visitor);
    }

    String text() {
      StringBuilder out = new StringBuilder();
      for (Object item : content) if (item instanceof String s) out.append(s);
      return out.toString().trim();
    }

    /** The namespace a prefix stands for here, or an empty string. */
    String prefix(String prefix) {
      for (Element e = this; e != null; e = e.parent)
        if (e.prefixes.containsKey(prefix)) return e.prefixes.get(prefix);
      return "";
    }
  }

  private LineXml() {}

  static Element read(ProjectInventory inventory, Path file) throws IOException {
    return parse(
        SafeProjectFiles.readUtf8Limited(
            inventory.root(), file, SafeProjectFiles.MAX_XML_FILE_BYTES));
  }

  static Element parse(String xml) throws IOException {
    String clean = SafeProjectFiles.xmlWithoutExternalDoctype(xml);
    if (clean.startsWith("\uFEFF")) clean = clean.substring(1);
    Element[] root = {null};
    try {
      SAXParserFactory factory = SAXParserFactory.newInstance();
      factory.setNamespaceAware(true);
      factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
      factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
      var reader = factory.newSAXParser().getXMLReader();
      var handler =
          new DefaultHandler() {
            private Locator locator;
            private Element current;
            private Map<String, String> pending = new LinkedHashMap<>();

            @Override
            public void setDocumentLocator(Locator value) {
              locator = value;
            }

            @Override
            public void startPrefixMapping(String prefix, String uri) {
              pending.put(prefix, uri);
            }

            @Override
            public void startElement(String uri, String local, String name, Attributes values) {
              var element = new Element(uri, local, name, locator.getLineNumber(), current);
              element.prefixes.putAll(pending);
              pending = new LinkedHashMap<>();
              for (int i = 0; i < values.getLength(); i++)
                element.attributes.put(values.getQName(i), values.getValue(i));
              if (current == null) root[0] = element;
              else current.content.add(element);
              current = element;
            }

            @Override
            public void endElement(String uri, String local, String name) {
              current = current.parent;
            }

            @Override
            public void characters(char[] text, int start, int length) {
              if (current != null) current.content.add(new String(text, start, length));
            }

            @Override
            public InputSource resolveEntity(String publicId, String systemId) {
              return new InputSource(new StringReader(""));
            }
          };
      reader.setContentHandler(handler);
      reader.setEntityResolver(handler);
      reader.setErrorHandler(handler);
      reader.parse(new InputSource(new StringReader(clean)));
    } catch (javax.xml.parsers.ParserConfigurationException | SAXException error) {
      throw new IOException("XML could not be parsed", error);
    }
    if (root[0] == null) throw new IOException("XML has no root element");
    return root[0];
  }
}
