package com.bakalis.pgscrape.diff;

import com.bakalis.pgscrape.data.LargeRows;
import com.bakalis.pgscrape.data.StoredRows;
import com.bakalis.pgscrape.data.TableRows.Column;
import com.bakalis.pgscrape.schemadiff.SchemaChanges;
import com.bakalis.pgscrape.snapshot.Snapshot;
import com.bakalis.pgscrape.snapshot.SqlText;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * The rows of the baseline as they are once the structure has changed, which is what the source is
 * compared with. PostgreSQL works out the values.
 */
public final class BaselineRows {
  private static final int PORTION = 1000;

  private final SchemaChanges changes;
  private final List<Snapshot> servers;
  private final Supplier<Path> files;
  private final Set<String> problems = new LinkedHashSet<>();

  /** By type and constant. */
  private final Map<String, String> added = new HashMap<>();

  /**
   * @param servers to ask, in this order. None of them may know both the old and the new types.
   * @param files for temporary files, needed if a table is large
   */
  public BaselineRows(SchemaChanges changes, List<Snapshot> servers, Supplier<Path> files) {
    this.files = files;
    this.changes = changes;
    this.servers = servers;
  }

  /** Values that cannot be converted. */
  public List<String> problems() {
    return List.copyOf(problems);
  }

  /** With the columns of the source, in its order. */
  public TableData shape(TableData baseline, TableData source) {
    var names = baseline.columnNames();
    var added = changes.newColumns(baseline.name());
    var types = changes.oldTypes(baseline.name());
    if (added.isEmpty() && types.isEmpty() && names.containsAll(source.columnNames())) {
      return baseline.withColumnsOf(source);
    }
    if (LargeRows.isLarge(baseline.rows())) {
      return shapeLarge(baseline, source);
    }
    var rows = new ArrayList<List<String>>();
    baseline.rows().forEach(row -> rows.add(new ArrayList<>()));
    for (Column column : source.columns()) {
      int position = names.indexOf(column.name());
      List<String> values;
      if (position < 0 || added.containsKey(column.name())) {
        String fill = value(column, added.get(column.name()));
        values = baseline.rows().stream().map(row -> fill).toList();
      } else {
        values = new ArrayList<>();
        baseline.rows().forEach(row -> values.add(row.get(position)));
        String old = types.get(column.name());
        if (old != null && !old.equals(column.type())) {
          convert(baseline, column, old, values);
        }
      }
      for (int i = 0; i < rows.size(); i++) {
        rows.get(i).add(values.get(i));
      }
    }
    return new TableData(
        baseline.name(), baseline.partitioned(), source.columns(), source.key(), rows);
  }

  private TableData shapeLarge(TableData baseline, TableData source) {
    Path file = files.get();
    try (var out = Files.newBufferedWriter(file)) {
      var portion = new ArrayList<List<String>>();
      var rows = baseline.rows().iterator();
      while (rows.hasNext()) {
        portion.add(rows.next());
        if (portion.size() == PORTION || !rows.hasNext()) {
          for (var row : shape(baseline.withRows(portion), source).rows()) {
            StoredRows.write(row, out);
          }
          portion.clear();
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return new TableData(
        baseline.name(),
        baseline.partitioned(),
        source.columns(),
        source.key(),
        new StoredRows(file, 0, baseline.rows().size()));
  }

  /** What existing rows get from ADD COLUMN with this default, a constant. */
  private String value(Column column, String constant) {
    return constant == null
        ? null
        : added.computeIfAbsent(column.type() + " " + constant, key -> ask(column, constant));
  }

  private String ask(Column column, String constant) {
    // Asked from the source, the last one, which has the type.
    return servers
        .getLast()
        .query(
            "SELECT "
                + column.asText("q.v")
                + " FROM (SELECT ("
                + constant
                + ")::"
                + column.type()
                + " AS v) q",
            row -> row.getString(1))
        .getFirst();
  }

  private void convert(TableData table, Column column, String old, List<String> values) {
    var distinct = new LinkedHashSet<>(values);
    distinct.remove(null);
    var all = List.copyOf(distinct);
    var converted = new HashMap<String, String>();
    for (int from = 0; from < all.size(); from += PORTION) {
      var portion = all.subList(from, Math.min(from + PORTION, all.size()));
      var results = convert(column, old, portion);
      if (results == null) {
        problems.add(
            "table %s: column %s: PostgreSQL cannot turn every value from %s into %s"
                    .formatted(table.name().full(), column.name(), old, column.type())
                + ". Change those rows or the type by hand.");
        return;
      }
      for (int i = 0; i < portion.size(); i++) {
        converted.put(portion.get(i), results.get(i));
      }
    }
    values.replaceAll(converted::get);
  }

  /** Null if no server can. The cast is the one in ALTER COLUMN TYPE. */
  private List<String> convert(Column column, String old, List<String> values) {
    var rows = new ArrayList<String>();
    for (int i = 0; i < values.size(); i++) {
      rows.add("(" + i + ", " + SqlText.literal(values.get(i)) + "::" + old + ")");
    }
    String sql =
        "SELECT "
            + column.asText("q.v")
            + " FROM (SELECT o.i, o.v::"
            + column.type()
            + " AS v FROM (VALUES "
            + String.join(", ", rows)
            + ") AS o(i, v)) q ORDER BY q.i";
    for (Snapshot server : servers) {
      var result = server.tryQuery(sql, row -> row.getString(1));
      if (result.isPresent()) {
        return result.get();
      }
    }
    return null;
  }
}
