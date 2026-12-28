package io.screentrace.parser.backend;

import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.expr.StringLiteralExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithAnnotations;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.Type;
import io.screentrace.core.ApplicationGraph.SourceLocation;
import io.screentrace.parser.backend.JavaProject.TypeInfo;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Java types that stand for another system: interfaces and stubs generated from a WSDL (JAX-WS,
 * Axis 1, Axis 2), Feign clients, and the classes that carry requests and responses.
 */
final class ServiceTypes {
  record Operation(
      String name,
      String action,
      List<MessageField> request,
      List<MessageField> response,
      SourceLocation source,
      String httpMethod,
      String path) {}

  static final class Service {
    final TypeInfo type;
    final String client;
    String name = "";
    String portType = "";
    String namespace = "";
    final List<ConfigFiles.Setting> addresses = new ArrayList<>();
    final Map<String, Operation> operations = new LinkedHashMap<>();

    Service(TypeInfo type, String client) {
      this.type = type;
      this.client = client;
    }
  }

  private final JavaProject project;
  private final ConfigFiles config;

  /** By the qualified name of the interface or stub the program calls. */
  final Map<String, Service> services = new TreeMap<>();

  private ServiceTypes(JavaProject project, ConfigFiles config) {
    this.project = project;
    this.config = config;
  }

  static ServiceTypes read(JavaProject project, ConfigFiles config, XmlFiles xml) {
    var types = new ServiceTypes(project, config);
    for (var type : project.types())
      if (type.node() instanceof ClassOrInterfaceDeclaration c) {
        types.annotated(type, c);
        types.axis(type, c);
        types.axisTwo(type, c);
        types.feign(type, c);
      }
    // An interface Spring turns into a client, without any annotation of its own.
    for (var bean : xml.beans) {
      if (!bean.type().endsWith("PortProxyFactoryBean")) continue;
      String name = bean.value("serviceInterface", "portInterface");
      var type = name == null ? null : project.qualified(name);
      if (type != null && !types.services.containsKey(name)) types.remote(type, "Spring 設定的遠端介面");
    }
    return types;
  }

  // ---- JAX-WS

  private void annotated(TypeInfo type, ClassOrInterfaceDeclaration declaration) {
    var annotation = JavaProject.annotation(declaration, "WebService");
    if (annotation == null || !declaration.isInterface()) return;
    // An interface the project implements itself is a service it offers, not one it calls.
    if (project.implementations(type).stream()
        .anyMatch(
            t ->
                t.node() instanceof ClassOrInterfaceDeclaration c
                    && JavaProject.annotation(c, "WebService") != null)) return;
    var service = new Service(type, "JAX-WS 介面");
    service.portType = or(text(annotation, "name"), type.name());
    service.name = service.portType;
    service.namespace = or(text(annotation, "targetNamespace"), "");
    for (var method : declaration.getMethods()) {
      var web = JavaProject.annotation(method, "WebMethod");
      if (web != null && "true".equals(value(web, "exclude"))) continue;
      String name = or(text(web, "operationName"), method.getNameAsString());
      List<MessageField> request = new ArrayList<>(), response = new ArrayList<>();
      for (var parameter : method.getParameters()) {
        var param = JavaProject.annotation(parameter, "WebParam");
        var field =
            field(
                or(text(param, "name"), parameter.getNameAsString()),
                parameter.getType(),
                type,
                project.source(parameter));
        String mode = value(param, "mode");
        if (mode == null || !mode.endsWith("OUT")) request.add(field);
        if (mode != null && mode.endsWith("OUT")) response.add(field);
        if (mode != null && mode.endsWith("INOUT")) request.add(field);
      }
      if (!method.getType().isVoidType()) {
        var result = JavaProject.annotation(method, "WebResult");
        response.add(
            field(
                or(text(result, "name"), "return"),
                method.getType(),
                type,
                project.source(method)));
      }
      request = wrapped(request, JavaProject.annotation(method, "RequestWrapper"), name);
      response =
          wrapped(response, JavaProject.annotation(method, "ResponseWrapper"), name + "Response");
      service.operations.put(
          method.getNameAsString(),
          new Operation(
              name,
              or(text(web, "action"), ""),
              request,
              response,
              project.source(method),
              "",
              ""));
    }
    // The class generated beside it knows the service's name and where its WSDL came from.
    for (var other : project.types())
      if (other.node() instanceof ClassOrInterfaceDeclaration c
          && other.packageName().equals(type.packageName())) {
        var client = JavaProject.annotation(c, "WebServiceClient");
        if (client == null) continue;
        service.name = or(text(client, "name"), service.name);
        String wsdl = text(client, "wsdlLocation");
        if (wsdl != null && wsdl.startsWith("http"))
          service.addresses.add(
              new ConfigFiles.Setting(
                  null, wsdl.replaceFirst("(?i)\\?wsdl$", ""), project.source(c)));
      }
    services.put(type.qualified(), service);
  }

  private static List<MessageField> wrapped(
      List<MessageField> fields, AnnotationExpr wrapper, String fallback) {
    if (wrapper == null) return fields;
    var root = new MessageField(or(text(wrapper, "localName"), fallback));
    root.children.addAll(fields);
    return List.of(root);
  }

  // ---- Axis 1 and JAX-RPC

  private void axis(TypeInfo type, ClassOrInterfaceDeclaration declaration) {
    if (!declaration.isInterface() || services.containsKey(type.qualified())) return;
    boolean remote =
        declaration.getExtendedTypes().stream().anyMatch(t -> t.getNameAsString().equals("Remote"));
    if (!remote) return;
    TypeInfo stub = null;
    for (var implementation : project.implementations(type))
      if (implementation.node() instanceof ClassOrInterfaceDeclaration c
          && c.getExtendedTypes().stream()
              .anyMatch(t -> t.getNameAsString().matches("Stub|StubBase"))) stub = implementation;
    // Without a stub the interface could as well be an EJB or RMI object.
    if (stub == null) return;
    var service = remote(type, "Axis 1 產生的程式");
    Map<String, List<String>> names = new HashMap<>();
    Map<String, String> returns = new HashMap<>();
    descriptions(stub, names, returns);
    for (var method : declaration.getMethods()) {
      var operation = service.operations.get(method.getNameAsString());
      if (operation == null) continue;
      String action = "";
      for (var body : stub.node().getMethodsByName(method.getNameAsString()))
        for (var call : body.findAll(MethodCallExpr.class))
          if (call.getNameAsString().equals("setSOAPActionURI") && !call.getArguments().isEmpty())
            action = or(MappingReader.text(call.getArgument(0)), "");
      List<MessageField> request = new ArrayList<>();
      var parameters = names.getOrDefault(method.getNameAsString(), List.of());
      for (int i = 0; i < operation.request().size(); i++) {
        var field = operation.request().get(i);
        request.add(i < parameters.size() ? renamed(field, parameters.get(i)) : field);
      }
      List<MessageField> response = operation.response();
      if (response.size() == 1 && returns.containsKey(method.getNameAsString()))
        response = List.of(renamed(response.get(0), returns.get(method.getNameAsString())));
      service.operations.put(
          method.getNameAsString(),
          new Operation(operation.name(), action, request, response, operation.source(), "", ""));
    }
    // The generated locator holds the address the service was generated with.
    for (var other : project.types())
      if (other.node() instanceof ClassOrInterfaceDeclaration c
          && other.packageName().equals(type.packageName())
          && c.getNameAsString().endsWith("Locator")) {
        service.name = c.getNameAsString().replaceFirst("(Service)?Locator$", "$1");
        for (FieldDeclaration field : c.getFields())
          for (var variable : field.getVariables()) {
            String address = MappingReader.text(variable.getInitializer().orElse(null));
            if (address != null && address.matches("(?i)https?://.*"))
              service.addresses.add(
                  new ConfigFiles.Setting(null, address, project.source(variable)));
          }
        for (var name : c.findAll(ObjectCreationExpr.class))
          if (name.getType().getNameAsString().equals("QName")
              && name.getArguments().size() == 2
              && service.namespace.isEmpty())
            service.namespace = or(MappingReader.text(name.getArgument(0)), "");
      }
  }

  /** Parameter and result names from a stub's operation descriptions, in the order written. */
  private void descriptions(
      TypeInfo stub, Map<String, List<String>> names, Map<String, String> returns) {
    for (var method : stub.node().getMethods()) {
      if (!method.getNameAsString().matches("_initOperationDesc\\d*")) continue;
      String current = null;
      for (var statement : method.findAll(com.github.javaparser.ast.stmt.ExpressionStmt.class)) {
        Expression expression = statement.getExpression();
        if (expression instanceof MethodCallExpr call) {
          if (call.getNameAsString().equals("setName") && !call.getArguments().isEmpty())
            current = MappingReader.text(call.getArgument(0));
          if (call.getNameAsString().equals("setReturnQName") && current != null) {
            String name = qualified(call.getArgument(0));
            if (name != null) returns.put(current, name);
          }
        }
        for (var created : expression.findAll(ObjectCreationExpr.class))
          if (created.getType().getNameAsString().equals("ParameterDesc")
              && !created.getArguments().isEmpty()
              && current != null) {
            String name = qualified(created.getArgument(0));
            if (name != null) names.computeIfAbsent(current, k -> new ArrayList<>()).add(name);
          }
      }
    }
  }

  private static String qualified(Expression expression) {
    if (expression instanceof ObjectCreationExpr created
        && created.getType().getNameAsString().equals("QName")
        && !created.getArguments().isEmpty())
      return MappingReader.text(created.getArgument(created.getArguments().size() - 1));
    return null;
  }

  private static MessageField renamed(MessageField field, String name) {
    var result = new MessageField(name, field.type, field.source);
    result.repeated = field.repeated;
    result.children.addAll(field.children);
    return result;
  }

  /** A plain remote interface: its methods are the operations. */
  private Service remote(TypeInfo type, String client) {
    var service = new Service(type, client);
    service.name = type.name();
    service.portType = type.name();
    for (var method : type.node().getMethods()) {
      List<MessageField> request = new ArrayList<>(), response = new ArrayList<>();
      for (var parameter : method.getParameters())
        request.add(
            field(
                parameter.getNameAsString(), parameter.getType(), type, project.source(parameter)));
      if (!method.getType().isVoidType())
        response.add(field("return", method.getType(), type, project.source(method)));
      service.operations.put(
          method.getNameAsString(),
          new Operation(
              method.getNameAsString(), "", request, response, project.source(method), "", ""));
    }
    services.put(type.qualified(), service);
    return service;
  }

  // ---- Axis 2

  private void axisTwo(TypeInfo type, ClassOrInterfaceDeclaration declaration) {
    if (declaration.isInterface()
        || !type.name().endsWith("Stub")
        || declaration.getExtendedTypes().stream()
            .noneMatch(t -> t.getNameAsString().equals("Stub"))
        || services.containsKey(type.qualified())) return;
    boolean axisTwo =
        declaration.getExtendedTypes().stream()
                .anyMatch(t -> t.getNameWithScope().startsWith("org.apache.axis2"))
            || JavaProject.imported(type.unit(), "Stub", "org.apache.axis2");
    if (!axisTwo) return;
    var service = new Service(type, "Axis 2 產生的程式");
    service.name = type.name().replaceFirst("Stub$", "");
    service.portType = service.name;
    for (var method : declaration.getMethods()) {
      if (!method.isPublic() || method.isStatic() || method.getNameAsString().startsWith("start"))
        continue;
      boolean remote =
          method.getThrownExceptions().stream()
              .anyMatch(t -> t.toString().endsWith("RemoteException"));
      if (!remote || method.getParameters().size() > 4) continue;
      String action = "";
      for (var call : method.findAll(MethodCallExpr.class))
        if (call.getNameAsString().equals("setAction") && !call.getArguments().isEmpty())
          action = or(MappingReader.text(call.getArgument(0)), "");
      List<MessageField> request = new ArrayList<>(), response = new ArrayList<>();
      for (var parameter : method.getParameters())
        request.add(
            message(
                parameter.getNameAsString(), parameter.getType(), type, project.source(parameter)));
      if (!method.getType().isVoidType())
        response.add(message("return", method.getType(), type, project.source(method)));
      service.operations.put(
          method.getNameAsString(),
          new Operation(
              method.getNameAsString(), action, request, response, project.source(method), "", ""));
    }
    if (service.operations.isEmpty()) return;
    for (var literal : declaration.findAll(StringLiteralExpr.class))
      if (literal.asString().matches("(?i)https?://.*")
          && literal
              .findAncestor(com.github.javaparser.ast.body.ConstructorDeclaration.class)
              .isPresent()
          && service.addresses.stream().noneMatch(a -> a.value().equals(literal.asString())))
        service.addresses.add(
            new ConfigFiles.Setting(null, literal.asString(), project.source(literal)));
    services.put(type.qualified(), service);
  }

  /** An Axis 2 message class is named after its element. */
  private MessageField message(String name, Type type, TypeInfo at, SourceLocation source) {
    var info = project.type(type, at.node()).info();
    var field = field(name, type, at, source);
    if (info == null) return field;
    for (var constant : info.node().findAll(ObjectCreationExpr.class)) {
      String local = qualified(constant);
      if (local != null)
        return renamed(
            field,
            constant.getArguments().size() > 1
                ? or(MappingReader.text(constant.getArgument(1)), local)
                : local);
    }
    return field;
  }

  // ---- Feign

  private void feign(TypeInfo type, ClassOrInterfaceDeclaration declaration) {
    var annotation = JavaProject.annotation(declaration, "FeignClient");
    if (annotation == null) return;
    var service = new Service(type, "Feign 介面");
    service.name = or(text(annotation, "name"), or(text(annotation, "value"), type.name()));
    String url = or(text(annotation, "url"), "");
    if (!url.isEmpty())
      service.addresses.addAll(
          config.expand(ConfigFiles.placeholderKey(url), url, project.source(annotation)));
    String prefix = or(text(annotation, "path"), "");
    for (var method : declaration.getMethods())
      for (var a : method.getAnnotations()) {
        String kind = a.getName().getIdentifier();
        if (!kind.matches("(Get|Post|Put|Delete|Patch|Request)Mapping|RequestLine")) continue;
        String path = or(text(a, "value"), or(text(a, "path"), ""));
        String http = kind.replace("Mapping", "").toUpperCase(java.util.Locale.ROOT);
        if (http.equals("REQUEST")) {
          String written = value(a, "method");
          http = written == null ? "" : written.replaceFirst(".*\\.", "");
        }
        List<MessageField> request = new ArrayList<>(), response = new ArrayList<>();
        for (var parameter : method.getParameters()) {
          AnnotationExpr named = null;
          for (String n : List.of("RequestParam", "PathVariable", "RequestHeader", "RequestBody"))
            if (JavaProject.annotation(parameter, n) != null)
              named = JavaProject.annotation(parameter, n);
          request.add(
              field(
                  or(text(named, "value"), or(text(named, "name"), parameter.getNameAsString())),
                  parameter.getType(),
                  type,
                  project.source(parameter)));
        }
        if (!method.getType().isVoidType())
          response.add(field("return", method.getType(), type, project.source(method)));
        service.operations.put(
            method.getNameAsString(),
            new Operation(
                method.getNameAsString(),
                "",
                request,
                response,
                project.source(method),
                http,
                prefix + path));
      }
    services.put(type.qualified(), service);
  }

  // ---- classes that carry data

  MessageField field(String name, Type type, TypeInfo at, SourceLocation source) {
    return field(name, type, at, source, new HashSet<>(), new int[] {600});
  }

  /** The fields of a class that carries a request or a response. */
  List<MessageField> fieldsOf(TypeInfo type) {
    return members(type, new HashSet<>(Set.of(type.qualified())), new int[] {600});
  }

  private MessageField field(
      String name, Type type, TypeInfo at, SourceLocation source, Set<String> open, int[] budget) {
    var field = new MessageField(name, "", source);
    Type element = type;
    while (element.isArrayType()) {
      if (!element.asArrayType().getComponentType().toString().equals("byte"))
        field.repeated = true;
      else break;
      element = element.asArrayType().getComponentType();
    }
    if (element instanceof ClassOrInterfaceType generic
        && generic
            .getNameAsString()
            .matches("List|Collection|Set|ArrayList|Holder|JAXBElement|ResponseEntity|Optional")
        && generic.getTypeArguments().isPresent()
        && !generic.getTypeArguments().get().isEmpty()) {
      if (generic.getNameAsString().matches("List|Collection|Set|ArrayList")) field.repeated = true;
      element = generic.getTypeArguments().get().get(0);
      if (element instanceof ClassOrInterfaceType inner
          && inner.getNameAsString().matches("List|Collection|Set")
          && inner.getTypeArguments().isPresent()) {
        field.repeated = true;
        element = inner.getTypeArguments().get().get(0);
      }
    }
    var info = project.type(element, at.node()).info();
    field.type =
        element.asString().replaceFirst("^.*\\.(?=[A-Z])", "").replaceFirst("^java\\.\\w+\\.", "");
    if (info == null || budget[0]-- <= 0) return field;
    if (info.node() instanceof com.github.javaparser.ast.body.EnumDeclaration constants) {
      field.type = "enum " + info.name();
      field.value =
          String.join(
              " | ",
              constants.getEntries().stream().map(e -> e.getNameAsString()).limit(20).toList());
      return field;
    }
    if (!open.add(info.qualified())) {
      field.type += "(同上層結構)";
      return field;
    }
    field.children.addAll(members(info, open, budget));
    open.remove(info.qualified());
    return field;
  }

  private List<MessageField> members(TypeInfo type, Set<String> open, int[] budget) {
    List<MessageField> result = new ArrayList<>();
    List<TypeInfo> all = new ArrayList<>(List.of(type));
    for (var parent : project.ancestors(type)) if (!parent.isInterface()) all.add(0, parent);
    for (var t : all) {
      Map<String, String> xmlNames = axisNames(t);
      for (var field : t.node().getFields()) {
        if (field.isStatic() || field.isTransient()) continue;
        for (var variable : field.getVariables()) {
          String property = variable.getNameAsString();
          if (property.startsWith("__") || property.matches("local\\w+Tracker")) continue;
          MethodDeclaration getter = getter(t, property);
          if (ignored(field) || (getter != null && ignored(getter))) continue;
          String name = xmlNames.getOrDefault(property, property);
          Boolean required = null;
          boolean attribute = false;
          for (NodeWithAnnotations<?> holder :
              getter == null ? List.<NodeWithAnnotations<?>>of(field) : List.of(field, getter)) {
            for (String n :
                List.of(
                    "XmlElement", "XmlAttribute", "JsonProperty", "SerializedName", "JSONField")) {
              var annotation = JavaProject.annotation(holder, n);
              if (annotation == null) continue;
              String given = or(text(annotation, "name"), text(annotation, "value"));
              if (given != null && !given.equals("##default")) name = given;
              if (value(annotation, "required") != null)
                required = value(annotation, "required").equals("true");
              attribute |= n.equals("XmlAttribute");
            }
          }
          if (property.startsWith("local") && property.length() > 5 && name.equals(property)) {
            // Axis 2: the element's own spelling is in the code that writes it.
            String plain = property.substring(5);
            name = Character.toLowerCase(plain.charAt(0)) + plain.substring(1);
            for (var literal : t.node().findAll(StringLiteralExpr.class))
              if (literal.asString().equalsIgnoreCase(plain)) name = literal.asString();
          }
          var item = field(name, variable.getType(), t, project.source(variable), open, budget);
          item.required = required;
          item.attribute = attribute;
          result.add(item);
        }
      }
      if (t.node() instanceof com.github.javaparser.ast.body.RecordDeclaration record)
        for (var parameter : record.getParameters())
          result.add(
              field(
                  parameter.getNameAsString(),
                  parameter.getType(),
                  t,
                  project.source(parameter),
                  open,
                  budget));
    }
    return result;
  }

  private static boolean ignored(NodeWithAnnotations<?> holder) {
    return JavaProject.annotation(holder, "XmlTransient") != null
        || JavaProject.annotation(holder, "JsonIgnore") != null;
  }

  private static MethodDeclaration getter(TypeInfo type, String property) {
    String suffix = Character.toUpperCase(property.charAt(0)) + property.substring(1);
    for (String name : List.of("get" + suffix, "is" + suffix))
      for (var method : type.node().getMethodsByName(name))
        if (method.getParameters().isEmpty()) return method;
    return null;
  }

  /** Axis 1 beans describe their element names in a static block: field name to element name. */
  private static Map<String, String> axisNames(TypeInfo type) {
    Map<String, String> result = new HashMap<>();
    String field = null;
    for (var call : type.node().findAll(MethodCallExpr.class)) {
      if (call.getArguments().size() != 1) continue;
      if (call.getNameAsString().equals("setFieldName"))
        field = MappingReader.text(call.getArgument(0));
      else if (call.getNameAsString().equals("setXmlName") && field != null) {
        String name = qualified(call.getArgument(0));
        if (name != null) result.put(field, name);
        field = null;
      }
    }
    return result;
  }

  // ---- annotation values

  private static String text(AnnotationExpr annotation, String member) {
    if (annotation == null) return null;
    String value = MappingReader.text(JavaProject.member(annotation, member));
    return value == null || value.isEmpty() ? null : value.strip();
  }

  private static String value(AnnotationExpr annotation, String member) {
    var expression = annotation == null ? null : JavaProject.member(annotation, member);
    return expression == null ? null : expression.toString();
  }

  static String or(String value, String fallback) {
    return value == null || value.isEmpty() ? fallback : value;
  }
}
