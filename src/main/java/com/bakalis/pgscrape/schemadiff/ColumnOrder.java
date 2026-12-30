package com.bakalis.pgscrape.schemadiff;

import java.util.ArrayList;
import java.util.Collections;

/**
 * PostgreSQL writes some lists of columns in the order of the table, which means nothing and can
 * differ between two databases.
 */
final class ColumnOrder {
  private ColumnOrder() {}

  /** The definition of extended statistics with its columns in a fixed order. */
  static String statistics(String definition) {
    return sorted(definition, end(definition, 0, " ON ") + 4, " FROM ");
  }

  /** The table of a publication, with its columns, if it has some, in a fixed order. */
  static String member(String definition) {
    int start = end(definition, 0, " (");
    boolean has = start < end(definition, 0, " WHERE ");
    return has ? sorted(definition, start + 2, ")") : definition;
  }

  private static String sorted(String text, int from, String after) {
    if (from >= text.length()) {
      return text;
    }
    int to = end(text, from, after);
    var parts = new ArrayList<String>();
    int at = from;
    while (at < to) {
      int next = Math.min(to, end(text, at, ", "));
      parts.add(text.substring(at, next));
      at = next + 2;
    }
    Collections.sort(parts);
    return text.substring(0, from) + String.join(", ", parts) + text.substring(to);
  }

  /** Where {@code what} is next, outside of quotes and brackets, or the length of the text. */
  static int end(String text, int from, String what) {
    int depth = 0;
    char quote = 0;
    for (int i = from; i < text.length(); i++) {
      char c = text.charAt(i);
      if (quote != 0) {
        quote = c == quote ? 0 : quote;
      } else if (depth == 0 && text.startsWith(what, i)) {
        return i;
      } else if (c == '\'' || c == '"') {
        quote = c;
      } else if (c == '(') {
        depth++;
      } else if (c == ')') {
        depth--;
      }
    }
    return text.length();
  }
}
