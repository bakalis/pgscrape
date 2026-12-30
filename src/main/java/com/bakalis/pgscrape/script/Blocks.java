package com.bakalis.pgscrape.script;

import com.bakalis.pgscrape.snapshot.SqlText;

/** Pieces that all generated scripts share. */
public final class Blocks {
  /**
   * What the SQL relies on. The client's own settings must not matter, and values must look the
   * same as when they were read, because drift checks compare them as text.
   */
  private static final String SESSION =
      """
      SET client_encoding = 'UTF8';
      SET standard_conforming_strings = on;
      SET check_function_bodies = false;
      SET xmloption = content;
      SET client_min_messages = warning;
      SET row_security = off;
      SET statement_timeout = 0;
      SET lock_timeout = '%s';
      SET TimeZone = 'UTC';
      SET DateStyle = 'ISO, YMD';
      SET IntervalStyle = 'postgres';
      SET extra_float_digits = 1;
      SET bytea_output = 'hex';
      SET lc_monetary = 'C';
      SET search_path = '';
      """;

  private Blocks() {}

  public static String session(String lockTimeout) {
    return SESSION.formatted(lockTimeout);
  }

  /** A DO statement. Its quote is one that the body, with names and values of others, lacks. */
  public static String run(String body) {
    String quote = "$pgscrape$";
    for (int i = 1; body.contains(quote); i++) {
      quote = "$pgscrape" + i + "$";
    }
    return "DO " + quote + "\n" + body.stripTrailing() + "\n" + quote + ";\n";
  }

  /** Stops with the message if the condition, an SQL expression, is true. */
  public static String stopIf(String condition, String message) {
    return run(
        "BEGIN\n  IF "
            + condition
            + " THEN\n    RAISE EXCEPTION USING MESSAGE = "
            + SqlText.literal(message)
            + ";\n  END IF;\nEND");
  }

  /** Stops if the query, whose column is called name, has rows, and lists them. */
  public static String stopIfAny(String message, String query) {
    return run(
        """
        DECLARE
          found text;
        BEGIN
          SELECT string_agg(name, ', ' ORDER BY name) INTO found FROM (
            %s
          ) q;
          IF found IS NOT NULL THEN
            RAISE EXCEPTION USING MESSAGE = %s || found;
          END IF;
        END\
        """
            .formatted(query, SqlText.literal(message + ": ")));
  }

  /** Stops if a table, given as schema and name, does not exist. */
  public static String stopIfMissing(java.util.List<String[]> tables) {
    String values =
        tables.stream()
            .map(t -> "(" + SqlText.literal(t[0]) + ", " + SqlText.literal(t[1]) + ")")
            .collect(java.util.stream.Collectors.joining(",\n      "));
    return stopIfAny(
        "The target lacks these tables",
        "SELECT v.a || '.' || v.b AS name FROM (VALUES\n      "
            + values
            + ") AS v(a, b)\n    WHERE NOT EXISTS (SELECT FROM pg_class o JOIN pg_namespace n"
            + " ON n.oid = o.relnamespace WHERE n.nspname = v.a AND o.relname = v.b)");
  }
}
