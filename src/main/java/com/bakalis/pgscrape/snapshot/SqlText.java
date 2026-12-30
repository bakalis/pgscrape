package com.bakalis.pgscrape.snapshot;

/** Quoting for SQL that pgscrape writes itself. */
public final class SqlText {
  private SqlText() {}

  public static String name(String schema, String name) {
    return name(schema) + "." + name(name);
  }

  public static String name(String name) {
    return "\"" + name.replace("\"", "\"\"") + "\"";
  }

  public static String literal(String value) {
    String quoted = "'" + value.replace("'", "''").replace("\\", "\\\\") + "'";
    return value.contains("\\") ? "E" + quoted : quoted;
  }
}
