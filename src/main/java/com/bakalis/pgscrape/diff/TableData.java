package com.bakalis.pgscrape.diff;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.data.LargeRows;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.data.RowReader;
import com.bakalis.pgscrape.data.TableRows.Column;
import com.bakalis.pgscrape.selection.Selection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The rows of one table as a diff sees them: a partitioned table is one table, whatever partitions
 * its rows are in.
 *
 * @param partitioned true if other tables hold the rows
 * @param key empty if nothing identifies a row
 */
public record TableData(
    TableName name,
    boolean partitioned,
    List<Column> columns,
    List<String> key,
    Collection<List<String>> rows) {

  /** One table with rows of its own: a plain table or a partition. */
  public record Part(
      TableName name,
      TableName whole,
      List<Column> columns,
      List<String> key,
      Collection<List<String>> rows) {}

  public static List<Part> parts(Selection selection, RowReader.Data data) {
    return data.tables().stream()
        .map(table ->
            new Part(
                name(table.table()),
                name(selection.whole(table.table().id())),
                table.columns(),
                table.key(),
                table.rows()))
        .toList();
  }

  private static TableName name(DbObject table) {
    return new TableName(table.schema(), table.name());
  }

  /** In the order of the first part of each. */
  public static Map<TableName, TableData> of(List<Part> parts) {
    var tables = new LinkedHashMap<TableName, TableData>();
    var rows = new HashMap<TableName, List<Collection<List<String>>>>();
    for (Part part : parts) {
      TableData before = tables.get(part.whole());
      if (before == null) {
        boolean partitioned = !part.name().equals(part.whole());
        tables.put(
            part.whole(),
            new TableData(part.whole(), partitioned, part.columns(), part.key(), List.of()));
        rows.put(part.whole(), new ArrayList<>(List.of(part.rows())));
        continue;
      }
      // Partitions can have their columns in another order.
      rows.get(part.whole()).add(LargeRows.map(part.rows(), before.reorder(part.columns())));
      if (!before.key().equals(part.key())) {
        tables.put(
            part.whole(),
            new TableData(before.name(), true, before.columns(), List.of(), List.of()));
      }
    }
    tables.replaceAll((name, table) -> table.withRows(LargeRows.concat(rows.get(name))));
    return tables;
  }

  public TableData withRows(Collection<List<String>> rows) {
    return new TableData(name, partitioned, columns, key, rows);
  }

  /** Puts a row with these columns in the order of this table. */
  private java.util.function.UnaryOperator<List<String>> reorder(List<Column> other) {
    var names = other.stream().map(Column::name).toList();
    int[] positions = columnNames().stream().mapToInt(names::indexOf).toArray();
    return row -> pick(row, positions);
  }

  public TableData withColumnsOf(TableData other) {
    var rows = LargeRows.map(this.rows, other.reorder(columns));
    return new TableData(name, partitioned, other.columns, other.key, rows);
  }

  public List<String> columnNames() {
    return columns.stream().map(Column::name).toList();
  }

  /** Null if one of the columns is not among those with values, such as a generated one. */
  public int[] positions(List<String> names) {
    int[] positions = names.stream().mapToInt(columnNames()::indexOf).toArray();
    return java.util.Arrays.stream(positions).anyMatch(p -> p < 0) ? null : positions;
  }

  PgscrapeException badKey(String side) {
    return new PgscrapeException(
        "The key (%s) of %s does not identify every row of the %s."
            .formatted(String.join(", ", key), name.full(), side));
  }

  /** The rows by key, in the order they have. */
  Map<List<String>, List<String>> byKey(String side) {
    int[] positions = positions(key);
    var rows = new LinkedHashMap<List<String>, List<String>>();
    for (var row : this.rows) {
      if (rows.put(pick(row, positions), row) != null) {
        throw badKey(side);
      }
    }
    return rows;
  }

  public static List<String> pick(List<String> row, int[] positions) {
    var values = new ArrayList<String>(positions.length);
    for (int position : positions) {
      values.add(row.get(position));
    }
    return values;
  }

  String from() {
    return (partitioned ? "" : "ONLY ") + name.sql();
  }
}
