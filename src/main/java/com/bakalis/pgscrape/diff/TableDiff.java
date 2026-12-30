package com.bakalis.pgscrape.diff;

import com.bakalis.pgscrape.data.LargeRows;
import com.bakalis.pgscrape.data.Relations.TableName;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/** The changes that give one table the rows of the source. */
public final class TableDiff {
  private final TableData table;
  private final Set<String> ignored;
  private final String filter;
  private final int baselineRows;
  private final List<RowChange> changes = new ArrayList<>();
  private Iterable<List<String>> unchanged = List.of();

  /**
   * @param filter the SQL condition that selects the rows, or null for all
   */
  private TableDiff(TableData table, Set<String> ignored, String filter, int baselineRows) {
    this.table = table;
    this.ignored = ignored;
    this.filter = filter;
    this.baselineRows = baselineRows;
  }

  /** The baseline must have the columns of the source, in its order. */
  public static TableDiff of(
      TableData source, TableData baseline, Set<String> ignored, String filter) {
    return of(source, baseline, ignored, filter, null);
  }

  /**
   * @param files for temporary files, needed if one of the tables is large
   */
  static TableDiff of(
      TableData source,
      TableData baseline,
      Set<String> ignored,
      String filter,
      Supplier<Path> files) {
    var diff = new TableDiff(source, ignored, filter, baseline.rows().size());
    boolean large = LargeRows.isLarge(source.rows()) || LargeRows.isLarge(baseline.rows());
    if (source.key().isEmpty()) {
      boolean same =
          large
              ? diff.sameRows(source, baseline, files)
              : diff.counts(source.rows()).equals(diff.counts(baseline.rows()));
      diff.replaceAll(source, baseline, same);
    } else if (large) {
      diff.compareLarge(source, baseline, files);
    } else {
      diff.compare(source, baseline);
    }
    return diff;
  }

  private void compare(TableData source, TableData baseline) {
    var same = new ArrayList<List<String>>();
    var old = baseline.byKey("baseline");
    source
        .byKey("source")
        .forEach((key, row) -> {
          var before = old.remove(key);
          var change = change(before, row);
          if (change == null) {
            same.add(before);
          } else {
            changes.add(change);
          }
        });
    old.values().forEach(row -> changes.add(deleted(row)));
    unchanged = same;
  }

  /** Null if nothing changes. */
  private RowChange change(List<String> before, List<String> row) {
    if (before == null) {
      return new RowChange(RowChange.Kind.INSERT, this, null, row, List.of());
    }
    var names = table.columnNames();
    var after = new ArrayList<>(row);
    var columns = new ArrayList<Integer>();
    for (int i = 0; i < names.size(); i++) {
      if (ignored.contains(names.get(i))) {
        after.set(i, before.get(i));
      } else if (!Objects.equals(before.get(i), row.get(i))) {
        columns.add(i);
      }
    }
    return columns.isEmpty()
        ? null
        : new RowChange(RowChange.Kind.UPDATE, this, before, after, columns);
  }

  private RowChange deleted(List<String> row) {
    return new RowChange(RowChange.Kind.DELETE, this, row, null, List.of());
  }

  private record Numbered(int number, RowChange change) {}

  /** The same changes in the same order, with only those in memory. */
  private void compareLarge(TableData source, TableData baseline, Supplier<Path> files) {
    int[] key = source.positions(source.key());
    var kept = new ArrayList<Numbered>();
    var gone = new ArrayList<Numbered>();
    Buckets.forEach(
        source.rows(),
        key,
        baseline.rows(),
        key,
        files,
        (left, right) -> {
          var old = new HashMap<List<String>, Buckets.Row>();
          for (var row : right) {
            if (old.put(TableData.pick(row.values(), key), row) != null) {
              throw source.badKey("baseline");
            }
          }
          var seen = new HashSet<List<String>>();
          for (var row : left) {
            var value = TableData.pick(row.values(), key);
            if (!seen.add(value)) {
              throw source.badKey("source");
            }
            var before = old.remove(value);
            var change = change(before == null ? null : before.values(), row.values());
            if (change != null) {
              kept.add(new Numbered(row.number(), change));
            }
          }
          old.values().forEach(row -> gone.add(new Numbered(row.number(), deleted(row.values()))));
        });
    for (var list : List.of(kept, gone)) {
      list.sort(Comparator.comparingInt(Numbered::number));
      list.forEach(numbered -> changes.add(numbered.change()));
    }
    var changed = new HashSet<List<String>>();
    for (RowChange change : changes) {
      if (change.before() != null) {
        changed.add(TableData.pick(change.before(), key));
      }
    }
    unchanged =
        () -> {
          var rows = baseline.rows().iterator();
          return new Iterator<>() {
            private List<String> next = advance();

            private List<String> advance() {
              while (rows.hasNext()) {
                var row = rows.next();
                if (!changed.contains(TableData.pick(row, key))) {
                  return row;
                }
              }
              return null;
            }

            @Override
            public boolean hasNext() {
              return next != null;
            }

            @Override
            public List<String> next() {
              if (next == null) {
                throw new NoSuchElementException();
              }
              var row = next;
              next = advance();
              return row;
            }
          };
        };
  }

  /** Without a key, rows cannot be paired. If they differ at all, all of them are replaced. */
  private void replaceAll(TableData source, TableData baseline, boolean same) {
    if (same) {
      unchanged = baseline.rows();
      return;
    }
    baseline.rows().forEach(row -> changes.add(deleted(row)));
    source.rows().forEach(row -> changes.add(change(null, row)));
  }

  private boolean sameRows(TableData source, TableData baseline, Supplier<Path> files) {
    if (source.rows().size() != baseline.rows().size()) {
      return false;
    }
    int[] compared = compared();
    boolean[] same = {true};
    Buckets.forEach(
        source.rows(),
        compared,
        baseline.rows(),
        compared,
        files,
        (left, right) ->
            same[0] =
                same[0]
                    && counts(left.stream().map(Buckets.Row::values).toList())
                        .equals(counts(right.stream().map(Buckets.Row::values).toList())));
    return same[0];
  }

  private int[] compared() {
    var names = table.columnNames();
    return IntStream.range(0, names.size()).filter(i -> !ignored.contains(names.get(i))).toArray();
  }

  private HashMap<List<String>, Integer> counts(Collection<List<String>> rows) {
    int[] compared = compared();
    var counts = new HashMap<List<String>, Integer>();
    rows.forEach(row -> counts.merge(TableData.pick(row, compared), 1, Integer::sum));
    return counts;
  }

  public TableName name() {
    return table.name();
  }

  /** With the columns, and the rows of the source. */
  public TableData table() {
    return table;
  }

  public Set<String> ignored() {
    return ignored;
  }

  public String filter() {
    return filter;
  }

  public int baselineRows() {
    return baselineRows;
  }

  public boolean hasKey() {
    return !table.key().isEmpty();
  }

  public List<RowChange> changes() {
    return Collections.unmodifiableList(changes);
  }

  public long count(RowChange.Kind kind) {
    return changes.stream().filter(change -> change.kind() == kind).count();
  }

  /** The rows as they are after the changes. Those that stay are only read here. */
  void forEachAfter(Consumer<List<String>> action) {
    unchanged.forEach(action);
    for (RowChange change : changes) {
      if (change.after() != null) {
        action.accept(change.after());
      }
    }
  }

  Iterable<List<String>> unchanged() {
    return unchanged;
  }
}
