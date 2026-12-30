package com.bakalis.pgscrape.schemadiff;

import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.config.JobConfig.Locks;
import com.bakalis.pgscrape.data.Relations;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.state.CatalogModel;
import com.bakalis.pgscrape.state.CatalogModel.EnumType;
import com.bakalis.pgscrape.state.ObjectKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** What a schema diff found, as SQL in the order it runs, and as facts for the rows. */
public final class SchemaChanges {
  /**
   * @param to the new name; {@code column} is null for a table
   */
  public record Renamed(TableName table, String column, String to) {}

  /** Changes on both sides, in the order they were found. */
  final List<Change> changes = new ArrayList<>();

  final List<Renamed> renames = new ArrayList<>();

  /** Things worth knowing that are no difference. */
  final List<String> notes = new ArrayList<>();

  final List<String> byNameOnly = new ArrayList<>();

  /** Objects that only the source has. Their SQL is in the archive of pg_dump. */
  final Set<ObjectKey> created = new LinkedHashSet<>();

  /** Objects that get a new definition in place, with the SQL of the archive. */
  final Set<ObjectKey> replaced = new LinkedHashSet<>();

  /**
   * What the target must still have as the baseline did: the objects that are dropped or replaced.
   */
  final List<CatalogModel.Definition> expected = new ArrayList<>();

  /** New partitions of tables that exist. */
  final Set<TableName> attached = new HashSet<>();

  /** Partitions that go, with their rows, whether or not they are made anew. */
  final Set<TableName> droppedPartitions = new HashSet<>();

  final List<String> schemas = new ArrayList<>();

  /** Roles to create, or to look for if roles are off. */
  final Set<String> roles = new java.util.TreeSet<>();

  /** Constraints of existing tables and domains that are new or made anew. */
  final Map<TableName, Set<String>> addedConstraints = new HashMap<>();

  /** Indexes of existing tables that are built after the transaction. */
  final Set<TableName> builtLater = new HashSet<>();

  /** Existing tables that change; what depends on them is created later. */
  final Set<TableName> altered = new HashSet<>();

  final List<String> enumValues = new ArrayList<>();

  /** Enums that get values, as the baseline has them, and the new values. */
  final List<EnumType> changedEnums = new ArrayList<>();

  private final Map<EnumType, List<String>> addedValues = new HashMap<>();

  void addValues(EnumType old, List<String> added) {
    changedEnums.add(old);
    addedValues.put(old, added);
  }

  List<String> addedValues(EnumType old) {
    return addedValues.get(old);
  }

  /** Before new objects are created: what makes room for them. */
  final List<String> drops = new ArrayList<>();

  /** Before the rows change. */
  final List<String> alters = new ArrayList<>();

  final List<String> lateDrops = new ArrayList<>();

  /** Once nothing on the target uses them any more. */
  final List<String> finalDrops = new ArrayList<>();

  final List<String> attach = new ArrayList<>();

  /** After the rows have changed: what they have to satisfy. */
  final List<String> constraints = new ArrayList<>();

  final List<String> foreignKeys = new ArrayList<>();
  final List<String> last = new ArrayList<>();

  /** For the file of event triggers and database settings. */
  final List<String> database = new ArrayList<>();

  /** Outside the transaction. */
  final List<String> concurrently = new ArrayList<>();

  /** Names of indexes that must not exist yet, or only as the rest of a failed attempt. */
  final List<TableName> newIndexes = new ArrayList<>();

  final Set<TableName> droppedTables = new HashSet<>();
  final Map<TableName, Set<String>> droppedConstraints = new HashMap<>();
  final Map<TableName, Set<String>> droppedColumns = new HashMap<>();

  /** New columns by table, with the default that gives existing rows their value, or null. */
  final Map<TableName, Map<String, String>> newColumns = new HashMap<>();

  /** Columns with another type, with the old one. */
  final Map<TableName, Map<String, String>> oldTypes = new HashMap<>();

  /** Columns that PostgreSQL lets updates change, although they are GENERATED ALWAYS after. */
  final Map<TableName, Set<String>> writableIdentity = new HashMap<>();

  /** Sequences that start anew, so that their position must be set in any case. */
  final Set<TableName> newSequences = new HashSet<>();

  /** Sequences that get another name: the new one, and the old. */
  final Map<TableName, TableName> sequenceNames = new HashMap<>();

  /** For a run that copies rows only: columns that differ stop it. */
  public static SchemaChanges stoppedBy(List<String> differences) {
    var changes = new SchemaChanges();
    differences.forEach(text ->
        changes.changes.add(
            new Change(text, Locks.NONE, null, "It is not changed: select.structure is false.")));
    return changes;
  }

  static <T> void add(Map<TableName, Set<T>> map, TableName table, T value) {
    map.computeIfAbsent(table, key -> new HashSet<>()).add(value);
  }

  public List<Change> changes() {
    return changes;
  }

  public List<String> notes() {
    return notes;
  }

  public List<String> byNameOnly() {
    return byNameOnly;
  }

  public boolean isEmpty() {
    return changes.isEmpty();
  }

  public List<String> impossible() {
    return changes.stream()
        .filter(change -> change.impossible() != null)
        .map(change -> change.text() + ". " + change.impossible())
        .toList();
  }

  public List<String> notAllowed(JobConfig.Diff settings) {
    return changes.stream()
        .filter(change -> change.impossible() == null)
        .map(change -> change.notAllowed(settings))
        .filter(text -> text != null)
        .toList();
  }

  public Set<ObjectKey> created() {
    return created;
  }

  public Set<ObjectKey> replaced() {
    return replaced;
  }

  public Set<TableName> attached() {
    return attached;
  }

  public Set<TableName> droppedPartitions() {
    return droppedPartitions;
  }

  public Set<String> roles() {
    return roles;
  }

  public Set<TableName> altered() {
    return altered;
  }

  /** The name a sequence has on the baseline. */
  public TableName oldSequence(TableName name) {
    return sequenceNames.getOrDefault(name, name);
  }

  public Set<TableName> newSequences() {
    return newSequences;
  }

  public Map<String, String> newColumns(TableName table) {
    return newColumns.getOrDefault(table, Map.of());
  }

  public Map<String, String> oldTypes(TableName table) {
    return oldTypes.getOrDefault(table, Map.of());
  }

  public Set<String> writableIdentity(TableName table) {
    return writableIdentity.getOrDefault(table, Set.of());
  }

  /** True if the changes create the table. */
  public boolean isNewTable(TableName table) {
    return created.contains(ObjectKey.table(table));
  }

  /** Foreign keys and unique values that hold while the rows change. */
  public Relations during(Relations baseline) {
    return new Relations(
        baseline.foreignKeys().stream()
            .filter(key ->
                !droppedTables.contains(key.child())
                    && !droppedTables.contains(key.parent())
                    && !gone(key.child(), key.name(), key.childColumns()))
            .toList(),
        baseline.uniqueKeys().stream()
            .filter(key ->
                !droppedTables.contains(key.table())
                    && !gone(key.table(), key.name(), key.columns()))
            .toList());
  }

  private boolean gone(TableName table, String name, List<String> columns) {
    var dropped = droppedColumns.getOrDefault(table, Set.of());
    return droppedConstraints.getOrDefault(table, Set.of()).contains(name)
        || columns.stream().anyMatch(dropped::contains);
  }
}
