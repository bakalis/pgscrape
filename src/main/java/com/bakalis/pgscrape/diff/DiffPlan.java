package com.bakalis.pgscrape.diff;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.config.JobConfig.Locks;
import com.bakalis.pgscrape.data.Relations;
import com.bakalis.pgscrape.data.Relations.ForeignKey;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.data.Relations.UniqueKey;
import com.bakalis.pgscrape.schemadiff.SchemaChanges;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * All row changes, and whether they may and can be made.
 *
 * @param tables every compared table, parents first
 * @param skipped tables without a key that no_key: skip leaves alone
 * @param steps empty if the changes are not possible or not allowed
 * @param rebuilt unique keys that are dropped while the rows change
 * @param knownForeignKeys those that may change rows elsewhere, as far as the diff knew
 * @param impossible why there is no script; the run returns 4
 * @param notAllowed what the settings would have to allow; the run returns 3
 */
public record DiffPlan(
    List<TableDiff> tables,
    List<TableName> skipped,
    List<ChangeOrder.Step> steps,
    List<UniqueKey> rebuilt,
    List<ForeignKey> knownForeignKeys,
    List<String> impossible,
    List<String> notAllowed,
    List<String> warnings) {

  /** Compares rows only, for a check that changes nothing. */
  public static List<TableDiff> compare(
      Collection<TableData> source,
      Map<TableName, TableData> baseline,
      JobConfig config,
      Supplier<Path> files) {
    var diffs = new ArrayList<TableDiff>();
    for (TableData table : source) {
      var settings = config.table(table.name().full());
      checkColumns(table, "ignore_columns", settings.ignoreColumns());
      checkColumns(table, "redact_columns", settings.redactColumns());
      for (String column : settings.ignoreColumns()) {
        if (table.key().contains(column)) {
          throw new PgscrapeException(
              "tables." + table.name().full() + ".ignore_columns: '" + column + "' is in the key",
              2,
              null);
        }
      }
      TableData other = baseline.get(table.name());
      diffs.add(
          TableDiff.of(
              table,
              other == null
                  ? new TableData(
                      table.name(), table.partitioned(), table.columns(), table.key(), List.of())
                  : other.withColumnsOf(table),
              Set.copyOf(settings.ignoreColumns()),
              settings.where(),
              files));
    }
    return diffs;
  }

  private static void checkColumns(TableData table, String setting, List<String> columns) {
    for (String column : columns) {
      if (!table.columnNames().contains(column)) {
        throw new PgscrapeException(
            "tables.%s.%s: there is no column '%s' to copy"
                .formatted(table.name().full(), setting, column),
            2,
            null);
      }
    }
  }

  public static DiffPlan of(
      Collection<TableData> source,
      Map<TableName, TableData> baseline,
      Relations relations,
      SchemaChanges changes,
      JobConfig config,
      Supplier<Path> files) {
    var withKey = new ArrayList<TableData>();
    var skipped = new ArrayList<TableName>();
    var stopped = new ArrayList<String>();
    for (TableData table : source) {
      if (!table.key().isEmpty() || config.data().noKey() == JobConfig.NoKey.REPLACE) {
        withKey.add(table);
      } else if (config.data().noKey() == JobConfig.NoKey.SKIP) {
        skipped.add(table.name());
      } else {
        stopped.add(table.name().full());
      }
    }
    if (!stopped.isEmpty()) {
      throw new PgscrapeException(
          "Nothing identifies the rows of: "
              + String.join(", ", stopped)
              + ". Set key for them under tables, or data.no_key to skip or replace.");
    }
    var diffs = compare(withKey, baseline, config, files);
    var impossible = new ArrayList<String>();
    var notAllowed = new ArrayList<String>();
    var warnings = new ArrayList<String>();
    checkIds(diffs, relations, changes, config, impossible);

    var rebuilt = new ArrayList<UniqueKey>();
    var order = ChangeOrder.of(diffs, relations, rebuilt);
    // Without one key, the rows can turn out to swap the values of the next.
    while (!order.swapped().isEmpty()) {
      boolean dropped = false;
      for (UniqueKey key : order.swapped()) {
        String what = "Rows of " + key.table().full() + " swap values of " + key.name() + ". ";
        if (key.referenced()) {
          impossible.add(what + "It cannot be rebuilt, because a foreign key relies on it.");
        } else {
          rebuilt.add(key);
          dropped = true;
          if (config.diff().locks() != Locks.ANY) {
            notAllowed.add(what + "Rebuilding it needs diff.locks: any.");
          }
        }
      }
      if (!dropped) {
        break;
      }
      order = ChangeOrder.of(diffs, relations, rebuilt);
    }
    impossible.addAll(order.impossible());

    for (TableDiff diff : diffs) {
      long deletes = diff.count(RowChange.Kind.DELETE);
      if (deletes > 0 && !config.diff().allows("delete")) {
        notAllowed.add(
            "Deleting %d rows of %s needs diff.allow_destructive: [delete]."
                .formatted(deletes, diff.name().full()));
      }
    }
    var known = new ArrayList<ForeignKey>();
    var cascades = cascades(diffs, relations, known);
    if (!cascades.isEmpty()) {
      String text = "Rows that are not compared can change too, through " + cascades + ".";
      if (config.diff().allows("cascade")) {
        warnings.add(text);
      } else {
        notAllowed.add(text + " That needs diff.allow_destructive: [cascade].");
      }
    }
    addUncheckedKeys(diffs, relations, warnings);
    boolean stop = !impossible.isEmpty() || !notAllowed.isEmpty();
    return new DiffPlan(
        diffs,
        skipped,
        stop ? List.of() : order.steps(),
        rebuilt,
        known,
        List.copyOf(new LinkedHashSet<>(impossible)),
        List.copyOf(new LinkedHashSet<>(notAllowed)),
        warnings);
  }

  /** Stops where a key pairs rows whose IDs differ: foreign keys would need translating. */
  private static void checkIds(
      List<TableDiff> diffs,
      Relations relations,
      SchemaChanges changes,
      JobConfig config,
      List<String> impossible) {
    for (TableDiff diff : diffs) {
      var changed = changedColumns(diff);
      for (var column : diff.table().columns()) {
        if (column.alwaysIdentity()
            && changed.contains(column.name())
            && !changes.writableIdentity(diff.name()).contains(column.name())) {
          impossible.add(
              "%s.%s differs in rows with the same key, and PostgreSQL does not let it be changed."
                  .formatted(diff.name().full(), column.name()));
        }
      }
      if (config.table(diff.name().full()).key().isEmpty()) {
        continue;
      }
      for (ForeignKey key : relations.foreignKeys()) {
        if (key.parent().equals(diff.name())
            && key.parentColumns().stream().anyMatch(changed::contains)) {
          impossible.add(
              "Rows of %s have another %s on the baseline, and foreign key %s of %s refers to it."
                      .formatted(
                          diff.name().full(),
                          String.join(", ", key.parentColumns()),
                          key.name(),
                          key.child().full())
                  + " pgscrape does not translate IDs.");
        }
      }
    }
  }

  private static Set<String> changedColumns(TableDiff diff) {
    var names = diff.table().columnNames();
    var changed = new TreeSet<String>();
    diff.changes().forEach(change -> change.columns().forEach(i -> changed.add(names.get(i))));
    return changed;
  }

  /** Names the foreign keys through which a delete or update reaches rows outside the diff. */
  private static String cascades(
      List<TableDiff> diffs, Relations relations, List<ForeignKey> known) {
    var compared = new LinkedHashMap<TableName, TableDiff>();
    diffs.forEach(diff -> compared.put(diff.name(), diff));
    var found = new TreeSet<String>();
    var reached = new ArrayList<TableName>();
    for (ForeignKey key : relations.foreignKeys()) {
      TableDiff parent = compared.get(key.parent());
      if (parent == null) {
        continue;
      }
      boolean deletes =
          parent.count(RowChange.Kind.DELETE) > 0 && ForeignKey.changesRows(key.onDelete());
      boolean updates =
          ForeignKey.changesRows(key.onUpdate())
              && key.parentColumns().stream().anyMatch(changedColumns(parent)::contains);
      if (!deletes && !updates) {
        continue;
      }
      known.add(key);
      TableDiff child = compared.get(key.child());
      // The rows of a table compared whole are changed by the diff itself, before the parent.
      if (child == null || child.filter() != null) {
        found.add(key.name() + " of " + key.child().full());
        if (deletes && key.onDelete() == 'c') {
          reached.add(key.child());
        }
      }
    }
    for (int i = 0; i < reached.size(); i++) {
      for (ForeignKey key : relations.foreignKeys()) {
        if (key.parent().equals(reached.get(i))
            && ForeignKey.changesRows(key.onDelete())
            && found.add(key.name() + " of " + key.child().full())
            && key.onDelete() == 'c') {
          reached.add(key.child());
        }
      }
    }
    return String.join(", ", found);
  }

  private static void addUncheckedKeys(
      List<TableDiff> diffs, Relations relations, List<String> warnings) {
    for (TableDiff diff : diffs) {
      boolean frees = diff.count(RowChange.Kind.DELETE) + diff.count(RowChange.Kind.UPDATE) > 0;
      boolean takes = diff.count(RowChange.Kind.INSERT) + diff.count(RowChange.Kind.UPDATE) > 0;
      for (UniqueKey key : relations.uniqueKeys()) {
        if (key.table().equals(diff.name())
            && frees
            && takes
            && (!key.readable() || diff.table().positions(key.columns()) == null)) {
          warnings.add(
              "Unique index %s of %s is on an expression, a generated column or part of the rows."
                      .formatted(key.name(), diff.name().full())
                  + " If rows exchange its values, the script stops and changes nothing.");
        }
      }
    }
  }

  public boolean hasChanges() {
    return tables.stream().anyMatch(diff -> !diff.changes().isEmpty());
  }
}
