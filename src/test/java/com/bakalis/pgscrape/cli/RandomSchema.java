package com.bakalis.pgscrape.cli;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * SQL for a random schema with rows. Two of them share their names, so that each object can be
 * missing or different in one. What a diff can never do is left out: columns of an enum keep their
 * type, enums only get values, and functions that a table uses keep theirs.
 */
final class RandomSchema {
  private static final List<String> TYPES =
      List.of("integer", "bigint", "numeric", "text", "varchar(20)");

  private final Random random;
  private final boolean hasAllValues;
  private final StringBuilder sql = new StringBuilder();

  /** Columns with their type, by table or view. */
  private final Map<String, Map<String, String>> relations = new LinkedHashMap<>();

  private RandomSchema(Random random, boolean hasAllValues) {
    this.random = random;
    this.hasAllValues = hasAllValues;
  }

  /**
   * @param last true for the side that the other becomes, which has every enum value
   */
  static String sql(long seed, boolean last) {
    var schema = new RandomSchema(new Random(seed), last);
    schema.write();
    return schema.sql.toString();
  }

  private boolean chance(int percent) {
    return random.nextInt(100) < percent;
  }

  private <T> T one(List<T> of) {
    return of.get(random.nextInt(of.size()));
  }

  private void add(String text, Object... values) {
    sql.append(text.formatted(values)).append(";\n");
  }

  private void write() {
    add(
        "CREATE TYPE cfg.kind AS ENUM ('a', 'b'%s)",
        hasAllValues ? ", 'c'" : chance(50) ? ", 'c'" : "");
    add(
        "CREATE DOMAIN cfg.amount AS bigint%s CONSTRAINT amount_check CHECK (value > -%d)",
        chance(30) ? " DEFAULT 1" : "", random.nextInt(3) + 1);
    add(
        "CREATE FUNCTION cfg.fixed() RETURNS integer LANGUAGE sql IMMUTABLE AS 'SELECT %d'",
        random.nextInt(9) + 1);
    if (chance(70)) {
      add("CREATE TYPE cfg.pair AS (x int, y %s)", one(TYPES));
      if (chance(60)) {
        add(
            "CREATE FUNCTION cfg.of_pair(p cfg.pair) RETURNS text LANGUAGE sql AS 'SELECT ''%d'''",
            random.nextInt(3));
      }
    }
    for (int i = 1; i <= 3; i++) {
      if (chance(75)) {
        add(
            "CREATE FUNCTION cfg.f%d(%s) RETURNS %s LANGUAGE sql AS 'SELECT %d::%4$s'"
                .replace("%4$s", "%3$s"),
            i,
            one(List.of("", "a int", "a int DEFAULT 1", "b text")),
            one(TYPES),
            random.nextInt(5));
      }
    }
    add(
        "CREATE FUNCTION cfg.fire() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN %sRETURN new; END'",
        chance(50) ? "/* x */ " : "");
    var keys = new ArrayList<String>();
    for (int i = 1; i <= 5; i++) {
      if (chance(80)) {
        table("t" + i, keys);
        keys.add("t" + i);
      }
    }
    if (chance(85)) {
      partitioned();
    }
    for (int i = 1; i <= 6; i++) {
      if (chance(70)) {
        view("v" + i, chance(20));
      }
    }
    for (String name : List.copyOf(relations.keySet())) {
      extras(name);
    }
  }

  private void table(String name, List<String> parents) {
    var columns = new TreeMap<String, String>();
    var parts = new ArrayList<String>();
    for (int i = 1; i <= 5; i++) {
      if (chance(75)) {
        columns.put("c" + i, one(TYPES));
      }
    }
    if (chance(50)) {
      columns.put("k", "cfg.kind");
    }
    if (chance(50)) {
      columns.put("m", "cfg.amount");
    }
    String id = one(List.of("integer", "bigint"));
    parts.add("id " + id + " CONSTRAINT " + name + "_pkey PRIMARY KEY");
    columns.forEach((column, type) -> {
      String text = column + " " + type;
      if (!type.startsWith("cfg.")) {
        text +=
            switch (random.nextInt(5)) {
              case 0 -> " DEFAULT cfg.fixed()";
              case 1 -> type.matches("text|varchar.*") ? " DEFAULT '5'" : " DEFAULT 5";
              case 2 -> " NOT NULL";
              case 3 ->
                  " CONSTRAINT "
                      + name
                      + "_"
                      + column
                      + "_check CHECK ("
                      + column
                      + " IS NOT NULL)";
              default -> "";
            };
      }
      parts.add(text);
    });
    if (columns.containsKey("c1") && chance(40)) {
      parts.add("CONSTRAINT " + name + "_unique UNIQUE (c1" + (chance(50) ? ", id)" : ")"));
    }
    if (columns.containsKey("c2") && columns.get("c2").matches("integer|bigint") && chance(50)) {
      parts.add("double " + columns.get("c2") + " GENERATED ALWAYS AS (c2 * 2) STORED");
    }
    String parent = parents.isEmpty() || chance(40) ? null : one(parents);
    if (parent != null) {
      parts.add("parent bigint");
    }
    // The order of columns does not count.
    Collections.shuffle(parts, random);
    add("CREATE TABLE cfg.%s (%s)", name, String.join(", ", parts));
    int rows = random.nextInt(6);
    for (int row = 1; row <= rows; row++) {
      var names = new ArrayList<>(List.of("id"));
      var values = new ArrayList<>(List.of(String.valueOf(row)));
      for (var column : columns.entrySet()) {
        names.add(column.getKey());
        values.add(
            switch (column.getValue()) {
              case "cfg.kind" -> chance(50) ? "'a'" : "'b'";
              case "cfg.amount" -> String.valueOf(random.nextInt(5));
              // One value for each row, so that every type can hold it and it can be unique.
              default -> "'" + (row * 10 + (chance(20) ? 5 : 0)) + "'";
            });
      }
      add(
          "INSERT INTO cfg.%s (%s) VALUES (%s)",
          name, String.join(", ", names), String.join(", ", values));
    }
    if (parent != null) {
      add("UPDATE cfg.%s SET parent = (SELECT max(id) FROM cfg.%s)", name, parent);
      add(
          "ALTER TABLE cfg.%s ADD CONSTRAINT %s_parent FOREIGN KEY (parent) REFERENCES cfg.%s%s",
          name, name, parent, one(List.of("", " ON DELETE CASCADE", " ON DELETE SET NULL")));
      columns.put("parent", "bigint");
    }
    columns.put("id", id);
    relations.put(name, columns);
    for (int i = 1; i <= 2; i++) {
      if (chance(50)) {
        String column = one(List.copyOf(columns.keySet()));
        add(
            "CREATE INDEX %s_i%d ON cfg.%s (%s)%s",
            name,
            i,
            name,
            chance(30) ? "id, " + column : column,
            chance(20) ? " WHERE id > " + random.nextInt(3) : "");
      }
    }
    if (chance(40)) {
      add(
          "CREATE TRIGGER fire BEFORE %s ON cfg.%s FOR EACH ROW EXECUTE FUNCTION cfg.fire()",
          chance(50) ? "INSERT" : "UPDATE OF " + one(List.copyOf(columns.keySet())), name);
      if (chance(30)) {
        add("ALTER TABLE cfg.%s DISABLE TRIGGER fire", name);
      }
    }
    if (chance(40)) {
      add(
          "CREATE POLICY own ON cfg.%s FOR %s TO %s USING (%s IS NOT NULL)",
          name,
          one(List.of("ALL", "SELECT")),
          one(List.of("reader", "writer", "PUBLIC")),
          one(List.copyOf(columns.keySet())));
      if (chance(60)) {
        add("ALTER TABLE cfg.%s ENABLE ROW LEVEL SECURITY", name);
      }
    }
    if (columns.size() > 2 && chance(30)) {
      add("CREATE STATISTICS cfg.%s_s ON id, %s FROM cfg.%s", name, first(columns), name);
    }
  }

  private static String first(Map<String, String> columns) {
    return columns.keySet().stream().filter(c -> !c.equals("id")).findFirst().orElseThrow();
  }

  /** Values 1 to 6, spread over the partitions in another way each time. */
  private void partitioned() {
    boolean key = chance(60);
    add(
        "CREATE TABLE cfg.parts (id int NOT NULL, k int NOT NULL, note %s%s) PARTITION BY LIST (k)",
        one(TYPES), key ? ", CONSTRAINT parts_pkey PRIMARY KEY (id, k)" : "");
    var values = new TreeMap<Integer, List<String>>();
    for (int i = 1; i <= 6; i++) {
      values.computeIfAbsent(random.nextInt(3) + 1, n -> new ArrayList<>()).add("" + i);
    }
    values.forEach((n, list) ->
        add(
            "CREATE TABLE cfg.parts_%d PARTITION OF cfg.parts FOR VALUES IN (%s)",
            n, String.join(", ", list)));
    if (chance(50)) {
      add("CREATE INDEX parts_note ON cfg.parts (note)");
    }
    add(
        "INSERT INTO cfg.parts SELECT n, n %% 6 + 1, n FROM generate_series(1, %d) n",
        random.nextInt(9));
    if (key && chance(50)) {
      add(
          "CREATE TABLE cfg.uses_parts (id int PRIMARY KEY, k int, CONSTRAINT uses_fk FOREIGN KEY (id, k) REFERENCES cfg.parts)");
      add("INSERT INTO cfg.uses_parts SELECT id, k FROM cfg.parts WHERE id < 3");
    }
    relations.put("parts", new TreeMap<>(Map.of("id", "integer", "k", "integer", "note", "text")));
  }

  private void view(String name, boolean materialized) {
    if (relations.isEmpty()) {
      return;
    }
    String from = one(List.copyOf(relations.keySet()));
    var columns = new LinkedHashMap<String, String>();
    for (var column : relations.get(from).entrySet()) {
      if (chance(60)) {
        columns.put(column.getKey(), column.getValue());
      }
    }
    if (columns.isEmpty()) {
      columns.put("one", null);
    }
    var items = new ArrayList<String>();
    columns.forEach((column, type) ->
        items.add(type == null ? "1 AS one" : column.equals("one") ? "one" : column));
    if (chance(30) && sql.indexOf("FUNCTION cfg.f1()") >= 0) {
      items.add("cfg.f1() AS calls");
    }
    add(
        "CREATE %sVIEW cfg.%s%s AS SELECT %s FROM cfg.%s%s",
        materialized ? "MATERIALIZED " : "",
        name,
        !materialized && chance(20) ? " WITH (security_invoker = true)" : "",
        String.join(", ", items),
        from,
        chance(30) ? " WHERE " + items.getFirst().replace("1 AS one", "1") + " IS NOT NULL" : "");
    columns.replaceAll((column, type) -> type == null ? "integer" : type);
    if (materialized && chance(60)) {
      add("CREATE INDEX %s_i ON cfg.%s (%s)", name, name, columns.keySet().iterator().next());
    }
    relations.put(name, new TreeMap<>(columns));
  }

  private void extras(String name) {
    boolean table = name.matches("t\\d|parts");
    String column = one(List.copyOf(relations.get(name).keySet()));
    if (chance(30)) {
      add("COMMENT ON COLUMN cfg.%s.%s IS '%d'", name, column, random.nextInt(3));
    }
    if (table && chance(30)) {
      add("COMMENT ON TABLE cfg.%s IS '%d'", name, random.nextInt(3));
    }
    if (chance(40)) {
      add(
          "GRANT %s ON cfg.%s TO %s%s",
          one(List.of("SELECT", "SELECT, INSERT", "ALL")),
          name,
          one(List.of("reader", "writer")),
          chance(20) ? " WITH GRANT OPTION" : "");
    }
    if (chance(20)) {
      add("GRANT SELECT (%s) ON cfg.%s TO reader", column, name);
    }
    if (table && chance(20)) {
      add("ALTER TABLE cfg.%s OWNER TO owner1", name);
    }
  }
}
