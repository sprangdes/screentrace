package io.screentrace.parser.backend;

import com.github.javaparser.ast.Node;
import io.screentrace.core.ApplicationGraph.ResolutionStatus;
import io.screentrace.core.ApplicationGraph.SourceLocation;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** The operations of other systems the application calls. */
final class ExternalModel {
  /** An address the program uses, and the setting that holds it. */
  record Address(String url, String key, SourceLocation source, boolean known) {}

  static final class Usage {
    Node member;
    String in = "";
    String via = "";
    SourceLocation source;
  }

  static final class Operation {
    final String key;
    String protocol = "HTTP";
    String service = "";
    String name = "";
    String client = "";
    String method = "";
    String namespace = "";
    String action = "";
    String soapVersion = "";
    String style = "";
    String contentType = "";
    SourceLocation definition;
    final Map<String, Address> addresses = new LinkedHashMap<>();
    List<MessageField> headers = new ArrayList<>();
    List<MessageField> soapHeader = new ArrayList<>();
    List<MessageField> request = new ArrayList<>();
    List<MessageField> response = new ArrayList<>();
    List<MessageField> faults = new ArrayList<>();

    /** What the fields were read from; empty when nothing shows them. */
    String requestBasis = "";

    String responseBasis = "";
    final Set<String> notes = new LinkedHashSet<>();
    final List<Usage> usages = new ArrayList<>();
    ResolutionStatus resolution = ResolutionStatus.CONFIRMED;

    Operation(String key) {
      this.key = key;
    }
  }

  final Map<String, Operation> operations = new TreeMap<>();

  /** Services the project itself offers; they are its own endpoints, not external ones. */
  final Set<String> offered = new java.util.TreeSet<>();

  Operation operation(String key) {
    return operations.computeIfAbsent(key, Operation::new);
  }
}
