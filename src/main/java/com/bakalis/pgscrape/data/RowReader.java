package com.bakalis.pgscrape.data;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.catalog.Catalog;
import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.catalog.ObjectId;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.selection.NamePattern;
import com.bakalis.pgscrape.selection.Selection;
import com.bakalis.pgscrape.snapshot.Snapshot;
import com.bakalis.pgscrape.snapshot.SqlText;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** Reads the rows of the data tables from the snapshot. The limit is for the caller to check. */
public final class RowReader {
  /**
   * @param largeObjects content in hexadecimal, by OID
   * @param warnings for the report
   */
  public record Data(
      List<TableRows> tables,
      List<SequenceValue> sequences,
      Map<Long, String> largeObjects,
      List<String> warnings) {}

  public record SequenceValue(DbObject sequence, long value, boolean called, long increment) {}

  private record SourceColumn(TableRows.Column column, boolean objectId) {}

  private final Snapshot snapshot;
  private final Selection selection;
  private final Catalog catalog;
  private final JobConfig config;
  private final List<String> warnings = new ArrayList<>();
  private final Map<Long, String> largeObjects = new TreeMap<>();

  /** Tables whose rows go to files, by name, and what gives the files. */
  private Set<String> large = Set.of();

  private Supplier<Path> files;

  /** True for the side that is changed, which may lack columns that the settings name. */
  private boolean lenient;

  public RowReader(Snapshot snapshot, Selection selection, JobConfig config) {
    this.snapshot = snapshot;
    this.selection = selection;
    this.catalog = selection.catalog();
    this.config = config;
  }

  /** For the side that is changed: its rows may still break the rules for what is copied. */
  public Data readUnchecked(Set<String> large, Supplier<Path> files) {
    lenient = true;
    this.large = large;
    this.files = files;
    return read(false);
  }

  /**
   * @param large tables too large for the memory; a partitioned table counts as a whole
   * @param files gives a new file for each
   */
  public Data read(Set<String> large, Supplier<Path> files) {
    this.large = large;
    this.files = files;
    return read(true);
  }

  private Data read(boolean checkForeignKeys) {
    if (selection.data().isEmpty()) {
      return new Data(List.of(), List.of(), Map.of(), List.of());
    }
    if (checkForeignKeys) {
      checkForeignKeys();
    }
    var tables = new ArrayList<TableRows>();
    for (DbObject table : loadOrder()) {
      tables.add(readTable(table));
    }
    // Last, so that no copied row has a number the sequence has yet to reach: sequences are not
    // part of the snapshot.
    var sequences =
        selection.objects(Kind.SEQUENCE).stream()
            .map(sequence ->
                snapshot
                    .query(
                        "SELECT last_value, is_called, (SELECT seqincrement FROM pg_sequence WHERE seqrelid = "
                            + sequence.id().oid()
                            + ") FROM "
                            + SqlText.name(sequence.schema(), sequence.name()),
                        row ->
                            new SequenceValue(
                                sequence, row.getLong(1), row.getBoolean(2), row.getLong(3)))
                    .getFirst())
            .toList();
    return new Data(tables, sequences, largeObjects, warnings);
  }

  /**
   * A table with more rows than the limit.
   *
   * @param estimatedRows of the whole table, also if a filter copies fewer; -1 if not known
   */
  public record Large(String table, long estimatedRows, long bytes, boolean filtered) {}

  /** The limit is for a partitioned table as a whole. Reads at most one row more than allowed. */
  public List<Large> aboveLimit() {
    var parts = new TreeMap<ObjectId, List<ObjectId>>();
    for (ObjectId id : selection.data()) {
      if (!catalog.get(id).flag()) {
        parts.computeIfAbsent(selection.whole(id).id(), key -> new ArrayList<>()).add(id);
      }
    }
    var large = new ArrayList<Large>();
    parts.forEach((whole, tables) -> {
      String rows =
          tables.stream()
              .map(id -> "SELECT FROM " + from(id) + where(id))
              .collect(Collectors.joining(" UNION ALL "));
      String count =
          snapshot.queryOne(
              "SELECT count(*) FROM (%s LIMIT %d) q".formatted(rows, config.data().maxRows() + 1));
      if (Long.parseLong(count) <= config.data().maxRows()) {
        return;
      }
      var estimates = tables.stream().map(id -> catalog.facts(id).estimatedRows()).toList();
      String size =
          tables.stream()
              .map(id -> "pg_table_size(" + id.oid() + ")")
              .collect(Collectors.joining(" + "));
      large.add(
          new Large(
              catalog.get(whole).fullName(),
              estimates.contains(-1L) ? -1 : estimates.stream().mapToLong(n -> n).sum(),
              Long.parseLong(snapshot.queryOne("SELECT " + size)),
              tables.stream().anyMatch(id -> filter(id) != null)));
    });
    large.sort(Comparator.comparing(Large::table));
    return large;
  }

  /** Copied rows must not refer to rows that are left out: the foreign key could not be created. */
  private void checkForeignKeys() {
    var problems = new ArrayList<String>();
    for (DbObject key : selection.objects(Kind.FOREIGN_KEY)) {
      if (!selection.data().contains(key.parent())) {
        continue;
      }
      boolean parentCopied = selection.data().contains(key.target());
      if (parentCopied && filter(key.target()) == null && notCopied(key.target()).isEmpty()) {
        continue;
      }
      var columns =
          snapshot.query(
              """
              SELECT a.attname, f.attname, format('OPERATOR(%%I.%%s)', n.nspname, o.oprname)
                FROM pg_constraint k
                  CROSS JOIN unnest(k.conkey, k.confkey, k.conpfeqop)
                    WITH ORDINALITY AS u(child, parent, operator, position)
                  JOIN pg_attribute a ON a.attrelid = k.conrelid AND a.attnum = u.child
                  JOIN pg_attribute f ON f.attrelid = k.confrelid AND f.attnum = u.parent
                  JOIN pg_operator o ON o.oid = u.operator
                  JOIN pg_namespace n ON n.oid = o.oprnamespace
                WHERE k.oid = %d ORDER BY u.position
              """
                  .formatted(key.id().oid()),
              row -> List.of(row.getString(1), row.getString(2), row.getString(3)));
      String filled =
          columns.stream()
              .map(c -> "c." + SqlText.name(c.get(0)) + " IS NOT NULL")
              .collect(Collectors.joining(" AND "));
      String join =
          columns.stream()
              .map(c ->
                  "p.%s %s c.%s"
                      .formatted(SqlText.name(c.get(1)), c.get(2), SqlText.name(c.get(0))))
              .collect(Collectors.joining(" AND "));
      String parentRows =
          parentCopied
              ? copiedRows(key.target())
              : "SELECT * FROM " + from(key.target()) + " WHERE false";
      long orphans =
          Long.parseLong(
              snapshot.queryOne(
                  "SELECT count(*) FROM (%s) c WHERE %s AND NOT EXISTS (SELECT FROM (%s) p WHERE %s)"
                      .formatted(copiedRows(key.parent()), filled, parentRows, join)));
      if (orphans > 0) {
        String parent = catalog.get(key.target()).fullName();
        problems.add(
            "%d rows of %s refer to rows of %s that are not copied (%s). %s"
                .formatted(
                    orphans,
                    catalog.get(key.parent()).fullName(),
                    parent,
                    key.name(),
                    parentCopied
                        ? "Change the where filters and exclusions so that they fit together."
                        : isExcluded(parent)
                            ? "Take " + parent + " out of data.exclude_tables."
                            : "Add " + parent + " to data.tables."));
      }
    }
    if (!problems.isEmpty()) {
      throw new PgscrapeException(String.join("\n", problems));
    }
  }

  private boolean isExcluded(String table) {
    return config.data().excludeTables().stream()
        .anyMatch(pattern -> NamePattern.of(pattern).matches(table));
  }

  private List<ObjectId> notCopied(ObjectId table) {
    return catalog.withPartitions(table).stream()
        .filter(id -> !selection.data().contains(id))
        .toList();
  }

  /** Without the partitions that are left out. */
  private String copiedRows(ObjectId table) {
    String rows = "SELECT * FROM " + from(table) + where(table);
    var missing = notCopied(table);
    return missing.isEmpty()
        ? rows
        : rows
            + (filter(table) == null ? " WHERE " : " AND ")
            + "tableoid <> ALL ('{%s}'::oid[])"
                .formatted(
                    missing.stream()
                        .map(id -> String.valueOf(id.oid()))
                        .collect(Collectors.joining(",")));
  }

  /** Tables with rows of their own, each after those it refers to, and otherwise by name. */
  private List<DbObject> loadOrder() {
    var open =
        new ArrayList<>(
            selection.data().stream()
                .map(catalog::get)
                .filter(table -> !table.flag())
                .sorted(DbObject.ORDER)
                .toList());
    var parents = new TreeMap<ObjectId, List<ObjectId>>();
    for (DbObject key : catalog.objects()) {
      if (key.kind() == Kind.FOREIGN_KEY && !key.parent().equals(key.target())) {
        for (ObjectId child : catalog.withPartitions(key.parent())) {
          parents
              .computeIfAbsent(child, id -> new ArrayList<>())
              .addAll(catalog.withPartitions(key.target()));
        }
      }
    }
    var order = new ArrayList<DbObject>();
    while (!open.isEmpty()) {
      var waiting = open.stream().map(DbObject::id).collect(Collectors.toSet());
      DbObject next =
          open.stream()
              .filter(table ->
                  parents.getOrDefault(table.id(), List.of()).stream()
                      .noneMatch(id -> !id.equals(table.id()) && waiting.contains(id)))
              .findFirst()
              .orElse(null);
      if (next == null) {
        if (!config.select().structure()) {
          warnings.add(
              "Foreign keys form a cycle between these tables, so loading them into existing"
                  + " tables can fail: "
                  + open.stream().map(DbObject::fullName).collect(Collectors.joining(", "))
                  + ".");
        }
        order.addAll(open);
        return order;
      }
      open.remove(next);
      order.add(next);
    }
    return order;
  }

  private TableRows readTable(DbObject table) {
    var source = columns(table);
    List<String> key = key(table, source);
    var columns = source.stream().map(SourceColumn::column).toList();
    for (SourceColumn column : source) {
      if (column.objectId() && !isLargeObject(table.id(), column.column().name())) {
        warnings.add(
            "Column %s of %s holds object IDs (%s), which may not be valid on the target."
                .formatted(column.column().name(), table.fullName(), column.column().type()));
      }
    }
    if (large.contains(selection.whole(table.id()).fullName())) {
      return store(table, columns, key);
    }
    String select = select(columns);
    String order =
        key.isEmpty()
            ? ""
            : " ORDER BY " + key.stream().map(SqlText::name).collect(Collectors.joining(", "));
    var rows =
        new ArrayList<>(
            snapshot.query(
                "SELECT "
                    + (select.isEmpty() ? "NULL" : select)
                    + " FROM "
                    + from(table.id())
                    + where(table.id())
                    + order,
                row -> values(row, columns.size())));
    if (key.isEmpty()) {
      Comparator<String> text = Comparator.nullsFirst(RowReader::compareText);
      rows.sort((a, b) -> {
        for (int i = 0; i < a.size(); i++) {
          int order1 = text.compare(a.get(i), b.get(i));
          if (order1 != 0) {
            return order1;
          }
        }
        return 0;
      });
      if (!rows.isEmpty()) {
        warnings.add(
            "Table " + table.fullName() + " has no key. A later diff needs one, or data.no_key.");
      }
    } else {
      checkKey(table, columns, key, rows);
    }
    readLargeObjects(table, columns, rows);
    return new TableRows(table, columns, key, rows);
  }

  /** As PostgreSQL does in the C collation, so that rows without a key have one order. */
  static int compareText(String a, String b) {
    for (int i = 0; i < Math.min(a.length(), b.length()); i++) {
      char left = a.charAt(i);
      char right = b.charAt(i);
      if (left != right) {
        // Characters outside the basic plane come last, but in Java their halves do not.
        return Character.isSurrogate(left) == Character.isSurrogate(right)
            ? Character.compare(left, right)
            : Character.isSurrogate(left) ? 1 : -1;
      }
    }
    return Integer.compare(a.length(), b.length());
  }

  /** The same rows in the same order, but the database sorts and checks, and a file holds them. */
  private TableRows store(DbObject table, List<TableRows.Column> columns, List<String> key) {
    String rows = from(table.id()) + where(table.id());
    if (!config.table(settingsOf(table.id())).key().isEmpty()) {
      checkKeyInDatabase(table, columns, key, rows);
    }
    var texts = columns.stream().map(column -> column.asText(SqlText.name(column.name()))).toList();
    String order =
        key.isEmpty()
            ? texts.stream()
                .map(text -> "(" + text + ") COLLATE \"C\" NULLS FIRST")
                .collect(Collectors.joining(", "))
            : key.stream().map(SqlText::name).collect(Collectors.joining(", "));
    Path file = files.get();
    long[] count = new long[1];
    try (var out = Files.newBufferedWriter(file)) {
      snapshot.forEach(
          "SELECT "
              + (texts.isEmpty() ? "NULL" : String.join(", ", texts))
              + " FROM "
              + rows
              + (order.isEmpty() ? "" : " ORDER BY " + order),
          portion(table),
          row -> {
            StoredRows.write(values(row, columns.size()), out);
            count[0]++;
          });
    } catch (IOException e) {
      throw new PgscrapeException(
          "Cannot store the rows of " + table.fullName() + " in " + file + ": " + e, 1, e);
    }
    if (key.isEmpty() && count[0] > 0) {
      warnings.add(
          "Table " + table.fullName() + " has no key. A later diff needs one, or data.no_key.");
    }
    var stored = new StoredRows(file, 0, count[0]);
    readLargeObjects(table, columns, stored);
    return new TableRows(table, columns, key, stored);
  }

  /** How many rows are about 16 MB, so that wide ones do not fill the memory. */
  private int portion(DbObject table) {
    long rows = catalog.facts(table.id()).estimatedRows();
    if (rows <= 0) {
      return 100;
    }
    long bytes =
        Long.parseLong(snapshot.queryOne("SELECT pg_table_size(" + table.id().oid() + ")"));
    return (int) Math.clamp((16L << 20) / Math.max(1, bytes / rows), 1L, 1000L);
  }

  private void checkKeyInDatabase(
      DbObject table, List<TableRows.Column> columns, List<String> key, String rows) {
    String values =
        columns.stream()
            .filter(column -> key.contains(column.name()))
            .map(column -> "(" + column.asText(SqlText.name(column.name())) + ")")
            .collect(Collectors.joining(", "));
    var bad =
        snapshot.query(
            "SELECT num_nulls(%1$s) > 0 FROM %2$s GROUP BY %1$s HAVING count(*) > 1 OR num_nulls(%1$s) > 0 LIMIT 1"
                .formatted(values, rows),
            row -> row.getBoolean(1));
    if (!bad.isEmpty()) {
      throw badKey(table, key, bad.getFirst());
    }
  }

  private static PgscrapeException badKey(DbObject table, List<String> key, boolean isNull) {
    return new PgscrapeException(
        "The key ("
            + String.join(", ", key)
            + ") of "
            + table.fullName()
            + " does not identify every row: "
            + (isNull ? "it can be null." : "some rows share it."));
  }

  private static String select(List<TableRows.Column> columns) {
    return columns.stream()
        .map(column -> column.asText(SqlText.name(column.name())))
        .collect(Collectors.joining(", "));
  }

  private static List<String> values(java.sql.ResultSet row, int count)
      throws java.sql.SQLException {
    var values = new ArrayList<String>(count);
    for (int i = 1; i <= count; i++) {
      values.add(row.getString(i));
    }
    return Collections.unmodifiableList(values);
  }

  /** The rows with these keys, whether or not the filter of the table lets them through. */
  public List<List<String>> byKey(
      Relations.TableName name,
      List<TableRows.Column> columns,
      List<String> key,
      List<List<String>> keys) {
    var byName =
        columns.stream().collect(Collectors.toMap(TableRows.Column::name, column -> column));
    DbObject table = catalog.table(name.schema(), name.name());
    String left =
        key.stream()
            .map(column -> byName.get(column).asText(SqlText.name(column)))
            .collect(Collectors.joining(", "));
    var found = new ArrayList<List<String>>();
    for (int from = 0; from < keys.size(); from += 1000) {
      String wanted =
          keys.subList(from, Math.min(from + 1000, keys.size())).stream()
              .map(values ->
                  values.stream()
                      .map(value -> SqlText.literal(value) + "::text")
                      .collect(Collectors.joining(", ", "(", ")")))
              .collect(Collectors.joining(", "));
      found.addAll(
          snapshot.query(
              "SELECT %s FROM %s WHERE (%s) IN (VALUES %s)"
                  .formatted(select(columns), from(table.id()), left, wanted),
              row -> values(row, columns.size())));
    }
    return found;
  }

  private List<SourceColumn> columns(DbObject table) {
    return snapshot.query(
        """
        SELECT a.attname, format_type(a.atttypid, a.atttypmod) AS type, a.attidentity::text AS identity,
            format_type(a.atttypid, -1) AS base_type,
            t.typnamespace = 'pg_catalog'::regnamespace AS built_in,
            t.typname IN ('int2', 'int4', 'int8', 'numeric', 'bool')
              AND t.typnamespace = 'pg_catalog'::regnamespace AS plain,
            t.typname ~ '^(oid|reg[a-z]+)$' AND t.typnamespace = 'pg_catalog'::regnamespace AS object_id
          FROM pg_attribute a JOIN pg_type t ON t.oid = a.atttypid
          WHERE a.attrelid = %d AND a.attnum > 0 AND NOT a.attisdropped AND a.attgenerated = ''
          ORDER BY a.attnum
        """
            .formatted(table.id().oid()),
        row ->
            new SourceColumn(
                new TableRows.Column(
                    row.getString("attname"),
                    row.getString("type"),
                    row.getString("base_type"),
                    row.getBoolean("plain"),
                    row.getBoolean("built_in"),
                    !row.getString("identity").isEmpty(),
                    row.getString("identity").equals("a")),
                row.getBoolean("object_id")));
  }

  /** The configured key, else the primary key, else a unique index that allows no nulls. */
  private List<String> key(DbObject table, List<SourceColumn> columns) {
    var names = columns.stream().map(column -> column.column().name()).toList();
    var configured = config.table(settingsOf(table.id())).key();
    if (lenient && !names.containsAll(configured)) {
      return List.of();
    }
    if (!configured.isEmpty()) {
      for (String name : configured) {
        if (!names.contains(name)) {
          throw new PgscrapeException(
              "tables." + table.fullName() + ".key: there is no column '" + name + "' to copy",
              2,
              null);
        }
      }
      return configured;
    }
    return snapshot
        .query(
            """
            SELECT array_agg(a.attname::text ORDER BY k.position) AS names
              FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                CROSS JOIN unnest(i.indkey::int2[]) WITH ORDINALITY AS k(attnum, position)
                JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = k.attnum
              WHERE i.indrelid = %d AND i.indisunique AND i.indisvalid AND i.indimmediate
                AND i.indpred IS NULL AND i.indexprs IS NULL AND k.position <= i.indnkeyatts
              GROUP BY i.indexrelid, i.indisprimary, c.relname
              HAVING bool_and(a.attnotnull AND a.attgenerated = '')
              ORDER BY i.indisprimary DESC, c.relname
            """
                .formatted(table.id().oid()),
            row -> List.of((String[]) row.getArray(1).getArray()))
        .stream()
        .findFirst()
        .orElse(List.of());
  }

  private static void checkKey(
      DbObject table, List<TableRows.Column> columns, List<String> key, List<List<String>> rows) {
    var names = columns.stream().map(TableRows.Column::name).toList();
    int[] positions = key.stream().mapToInt(names::indexOf).toArray();
    var seen = new HashSet<List<String>>();
    for (var row : rows) {
      var value = new ArrayList<String>();
      for (int position : positions) {
        value.add(row.get(position));
      }
      if (value.contains(null) || !seen.add(value)) {
        throw badKey(table, key, value.contains(null));
      }
    }
  }

  private boolean isLargeObject(ObjectId table, String column) {
    return config.data().largeObjects()
        && config.table(settingsOf(table)).largeObjectColumns().contains(column);
  }

  private void readLargeObjects(
      DbObject table, List<TableRows.Column> columns, Collection<List<String>> rows) {
    if (!config.data().largeObjects()) {
      return;
    }
    var names = columns.stream().map(TableRows.Column::name).toList();
    for (String name : config.table(settingsOf(table.id())).largeObjectColumns()) {
      int position = names.indexOf(name);
      if (position < 0 && lenient) {
        continue;
      }
      if (position < 0) {
        throw new PgscrapeException(
            "tables."
                + table.fullName()
                + ".large_object_columns: there is no column '"
                + name
                + "'",
            2,
            null);
      }
      for (var row : rows) {
        String oid = row.get(position);
        if (oid == null || !oid.matches("\\d+") || oid.equals("0")) {
          continue;
        }
        largeObjects.computeIfAbsent(
            Long.valueOf(oid),
            id -> {
              var content =
                  snapshot.query(
                      "SELECT encode(lo_get(oid), 'hex') FROM pg_largeobject_metadata WHERE oid = "
                          + id,
                      result -> result.getString(1));
              if (content.isEmpty()) {
                warnings.add(
                    "%s.%s refers to large object %d, which does not exist."
                        .formatted(table.fullName(), name, id));
                return null;
              }
              return content.getFirst();
            });
      }
    }
  }

  /** The rows of the table itself; those of a partitioned table are in its partitions. */
  private String from(ObjectId id) {
    DbObject table = catalog.get(id);
    return (table.flag() ? "" : "ONLY ") + SqlText.name(table.schema(), table.name());
  }

  private String where(ObjectId table) {
    String filter = filter(table);
    // On lines of its own, so that a comment in the filter ends there.
    return filter == null ? "" : " WHERE (\n" + filter + "\n)";
  }

  private String filter(ObjectId table) {
    return config.table(settingsOf(table)).where();
  }

  /** The settings under `tables` that apply: a partition uses those of its parent. */
  private String settingsOf(ObjectId table) {
    for (ObjectId at = table; at != null; at = catalog.partitionParent(at)) {
      if (catalog.get(at) != null
          && config.tableSettings().containsKey(catalog.get(at).fullName())) {
        return catalog.get(at).fullName();
      }
    }
    return catalog.get(table).fullName();
  }
}
