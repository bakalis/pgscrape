package com.bakalis.pgscrape.structure;

import com.bakalis.pgscrape.catalog.ObjectId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One entry of a pg_dump archive.
 *
 * @param type such as TABLE or FK CONSTRAINT
 * @param known false if pgscrape has no rule for the type
 * @param rest schema, name and owner, which the list does not separate clearly
 * @param line as pg_restore --use-list wants it back
 */
public record ArchiveEntry(
    int dumpId,
    ObjectId object,
    String type,
    boolean known,
    String rest,
    List<Integer> dependsOn,
    String line) {

  /** Matched to the catalog by the ID in the list. */
  static final Set<String> OBJECTS =
      Set.of(
          "ACCESS METHOD",
          "AGGREGATE",
          "CAST",
          "CHECK CONSTRAINT",
          "COLLATION",
          "CONSTRAINT",
          "CONVERSION",
          "DEFAULT",
          "DEFAULT ACL",
          "DOMAIN",
          "EVENT TRIGGER",
          "EXTENSION",
          "FK CONSTRAINT",
          "FOREIGN DATA WRAPPER",
          "FOREIGN TABLE",
          "FUNCTION",
          "INDEX",
          "MATERIALIZED VIEW",
          "OPERATOR",
          "OPERATOR CLASS",
          "OPERATOR FAMILY",
          "POLICY",
          "PROCEDURAL LANGUAGE",
          "PROCEDURE",
          "PUBLICATION",
          "PUBLICATION TABLE",
          "PUBLICATION TABLES IN SCHEMA",
          "RULE",
          "SCHEMA",
          "SEQUENCE",
          "SERVER",
          "STATISTICS",
          "SUBSCRIPTION",
          "TABLE",
          "TEXT SEARCH CONFIGURATION",
          "TEXT SEARCH DICTIONARY",
          "TEXT SEARCH PARSER",
          "TEXT SEARCH TEMPLATE",
          "TRANSFORM",
          "TRIGGER",
          "TYPE",
          "VIEW");

  /** Without an ID of their own; they go with the entries they depend on. */
  static final Set<String> ATTACHED =
      Set.of(
          "ACL",
          "COMMENT",
          "INDEX ATTACH",
          "ROW SECURITY",
          "SECURITY LABEL",
          "SEQUENCE OWNED BY",
          "TABLE ATTACH");

  static final String SHELL_TYPE = "SHELL TYPE";
  static final String USER_MAPPING = "USER MAPPING";

  /** Rows, statistics, and settings of the dump or of the database itself. */
  static final Set<String> IGNORED =
      Set.of(
          "BLOB",
          "BLOB COMMENTS",
          "BLOB METADATA",
          "BLOBS",
          "DATABASE",
          "DATABASE PROPERTIES",
          "ENCODING",
          "MATERIALIZED VIEW DATA",
          "SEARCHPATH",
          "SEQUENCE SET",
          "STATISTICS DATA",
          "STDSTRINGS",
          "SUBSCRIPTION TABLE",
          "TABLE DATA");

  private static final List<String> TYPES;

  static {
    var types = new ArrayList<>(OBJECTS);
    types.addAll(ATTACHED);
    types.addAll(IGNORED);
    types.add(SHELL_TYPE);
    types.add(USER_MAPPING);
    // Longest first: TABLE ATTACH is not a TABLE.
    types.sort(Comparator.comparing(String::length).reversed());
    TYPES = List.copyOf(types);
  }

  private static final Pattern ENTRY = Pattern.compile("(\\d+); (\\d+) (\\d+) (.*)");
  private static final Pattern DEPENDENCIES = Pattern.compile(";\\s+depends on:([ \\d]+)");
  private static final Pattern CAPITALS = Pattern.compile("[A-Z]+( [A-Z]+)*(?= |$)");

  public boolean isUserMapping() {
    return type.equals(USER_MAPPING);
  }

  /** User mappings have no ID in the list. The owner follows the name. */
  public boolean isUserMapping(String name) {
    return isUserMapping() && (rest + " ").startsWith("- USER MAPPING " + name + " ");
  }

  /** With the other name of its role, as the catalogs are read. */
  ArchiveEntry withRoles(Map<String, String> roles) {
    if (isUserMapping()) {
      for (var role : roles.entrySet()) {
        String start = "- USER MAPPING " + role.getKey() + " SERVER ";
        if (rest.startsWith(start)) {
          String renamed =
              "- USER MAPPING " + role.getValue() + " SERVER " + rest.substring(start.length());
          return new ArchiveEntry(dumpId, object, type, known, renamed, dependsOn, line);
        }
      }
    }
    return this;
  }

  /** Reads the output of pg_restore --list --verbose. */
  public static List<ArchiveEntry> parse(String list) {
    var entries = new ArrayList<ArchiveEntry>();
    for (String line : list.split("\n")) {
      Matcher dependencies = DEPENDENCIES.matcher(line);
      if (dependencies.matches() && !entries.isEmpty()) {
        var ids = new ArrayList<Integer>();
        for (String id : dependencies.group(1).strip().split(" +")) {
          ids.add(Integer.valueOf(id));
        }
        entries.add(entries.removeLast().withDependencies(ids));
        continue;
      }
      Matcher entry = ENTRY.matcher(line);
      if (!entry.matches()) {
        continue;
      }
      String text = entry.group(4);
      String type =
          TYPES.stream().filter(name -> text.startsWith(name + " ")).findFirst().orElse(null);
      boolean known = type != null;
      if (!known) {
        Matcher capitals = CAPITALS.matcher(text);
        type = capitals.lookingAt() ? capitals.group() : text;
      }
      entries.add(
          new ArchiveEntry(
              Integer.parseInt(entry.group(1)),
              new ObjectId(Long.parseLong(entry.group(2)), Long.parseLong(entry.group(3))),
              type,
              known,
              text.substring(type.length()).strip(),
              List.of(),
              line));
    }
    return entries;
  }

  private ArchiveEntry withDependencies(List<Integer> ids) {
    return new ArchiveEntry(dumpId, object, type, known, rest, List.copyOf(ids), line);
  }
}
