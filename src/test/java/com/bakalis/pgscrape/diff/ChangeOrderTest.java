package com.bakalis.pgscrape.diff;

import static org.assertj.core.api.Assertions.assertThat;

import com.bakalis.pgscrape.data.Relations;
import com.bakalis.pgscrape.data.Relations.ForeignKey;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.data.Relations.UniqueKey;
import com.bakalis.pgscrape.data.TableRows.Column;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** Each table has the columns id, ref and code. */
class ChangeOrderTest {
  private static TableData table(String name, String... rows) {
    var columns =
        List.of("id", "ref", "code").stream()
            .map(c -> new Column(c, "text", "text", false, true, false, false))
            .toList();
    return new TableData(
        new TableName("s", name),
        false,
        columns,
        List.of("id"),
        Arrays.stream(rows)
            .map(row -> Arrays.stream(row.split(" ")).map(v -> v.equals("-") ? null : v).toList())
            .toList());
  }

  private static TableDiff diff(TableData before, TableData after) {
    return TableDiff.of(after, before, Set.of(), null);
  }

  private static ForeignKey refers(String child, String parent) {
    return new ForeignKey(
        child + "_ref",
        new TableName("s", child),
        List.of("ref"),
        new TableName("s", parent),
        List.of("id"),
        'c',
        'a',
        parent + "_pkey");
  }

  private static UniqueKey uniqueCode(String table) {
    return new UniqueKey(
        table + "_code", new TableName("s", table), List.of("code"), false, true, "", "", false);
  }

  /** Such as "INSERT a 1,2 + INSERT b 1 | DELETE a 3". */
  private static String order(ChangeOrder.Result result) {
    assertThat(result.impossible()).isEmpty();
    assertThat(result.swapped()).isEmpty();
    return result.steps().stream()
        .map(step ->
            step.groups().stream()
                .map(group ->
                    group.kind()
                        + " "
                        + group.table().name().name()
                        + " "
                        + group.changes().stream()
                            .map(c -> (c.after() != null ? c.after() : c.before()).getFirst())
                            .sorted()
                            .collect(Collectors.joining(",")))
                .collect(Collectors.joining(" + ")))
        .collect(Collectors.joining(" | "));
  }

  private static ChangeOrder.Result solve(
      List<TableDiff> diffs, List<ForeignKey> foreignKeys, List<UniqueKey> uniqueKeys) {
    return ChangeOrder.of(diffs, new Relations(foreignKeys, uniqueKeys), List.of());
  }

  @Test
  void movesChildrenBeforeTheirOldParentGoes() {
    var a = diff(table("a", "1 - -"), table("a", "2 - -"));
    var b = diff(table("b", "1 1 -", "2 1 -"), table("b", "1 2 -"));
    assertThat(order(solve(List.of(a, b), List.of(refers("b", "a")), List.of())))
        .isEqualTo("INSERT a 2 | UPDATE b 1 | DELETE b 2 | DELETE a 1");
  }

  @Test
  void aTreeIsOneStatement() {
    var a = diff(table("a"), table("a", "1 2 -", "2 3 -", "3 - -"));
    assertThat(order(solve(List.of(a), List.of(refers("a", "a")), List.of())))
        .isEqualTo("INSERT a 1,2,3");
  }

  @Test
  void rowsThatNeedEachOtherShareAStatement() {
    var a = diff(table("a"), table("a", "1 1 -", "2 - -"));
    var b = diff(table("b"), table("b", "1 1 -"));
    var keys = List.of(refers("a", "b"), refers("b", "a"));
    assertThat(order(solve(List.of(a, b), keys, List.of())))
        .isEqualTo("INSERT a 1 + INSERT b 1 | INSERT a 2");
  }

  @Test
  void freesAUniqueValueFirst() {
    var a = diff(table("a", "1 - x", "2 - y"), table("a", "2 - z", "3 - x", "4 - y", "5 - q"));
    assertThat(order(solve(List.of(a), List.of(), List.of(uniqueCode("a")))))
        .isEqualTo("INSERT a 5 | UPDATE a 2 | INSERT a 4 | DELETE a 1 | INSERT a 3");
  }

  @Test
  void shiftsAChainOfValuesOneByOne() {
    var a = diff(table("a", "1 - x", "2 - y"), table("a", "1 - y", "2 - z"));
    assertThat(order(solve(List.of(a), List.of(), List.of(uniqueCode("a")))))
        .isEqualTo("UPDATE a 2 | UPDATE a 1");
  }

  @Test
  void findsSwappedValues() {
    var a = diff(table("a", "1 - x", "2 - y"), table("a", "1 - y", "2 - x"));
    var key = uniqueCode("a");
    assertThat(solve(List.of(a), List.of(), List.of(key)).swapped()).containsExactly(key);
    var result = ChangeOrder.of(List.of(a), new Relations(List.of(), List.of(key)), List.of(key));
    assertThat(order(result)).isEqualTo("UPDATE a 1,2");
  }

  @Test
  void refusesToLeaveARowWithoutItsParent() {
    var a = diff(table("a", "1 - -"), table("a"));
    var b = diff(table("b", "1 1 -"), table("b", "1 1 -"));
    assertThat(solve(List.of(a, b), List.of(refers("b", "a")), List.of()).impossible())
        .singleElement()
        .asString()
        .contains("1 rows of s.b would refer to rows of s.a");
  }

  @Test
  void nullsNeverClash() {
    var a = diff(table("a", "1 - -"), table("a", "2 - -"));
    assertThat(order(solve(List.of(a), List.of(refers("a", "a")), List.of(uniqueCode("a")))))
        .isEqualTo("INSERT a 2 | DELETE a 1");
  }
}
