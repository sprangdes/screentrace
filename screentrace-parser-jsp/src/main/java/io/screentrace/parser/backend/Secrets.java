package io.screentrace.parser.backend;

import java.util.regex.Pattern;

/** Keeps passwords, tokens and other secrets out of everything the analysis writes. */
final class Secrets {
  private static final Pattern NAME =
      Pattern.compile(
          "(?i).*(pass(?!enger|port|ive)|pwd|passwd|secret|token|credential|private.?key|api.?key|"
              + "access.?key|auth(?!or)|signature|cipher|encrypt|(^|[._-])(pin|key|salt)$).*");

  static final String HIDDEN = "(已隱藏)";

  private Secrets() {}

  /** A name that usually holds a secret: its value is never written, only its name. */
  static boolean named(String name) {
    return name != null && NAME.matcher(name).matches();
  }

  /** A name that usually holds who signs in: a fixed value in a message is half a credential. */
  static boolean account(String name) {
    return name != null
        && name.matches(
            "(?i).*(user.?(id|name|code)?|account|acct|login.?(id|name)?|uid|caller.?id)$");
  }

  /**
   * A URL without user information, query values, JDBC properties or fragments; what is left is the
   * scheme, the host, the port and the path.
   */
  static String url(String value) {
    String url = value.trim();
    // jdbc:oracle:thin:user/password@host
    url = url.replaceFirst("(?i)^(jdbc:oracle:[a-z0-9]+:)[^@/]*/[^@]*@", "$1@");
    url = url.replaceFirst("(//)[^/@?#]*@", "$1");
    int end = url.length();
    for (char stop : new char[] {'?', '#', ';'}) {
      int at = url.indexOf(stop);
      if (at >= 0) end = Math.min(end, at);
    }
    String base = url.substring(0, end);
    // SQL Server and Db2 write the database name as a property after the host.
    var database =
        Pattern.compile("(?i)[;:?&](databaseName|database)=([^;&]+)").matcher(url.substring(end));
    return database.find() ? base + ";" + database.group(1) + "=" + database.group(2) : base;
  }
}
