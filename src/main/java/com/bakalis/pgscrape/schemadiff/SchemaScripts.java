package com.bakalis.pgscrape.schemadiff;

import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.script.Blocks;
import com.bakalis.pgscrape.script.ExportScripts;
import com.bakalis.pgscrape.script.Extras;
import com.bakalis.pgscrape.snapshot.SqlText;
import com.bakalis.pgscrape.state.CatalogModel;
import com.bakalis.pgscrape.state.CatalogModel.EnumType;
import com.bakalis.pgscrape.state.CatalogModelReader;
import com.bakalis.pgscrape.state.ObjectKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The structure side of the SQL files of a diff.
 *
 * @param baseline as it was read, with its old names
 * @param newRoles to create; if include.roles is off, there are none
 */
public record SchemaScripts(
    SchemaChanges changes,
    CreatedSql created,
    CatalogModel baseline,
    Renames renames,
    List<Extras.Role> newRoles) {
  private static final Set<String> RELATIONS =
      Set.of("table", "view", "materialized view", "sequence", "foreign table", "index");

  private static final String CHANGED =
      " The target has changed since the diff was made, or it is not the baseline";

  public boolean isEmpty() {
    return changes.isEmpty();
  }

  /** The name before the changes, or null for a new table. */
  public TableName oldName(TableName table) {
    return changes.isNewTable(table) ? null : renames.before(table);
  }

  public String enumValues() {
    return lines(changes.enumValues);
  }

  public String roles() {
    return ExportScripts.roles(newRoles);
  }

  /** Event triggers act on every later change, so they come last. */
  public String database() {
    return created.eventTriggers() + lines(changes.database);
  }

  /** Stops if a table that changes is not as the baseline had it. */
  public String preflight() {
    var sql = new StringBuilder();
    var touched = new TreeSet<TableName>();
    Stream.concat(changes.altered.stream(), changes.droppedTables.stream())
        .map(this::oldName)
        .filter(name -> name != null)
        .forEach(touched::add);
    String tables =
        baseline.tables().stream()
            .filter(table -> touched.contains(table.id()))
            .map(table ->
                "(%s, %s, %s)"
                    .formatted(
                        SqlText.literal(table.schema()),
                        SqlText.literal(table.name()),
                        SqlText.literal(columns(table))))
            .collect(Collectors.joining(",\n      "));
    if (!tables.isEmpty()) {
      sql.append(
          Blocks.stopIfAny(
              "These tables do not have the expected columns." + CHANGED,
              """
              SELECT v.a || '.' || v.b AS name FROM (VALUES
                    %s) AS v(a, b, columns)
                  WHERE v.columns IS DISTINCT FROM (
                    SELECT coalesce(string_agg(a.attname || ' ' || format_type(a.atttypid, a.atttypmod)
                        || CASE WHEN a.attnotnull THEN ' not null' ELSE '' END, ', '
                        ORDER BY a.attname COLLATE "C"), '')
                      FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                        LEFT JOIN pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0
                          AND NOT a.attisdropped
                      WHERE n.nspname = v.a AND c.relname = v.b HAVING count(c.oid) > 0)\
              """
                  .formatted(tables)));
    }
    // The baseline may call them otherwise, so its own definitions count.
    var expected = changes.expected.stream().map(CatalogModel.Definition::identity).toList();
    var originals =
        baseline.objects().stream()
            .filter(d -> expected.contains(d.identity()) && isExpected(d))
            .toList();
    for (String query : CatalogModelReader.changed(originals)) {
      sql.append(Blocks.stopIfAny("These objects are not defined as expected." + CHANGED, query));
    }
    if (newRoles.isEmpty()) {
      sql.append(ExportScripts.missingRoles(List.copyOf(changes.roles)));
    }
    var known = new TreeSet<TableName>();
    baseline.tables().forEach(t -> known.add(t.id()));
    baseline.objects().stream()
        .filter(o -> RELATIONS.contains(o.kind()))
        .forEach(o -> known.add(new TableName(o.schema(), o.name())));
    baseline.sequences().forEach(s -> known.add(new TableName(s.schema(), s.name())));
    baseline.indexes().forEach(i -> known.add(new TableName(i.schema(), i.name())));
    var relations = new ArrayList<TableName>(changes.newIndexes);
    changes.created.stream()
        .filter(key -> RELATIONS.contains(key.kind()))
        .map(SchemaScripts::name)
        .filter(name -> !known.contains(name))
        .forEach(relations::add);
    sql.append(
        existing(
            relations,
            "pg_class o JOIN pg_namespace n ON n.oid = o.relnamespace"
                + " LEFT JOIN pg_index i ON i.indexrelid = o.oid",
            "o.relname",
            " AND i.indisvalid IS NOT FALSE"));
    var types = new TreeSet<TableName>();
    baseline.enums().forEach(e -> types.add(new TableName(e.schema(), e.name())));
    baseline.objects().stream()
        .filter(o -> o.kind().equals("type"))
        .forEach(o -> types.add(new TableName(o.schema(), o.name())));
    var functions = new TreeSet<TableName>();
    baseline.objects().stream()
        .filter(o -> o.kind().equals("function"))
        .forEach(o -> functions.add(new TableName(o.schema(), o.name())));
    sql.append(
        existing(
            changes.created.stream()
                .filter(key -> key.kind().equals("function"))
                .map(SchemaScripts::name)
                .filter(name -> !functions.contains(name))
                .toList(),
            "pg_proc o JOIN pg_namespace n ON n.oid = o.pronamespace",
            "o.proname || '(' || oidvectortypes(o.proargtypes) || ')'",
            ""));
    sql.append(
        existing(
            changes.created.stream()
                .filter(key -> key.kind().equals("type"))
                .map(SchemaScripts::name)
                .filter(name -> !types.contains(name))
                .toList(),
            "pg_type o JOIN pg_namespace n ON n.oid = o.typnamespace AND o.typisdefined",
            "o.typname",
            ""));
    for (EnumType type : changes.changedEnums) {
      // New values can be there from an attempt that stopped later: they are committed first.
      String old = labels(type.labels());
      sql.append(
          Blocks.stopIf(
              """
              ARRAY(SELECT e.enumlabel::text FROM pg_enum e JOIN pg_type t ON t.oid = e.enumtypid
                    JOIN pg_namespace n ON n.oid = t.typnamespace
                    WHERE n.nspname = %s AND t.typname = %s AND e.enumlabel::text <> ALL (%s)
                    ORDER BY e.enumsortorder) <> %s\
              """
                  .formatted(
                      SqlText.literal(type.schema()),
                      SqlText.literal(type.name()),
                      labels(changes.addedValues(type)),
                      old),
              "Type "
                  + type.schema()
                  + "."
                  + type.name()
                  + " does not have the expected values."
                  + CHANGED));
    }
    return sql.toString();
  }

  private boolean isExpected(CatalogModel.Definition original) {
    return changes.expected.stream()
        .anyMatch(
            e -> e.kind().equals(original.kind()) && e.identity().equals(original.identity()));
  }

  private static TableName name(ObjectKey key) {
    return new TableName(key.schema(), key.name());
  }

  private static String labels(List<String> labels) {
    return labels.stream()
        .map(SqlText::literal)
        .collect(Collectors.joining(", ", "ARRAY[", "]::text[]"));
  }

  private static String columns(CatalogModel.Table table) {
    return table.columns().stream()
        .sorted(Comparator.comparing(CatalogModel.Column::name))
        .map(c -> c.name() + " " + c.type() + (c.notNull() ? " not null" : ""))
        .collect(Collectors.joining(", "));
  }

  private static String existing(List<TableName> names, String from, String name, String more) {
    if (names.isEmpty()) {
      return "";
    }
    String values =
        names.stream()
            .distinct()
            .sorted()
            .map(n -> "(%s, %s)".formatted(SqlText.literal(n.schema()), SqlText.literal(n.name())))
            .collect(Collectors.joining(",\n      "));
    return Blocks.stopIfAny(
        "The target already has",
        "SELECT v.a || '.' || v.b AS name FROM (VALUES\n      "
            + values
            + ") AS v(a, b)\n    WHERE EXISTS (SELECT FROM "
            + from
            + " WHERE n.nspname = v.a AND "
            + name
            + " = v.b"
            + more
            + ")");
  }

  /** Everything the rows need, in the order in which it can run. */
  public String beforeData() {
    var sql = new StringBuilder();
    for (var rename : changes.renames) {
      sql.append(
          rename.column() == null
              ? "ALTER TABLE %s RENAME TO %s;\n"
                  .formatted(rename.table().sql(), SqlText.name(rename.to()))
              : "ALTER TABLE %s RENAME COLUMN %s TO %s;\n"
                  .formatted(
                      rename.table().sql(),
                      SqlText.name(rename.column()),
                      SqlText.name(rename.to())));
    }
    var present = baseline.schemas();
    Stream.concat(
            changes.schemas.stream(),
            changes.created.stream()
                .map(ObjectKey::schema)
                .filter(schema -> schema != null && !present.contains(schema)))
        .distinct()
        .sorted()
        .forEach(
            schema -> sql.append("CREATE SCHEMA IF NOT EXISTS " + SqlText.name(schema) + ";\n"));
    return sql.append(lines(changes.drops))
        .append(created.early())
        .append(lines(changes.alters))
        .append(lines(changes.lateDrops))
        .append(created.late())
        .append(lines(changes.attach))
        .append(lines(changes.finalDrops))
        .toString();
  }

  /** What the rows have to satisfy, and what must not act on them. */
  public String afterData() {
    return lines(changes.constraints)
        + created.afterData()
        + lines(changes.foreignKeys)
        + lines(changes.last);
  }

  /** Outside a transaction. Nobody else waits for these, so they may wait for others. */
  public String concurrently(String lockTimeout) {
    if (changes.concurrently.isEmpty()) {
      return "";
    }
    var indexes = changes.concurrently.stream().filter(s -> !s.startsWith("ALTER ")).toList();
    var tables = changes.concurrently.stream().filter(s -> s.startsWith("ALTER ")).toList();
    return "SET lock_timeout = 0;\n"
        + lines(indexes)
        + (tables.isEmpty() ? "" : "SET lock_timeout = '" + lockTimeout + "';\n" + lines(tables));
  }

  private static String lines(List<String> statements) {
    return statements.stream().map(statement -> statement + "\n").collect(Collectors.joining());
  }
}
