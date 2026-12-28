package io.screentrace.parser.backend;

import io.screentrace.core.ApplicationGraph.SourceLocation;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads WSDL 1.1 documents and XML Schemas in the project: each operation, its address, SOAP
 * action, and the fields of its request and response. Imports are followed only to files the
 * project holds; nothing is downloaded.
 */
final class WsdlReader {
  record Operation(
      String portType,
      String service,
      String name,
      String namespace,
      String action,
      String soapVersion,
      String style,
      List<String> addresses,
      List<MessageField> request,
      List<MessageField> response,
      List<MessageField> faults,
      SourceLocation source,
      List<SourceLocation> addressSources) {}

  private record Definition(LineXml.Element element, String file, String namespace) {}

  /** Schema parts by "kind {namespace}name". */
  private final Map<String, Definition> schema = new HashMap<>();

  private final Map<String, Definition> messages = new HashMap<>();
  private final Map<String, Definition> portTypes = new HashMap<>();
  private final List<Definition> bindings = new ArrayList<>();
  private final List<Definition> services = new ArrayList<>();
  final List<Operation> operations = new ArrayList<>();

  /** Global elements by local name, for services that only carry a schema. */
  static WsdlReader read(XmlFiles xml) {
    var reader = new WsdlReader();
    for (var document : xml.documents) reader.collect(document);
    reader.operations();
    return reader;
  }

  private void collect(XmlFiles.Document document) {
    document
        .root()
        .walk(
            element -> {
              if (element.namespace.equals("http://www.w3.org/2001/XMLSchema")
                  && element.local.equals("schema")) {
                String namespace = element.get("targetNamespace");
                for (var child : element.children())
                  if (child.local.matches("element|complexType|simpleType|group|attributeGroup")
                      && !child.get("name").isEmpty())
                    schema.putIfAbsent(
                        key(child.local, namespace, child.get("name")),
                        new Definition(child, document.file(), namespace));
              }
              if (!element.namespace.equals("http://schemas.xmlsoap.org/wsdl/")) return;
              String namespace = targetNamespace(element);
              var definition = new Definition(element, document.file(), namespace);
              switch (element.local) {
                case "message" ->
                    messages.putIfAbsent(
                        key("message", namespace, element.get("name")), definition);
                case "portType" ->
                    portTypes.putIfAbsent(
                        key("portType", namespace, element.get("name")), definition);
                case "binding" -> bindings.add(definition);
                case "service" -> services.add(definition);
                default -> {
                  // types, imports and documentation are read where they are used
                }
              }
            });
  }

  private static String targetNamespace(LineXml.Element element) {
    for (var e = element; e != null; e = e.parent)
      if (!e.get("targetNamespace").isEmpty()) return e.get("targetNamespace");
    return "";
  }

  private static String key(String kind, String namespace, String name) {
    return kind + " {" + namespace + "}" + name;
  }

  /** The key of a prefixed name written in an element. */
  private static String key(String kind, LineXml.Element at, String qualified) {
    int colon = qualified.indexOf(':');
    return key(
        kind,
        at.prefix(colon < 0 ? "" : qualified.substring(0, colon)),
        qualified.substring(colon + 1));
  }

  private Definition find(
      Map<String, Definition> map, String kind, LineXml.Element at, String name) {
    var found = map.get(key(kind, at, name));
    if (found != null || name.contains(":")) return found;
    // An unprefixed name without a default namespace: the document's own.
    return map.get(key(kind, targetNamespace(at), name));
  }

  private void operations() {
    for (var portType : portTypes.values())
      for (var operation : portType.element().children("operation")) {
        String name = operation.get("name");
        String action = "", version = "", style = "", service = "";
        List<String> addresses = new ArrayList<>();
        List<SourceLocation> addressSources = new ArrayList<>();
        for (var binding : bindings) {
          var target =
              find(portTypes, "portType", binding.element(), binding.element().get("type"));
          if (target == null || target.element() != portType.element()) continue;
          for (var child : binding.element().children())
            if (child.local.equals("binding")) {
              if (version.isEmpty()) version = child.namespace.contains("soap12") ? "1.2" : "1.1";
              if (style.isEmpty()) style = child.get("style");
            }
          for (var bound : binding.element().children("operation"))
            if (bound.get("name").equals(name))
              for (var child : bound.children("operation")) {
                if (action.isEmpty()) action = child.get("soapAction");
                if (!child.get("style").isEmpty()) style = child.get("style");
              }
          for (var item : services)
            for (var port : item.element().children("port")) {
              String reference = port.get("binding");
              if (!reference
                  .substring(reference.indexOf(':') + 1)
                  .equals(binding.element().get("name"))) continue;
              if (service.isEmpty()) service = item.element().get("name");
              for (var address : port.children("address"))
                if (!address.get("location").isEmpty()
                    && !addresses.contains(address.get("location"))) {
                  addresses.add(address.get("location"));
                  addressSources.add(new SourceLocation(item.file(), address.line));
                }
            }
        }
        List<MessageField> faults = new ArrayList<>();
        for (var fault : operation.children("fault")) faults.addAll(message(fault));
        operations.add(
            new Operation(
                portType.element().get("name"),
                service,
                name,
                portType.namespace(),
                action,
                version,
                style.isEmpty() ? "document" : style,
                addresses,
                operation.child("input") == null ? List.of() : message(operation.child("input")),
                operation.child("output") == null ? List.of() : message(operation.child("output")),
                faults,
                new SourceLocation(portType.file(), operation.line),
                addressSources));
      }
    operations.sort(
        java.util.Comparator.comparing(Operation::namespace)
            .thenComparing(Operation::portType)
            .thenComparing(Operation::name));
  }

  private List<MessageField> message(LineXml.Element reference) {
    var message = find(messages, "message", reference, reference.get("message"));
    List<MessageField> result = new ArrayList<>();
    if (message == null) return result;
    for (var part : message.element().children("part")) {
      int[] budget = {800};
      if (!part.get("element").isEmpty()) {
        var definition = find(schema, "element", part, part.get("element"));
        String name = part.get("element");
        if (definition == null) {
          var field =
              new MessageField(
                  name.substring(name.indexOf(':') + 1),
                  "",
                  new SourceLocation(message.file(), part.line));
          field.type = "(找不到定義)";
          result.add(field);
        } else result.add(element(definition, new HashSet<>(), budget));
      } else {
        var field =
            new MessageField(part.get("name"), "", new SourceLocation(message.file(), part.line));
        type(field, part, part.get("type"), new HashSet<>(), budget);
        result.add(field);
      }
    }
    return result;
  }

  private MessageField element(Definition definition, Set<LineXml.Element> open, int[] budget) {
    var element = definition.element();
    var field =
        new MessageField(
            element.get("name"), "", new SourceLocation(definition.file(), element.line));
    content(field, element, definition.file(), open, budget);
    return field;
  }

  /** Fills in what an element's declaration says: its named type, or the type written inside. */
  private void content(
      MessageField field,
      LineXml.Element element,
      String file,
      Set<LineXml.Element> open,
      int[] budget) {
    if (budget[0]-- <= 0) return;
    if (!element.get("type").isEmpty()) type(field, element, element.get("type"), open, budget);
    else
      for (var child : element.children()) {
        if (child.local.equals("complexType")) complex(field, child, file, open, budget);
        if (child.local.equals("simpleType")) simple(field, child, open);
      }
    if (!element.get("fixed").isEmpty() && !Secrets.named(field.name))
      field.value = element.get("fixed");
  }

  private void type(
      MessageField field,
      LineXml.Element at,
      String name,
      Set<LineXml.Element> open,
      int[] budget) {
    String local = name.substring(name.indexOf(':') + 1);
    int colon = name.indexOf(':');
    if (at.prefix(colon < 0 ? "" : name.substring(0, colon))
        .equals("http://www.w3.org/2001/XMLSchema")) {
      field.type = local;
      return;
    }
    var complex = find(schema, "complexType", at, name);
    if (complex != null) {
      field.type = local;
      if (open.contains(complex.element())) {
        field.type = local + "(同上層結構)";
        return;
      }
      complex(field, complex.element(), complex.file(), open, budget);
      return;
    }
    var simple = find(schema, "simpleType", at, name);
    if (simple != null) simple(field, simple.element(), open);
    else field.type = local;
  }

  private void complex(
      MessageField field,
      LineXml.Element type,
      String file,
      Set<LineXml.Element> open,
      int[] budget) {
    if (!open.add(type)) return;
    try {
      particles(field, type, file, false, open, budget);
    } finally {
      open.remove(type);
    }
  }

  private void particles(
      MessageField field,
      LineXml.Element parent,
      String file,
      boolean choice,
      Set<LineXml.Element> open,
      int[] budget) {
    for (var child : parent.children()) {
      if (budget[0] <= 0) return;
      switch (child.local) {
        case "sequence", "all", "complexContent" ->
            particles(field, child, file, choice, open, budget);
        case "choice" -> particles(field, child, file, true, open, budget);
        case "extension", "restriction" -> {
          if (parent.local.equals("simpleContent")) {
            var value = new MessageField("");
            type(value, child, child.get("base"), open, budget);
            field.type = value.type;
          } else if (child.get("base").endsWith(":Array")) {
            // SOAP encoding: the item type is an attribute of the restriction.
            field.repeated = true;
            for (var attribute : child.all("attribute"))
              for (var entry : attribute.attributes.entrySet())
                if (entry.getKey().endsWith("arrayType"))
                  type(field, attribute, entry.getValue().replaceAll("\\[.*", ""), open, budget);
            continue;
          } else {
            var base = find(schema, "complexType", child, child.get("base"));
            if (base != null) complex(field, base.element(), base.file(), open, budget);
          }
          particles(field, child, file, choice, open, budget);
        }
        case "simpleContent" -> particles(field, child, file, choice, open, budget);
        case "group" -> {
          var group = find(schema, "group", child, child.get("ref"));
          if (group != null) particles(field, group.element(), group.file(), choice, open, budget);
        }
        case "element" -> {
          MessageField item;
          if (!child.get("ref").isEmpty()) {
            var target = find(schema, "element", child, child.get("ref"));
            item =
                target == null
                    ? new MessageField(MessageText.local(child.get("ref")))
                    : element(target, open, budget);
          } else {
            item = new MessageField(child.get("name"), "", new SourceLocation(file, child.line));
            content(item, child, file, open, budget);
          }
          String max = child.get("maxOccurs");
          if (max.equals("unbounded") || (max.matches("\\d+") && Integer.parseInt(max) > 1))
            item.repeated = true;
          item.required =
              !choice
                  && !child.get("minOccurs").equals("0")
                  && !child.get("nillable").equals("true");
          field.children.add(item);
        }
        case "attribute" -> {
          if (child.get("name").isEmpty()) continue;
          var item = new MessageField(child.get("name"), "", new SourceLocation(file, child.line));
          item.attribute = true;
          item.required = child.get("use").equals("required");
          content(item, child, file, open, budget);
          field.children.add(item);
        }
        default -> {
          // annotations, wildcards (xs:any) and identity constraints name no field
        }
      }
    }
  }

  private void simple(MessageField field, LineXml.Element type, Set<LineXml.Element> open) {
    var restriction = type.child("restriction");
    if (restriction == null) {
      field.type = "string";
      return;
    }
    if (!restriction.get("base").isEmpty() && open.add(type)) {
      type(field, restriction, restriction.get("base"), open, new int[] {10});
      open.remove(type);
    }
    List<String> limits = new ArrayList<>(), values = new ArrayList<>();
    for (var facet : restriction.children()) {
      if (facet.local.equals("enumeration")) values.add(facet.get("value"));
      else if (facet.local.matches("length|minLength|maxLength|totalDigits|fractionDigits|pattern"))
        limits.add(facet.local + " " + facet.get("value"));
    }
    if (!limits.isEmpty()) field.type += "(" + String.join(", ", limits) + ")";
    if (!values.isEmpty())
      field.value =
          String.join(" | ", values.subList(0, Math.min(20, values.size())))
              + (values.size() > 20 ? " …" : "");
  }
}
