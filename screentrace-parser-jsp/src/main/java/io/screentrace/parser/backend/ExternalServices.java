package io.screentrace.parser.backend;

import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.CallableDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.expr.ClassExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import io.screentrace.core.ApplicationGraph.ResolutionStatus;
import io.screentrace.core.ApplicationGraph.SourceLocation;
import io.screentrace.parser.backend.Calls.Built;
import io.screentrace.parser.backend.Calls.Effect;
import io.screentrace.parser.backend.Calls.Facts;
import io.screentrace.parser.backend.Calls.Kind;
import io.screentrace.parser.backend.Calls.Named;
import io.screentrace.parser.backend.ExternalModel.Address;
import io.screentrace.parser.backend.ExternalModel.Operation;
import io.screentrace.parser.backend.ExternalModel.Usage;
import io.screentrace.parser.backend.JavaProject.TypeInfo;
import io.screentrace.scanner.ProjectScanner.ProjectInventory;
import io.screentrace.scanner.SafeProjectFiles;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Puts together what the application asks of other systems: each operation, where it is, and the
 * fields sent and received. A WSDL says most; generated classes, hand-written messages and the code
 * that reads the answer say the rest. Where none does, the format is left open and says so.
 */
final class ExternalServices {
  private final ProjectInventory inventory;
  private final JavaProject project;
  private final ConfigFiles config;
  private final XmlFiles xml;
  private final Calls calls;
  private final WsdlReader wsdl;
  private final ServiceTypes types;
  private final ExternalModel model = new ExternalModel();
  private final Set<WsdlReader.Operation> usedWsdl = new HashSet<>();

  private ExternalServices(
      ProjectInventory inventory,
      JavaProject project,
      ConfigFiles config,
      XmlFiles xml,
      Calls calls) {
    this.inventory = inventory;
    this.project = project;
    this.config = config;
    this.xml = xml;
    this.calls = calls;
    wsdl = WsdlReader.read(xml);
    types = ServiceTypes.read(project, config, xml);
  }

  static ExternalModel read(
      ProjectInventory inventory,
      JavaProject project,
      ConfigFiles config,
      XmlFiles xml,
      Calls calls,
      List<Effect> effects) {
    var services = new ExternalServices(inventory, project, config, xml, calls);
    services.offered();
    services.typed();
    services.libraryInterfaces();
    for (var effect : effects)
      // A generated stub sends for its interface, which is listed with its format already.
      if (services.stub(effect.member())) continue;
      else if (Calls.remote(effect.kind())) services.request(effect);
      else if (effect.kind() == Kind.OTHER) services.other(effect);
    services.uncalled();
    return services.model;
  }

  private boolean stub(Node member) {
    var type = project.enclosing(member);
    return type != null
        && (types.services.containsKey(type.qualified())
            || project.libraryAncestors(type).stream()
                .anyMatch(n -> n.matches("(.*\\.)?Stub(Base)?")));
  }

  /** Services the project answers itself: annotated classes and Axis 1 deployment files. */
  private void offered() {
    for (var type : project.types()) {
      if (!(type.node() instanceof ClassOrInterfaceDeclaration c) || c.isInterface()) continue;
      if (JavaProject.annotation(c, "WebService") == null) continue;
      model.offered.add(type.name());
      for (var parent : project.ancestors(type))
        if (parent.isInterface()) model.offered.add(parent.name());
      for (String member : List.of("name", "serviceName", "portName", "endpointInterface")) {
        String value =
            MappingReader.text(JavaProject.member(JavaProject.annotation(c, "WebService"), member));
        if (value != null) model.offered.add(value.substring(value.lastIndexOf('.') + 1));
      }
    }
    for (var document : xml.documents)
      if (document.root().namespace.contains("axis/wsdd")
          || document.file().endsWith("services.xml"))
        for (var service : document.root().all("service"))
          if (!service.get("name").isEmpty()) model.offered.add(service.get("name"));
  }

  private boolean offered(WsdlReader.Operation operation) {
    return model.offered.contains(operation.portType())
        || model.offered.contains(operation.service());
  }

  // ---- calls through an interface or a generated class

  private void typed() {
    for (var call : calls.typedCalls) {
      var service = service(call.type());
      if (service == null) continue;
      var found = service.operations.get(call.call().getNameAsString());
      if (found == null) continue; // a getter of the stub's own settings
      if (model.offered.contains(call.type().name())) continue;
      var described = described(service, found.name());
      var operation =
          model.operation(
              "typed|" + service.type.qualified() + "|" + call.call().getNameAsString());
      if (operation.usages.isEmpty()) {
        operation.protocol = service.client.startsWith("Feign") ? "HTTP" : "SOAP";
        operation.service = service.name;
        operation.name = found.name();
        operation.client = service.client;
        operation.method = found.httpMethod();
        operation.namespace = service.namespace;
        operation.action = found.action();
        operation.definition = found.source();
        operation.request = found.request();
        operation.response = found.response();
        operation.requestBasis = operation.responseBasis = service.client;
        if (described != null) describe(operation, described);
        for (var address : service.addresses)
          address(
              operation,
              join(address.value(), found.path()),
              address.key(),
              address.source(),
              true);
        beans(operation, service.type.qualified());
        if (service.client.startsWith("Spring"))
          operation.protocol = protocol(service.type.qualified());
      }
      endpoints(operation, call.member());
      operation.usages.add(usage(call.member(), project.source(call.call()), List.of()));
    }
    for (var operation : model.operations.values()) {
      if (operation.addresses.isEmpty()) operation.notes.add("找不到服務位址的設定");
    }
  }

  private static String join(String base, String path) {
    if (path.isEmpty()) return base;
    return base.replaceFirst("/$", "") + (path.startsWith("/") ? path : "/" + path);
  }

  private ServiceTypes.Service service(TypeInfo type) {
    var service = types.services.get(type.qualified());
    if (service != null) return service;
    for (var parent : project.ancestors(type))
      if (types.services.containsKey(parent.qualified()))
        return types.services.get(parent.qualified());
    return null;
  }

  /** The WSDL operation behind a generated one, when exactly one fits. */
  private WsdlReader.Operation described(ServiceTypes.Service service, String name) {
    var fitting =
        wsdl.operations.stream()
            .filter(o -> o.name().equalsIgnoreCase(name))
            .filter(
                o ->
                    o.portType().equals(service.portType)
                        || o.portType().equals(service.type.name())
                        || o.service().equals(service.name))
            .toList();
    if (fitting.size() > 1 && !service.namespace.isEmpty())
      fitting = fitting.stream().filter(o -> o.namespace().equals(service.namespace)).toList();
    return fitting.size() == 1 ? fitting.get(0) : null;
  }

  private void describe(Operation operation, WsdlReader.Operation found) {
    usedWsdl.add(found);
    operation.protocol = "SOAP";
    if (!found.service().isEmpty()) operation.service = found.service();
    else if (operation.service.isEmpty()) operation.service = found.portType();
    operation.name = found.name();
    operation.namespace = found.namespace();
    if (!found.action().isEmpty()) operation.action = found.action();
    operation.soapVersion = found.soapVersion();
    operation.style = found.style();
    operation.definition = found.source();
    operation.request = found.request();
    operation.response = found.response();
    operation.faults = found.faults();
    operation.requestBasis = operation.responseBasis = "WSDL";
    for (int i = 0; i < found.addresses().size(); i++)
      address(operation, found.addresses().get(i), null, found.addressSources().get(i), true);
  }

  /** Clients Spring builds: the address is a property of the bean. */
  private void beans(Operation operation, String type) {
    for (var bean : xml.beans)
      if (type.equals(bean.value("serviceInterface", "portInterface", "serviceClass")))
        for (String name : List.of("endpointAddress", "address", "serviceUrl", "wsdlDocumentUrl"))
          if (bean.values().containsKey(name))
            configured(operation, bean.values().get(name), bean.source());
    for (var document : xml.documents)
      document
          .root()
          .walk(
              element -> {
                if (element.local.matches("client|remoting-destination")
                    && type.equals(element.get("serviceClass"))
                    && !element.get("address").isEmpty())
                  configured(
                      operation,
                      element.get("address"),
                      new SourceLocation(document.file(), element.line));
              });
  }

  private String protocol(String type) {
    for (var bean : xml.beans)
      if (type.equals(bean.value("serviceInterface", "portInterface"))) {
        if (bean.type().contains("Hessian")) return "HESSIAN";
        if (bean.type().contains("HttpInvoker")) return "HTTP_INVOKER";
        if (bean.type().contains("Rmi")) return "RMI";
      }
    return "SOAP";
  }

  /** Clients whose interface comes from a library: what is called shows, the format does not. */
  private void libraryInterfaces() {
    Map<String, Set<String>> names = new TreeMap<>(); // simple name -> configured qualified names
    for (var bean : xml.beans) {
      if (!bean.type().endsWith("ProxyFactoryBean")) continue;
      String name = bean.value("serviceInterface", "portInterface", "serviceClass");
      if (name != null && project.qualified(name) == null)
        names.computeIfAbsent(simple(name), k -> new TreeSet<>()).add(name);
    }
    for (var document : xml.documents)
      for (var client : document.root().all("client")) {
        String name = client.get("serviceClass");
        if (!name.isEmpty() && project.qualified(name) == null)
          names.computeIfAbsent(simple(name), k -> new TreeSet<>()).add(name);
      }
    for (var unit : project.units())
      for (var call : unit.findAll(MethodCallExpr.class)) {
        if (!call.getNameAsString().matches("getPort|setServiceClass|createProxy")) continue;
        for (var argument : call.getArguments())
          if (argument instanceof ClassExpr literal) {
            var type = project.type(literal.getType(), call);
            if (type.info() == null)
              names.computeIfAbsent(simple(type.name()), k -> new TreeSet<>()).add(type.name());
          }
      }
    // An interface the project holds without a sign of its own (no annotation):
    // JaxWsProxyFactoryBean.
    if (names.isEmpty()) return;
    for (var unit : project.units())
      for (var call : unit.findAll(MethodCallExpr.class)) {
        var scope = call.getScope().orElse(null);
        if (scope == null) continue;
        var type = project.typeOf(scope);
        if (type.info() != null || !names.containsKey(simple(type.name()))) continue;
        Node member = member(call);
        String interfaceName = simple(type.name());
        String name = call.getNameAsString();
        if (name.matches("getClass|hashCode|toString|equals")) continue;
        var operation = model.operation("library|" + interfaceName + "|" + name);
        if (operation.usages.isEmpty()) {
          operation.protocol = "SOAP";
          operation.service = interfaceName;
          operation.name = name;
          operation.client = "介面在外部套件裡";
          operation.definition = project.source(call);
          var described =
              wsdl.operations.stream()
                  .filter(
                      o -> o.name().equalsIgnoreCase(name) && o.portType().equals(interfaceName))
                  .toList();
          if (described.size() == 1) describe(operation, described.get(0));
          else {
            operation.resolution = ResolutionStatus.UNRESOLVED;
            operation.notes.add("介面 " + interfaceName + " 在外部套件裡，專案沒有它的 WSDL 或原始碼，格式無法得知");
          }
          for (String qualified : names.get(interfaceName)) beans(operation, qualified);
        }
        endpoints(operation, member);
        operation.usages.add(usage(member, project.source(call), List.of()));
      }
  }

  private static String simple(String name) {
    return name.substring(name.lastIndexOf('.') + 1);
  }

  private Node member(Node node) {
    var callable = project.callable(node);
    if (callable != null) return callable;
    return node.findAncestor(com.github.javaparser.ast.body.FieldDeclaration.class)
        .map(f -> (Node) f)
        .orElse(node);
  }

  /** The address the calling class sets on its client, in the same method or another. */
  private void endpoints(Operation operation, Node member) {
    List<Node> places = new ArrayList<>(List.of(member));
    places.addAll(calls.facts(member).helpers);
    var owner = project.enclosing(member);
    if (owner != null) {
      places.addAll(owner.node().getConstructors());
      places.addAll(owner.node().getMethods());
    }
    for (var place : places) {
      var endpoint = calls.facts(place).endpoint;
      if (endpoint.isEmpty()) continue;
      for (var text : endpoint) address(operation, text);
      return;
    }
  }

  // ---- addresses

  private void configured(Operation operation, String value, SourceLocation source) {
    for (var setting : config.expand(ConfigFiles.placeholderKey(value), value, source))
      address(
          operation,
          setting.value().replaceFirst("(?i)\\?wsdl$", ""),
          setting.key(),
          setting.source(),
          !setting.value().contains("${"));
  }

  private void address(Operation operation, TextValue text) {
    String url = text.readable().strip();
    if (url.isEmpty()) return;
    String key = text.keys().isEmpty() ? null : String.join(", ", text.keys());
    address(operation, url, key, text.source(), text.known());
  }

  private static void address(
      Operation operation, String url, String key, SourceLocation source, boolean known) {
    String shown = Secrets.url(url);
    if (shown.length() > 300) shown = shown.substring(0, 300) + "…";
    var before = operation.addresses.get(shown);
    if (before == null || (before.key() == null && key != null))
      operation.addresses.put(shown, new Address(shown, key, source, known));
  }

  // ---- requests the program writes itself

  private void request(Effect effect) {
    var facts = gather(effect);
    boolean shared = effect.facts().containsKey("shared");
    var addresses = effect.text("address");
    var body = effect.text("body");
    boolean fromFile = false;
    if (!shared && body.stream().allMatch(TextValue::nothingWritten)) {
      var template = template(effect);
      if (template != null) body = List.of(template);
      fromFile = template != null;
    }
    TextValue message =
        body.stream()
            .filter(t -> MessageText.xml(t.render()) || MessageText.json(t.render()))
            .findFirst()
            .orElse(null);
    List<MessageField> roots =
        message != null && MessageText.xml(message.render())
            ? MessageText.distinct(MessageText.readXml(message))
            : List.of();
    var envelope =
        roots.stream().filter(r -> r.name.equalsIgnoreCase("Envelope")).findFirst().orElse(null);
    if (envelope == null && !roots.isEmpty())
      // The envelope is put around the content elsewhere, or its start is not a literal.
      envelope =
          roots.stream()
              .filter(r -> r.children.stream().anyMatch(c -> c.name.equals("Body")))
              .findFirst()
              .orElse(null);
    boolean soap =
        envelope != null || !effect.text("action").isEmpty() || effect.kind() != Kind.HTTP;
    var operation =
        soap
            ? soap(effect, facts, message, roots, envelope, shared)
            : http(effect, facts, message, roots, shared);
    if (fromFile && operation.requestBasis.startsWith("程式組出的"))
      operation.requestBasis = "範本檔 " + message.source().file().replaceFirst(".*/", "");
  }

  private Operation soap(
      Effect effect,
      List<Facts> facts,
      TextValue message,
      List<MessageField> roots,
      MessageField envelope,
      boolean shared) {
    MessageField content = null, header = null;
    if (envelope != null)
      for (var child : envelope.children) {
        if (child.name.equals("Body") && !child.children.isEmpty()) content = child.children.get(0);
        if (child.name.equals("Header")) header = child;
      }
    else if (!roots.isEmpty()) content = roots.get(0);
    var own = facts.get(0);
    var built = content == null ? built(facts, false) : List.<MessageField>of();
    if (content == null && !built.isEmpty()) content = built.get(0);
    String action = text(effect.text("action")).replaceAll("^\"|\"$", "");
    String name =
        content != null
            ? content.name
            : !effect.text("operation").isEmpty()
                ? text(effect.text("operation"))
                : action.isEmpty() ? "" : action.replaceFirst("^.*[/#:]", "");
    String namespace =
        content == null || message == null
            ? ""
            : MessageText.namespace(message.render(), content.name);
    var described = byName(name, namespace, action);
    String place = place(effect);
    var operation =
        model.operation(
            described != null
                ? "wsdl|"
                    + described.namespace()
                    + "|"
                    + described.portType()
                    + "|"
                    + described.name()
                : name.isEmpty()
                    ? "unknown|" + place
                    : "soap|"
                        + namespace
                        + "|"
                        + name
                        + "|"
                        + (namespace.isEmpty() ? path(effect) : ""));
    boolean first = operation.usages.isEmpty();
    if (first) {
      operation.protocol = "SOAP";
      operation.name = name;
      operation.namespace = namespace;
      operation.action = action;
      operation.client =
          switch (effect.kind()) {
            case HTTP -> "程式自己組 XML，用 HTTP 送出";
            case AXIS_CALL -> "Axis 1 動態呼叫";
            case SOAP_CONNECTION -> "SAAJ";
            case AXIS_CLIENT -> "Axis 2 動態呼叫";
            case SPRING_WS -> "Spring WS";
            default -> "CXF 動態呼叫";
          };
      operation.definition =
          message != null && message.source() != null
              ? message.source()
              : project.source(effect.node());
      if (message != null)
        operation.soapVersion =
            message.render().contains("2003/05/soap-envelope")
                ? "1.2"
                : message.render().contains("schemas.xmlsoap.org/soap/envelope") ? "1.1" : "";
      if (described != null) describe(operation, described);
    }
    if (header != null) operation.soapHeader = merge(operation.soapHeader, header.children);
    if (operation.requestBasis.isEmpty() || !operation.requestBasis.equals("WSDL")) {
      if (content != null) {
        operation.request = merge(operation.request, List.of(content));
        operation.requestBasis = message != null ? "程式組出的 XML" : "程式逐一加入的元素";
      } else if (!own.rpcParameters.isEmpty()) {
        operation.request = merge(operation.request, fields(own.rpcParameters));
        operation.requestBasis = "addParameter 的設定";
      } else typeFields(operation, effect, own, true);
    }
    if (operation.service.isEmpty()) operation.service = host(effect);
    finish(operation, effect, facts, shared);
    return operation;
  }

  /** The WSDL operation a written message is for, when only one has its element name. */
  private WsdlReader.Operation byName(String name, String namespace, String action) {
    List<WsdlReader.Operation> fitting = new ArrayList<>();
    for (var operation : wsdl.operations) {
      boolean element =
          operation.request().stream().anyMatch(f -> f.name.equals(name))
              || operation.name().equals(name);
      boolean sameAction = !action.isEmpty() && action.equals(operation.action());
      if ((element || sameAction) && !offered(operation)) fitting.add(operation);
    }
    if (fitting.size() > 1 && !namespace.isEmpty())
      fitting = fitting.stream().filter(o -> o.namespace().equals(namespace)).toList();
    if (fitting.size() > 1 && !action.isEmpty())
      fitting = fitting.stream().filter(o -> o.action().equals(action)).toList();
    return fitting.size() == 1 ? fitting.get(0) : null;
  }

  private Operation http(
      Effect effect,
      List<Facts> facts,
      TextValue message,
      List<MessageField> roots,
      boolean shared) {
    var own = facts.get(0);
    String method =
        effect.facts().getOrDefault("method", shared ? "" : text(effect.text("method")));
    if (method.isEmpty() && effect.kind() == Kind.HTTP && !shared)
      // HttpURLConnection sends GET unless something is written to it.
      method = message == null && own.body.isEmpty() ? "GET" : "POST";
    if (!method.matches("[A-Z]+")) method = "";
    String path = path(effect);
    var operation =
        model.operation(
            path.isEmpty() ? "unknown|" + place(effect) : "http|" + path + "|" + method);
    boolean first = operation.usages.isEmpty();
    if (first) {
      operation.protocol = "HTTP";
      operation.method = method;
      operation.name = path.isEmpty() ? "" : path;
      operation.service = host(effect);
      operation.client = "HTTP";
      operation.definition = project.source(effect.node());
    }
    // Query parameters are fields of the request; their values stay out of the address.
    List<MessageField> parameters = new ArrayList<>();
    for (var address : effect.text("address")) parameters.addAll(query(address));
    if (!shared)
      for (var field : fields(own.parameters)) {
        field.place = method.equals("GET") ? "query" : "form";
        parameters.add(field);
      }
    operation.request = merge(operation.request, parameters);
    if (!parameters.isEmpty()) operation.requestBasis = "網址與表單參數";
    if (message != null) {
      boolean json = roots.isEmpty();
      operation.request =
          merge(
              operation.request,
              json ? MessageText.distinct(MessageText.readJson(message)) : roots);
      operation.requestBasis = json ? "程式組出的 JSON" : "程式組出的 XML";
      if (operation.contentType.isEmpty())
        operation.contentType = json ? "application/json" : "text/xml";
    } else if (!shared && !own.json.isEmpty() && !method.equals("GET")) {
      operation.request = merge(operation.request, built(facts, true));
      operation.requestBasis = "程式組出的 JSON";
    } else if (!method.equals("GET")
        && !entries(effect.facts().getOrDefault("bodyMap", shared ? null : own.bodyMap), facts)
            .isEmpty()) {
      boolean form =
          text(effect.text("contentType")).contains("form") || !operation.request.isEmpty();
      var fields =
          entries(effect.facts().getOrDefault("bodyMap", shared ? null : own.bodyMap), facts);
      if (form) fields.forEach(f -> f.place = "form");
      operation.request = merge(operation.request, fields);
      operation.requestBasis = form ? "表單參數" : "程式放進 Map 的內容";
      if (operation.contentType.isEmpty() && !form) operation.contentType = "application/json";
    } else if (!method.equals("GET") && !form(effect).isEmpty()) {
      operation.request = merge(operation.request, form(effect));
      operation.requestBasis = "程式組出的表單內容";
      if (operation.contentType.isEmpty())
        operation.contentType = "application/x-www-form-urlencoded";
    } else typeFields(operation, effect, own, true);
    finish(operation, effect, facts, shared);
    return operation;
  }

  /** {@code "to=" + receiver + "&message=" + text}, written as the request's body. */
  private static List<MessageField> form(Effect effect) {
    for (var body : effect.text("body"))
      if (body.render().matches("(?s)[\\w.\\[\\]-]+=[^<>{]*"))
        return pairs(body, body.render(), "form");
    return List.of();
  }

  /** The entries of a map the request sends, with the maps put into it. */
  private static List<MessageField> entries(String map, List<Facts> facts) {
    if (map == null) return List.of();
    for (var item : facts) {
      var fields = entries(map, item, new java.util.HashSet<>());
      if (!fields.isEmpty()) return fields;
    }
    return List.of();
  }

  private static List<MessageField> entries(String map, Facts facts, Set<String> open) {
    if (!open.add(map)) return List.of();
    List<MessageField> result = new ArrayList<>();
    for (var part : facts.mapped) {
      if (!map.equals(part.owner())) continue;
      var field = new MessageField(part.named().name(), part.named().type(), part.named().source());
      var children = part.variable() == null ? null : entries(part.variable(), facts, open);
      if (children != null && !children.isEmpty()) {
        field.type = "object";
        field.children.addAll(children);
      } else value(field, part.named().value());
      result.add(field);
    }
    open.remove(map);
    return MessageText.distinct(result);
  }

  /** The class a request or an answer is turned from or into. */
  private void typeFields(Operation operation, Effect effect, Facts own, boolean request) {
    String name = effect.facts().get(request ? "requestType" : "responseType");
    TypeInfo type = name == null ? null : project.qualified(name);
    if (type == null) type = own.responseTypes.get(request ? "request" : "response");
    if (type == null) return;
    var fields = types.fieldsOf(type);
    if (fields.isEmpty()) return;
    boolean root = operation.protocol.equals("SOAP");
    if (root) {
      var element = new MessageField(rootName(type), type.name(), project.source(type.node()));
      element.children.addAll(fields);
      fields = List.of(element);
    }
    if (request) {
      operation.request = merge(operation.request, fields);
      operation.requestBasis = "類別 " + type.name();
    } else {
      operation.response = merge(operation.response, fields);
      operation.responseBasis = "類別 " + type.name();
      if ("true".equals(effect.facts().get("responseMany")))
        operation.notes.add("回應是一個清單，欄位為其中每一筆");
    }
  }

  private static String rootName(TypeInfo type) {
    if (type.node() instanceof ClassOrInterfaceDeclaration c) {
      var annotation = JavaProject.annotation(c, "XmlRootElement");
      String name =
          annotation == null ? null : MappingReader.text(JavaProject.member(annotation, "name"));
      if (name != null) return name;
    }
    return type.name();
  }

  /** What every kind of request shares: headers, addresses, the answer and who sends it. */
  private void finish(Operation operation, Effect effect, List<Facts> facts, boolean shared) {
    var own = facts.get(0);
    if (!shared) {
      operation.headers = merge(operation.headers, headers(facts));
      String type = text(effect.text("contentType"));
      if (!type.isEmpty() && type.length() < 100) operation.contentType = type;
      if (operation.contentType.isEmpty())
        for (var header : operation.headers)
          if (header.name.equalsIgnoreCase("Content-Type") && header.value != null)
            operation.contentType = header.value;
    } else operation.notes.add("同一個方法送出多個請求，標頭與內容無法分辨屬於哪一個");
    for (var address : effect.text("address")) address(operation, address);
    if (operation.addresses.isEmpty()
        || operation.addresses.values().stream().noneMatch(Address::known))
      operation.notes.add("服務位址要到執行時才知道");
    if (!operation.responseBasis.equals("WSDL")) {
      for (var item : facts) {
        if (!operation.response.isEmpty()) break;
        typeFields(operation, effect, item, false);
      }
      if (operation.response.isEmpty() || operation.responseBasis.startsWith("讀取")) {
        List<Named> reads = new ArrayList<>();
        for (var item : facts) reads.addAll(item.reads);
        if (!reads.isEmpty()) {
          operation.response = merge(operation.response, tree(reads));
          operation.responseBasis = "讀取回應的程式";
          operation.notes.add("回應欄位由程式讀了哪些名稱反推，服務實際可能回傳更多");
        }
      }
      if (operation.response.isEmpty() && own.returnType != null) {
        operation.response =
            List.of(new MessageField("return", own.returnType, project.source(effect.node())));
        operation.responseBasis = "setReturnType 的設定";
      }
    }
    if (operation.request.isEmpty() && !operation.method.equals("GET"))
      operation.notes.add("看不出送出的內容格式");
    if (operation.response.isEmpty()) operation.notes.add("看不出回應的內容格式");
    if (operation.name.isEmpty()) operation.resolution = ResolutionStatus.UNRESOLVED;
    operation.usages.add(usage(effect.member(), project.source(effect.node()), effect.through()));
  }

  /**
   * What the sending method says, then the ones between, then those it calls to read the answer.
   */
  private List<Facts> gather(Effect effect) {
    Set<Node> members = new LinkedHashSet<>();
    if (!effect.through().isEmpty()) members.add(effect.through().get(0));
    members.add(effect.member());
    members.addAll(effect.through());
    for (int round = 0; round < 2; round++)
      for (var member : List.copyOf(members)) members.addAll(calls.facts(member).helpers);
    return members.stream().map(calls::facts).toList();
  }

  private static List<MessageField> headers(List<Facts> facts) {
    List<MessageField> result = new ArrayList<>();
    for (var item : facts) result.addAll(fields(item.headers));
    return MessageText.distinct(result);
  }

  private static List<MessageField> fields(List<Named> named) {
    List<MessageField> result = new ArrayList<>();
    for (var item : named) {
      var field = new MessageField(item.name(), item.type(), item.source());
      value(field, item.value());
      result.add(field);
    }
    return MessageText.distinct(result);
  }

  private static void value(MessageField field, List<TextValue> values) {
    if (values.isEmpty()) return;
    if (values.stream().allMatch(TextValue::known)) {
      String all = String.join(" | ", values.stream().map(TextValue::render).distinct().toList());
      if (Secrets.named(field.name) || Secrets.account(field.name)) field.value = Secrets.HIDDEN;
      else if (!all.isBlank() && all.length() <= 80) field.value = all;
    } else {
      String expression = values.get(0).readable();
      field.expression =
          values.get(0).nothingWritten() && values.get(0).parts().size() == 1
              ? expression.replaceAll("^\\{(.*)}$", "$1")
              : expression;
    }
  }

  /** Names read from an answer, nested as their paths say. */
  private static List<MessageField> tree(List<Named> reads) {
    var root = new MessageField("");
    for (var read : reads) {
      var at = root;
      for (String step : read.name().split("/")) {
        if (step.matches("Envelope|Body")) continue;
        MessageField next = null;
        boolean attribute = step.startsWith("@");
        String name = attribute ? step.substring(1) : step;
        for (var child : at.children)
          if (child.name.equals(name) && child.attribute == attribute) next = child;
        if (next == null) {
          next = new MessageField(name, "", read.source());
          next.attribute = attribute;
          at.children.add(next);
        }
        at = next;
      }
      if (at.type.isEmpty() && at != root) at.type = read.type();
    }
    return root.children;
  }

  /** Messages built element by element or property by property, nested by the variables used. */
  private static List<MessageField> built(List<Facts> facts, boolean json) {
    List<MessageField> roots = new ArrayList<>();
    for (var item : facts) {
      List<Built> parts = json ? item.json : item.built;
      if (parts.isEmpty()) continue;
      Map<String, MessageField> byVariable = new java.util.LinkedHashMap<>();
      List<MessageField> fields = new ArrayList<>();
      for (var part : parts) {
        var field =
            new MessageField(part.named().name(), part.named().type(), part.named().source());
        value(field, part.named().value());
        fields.add(field);
        if (part.variable() != null) byVariable.putIfAbsent(part.variable(), field);
      }
      Map<String, String> owners = new java.util.HashMap<>();
      for (String[] pair : item.inside) owners.putIfAbsent(pair[1], pair[0]);
      for (int i = 0; i < parts.size(); i++) {
        var part = parts.get(i);
        var field = fields.get(i);
        if (part.variable() != null && item.content.containsKey(part.variable()))
          value(field, item.content.get(part.variable()));
        MessageField owner = part.owner() == null ? null : byVariable.get(part.owner());
        if (owner == null && part.variable() != null && owners.containsKey(part.variable()))
          owner = byVariable.get(owners.get(part.variable()));
        if (owner == null || owner == field || holds(field, owner)) roots.add(field);
        else {
          owner.children.add(field);
          if (json) {
            owner.expression = null;
            owner.type = "object";
          }
        }
      }
      if (!roots.isEmpty()) break;
    }
    return MessageText.distinct(roots);
  }

  private static boolean holds(MessageField field, MessageField sought) {
    return field == sought || field.children.stream().anyMatch(c -> holds(c, sought));
  }

  /** The fields of both, each once, with what either says about it. */
  static List<MessageField> merge(List<MessageField> known, List<MessageField> more) {
    if (known.isEmpty()) return new ArrayList<>(more);
    List<MessageField> result = new ArrayList<>(known);
    for (var field : more) {
      MessageField same = null;
      for (var item : result)
        if (item.name.equals(field.name) && item.attribute == field.attribute) same = item;
      if (same == null) {
        result.add(field);
        continue;
      }
      if (same == field) continue;
      if (same.type.isEmpty()) same.type = field.type;
      if (same.value != null
          && field.value != null
          && !List.of(same.value.split(" \\| ")).contains(field.value)
          && same.value.length() < 200) same.value += " | " + field.value;
      if (same.expression == null) same.expression = field.expression;
      same.repeated |= field.repeated;
      var children = merge(same.children, field.children);
      if (children.size() > same.children.size()) {
        same.children.clear();
        same.children.addAll(children);
      }
    }
    return result;
  }

  private static List<MessageField> query(TextValue address) {
    String text = address.render();
    int from = text.indexOf('?');
    return from < 0 ? List.of() : pairs(address, text.substring(from + 1), "query");
  }

  private static List<MessageField> pairs(TextValue address, String text, String place) {
    List<MessageField> result = new ArrayList<>();
    for (String pair : text.split("&")) {
      int equals = pair.indexOf('=');
      String name = equals < 0 ? pair : pair.substring(0, equals);
      if (!name.matches("[\\w.\\[\\]-]+") || name.equalsIgnoreCase("wsdl")) continue;
      var field = new MessageField(name, "", address.source());
      field.place = place;
      String value = equals < 0 ? "" : pair.substring(equals + 1);
      if (value.indexOf(TextValue.OPEN) >= 0)
        field.expression = address.fill(value).replaceAll("^\\{(.*)}$", "$1");
      else if (!value.isEmpty())
        field.value = Secrets.named(name) || Secrets.account(name) ? Secrets.HIDDEN : value;
      result.add(field);
    }
    return result;
  }

  /** A request text kept in a file of its own, named in the sending method. */
  private TextValue template(Effect effect) {
    Set<Node> members = new LinkedHashSet<>(List.of(effect.member()));
    members.addAll(effect.through());
    for (var member : List.copyOf(members)) members.addAll(calls.facts(member).helpers);
    for (var member : members)
      for (var literal : member.findAll(StringLiteralExpr.class)) {
        String name = literal.asString().replaceFirst("^(classpath:)?/*", "");
        if (!name.matches("[\\w./-]+\\.(xml|vm|ftl|json|txt|tpl)")) continue;
        for (Path file : inventory.files()) {
          String relative = inventory.root().relativize(file).toString().replace('\\', '/');
          if (!("/" + relative).endsWith("/" + name) || ConfigFiles.testSource(relative)) continue;
          try {
            String text =
                SafeProjectFiles.readUtf8Limited(
                    inventory.root(), file, SafeProjectFiles.MAX_XML_FILE_BYTES);
            if (MessageText.xml(text) || MessageText.json(text)) return lines(text, relative);
          } catch (Exception ignored) {
            // Without its text the format stays open, and the operation says so.
          }
        }
      }
    return null;
  }

  /** A file's text with the line of each part. */
  private static TextValue lines(String text, String file) {
    List<TextValue.Part> parts = new ArrayList<>();
    int from = 0, line = 1;
    while (from < text.length()) {
      int end = text.indexOf('\n', from);
      end = end < 0 ? text.length() : end + 1;
      parts.add(
          new TextValue.Part(
              text.substring(from, end), null, -1, null, new SourceLocation(file, line++)));
      from = end;
    }
    return new TextValue(parts, Set.of(), false);
  }

  private static String text(List<TextValue> values) {
    return values.isEmpty() || !values.get(0).known() ? "" : values.get(0).render().strip();
  }

  /** The address without its host, so the same service in two environments is one. */
  private static String path(Effect effect) {
    for (var address : effect.text("address")) {
      if (address.nothingWritten()) continue;
      String path = Secrets.url(address.readable()).replaceFirst("(?i)^https?://[^/]*", "");
      return path.isEmpty() ? "/" : path;
    }
    return "";
  }

  private static String host(Effect effect) {
    for (var address : effect.text("address")) {
      if (!address.keys().isEmpty()) return String.join(", ", address.keys());
      var host =
          java.util.regex.Pattern.compile("(?i)^https?://([^/]+)")
              .matcher(Secrets.url(address.readable()));
      if (host.find()) return host.group(1);
    }
    return "";
  }

  private String place(Effect effect) {
    return label(effect.member()) + "|" + project.file(effect.member());
  }

  // ---- other ways out

  private void other(Effect effect) {
    String protocol = effect.facts().get("protocol");
    String address =
        effect.text("address").stream()
            .map(TextValue::readable)
            .findFirst()
            .map(Secrets::url)
            .orElse("");
    var operation =
        model.operation("other|" + protocol + "|" + (address.isEmpty() ? place(effect) : address));
    operation.protocol = protocol;
    operation.name = address;
    operation.service = protocol;
    operation.client = protocol;
    if (operation.definition == null) operation.definition = project.source(effect.node());
    for (var text : effect.text("address")) address(operation, text);
    operation.notes.add("只列出這個連線，傳送的內容格式沒有分析");
    if (address.isEmpty()) operation.resolution = ResolutionStatus.UNRESOLVED;
    operation.usages.add(usage(effect.member(), project.source(effect.node()), effect.through()));
  }

  // ---- definitions nothing was seen to call

  /**
   * A WSDL none of whose operations is called still tells of a service; one that is, needs no list.
   */
  private void uncalled() {
    Set<String> called = new HashSet<>();
    for (var operation : usedWsdl) called.add(operation.namespace() + "|" + operation.portType());
    for (var found : wsdl.operations) {
      if (usedWsdl.contains(found)
          || offered(found)
          || called.contains(found.namespace() + "|" + found.portType())) continue;
      var operation =
          model.operation(
              "wsdl|" + found.namespace() + "|" + found.portType() + "|" + found.name());
      describe(operation, found);
      operation.client = "只有 WSDL";
      operation.resolution = ResolutionStatus.INFERRED;
      operation.notes.add("專案有這個服務的 WSDL，但找不到呼叫它的程式");
    }
  }

  private Usage usage(Node member, SourceLocation source, List<Node> through) {
    var usage = new Usage();
    usage.member = member;
    usage.in = label(member);
    usage.source = source;
    usage.via = String.join(" → ", through.stream().map(this::label).toList());
    return usage;
  }

  private String label(Node member) {
    if (member instanceof CallableDeclaration<?> callable) {
      String label = project.label(callable);
      return label.endsWith("#jspPage") ? project.file(member) : label;
    }
    var owner = project.enclosing(member);
    return owner == null ? project.file(member) : owner.name();
  }
}
