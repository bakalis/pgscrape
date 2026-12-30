package com.bakalis.pgscrape.diff;

import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.state.CatalogModel;
import com.bakalis.pgscrape.state.CatalogModel.Table;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Finds what makes copying rows impossible where structures are not compared. */
public final class ColumnDiff {
  private ColumnDiff() {}

  /** For a run that copies rows only: the tables must exist and have the same columns. */
  public static List<String> compare(
      CatalogModel source, CatalogModel baseline, Set<TableName> tables) {
    var differences = new ArrayList<String>();
    pair(
        tables(source, tables),
        tables(baseline, tables),
        table -> "table " + table.schema() + "." + table.name(),
        (name, a, b) ->
            pair(
                a.columns(),
                b.columns(),
                column -> name + ": column " + column.name(),
                (column, x, y) -> {
                  property(column, "type", x.type(), y.type(), differences);
                  property(column, "generated", x.generated(), y.generated(), differences);
                },
                differences),
        differences);
    return differences;
  }

  private static List<Table> tables(CatalogModel model, Set<TableName> names) {
    return model.tables().stream()
        .filter(table -> names.contains(new TableName(table.schema(), table.name())))
        .toList();
  }

  private interface Both<T> {
    void accept(String name, T source, T baseline);
  }

  private static <T> void pair(
      List<T> source,
      List<T> baseline,
      Function<T, String> name,
      Both<T> both,
      List<String> differences) {
    var left = byName(source, name);
    var right = byName(baseline, name);
    left.forEach((key, value) -> {
      if (right.containsKey(key)) {
        both.accept(key, value, right.get(key));
      } else {
        differences.add(key + ": only on the source");
      }
    });
    right.keySet().stream()
        .filter(key -> !left.containsKey(key))
        .forEach(key -> differences.add(key + ": only on the baseline"));
  }

  private static <T> Map<String, T> byName(List<T> values, Function<T, String> name) {
    return values.stream().collect(Collectors.toMap(name, v -> v, (a, b) -> a, TreeMap::new));
  }

  private static void property(
      String object, String property, Object a, Object b, List<String> differences) {
    if (!Objects.equals(a, b)) {
      differences.add(
          object
              + ": "
              + property
              + " is "
              + text(a)
              + " on the source, "
              + text(b)
              + " on the baseline");
    }
  }

  private static String text(Object value) {
    return value == null ? "none" : value.toString();
  }
}
