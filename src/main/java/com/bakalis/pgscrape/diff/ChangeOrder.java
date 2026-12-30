package com.bakalis.pgscrape.diff;

import com.bakalis.pgscrape.data.Relations;
import com.bakalis.pgscrape.data.Relations.ForeignKey;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.data.Relations.UniqueKey;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Puts row changes in an order in which foreign keys and unique values hold after every statement.
 *
 * <p>It orders rows, not tables: tables that refer to each other seldom have rows that do.
 * PostgreSQL checks foreign keys when a statement ends, so rows that need each other go into one
 * statement. It checks unique values row by row, so a value must be free before the statement that
 * takes it.
 */
public final class ChangeOrder {
  /** Changes of one table and kind that one command makes. An update sets the same columns. */
  public record Group(
      TableDiff table, RowChange.Kind kind, List<Integer> columns, List<RowChange> changes) {}

  /** One statement. More than one group if their rows need each other. */
  public record Step(List<Group> groups) {}

  /**
   * @param swapped unique keys whose values kept rows exchange; no order can do that
   * @param impossible why there is no safe order; empty if there is one
   */
  public record Result(List<Step> steps, List<UniqueKey> swapped, List<String> impossible) {}

  /** {@code unique} is null if the rows may share a statement. */
  private record Edge(int to, UniqueKey unique) {}

  private record GroupKey(int kind, int table, List<Integer> columns)
      implements Comparable<GroupKey> {
    @Override
    public int compareTo(GroupKey other) {
      return Comparator.comparingInt(GroupKey::kind)
          .thenComparingInt(GroupKey::table)
          .thenComparing(key -> key.columns().toString())
          .compare(this, other);
    }
  }

  private static final UniqueKey WHOLE_TABLE =
      new UniqueKey("", null, List.of(), false, false, null, null, true);

  private final Map<TableName, TableDiff> tables = new LinkedHashMap<>();
  private final List<RowChange> changes = new ArrayList<>();
  private final Map<TableDiff, List<Integer>> nodes = new HashMap<>();
  private final List<List<Edge>> edges = new ArrayList<>();
  private final List<GroupKey> groups = new ArrayList<>();
  private final Set<String> impossible = new TreeSet<>();

  private ChangeOrder(Collection<TableDiff> diffs) {
    int rank = 0;
    for (TableDiff diff : diffs) {
      rank++;
      tables.put(diff.name(), diff);
      var own = new ArrayList<Integer>();
      for (RowChange change : diff.changes()) {
        own.add(changes.size());
        changes.add(change);
        edges.add(new ArrayList<>());
        // Children first when deleting.
        int table = change.kind() == RowChange.Kind.DELETE ? -rank : rank;
        groups.add(new GroupKey(change.kind().ordinal(), table, change.columns()));
      }
      nodes.put(diff, own);
    }
  }

  /**
   * @param diffs parents before children, which is only the preferred order
   * @param dropped unique keys that are not in force while the rows change
   */
  public static Result of(
      Collection<TableDiff> diffs, Relations relations, Collection<UniqueKey> dropped) {
    var order = new ChangeOrder(diffs);
    relations.foreignKeys().forEach(order::addForeignKey);
    relations.uniqueKeys().stream()
        .filter(key -> !dropped.contains(key))
        .forEach(order::addUniqueKey);
    diffs.stream().filter(diff -> !diff.hasKey()).forEach(order::replaceWhole);
    return order.solve();
  }

  /** The changes that take a value away, or that bring one, by that value. */
  private Map<List<String>, Integer> holders(
      TableDiff table, int[] positions, boolean after, boolean nulls) {
    var holders = new HashMap<List<String>, Integer>();
    for (int node : nodes.get(table)) {
      RowChange change = changes.get(node);
      var value = value(table, after ? change.after() : change.before(), positions, nulls);
      var other = value(table, after ? change.before() : change.after(), positions, nulls);
      if (value != null && !value.equals(other)) {
        holders.put(value, node);
      }
    }
    return holders;
  }

  /** Null if there is no row, or a null keeps the value from counting. */
  private static List<String> value(
      TableDiff table, List<String> row, int[] positions, boolean nulls) {
    if (row == null) {
      return null;
    }
    var value = TableData.pick(row, positions);
    if (!nulls && value.contains(null)) {
      return null;
    }
    for (int i = 0; i < positions.length; i++) {
      // 1.50 and 1.5 are the same number.
      if (value.get(i) != null
          && value.get(i).contains(".")
          && table.table().columns().get(positions[i]).baseType().equals("numeric")) {
        value.set(i, value.get(i).replaceAll("\\.?0+$", ""));
      }
    }
    return value;
  }

  private void addForeignKey(ForeignKey key) {
    TableDiff child = tables.get(key.child());
    TableDiff parent = tables.get(key.parent());
    if (child == null || parent == null) {
      return;
    }
    int[] from = child.table().positions(key.childColumns());
    int[] to = parent.table().positions(key.parentColumns());
    if (from == null || to == null) {
      return;
    }
    var brought = holders(parent, to, true, false);
    var taken = holders(parent, to, false, false);
    var missing = new HashSet<List<String>>();
    if (parent.filter() == null) {
      for (int node : nodes.get(child)) {
        var after = value(child, changes.get(node).after(), from, false);
        if (after != null && !brought.containsKey(after)) {
          missing.add(after);
        }
      }
    }
    if (!missing.isEmpty()) {
      parent.forEachAfter(row -> missing.remove(value(parent, row, to, true)));
    }
    int stuck = 0;
    if (!taken.isEmpty()) {
      for (var row : child.unchanged()) {
        if (taken.containsKey(value(child, row, from, false))) {
          stuck++;
        }
      }
    }
    for (int node : nodes.get(child)) {
      RowChange change = changes.get(node);
      var before = value(child, change.before(), from, false);
      var after = value(child, change.after(), from, false);
      if (after != null && after.equals(before)) {
        if (taken.containsKey(before)) {
          stuck++;
        }
        continue;
      }
      if (after != null && brought.containsKey(after)) {
        edge(brought.get(after), node, null);
      } else if (after != null && missing.contains(after)) {
        stuck++;
      }
      if (before != null && taken.containsKey(before)) {
        edge(node, taken.get(before), null);
      }
    }
    if (stuck > 0) {
      impossible.add(
          "Foreign key %s: %d rows of %s would refer to rows of %s that go away or are missing."
              .formatted(key.name(), stuck, key.child().full(), key.parent().full()));
    }
  }

  private void addUniqueKey(UniqueKey key) {
    TableDiff table = tables.get(key.table());
    int[] positions =
        table == null || !key.readable() ? null : table.table().positions(key.columns());
    if (positions == null) {
      return;
    }
    var taken = holders(table, positions, false, key.nullsEqual());
    holders(table, positions, true, key.nullsEqual())
        .forEach((value, node) -> {
          if (taken.containsKey(value)) {
            edge(taken.get(value), node, key);
          }
        });
  }

  /** All rows go at once, and before the new ones come. */
  private void replaceWhole(TableDiff table) {
    var deletes = new ArrayList<Integer>();
    var inserts = new ArrayList<Integer>();
    for (int node : nodes.get(table)) {
      (changes.get(node).kind() == RowChange.Kind.DELETE ? deletes : inserts).add(node);
    }
    if (deletes.isEmpty()) {
      return;
    }
    for (int i = 0; i < deletes.size() && deletes.size() > 1; i++) {
      edge(deletes.get(i), deletes.get((i + 1) % deletes.size()), null);
    }
    inserts.forEach(insert -> edge(deletes.getFirst(), insert, WHOLE_TABLE));
  }

  private void edge(int from, int to, UniqueKey unique) {
    if (from != to) {
      edges.get(from).add(new Edge(to, unique));
    }
  }

  private Result solve() {
    int[] component = components();
    int count = Arrays.stream(component).max().orElse(-1) + 1;
    var members = new ArrayList<List<Integer>>();
    for (int i = 0; i < count; i++) {
      members.add(new ArrayList<>());
    }
    int[] waitingFor = new int[count];
    var swapped = new LinkedHashMap<String, UniqueKey>();
    for (int node = 0; node < component.length; node++) {
      members.get(component[node]).add(node);
      for (Edge edge : edges.get(node)) {
        if (component[edge.to()] != component[node]) {
          waitingFor[component[edge.to()]]++;
        } else if (edge.unique() == WHOLE_TABLE) {
          String name = changes.get(node).table().name().full();
          impossible.add("The rows of " + name + ", which has no key, cannot be replaced at once.");
        } else if (edge.unique() != null) {
          swapped.put(edge.unique().table().full() + " " + edge.unique().name(), edge.unique());
        }
      }
    }
    if (!swapped.isEmpty() || !impossible.isEmpty()) {
      return new Result(List.of(), List.copyOf(swapped.values()), List.copyOf(impossible));
    }
    // Null for rows of different groups that need each other: they are a statement of their own.
    var groupOf = new ArrayList<GroupKey>();
    var ready = new TreeMap<GroupKey, List<Integer>>();
    var readyMixed = new TreeMap<Integer, Integer>();
    for (int c = 0; c < count; c++) {
      var keys = new TreeSet<GroupKey>();
      members.get(c).forEach(node -> keys.add(groups.get(node)));
      groupOf.add(keys.size() == 1 ? keys.first() : null);
    }
    for (int c = 0; c < count; c++) {
      if (waitingFor[c] == 0) {
        makeReady(c, groupOf, members, ready, readyMixed);
      }
    }
    var steps = new ArrayList<Step>();
    int[] heldUntilAfter = new int[count];
    Arrays.fill(heldUntilAfter, -1);
    while (!ready.isEmpty() || !readyMixed.isEmpty()) {
      GroupKey group = null;
      var statement = new ArrayDeque<Integer>();
      if (!readyMixed.isEmpty()) {
        statement.add(readyMixed.pollFirstEntry().getValue());
      } else {
        group = ready.firstKey();
        statement.addAll(ready.remove(group));
      }
      var rows = new ArrayList<Integer>();
      while (!statement.isEmpty()) {
        int c = statement.pop();
        rows.addAll(members.get(c));
        for (int node : members.get(c)) {
          for (Edge edge : edges.get(node)) {
            int next = component[edge.to()];
            if (next == c) {
              continue;
            }
            if (edge.unique() != null) {
              heldUntilAfter[next] = steps.size();
            }
            if (--waitingFor[next] == 0) {
              boolean same = group != null && group.equals(groupOf.get(next));
              if (same && heldUntilAfter[next] != steps.size()) {
                statement.add(next);
              } else {
                makeReady(next, groupOf, members, ready, readyMixed);
              }
            }
          }
        }
      }
      steps.add(step(rows));
    }
    return new Result(steps, List.of(), List.of());
  }

  private static void makeReady(
      int component,
      List<GroupKey> groupOf,
      List<List<Integer>> members,
      Map<GroupKey, List<Integer>> ready,
      Map<Integer, Integer> readyMixed) {
    GroupKey group = groupOf.get(component);
    if (group == null) {
      readyMixed.put(members.get(component).getFirst(), component);
    } else {
      ready.computeIfAbsent(group, key -> new ArrayList<>()).add(component);
    }
  }

  private Step step(List<Integer> rows) {
    rows.sort(null);
    var byGroup = new TreeMap<GroupKey, List<RowChange>>();
    for (int node : rows) {
      byGroup.computeIfAbsent(groups.get(node), key -> new ArrayList<>()).add(changes.get(node));
    }
    return new Step(
        byGroup.values().stream()
            .map(list ->
                new Group(
                    list.getFirst().table(),
                    list.getFirst().kind(),
                    list.getFirst().columns(),
                    List.copyOf(list)))
            .toList());
  }

  /** Tarjan's strongly connected components, without recursion: chains can be long. */
  private int[] components() {
    int size = changes.size();
    int[] component = new int[size];
    int[] index = new int[size];
    int[] low = new int[size];
    int[] position = new int[size];
    Arrays.fill(component, -1);
    Arrays.fill(index, -1);
    var open = new ArrayDeque<Integer>();
    var path = new ArrayDeque<Integer>();
    int next = 0;
    int found = 0;
    for (int start = 0; start < size; start++) {
      if (index[start] >= 0) {
        continue;
      }
      path.push(start);
      while (!path.isEmpty()) {
        int node = path.peek();
        if (index[node] < 0) {
          index[node] = low[node] = next++;
          open.push(node);
        }
        if (position[node] < edges.get(node).size()) {
          int to = edges.get(node).get(position[node]++).to();
          if (index[to] < 0) {
            path.push(to);
          } else if (component[to] < 0) {
            low[node] = Math.min(low[node], index[to]);
          }
          continue;
        }
        path.pop();
        if (!path.isEmpty()) {
          low[path.peek()] = Math.min(low[path.peek()], low[node]);
        }
        if (low[node] == index[node]) {
          int member;
          do {
            member = open.pop();
            component[member] = found;
          } while (member != node);
          found++;
        }
      }
    }
    return component;
  }
}
