package com.bakalis.pgscrape.structure;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Replaces passwords in the SQL of user mappings, subscriptions and foreign servers. */
public final class SecretRedactor {
  public static final String REPLACEMENT = "CHANGE_ME";

  /** Entries whose SQL can contain a password. */
  public static final Set<String> TYPES =
      Set.of("USER MAPPING", "SUBSCRIPTION", "SERVER", "FOREIGN DATA WRAPPER", "FOREIGN TABLE");

  /** Any other option of a user mapping is hidden: a wrapper can give secrets any name. */
  private static final Set<String> SAFE_OPTIONS =
      Set.of("user", "username", "password_required", "sslcert", "sslkey", "sslrootcert");

  private static final Pattern SECRET_NAME =
      Pattern.compile(
          "pass|pwd|secret|token|credential|private|api_?key", Pattern.CASE_INSENSITIVE);

  private static final Pattern TOKEN =
      Pattern.compile(
          "--[^\\n]*|[eE]'(?:[^'\\\\]|''|\\\\.)*'|'(?:[^']|'')*'|\"(?:[^\"]|\"\")*\"|[\\w$]+|.",
          Pattern.DOTALL);
  private static final Pattern SETTING =
      Pattern.compile("\\s*(\\w+)\\s*=\\s*('(?:[^'\\\\]|\\\\.)*'|(?:[^\\s'\\\\]|\\\\.)*)");

  private SecretRedactor() {}

  public record Redacted(String sql, int count) {}

  public static Redacted redact(String sql) {
    var tokens = new ArrayList<String>();
    Matcher matcher = TOKEN.matcher(sql);
    while (matcher.find()) {
      tokens.add(matcher.group());
    }
    int count = 0;
    boolean mapping = false;
    boolean options = false;
    String previous = "";
    var out = new StringBuilder();
    for (String token : tokens) {
      if (token.isBlank() || token.startsWith("--")) {
        out.append(token);
        continue;
      }
      if (previous.equals("USER") && token.equals("MAPPING")) {
        mapping = true;
      } else if (token.equals(";")) {
        mapping = false;
        options = false;
      } else if (previous.equals("OPTIONS") && token.equals("(")) {
        options = true;
      } else if (options && token.equals(")")) {
        options = false;
      }
      String written = token;
      if (isLiteral(token)) {
        if (options && isSecret(mapping, unquote(previous))) {
          written = "'" + REPLACEMENT + "'";
        } else if (previous.equals("CONNECTION")) {
          written = literal(redactConnection(value(token)));
        }
        count += written.equals(token) ? 0 : 1;
      }
      out.append(written);
      previous = token;
    }
    return new Redacted(out.toString(), count);
  }

  /** {@code mapping} is true for the options of a user mapping. */
  public static boolean isSecret(boolean mapping, String option) {
    String name = option.toLowerCase(Locale.ROOT);
    return !SAFE_OPTIONS.contains(name) && (mapping || SECRET_NAME.matcher(name).find());
  }

  /** A libpq connection string, in either of its two forms. */
  static String redactConnection(String connection) {
    if (connection.matches("(?s)postgres(ql)?://.*")) {
      return connection
          .replaceFirst("^(\\w+://[^:@/?]*):[^@]*@", "$1:" + REPLACEMENT + "@")
          .replaceAll("([?&]\\w*(?:password|secret)\\w*=)[^&]*", "$1" + REPLACEMENT);
    }
    var out = new ArrayList<String>();
    Matcher setting = SETTING.matcher(connection);
    int end = 0;
    while (end < connection.length() && setting.find(end) && setting.start() == end) {
      boolean secret = SECRET_NAME.matcher(setting.group(1)).find();
      boolean file = setting.group(1).equals("passfile");
      out.add(setting.group(1) + "=" + (secret && !file ? REPLACEMENT : setting.group(2)));
      end = setting.end();
    }
    // What cannot be read might hide a password, so nothing of it is kept.
    return connection.substring(end).isBlank() ? String.join(" ", out) : "password=" + REPLACEMENT;
  }

  private static boolean isLiteral(String token) {
    return token.startsWith("'") || token.matches("(?s)[eE]'.*");
  }

  private static String unquote(String name) {
    return name.startsWith("\"")
        ? name.substring(1, name.length() - 1).replace("\"\"", "\"")
        : name;
  }

  private static String value(String literal) {
    boolean escaped = !literal.startsWith("'");
    String body = literal.substring(escaped ? 2 : 1, literal.length() - 1).replace("''", "'");
    return escaped ? body.replaceAll("(?s)\\\\(.)", "$1") : body;
  }

  private static String literal(String value) {
    String quoted = "'" + value.replace("'", "''").replace("\\", "\\\\") + "'";
    return value.contains("\\") ? "E" + quoted : quoted;
  }

  /** The names of the entries that can hold a secret, for the report. */
  public static List<String> names(List<ArchiveEntry> entries) {
    return entries.stream()
        .filter(entry -> Set.of("USER MAPPING", "SUBSCRIPTION").contains(entry.type()))
        .map(entry ->
            entry.type().toLowerCase(Locale.ROOT)
                + " "
                + entry.rest().replaceFirst("^- (USER MAPPING )?", "").replaceFirst(" \\S+$", ""))
        .toList();
  }
}
