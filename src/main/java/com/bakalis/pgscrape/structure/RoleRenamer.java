package com.bakalis.pgscrape.structure;

import com.bakalis.pgscrape.snapshot.SqlText;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Writes other role names into the SQL of pg_dump: in grants, owners, policies, default privileges
 * and user mappings. The same word anywhere else, such as in a function or a table name, stays.
 */
final class RoleRenamer {
  private final String sql;
  private final Map<String, String> roles;
  private final StringBuilder out = new StringBuilder();

  /** Of the current statement, without what is in parentheses. */
  private final List<String> words = new ArrayList<>();

  private int depth;

  /** True if the next name is that of a role. */
  private boolean expected;

  /** True in a list of roles, where a comma starts the next one. */
  private boolean list;

  private RoleRenamer(String sql, Map<String, String> roles) {
    this.sql = sql;
    this.roles = roles;
  }

  static String rename(String sql, Map<String, String> roles) {
    return roles.isEmpty() ? sql : new RoleRenamer(sql, roles).run();
  }

  private String run() {
    for (int from = 0, to; from < sql.length(); from = to) {
      to = end(from);
      String token = sql.substring(from, to);
      out.append(token.isBlank() || token.startsWith("--") ? token : write(token));
    }
    return out.toString();
  }

  private String write(String token) {
    if (token.equals(";")) {
      words.clear();
      depth = 0;
      expected = false;
      list = false;
      return token;
    }
    if (token.equals(")")) {
      depth--;
      return token;
    }
    if (token.equals("(")) {
      depth++;
      return token;
    }
    if (depth > 0) {
      return token;
    }
    if (expected) {
      expected = false;
      String name = token.startsWith("\"") ? unquote(token) : token;
      return roles.containsKey(name) ? SqlText.name(roles.get(name)) : token;
    }
    if (list && token.equals(",")) {
      expected = true;
      return token;
    }
    // A quoted name is never one of the words that are looked for.
    words.add(token);
    list = startsList();
    expected = list || startsName();
    return token;
  }

  private boolean startsList() {
    return switch (words.getFirst()) {
      case "GRANT" -> words.getLast().equals("TO");
      case "REVOKE" -> words.getLast().equals("FROM");
      case "ALTER" ->
          starts("ALTER", "DEFAULT", "PRIVILEGES")
              && (words.getLast().equals("TO") || words.getLast().equals("FROM"));
      case "CREATE" -> starts("CREATE", "POLICY") && words.getLast().equals("TO");
      default -> false;
    };
  }

  private boolean startsName() {
    return switch (words.getFirst()) {
      case "ALTER" ->
          ends("OWNER", "TO") || (starts("ALTER", "DEFAULT", "PRIVILEGES") && ends("FOR", "ROLE"));
      case "CREATE" -> starts("CREATE", "USER", "MAPPING") && ends("FOR");
      case "GRANT", "REVOKE" -> ends("GRANTED", "BY");
      case "SET" -> ends("SESSION", "AUTHORIZATION");
      default -> false;
    };
  }

  private boolean starts(String... expected) {
    return words.size() >= expected.length
        && words.subList(0, expected.length).equals(List.of(expected));
  }

  private boolean ends(String... expected) {
    return words.size() >= expected.length
        && words.subList(words.size() - expected.length, words.size()).equals(List.of(expected));
  }

  private static String unquote(String name) {
    return name.substring(1, name.length() - 1).replace("\"\"", "\"");
  }

  /** Where the token ends that starts here. By hand, because a value can be megabytes long. */
  private int end(int from) {
    char c = sql.charAt(from);
    if (sql.startsWith("--", from)) {
      int line = sql.indexOf('\n', from);
      return line < 0 ? sql.length() : line;
    }
    if (c == '\'' || c == '"') {
      return quoted(from + 1, c, false);
    }
    if ((c == 'E' || c == 'e') && sql.startsWith("'", from + 1)) {
      return quoted(from + 2, '\'', true);
    }
    if (c == '$') {
      int tag = from + 1;
      while (tag < sql.length() && isWord(sql.charAt(tag)) && sql.charAt(tag) != '$') {
        tag++;
      }
      boolean parameter = Character.isDigit(sql.charAt(Math.min(from + 1, sql.length() - 1)));
      if (!parameter && tag < sql.length() && sql.charAt(tag) == '$') {
        String quote = sql.substring(from, tag + 1);
        int close = sql.indexOf(quote, tag + 1);
        return close < 0 ? sql.length() : close + quote.length();
      }
    }
    if (!isWord(c)) {
      return from + 1;
    }
    int to = from + 1;
    while (to < sql.length() && isWord(sql.charAt(to))) {
      to++;
    }
    return to;
  }

  private int quoted(int from, char quote, boolean escapes) {
    for (int i = from; i < sql.length(); i++) {
      char c = sql.charAt(i);
      if (escapes && c == '\\') {
        i++;
      } else if (c == quote) {
        if (!sql.startsWith(String.valueOf(quote), i + 1)) {
          return i + 1;
        }
        i++;
      }
    }
    return sql.length();
  }

  private static boolean isWord(char c) {
    return c == '_' || c == '$' || c > 127 || Character.isLetterOrDigit(c);
  }
}
