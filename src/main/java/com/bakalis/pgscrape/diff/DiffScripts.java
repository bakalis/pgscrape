package com.bakalis.pgscrape.diff;

import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.data.DataScripts;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.data.Relations.UniqueKey;
import com.bakalis.pgscrape.data.TableRows.Column;
import com.bakalis.pgscrape.schemadiff.SchemaScripts;
import com.bakalis.pgscrape.script.Blocks;
import com.bakalis.pgscrape.script.ExportScripts;
import com.bakalis.pgscrape.snapshot.SqlText;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** The SQL files of a diff. */
public final class DiffScripts {
  /** Types whose equality is that of their text, so that an index on the key can be used. */
  private static final Set<String> COMPARABLE =
      Set.of("smallint", "integer", "bigint", "uuid", "text", "character varying");

  private static final String CHANGED =
      ". The target has changed since the diff was made, or a trigger or rule interfered.";

  /** A sequence to raise. {@code next} is the number it must give next, or one beyond. */
  public record SequenceChange(
      String schema, String name, long value, boolean called, long increment) {
    BigInteger next() {
      return BigInteger.valueOf(value).add(BigInteger.valueOf(called ? increment : 0));
    }

    /** True if this one has yet to reach the other. */
    public boolean isBehind(SequenceChange other) {
      return (next().compareTo(other.next()) * Long.signum(other.increment)) < 0;
    }
  }

  /** {@code before} is null for a large object that the baseline does not have. */
  public record LargeObjectChange(long oid, String before, String after) {}

  private final DiffPlan plan;
  private final SchemaScripts schema;
  private final List<SequenceChange> sequences;
  private final List<LargeObjectChange> largeObjects;
  private final JobConfig config;

  public DiffScripts(
      DiffPlan plan,
      SchemaScripts schema,
      List<SequenceChange> sequences,
      List<LargeObjectChange> largeObjects,
      JobConfig config) {
    this.plan = plan;
    this.schema = schema;
    this.sequences = sequences;
    this.largeObjects = largeObjects;
    this.config = config;
  }

  /** The files by name, in the order they run; none if there is nothing to change. */
  public Map<String, String> files() {
    var files = new LinkedHashMap<String, String>();
    if (schema.isEmpty() && !plan.hasChanges() && sequences.isEmpty() && largeObjects.isEmpty()) {
      return files;
    }
    files.put("00_preflight.sql", preflight());
    files.put(ExportScripts.ROLES, schema.roles());
    files.put(ExportScripts.ENUM_VALUES, schema.enumValues());
    files.put("10_before_data.sql", beforeData());
    if (!plan.steps().isEmpty()) {
      files.put(
          "20_data.sql",
          "SET CONSTRAINTS ALL DEFERRED;\n\n"
              + plan.steps().stream().map(this::statement).collect(Collectors.joining("\n")));
    }
    files.put("25_large_objects.sql", largeObjects());
    files.put("30_sequences.sql", raiseSequences(false));
    String after = afterData();
    // PostgreSQL alters no table that still has checks to do.
    String check = "SET CONSTRAINTS ALL IMMEDIATE;\n\n";
    files.put("40_after_data.sql", after.isEmpty() ? "" : check + after);
    files.put("50_refresh.sql", schema.created().refresh());
    files.put("55_database.sql", schema.database());
    files.put("90_verify.sql", plan.steps().isEmpty() ? "" : check + verify());
    files.put(ExportScripts.INDEXES, schema.concurrently(config.diff().lockTimeout()));
    files.values().removeIf(String::isBlank);
    return files;
  }

  private List<TableDiff> changed() {
    return plan.tables().stream().filter(diff -> !diff.changes().isEmpty()).toList();
  }

  private String preflight() {
    var sql = new StringBuilder("-- Stops if the target is not fit. Changes nothing.\n");
    var tables =
        changed().stream()
            .map(diff -> schema.oldName(diff.name()))
            .filter(name -> name != null)
            .map(name -> new String[] {name.schema(), name.name()})
            .toList();
    if (!tables.isEmpty()) {
      sql.append(Blocks.stopIfMissing(tables));
    }
    sql.append(schema.preflight());
    // With the names and columns that these checks use, if they are there already.
    return sql.append(schema.isEmpty() ? rowChecks() : "").toString();
  }

  private String rowChecks() {
    var sql = new StringBuilder();
    for (TableDiff diff : changed()) {
      if (schema.oldName(diff.name()) == null) {
        continue;
      }
      if (!diff.hasKey()) {
        sql.append(
            Blocks.stopIf(
                "(SELECT count(*) FROM %s%s) <> %d"
                    .formatted(diff.table().from(), where(diff), diff.baselineRows()),
                diff.name().full() + " no longer has " + diff.baselineRows() + " rows" + CHANGED));
      }
      if (diff.count(RowChange.Kind.DELETE) > 0) {
        sql.append(unknownCascades(diff, "k.confdeltype IN ('c', 'n', 'd')"));
      }
      String columns =
          diff.changes().stream()
              .flatMap(change -> change.columns().stream())
              .distinct()
              .sorted()
              .map(i -> SqlText.literal(diff.table().columns().get(i).name()))
              .collect(Collectors.joining(", "));
      if (!columns.isEmpty()) {
        sql.append(
            unknownCascades(
                diff,
                "k.confupdtype IN ('c', 'n', 'd') AND EXISTS (SELECT FROM pg_attribute a"
                    + " WHERE a.attrelid = k.confrelid AND a.attnum = ANY (k.confkey)"
                    + " AND a.attname IN ("
                    + columns
                    + "))"));
      }
    }
    return sql.toString();
  }

  /** The baseline can be a folder, and a target can get new foreign keys after the diff. */
  private String unknownCascades(TableDiff diff, String changesRows) {
    String known =
        plan.knownForeignKeys().stream()
            .filter(key -> key.parent().equals(diff.name()))
            .map(key ->
                "(%s, %s)"
                    .formatted(SqlText.literal(key.child().schema()), SqlText.literal(key.name())))
            .distinct()
            .collect(Collectors.joining(", "));
    String table = SqlText.literal(diff.name().sql()) + "::regclass";
    return Blocks.stopIfAny(
        "Changing rows of "
            + diff.name().full()
            + " also changes rows that the diff did not know of",
        """
        SELECT k.conname || ' of ' || k.conrelid::regclass AS name
              FROM pg_constraint k JOIN pg_class c ON c.oid = k.conrelid
                JOIN pg_namespace n ON n.oid = c.relnamespace
              WHERE k.contype = 'f' AND k.conparentid = 0 AND %3$s
                AND (k.confrelid = %1$s OR k.confrelid IN (SELECT relid FROM pg_partition_tree(%1$s)))%2$s\
        """
            .formatted(
                table,
                known.isEmpty()
                    ? ""
                    : "\n        AND (n.nspname, k.conname) NOT IN (" + known + ")",
                changesRows));
  }

  private String beforeData() {
    var sql = new StringBuilder(schema.beforeData());
    if (!schema.isEmpty()) {
      sql.append(rowChecks());
    }
    if (config.diff().disableTriggers()) {
      for (TableDiff diff : changed()) {
        sql.append(disableTriggers(diff));
      }
    }
    for (UniqueKey key : plan.rebuilt()) {
      sql.append(
          key.constraint() == null
              ? "DROP INDEX " + SqlText.name(key.table().schema(), key.name()) + ";\n"
              : "ALTER TABLE %s DROP CONSTRAINT %s;\n"
                  .formatted(key.table().sql(), SqlText.name(key.name())));
    }
    return sql.toString();
  }

  private String afterData() {
    var sql = new StringBuilder();
    for (UniqueKey key : plan.rebuilt()) {
      sql.append(
          key.constraint() == null
              ? key.index() + ";\n"
              : "ALTER TABLE %s ADD CONSTRAINT %s %s;\n"
                  .formatted(key.table().sql(), SqlText.name(key.name()), key.constraint()));
    }
    sql.append(schema.afterData());
    if (config.diff().disableTriggers() && !changed().isEmpty()) {
      sql.append(ENABLE_TRIGGERS);
    }
    sql.append(raiseSequences(true));
    return sql.toString();
  }

  /** Remembers how each trigger was enabled, in a setting that ends with the transaction. */
  private static String disableTriggers(TableDiff diff) {
    return Blocks.run(
        """
        DECLARE
          found record;
        BEGIN
          FOR found IN
            SELECT t.tgrelid::regclass AS relation, t.tgname, t.tgenabled FROM pg_trigger t
              WHERE NOT t.tgisinternal AND t.tgenabled <> 'D'
                AND (t.tgrelid = %1$s OR t.tgrelid IN (SELECT relid FROM pg_partition_tree(%1$s)))
              ORDER BY 1, 2
          LOOP
            EXECUTE format('ALTER TABLE ONLY %%s DISABLE TRIGGER %%I', found.relation, found.tgname);
            PERFORM set_config('pgscrape.triggers',
              coalesce(current_setting('pgscrape.triggers', true), '')
                || format('ALTER TABLE ONLY %%s ENABLE %%s TRIGGER %%I; ', found.relation,
                  CASE found.tgenabled WHEN 'A' THEN 'ALWAYS' WHEN 'R' THEN 'REPLICA' ELSE '' END,
                  found.tgname), true);
          END LOOP;
        END\
        """
            .formatted(SqlText.literal(diff.name().sql()) + "::regclass"));
  }

  private static final String ENABLE_TRIGGERS =
      Blocks.run(
          """
          BEGIN
            IF coalesce(current_setting('pgscrape.triggers', true), '') <> '' THEN
              EXECUTE current_setting('pgscrape.triggers');
              PERFORM set_config('pgscrape.triggers', '', true);
            END IF;
          END\
          """);

  private String statement(ChangeOrder.Step step) {
    var groups = step.groups();
    var body = new StringBuilder();
    for (var group : groups) {
      if (!group.table().hasKey() && group.kind() == RowChange.Kind.DELETE) {
        body.append(checkAllRows(group));
      }
    }
    String expected =
        groups.stream()
            .map(group ->
                "%d %s of %s"
                    .formatted(
                        group.changes().size(),
                        switch (group.kind()) {
                          case INSERT -> "inserts";
                          case UPDATE -> "updates";
                          case DELETE -> "deletes";
                        },
                        group.table().name().full()))
            .collect(Collectors.joining(", "));
    String counts;
    if (groups.size() == 1) {
      body.append("  ").append(command(groups.getFirst())).append(";\n");
      body.append("  GET DIAGNOSTICS pgscrape_n = ROW_COUNT;\n");
      counts = String.valueOf(groups.getFirst().changes().size());
    } else {
      // These rows need each other. PostgreSQL checks foreign keys when the statement ends.
      body.append("  WITH ");
      for (int i = 0; i < groups.size(); i++) {
        body.append(i == 0 ? "" : ", ").append("c").append(i + 1).append(" AS (\n  ");
        body.append(command(groups.get(i))).append("\n  RETURNING 1)");
      }
      body.append("\n  SELECT concat_ws(', '");
      for (int i = 0; i < groups.size(); i++) {
        body.append(", (SELECT count(*) FROM c").append(i + 1).append(")");
      }
      body.append(") INTO pgscrape_n;\n");
      counts =
          SqlText.literal(
              groups.stream()
                  .map(group -> String.valueOf(group.changes().size()))
                  .collect(Collectors.joining(", ")));
    }
    return Blocks.run(
        "DECLARE\n  pgscrape_n "
            + (groups.size() == 1 ? "bigint" : "text")
            + ";\nBEGIN\n"
            + body
            + "  IF pgscrape_n <> "
            + counts
            + " THEN\n    RAISE EXCEPTION USING MESSAGE = "
            + SqlText.literal("Expected " + expected + ", got ")
            + " || pgscrape_n || "
            + SqlText.literal(CHANGED)
            + ";\n  END IF;\nEND");
  }

  private String command(ChangeOrder.Group group) {
    return switch (group.kind()) {
      case INSERT -> insert(group);
      case UPDATE -> update(group);
      case DELETE -> delete(group);
    };
  }

  private static String insert(ChangeOrder.Group group) {
    TableData table = group.table().table();
    if (table.columns().isEmpty()) {
      return "INSERT INTO %s SELECT FROM generate_series(1, %d)"
          .formatted(table.name().sql(), group.changes().size());
    }
    var columns = table.columns();
    return "INSERT INTO "
        + table.name().sql()
        + " ("
        + columns.stream()
            .map(column -> SqlText.name(column.name()))
            .collect(Collectors.joining(", "))
        + ")"
        + (columns.stream().anyMatch(Column::identity) ? " OVERRIDING SYSTEM VALUE" : "")
        + " VALUES\n"
        + group.changes().stream()
            .map(change ->
                IntStream.range(0, columns.size())
                    .mapToObj(i -> DataScripts.value(columns.get(i), change.after().get(i)))
                    .collect(Collectors.joining(", ", "    (", ")")))
            .collect(Collectors.joining(",\n"));
  }

  private static String update(ChangeOrder.Group group) {
    TableData table = group.table().table();
    var set = new ArrayList<String>();
    var where = new ArrayList<String>();
    var values = new Values();
    addKey(table, values, where);
    for (int i : group.columns()) {
      Column column = table.columns().get(i);
      String name = SqlText.name(column.name());
      where.add(column.asText("t." + name) + " IS NOT DISTINCT FROM v." + values.old(i));
      set.add(name + " = v." + values.typed(i, column, true));
    }
    return "UPDATE %s t SET %s\n    FROM (VALUES\n%s) AS v(%s)\n    WHERE %s"
        .formatted(
            table.from(),
            String.join(", ", set),
            values.rows(group.changes()),
            values.names(),
            String.join("\n      AND ", where));
  }

  private static String delete(ChangeOrder.Group group) {
    TableData table = group.table().table();
    if (!group.table().hasKey()) {
      return "DELETE FROM " + table.from() + where(group.table());
    }
    var where = new ArrayList<String>();
    var values = new Values();
    addKey(table, values, where);
    for (int i = 0; i < table.columns().size(); i++) {
      Column column = table.columns().get(i);
      if (!table.key().contains(column.name())
          && !group.table().ignored().contains(column.name())) {
        where.add(
            column.asText("t." + SqlText.name(column.name()))
                + " IS NOT DISTINCT FROM v."
                + values.old(i));
      }
    }
    return "DELETE FROM %s t\n    USING (VALUES\n%s) AS v(%s)\n    WHERE %s"
        .formatted(
            table.from(),
            values.rows(group.changes()),
            values.names(),
            String.join("\n      AND ", where));
  }

  private static void addKey(TableData table, Values values, List<String> where) {
    for (int i : table.positions(table.key())) {
      Column column = table.columns().get(i);
      String reference = "t." + SqlText.name(column.name());
      where.add(
          COMPARABLE.contains(column.baseType())
              ? reference + " = v." + values.typed(i, column, false)
              : column.asText(reference) + " = v." + values.key(i));
    }
  }

  /** The list of rows that an update or delete is joined with. */
  private static final class Values {
    private record Cell(int position, Column type, boolean after) {}

    private final List<Cell> cells = new ArrayList<>();
    private final List<String> names = new ArrayList<>();

    private String add(String prefix, Cell cell) {
      cells.add(cell);
      long before = names.stream().filter(name -> name.startsWith(prefix)).count();
      names.add(prefix + (before + 1));
      return names.getLast();
    }

    /** The old value as text, which can be compared for every type. */
    String old(int position) {
      return add("old", new Cell(position, null, false));
    }

    String key(int position) {
      return add("key", new Cell(position, null, false));
    }

    String typed(int position, Column column, boolean after) {
      return add(after ? "new" : "key", new Cell(position, column, after));
    }

    String names() {
      return String.join(", ", names);
    }

    String rows(List<RowChange> changes) {
      return rows(changes, null);
    }

    String rows(List<RowChange> changes, Function<RowChange, String> last) {
      var rows = new ArrayList<String>();
      for (RowChange change : changes) {
        var row = new ArrayList<String>();
        for (Cell cell : cells) {
          boolean after = cell.after() || change.before() == null;
          String value = (after ? change.after() : change.before()).get(cell.position());
          row.add(text(cell, value, rows.isEmpty()));
        }
        if (last != null) {
          row.add(last.apply(change));
        }
        rows.add("      (" + String.join(", ", row) + ")");
      }
      return String.join(",\n", rows);
    }

    /** A type in the first row counts for all. */
    private static String text(Cell cell, String value, boolean first) {
      if (cell.type() == null) {
        return value == null ? "NULL" : SqlText.literal(value);
      }
      String sql = DataScripts.value(cell.type(), value);
      if (!first) {
        return sql;
      }
      // -32768::smallint would be -(32768::smallint).
      return (sql.startsWith("-") ? "'" + sql + "'" : sql) + "::" + cell.type().baseType();
    }
  }

  private static String where(TableDiff diff) {
    // On lines of its own, so that a comment in the filter ends there.
    return diff.filter() == null ? "" : " WHERE (\n" + diff.filter() + "\n)";
  }

  /** For a table without a key: the rows that are about to go must be those the diff saw. */
  private String checkAllRows(ChangeOrder.Group group) {
    TableDiff diff = group.table();
    var columns = diff.table().columns();
    var compared =
        IntStream.range(0, columns.size())
            .filter(i -> !diff.ignored().contains(columns.get(i).name()))
            .boxed()
            .toList();
    if (compared.isEmpty()) {
      return "";
    }
    String rows =
        group.changes().stream()
            .map(change ->
                compared.stream()
                    .map(i -> change.before().get(i))
                    .map(value -> value == null ? "NULL" : SqlText.literal(value))
                    .collect(Collectors.joining(", ", "      (", ")")))
            .collect(Collectors.joining(",\n"));
    return "  IF EXISTS (SELECT "
        + compared.stream()
            .map(i -> columns.get(i).asText(SqlText.name(columns.get(i).name())))
            .collect(Collectors.joining(", "))
        + " FROM "
        + diff.table().from()
        + where(diff)
        + "\n    EXCEPT ALL VALUES\n"
        + rows
        + ") THEN\n    RAISE EXCEPTION USING MESSAGE = "
        + SqlText.literal("The rows of " + diff.name().full() + " are not those expected" + CHANGED)
        + ";\n  END IF;\n";
  }

  private String largeObjects() {
    var sql = new StringBuilder();
    for (var change : largeObjects) {
      if (change.before() == null) {
        sql.append(
            Blocks.run(
                "BEGIN PERFORM pg_catalog.lo_from_bytea(%d, '\\x%s'); END"
                    .formatted(change.oid(), change.after())));
        continue;
      }
      // Changed in place, so that its owner and grants stay. 131072 opens it for writing.
      sql.append(
          Blocks.run(
              """
              BEGIN
                IF pg_catalog.lo_get(%1$d) <> '\\x%2$s' THEN
                  RAISE EXCEPTION USING MESSAGE = %4$s;
                END IF;
                PERFORM pg_catalog.lo_truncate(pg_catalog.lo_open(%1$d, 131072), 0);
                PERFORM pg_catalog.lo_put(%1$d, 0, '\\x%3$s');
              END\
              """
                  .formatted(
                      change.oid(),
                      change.before(),
                      change.after(),
                      SqlText.literal(
                          "Large object " + change.oid() + " is not as expected" + CHANGED))));
    }
    return sql.toString();
  }

  /** Some of the new sequences come with a column that becomes an identity after the rows. */
  private String raiseSequences(boolean isNew) {
    var sql = new StringBuilder();
    var created = schema.changes().newSequences();
    for (var sequence : sequences) {
      if (created.contains(new TableName(sequence.schema(), sequence.name())) != isNew) {
        continue;
      }
      String name = SqlText.name(sequence.schema(), sequence.name());
      sql.append(
          Blocks.run(
              """
              DECLARE
                pgscrape_next numeric;
              BEGIN
                SELECT last_value::numeric + CASE WHEN is_called THEN %d ELSE 0 END INTO pgscrape_next
                  FROM %s;
                IF pgscrape_next %s %d THEN
                  PERFORM pg_catalog.setval(%s, %d, %s);
                END IF;
              END\
              """
                  .formatted(
                      sequence.increment(),
                      name,
                      sequence.increment() > 0 ? "<" : ">",
                      sequence.next(),
                      SqlText.literal(name),
                      sequence.value(),
                      sequence.called())));
    }
    return sql.toString();
  }

  /**
   * Checks the new and changed rows only: others may be changing the rest meanwhile. This finds
   * what a trigger made of them.
   */
  private String verify() {
    var sql = new StringBuilder();
    for (TableDiff diff : changed()) {
      var rows = diff.changes().stream().filter(change -> change.after() != null).toList();
      if (rows.isEmpty() || !diff.hasKey()) {
        continue;
      }
      TableData table = diff.table();
      var compared =
          IntStream.range(0, table.columns().size())
              .filter(i -> !diff.ignored().contains(table.columns().get(i).name()))
              .boxed()
              .toList();
      String text =
          compared.stream()
              .map(i -> table.columns().get(i))
              .map(column -> column.asText("t." + SqlText.name(column.name())))
              .map(value -> "coalesce(length(" + value + ")::text || ':' || " + value + ", '-')")
              .collect(Collectors.joining(" || "));
      var where = new ArrayList<String>();
      var keys = new Values();
      addKey(table, keys, where);
      where.add("md5(convert_to(" + text + ", 'UTF8')) = v.checksum");
      String values = keys.rows(rows, change -> "'" + checksum(change.after(), compared) + "'");
      sql.append(
          Blocks.stopIf(
              "(SELECT count(*) FROM %s t JOIN (VALUES\n%s) AS v(%s, checksum)\n    ON %s) <> %d"
                  .formatted(
                      table.from(),
                      values,
                      keys.names(),
                      String.join("\n      AND ", where),
                      rows.size()),
              "Rows of "
                  + diff.name().full()
                  + " do not have the values of the source. If a trigger changes them, list the"
                  + " columns under ignore_columns."));
    }
    return sql.toString();
  }

  static String checksum(List<String> row, List<Integer> compared) {
    var text = new StringBuilder();
    for (int i : compared) {
      String value = row.get(i);
      text.append(value == null ? "-" : value.codePointCount(0, value.length()) + ":" + value);
    }
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("MD5")
                  .digest(text.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
