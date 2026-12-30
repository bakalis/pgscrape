package com.bakalis.pgscrape.diff;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bakalis.pgscrape.data.Relations;
import com.bakalis.pgscrape.data.Relations.ForeignKey;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.data.StoredRows;
import com.bakalis.pgscrape.data.TableRows.Column;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Tables in files have to give the same diff as tables in memory. */
class LargeDiffTest {
  private static final List<Column> COLUMNS =
      List.of("id", "ref", "code").stream()
          .map(c -> new Column(c, "text", "text", false, true, false, false))
          .toList();

  @TempDir Path folder;
  private int files;

  private Supplier<Path> newFiles() {
    return () -> folder.resolve(String.valueOf(files++));
  }

  private static TableData small(String name, List<String> key, List<List<String>> rows) {
    return new TableData(new TableName("s", name), false, COLUMNS, key, rows);
  }

  private TableData large(TableData table) {
    Path file = newFiles().get();
    try (var out = Files.newBufferedWriter(file)) {
      for (var row : table.rows()) {
        StoredRows.write(row, out);
      }
    } catch (IOException e) {
      throw new AssertionError(e);
    }
    return table.withRows(new StoredRows(file, 0, table.rows().size()));
  }

  private static List<List<String>> rows(Random random, int ids, boolean withKey) {
    var rows = new ArrayList<List<String>>();
    for (int id = 0; id < ids; id++) {
      if (random.nextInt(4) > 0) {
        String ref = random.nextInt(3) == 0 ? null : String.valueOf(random.nextInt(ids));
        String code = List.of("a", "ü\r\n", "", "😀").get(random.nextInt(random.nextInt(4) + 1));
        rows.add(Arrays.asList(withKey ? "k" + id : "k", ref, code));
      }
    }
    Collections.shuffle(rows, random);
    return rows;
  }

  private static List<String> changes(TableDiff diff) {
    return diff.changes().stream()
        .map(c -> c.kind() + " " + c.before() + " " + c.after() + " " + c.columns())
        .toList();
  }

  private static String order(TableDiff parent, TableDiff child) {
    var key =
        new ForeignKey(
            "child_ref",
            new TableName("s", "child"),
            List.of("ref"),
            new TableName("s", "parent"),
            List.of("code"),
            'a',
            'a',
            "parent_code");
    var result =
        ChangeOrder.of(List.of(parent, child), new Relations(List.of(key), List.of()), List.of());
    return result.impossible()
        + " "
        + result.steps().stream()
            .flatMap(step -> step.groups().stream())
            .flatMap(group -> group.changes().stream())
            .map(c -> c.kind() + " " + c.before() + " " + c.after())
            .toList();
  }

  @Test
  void theChangesAndTheirOrderAreTheSame() {
    for (int seed = 0; seed < 60; seed++) {
      var random = new Random(seed);
      boolean withKey = seed % 4 != 0;
      var key = withKey ? List.of("id") : List.<String>of();
      Set<String> ignored = seed % 3 == 0 ? Set.of("code") : Set.of();
      var diffs = new ArrayList<TableDiff>();
      for (String name : List.of("parent", "child")) {
        var before = small(name, key, rows(random, 40, withKey));
        var after =
            seed % 8 == 0
                ? small(name, key, before.rows().stream().sorted(LargeDiffTest::compare).toList())
                : small(name, key, rows(random, 40, withKey));
        var expected = TableDiff.of(after, before, ignored, null);
        diffs.add(expected);
        for (int side = 1; side < 4; side++) {
          var diff =
              TableDiff.of(
                  (side & 1) == 0 ? after : large(after),
                  (side & 2) == 0 ? before : large(before),
                  ignored,
                  null,
                  newFiles());
          assertThat(changes(diff)).as("seed " + seed).isEqualTo(changes(expected));
          assertThat(diff.unchanged())
              .as("seed " + seed)
              .containsExactlyInAnyOrderElementsOf(expected.unchanged());
          if (side == 3) {
            diffs.add(diff);
          }
        }
      }
      assertThat(order(diffs.get(1), diffs.get(3)))
          .as("seed " + seed)
          .isEqualTo(order(diffs.get(0), diffs.get(2)));
    }
  }

  private static int compare(List<String> a, List<String> b) {
    return a.toString().compareTo(b.toString());
  }

  @Test
  void aSharedKeyIsFound() {
    var twice = small("t", List.of("id"), List.of(List.of("1", "a", "b"), List.of("1", "c", "d")));
    var none = small("t", List.of("id"), List.of());
    assertThatThrownBy(() -> TableDiff.of(large(twice), large(none), Set.of(), null, newFiles()))
        .hasMessage("The key (id) of s.t does not identify every row of the source.");
    assertThatThrownBy(() -> TableDiff.of(large(none), large(twice), Set.of(), null, newFiles()))
        .hasMessage("The key (id) of s.t does not identify every row of the baseline.");
  }
}
