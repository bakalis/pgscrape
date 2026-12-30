package com.bakalis.pgscrape.schemadiff;

import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.config.JobConfig.Locks;
import com.bakalis.pgscrape.data.Relations;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.schemadiff.SchemaChanges.Renamed;
import com.bakalis.pgscrape.script.Blocks;
import com.bakalis.pgscrape.snapshot.SqlText;
import com.bakalis.pgscrape.state.CatalogModel;
import com.bakalis.pgscrape.state.CatalogModel.Column;
import com.bakalis.pgscrape.state.CatalogModel.Constraint;
import com.bakalis.pgscrape.state.CatalogModel.Definition;
import com.bakalis.pgscrape.state.CatalogModel.Domain;
import com.bakalis.pgscrape.state.CatalogModel.EnumType;
import com.bakalis.pgscrape.state.CatalogModel.Index;
import com.bakalis.pgscrape.state.CatalogModel.Sequence;
import com.bakalis.pgscrape.state.CatalogModel.Table;
import com.bakalis.pgscrape.state.ObjectKey;
import com.bakalis.pgscrape.structure.StructureExporter.WholeDefinition;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Compares two structures and writes the SQL that turns the baseline into the source. This class
 * knows tables with their columns, constraints, indexes and sequences, and enums. {@link
 * ObjectDiff} and {@link PropertyDiff} know the rest. Objects that only the source has are left to
 * pg_dump.
 */
public final class SchemaDiff {
  /** A structure with the definitions that the catalog model does not have. */
  public record Side(CatalogModel model, List<WholeDefinition> definitions) {}

  /**
   * @param relations all foreign keys and unique values of the baseline
   * @param targetVersion the major version that runs the SQL
   * @param rowsCopied the tables whose rows are copied; true if a filter leaves some out
   * @param roles all roles on the baseline's server, or null if they are not known
   * @param indexesForKeys unique indexes that foreign keys of the source rely on
   */
  public record Context(
      Relations relations,
      int targetVersion,
      Map<TableName, Boolean> rowsCopied,
      Set<TableName> indexesForKeys,
      Map<String, String> settingOfKind,
      Set<String> roles,
      Renames renames) {}

  private final CatalogModel source;
  private final CatalogModel baseline;

  /** With the partitions that are made anew, which {@code baseline} does not have. */
  private final CatalogModel wholeBaseline;

  private final Map<TableName, Table> allBaselineTables;

  /** Partitions that keep their name but get other rows. */
  private final Set<TableName> remade;

  /** Partitions that are detached and attached again, and do not follow their parent meanwhile. */
  private final Set<TableName> detached = new HashSet<>();

  private final ObjectDiff objects;
  private final Context context;
  private final JobConfig config;
  private final SchemaChanges out = new SchemaChanges();
  private final Map<TableName, Table> sourceTables;
  private final Map<TableName, Table> baselineTables;

  /** What was already done to a table, so that it is not repeated for its children. */
  private final Set<String> done = new HashSet<>();

  private SchemaDiff(Side source, Side baseline, Context context, JobConfig config) {
    this.source = source.model();
    this.wholeBaseline = baseline.model();
    this.context = context;
    this.config = config;
    this.sourceTables = byKey(this.source.tables(), Table::id);
    this.allBaselineTables = byKey(wholeBaseline.tables(), Table::id);
    this.remade = remadePartitions();
    this.baseline = without(wholeBaseline, remade);
    this.baselineTables = byKey(this.baseline.tables(), Table::id);
    this.objects =
        new ObjectDiff(
            source, new Side(this.baseline, baseline.definitions()), context, config, out);
  }

  /** The baseline must have its new names already. */
  public static SchemaChanges compare(
      Side source, Side baseline, Context context, JobConfig config) {
    return new SchemaDiff(source, baseline, context, config).compare();
  }

  private static <K extends Comparable<K>, T> Map<K, T> byKey(List<T> values, Function<T, K> key) {
    return values.stream().collect(Collectors.toMap(key, v -> v, (a, b) -> a, TreeMap::new));
  }

  private SchemaChanges compare() {
    renames();
    enums();
    foreignKeys();
    var both = new ArrayList<TableName>();
    for (TableName name : sourceTables.keySet()) {
      if (baselineTables.containsKey(name)) {
        both.add(name);
      } else {
        newTable(sourceTables.get(name));
      }
    }
    var dropped = new ArrayList<TableName>(remade);
    baselineTables.keySet().stream()
        .filter(name -> !sourceTables.containsKey(name))
        .forEach(dropped::add);
    out.droppedTables.addAll(dropped);
    objects.compare(changingColumns(both), dropped);
    dropTables(dropped);
    both.sort(Comparator.<TableName>comparingInt(this::depth).thenComparing(n -> n));
    both.forEach(name -> compareTable(sourceTables.get(name), baselineTables.get(name)));
    indexes();
    sequences();
    schemasAndRoles();
    var properties = new PropertyDiff(source, wholeBaseline, config, out);
    properties.compare();
    properties.settings();
    return out;
  }

  private void schemasAndRoles() {
    source.rest().schemas().stream()
        .filter(schema -> !baseline.rest().schemas().contains(schema))
        .forEach(schema -> {
          change("schema " + schema + ": only on the source", Locks.NONE);
          out.schemas.add(schema);
        });
    baseline.rest().schemas().stream()
        .filter(schema -> !source.rest().schemas().contains(schema))
        .forEach(schema ->
            out.notes.add("Schema " + schema + " is only on the baseline. It is never dropped."));
    var known = context.roles() == null ? Set.copyOf(baseline.rest().roles()) : context.roles();
    source.rest().roles().stream()
        .filter(role -> !known.contains(role))
        .forEach(role -> {
          if (config.include().isOn("roles")) {
            change("role " + role + ": only on the source", Locks.NONE);
          }
          out.roles.add(role);
        });
  }

  // Partitions

  /**
   * A partition with another range of values holds other rows. If those are copied, the partition
   * is made anew, and gets its rows from the source.
   */
  private Set<TableName> remadePartitions() {
    var found = new java.util.TreeSet<TableName>();
    allBaselineTables.forEach((name, old) -> {
      Table now = sourceTables.get(name);
      if (now != null
          && isRebound(now, old)
          && Boolean.FALSE.equals(context.rowsCopied().get(name))) {
        found.add(name);
      }
    });
    // Dropping one takes its own partitions along.
    int size;
    do {
      size = found.size();
      allBaselineTables.values().stream()
          .filter(t -> t.partitionBound() != null && t.parents().stream().anyMatch(found::contains))
          .forEach(t -> found.add(t.id()));
    } while (found.size() > size);
    return found;
  }

  private static boolean isRebound(Table now, Table old) {
    boolean partition = now.partitionBound() != null || old.partitionBound() != null;
    return partition
        && (!Objects.equals(now.partitionBound(), old.partitionBound())
            || !now.parents().equals(old.parents()));
  }

  private static CatalogModel without(CatalogModel model, Set<TableName> tables) {
    if (tables.isEmpty()) {
      return model;
    }
    return new CatalogModel(
        model.format(),
        model.serverVersion(),
        model.tables().stream().filter(t -> !tables.contains(t.id())).toList(),
        model.indexes().stream().filter(i -> !tables.contains(i.table())).toList(),
        model.sequences().stream()
            .filter(s -> s.owner() == null || !tables.contains(s.owner()))
            .toList(),
        model.enums(),
        model.domains(),
        model.objects().stream()
            .filter(o -> o.table() == null || !tables.contains(o.table()))
            .toList(),
        model.dependents(),
        model.rest());
  }

  /** The tables that a partition of the baseline is a part of. */
  private List<TableName> wholes(TableName partition) {
    var wholes = new ArrayList<TableName>();
    Table at = allBaselineTables.get(partition);
    while (at != null && at.partitionBound() != null) {
      TableName parent = at.parents().getFirst();
      wholes.add(parent);
      at = allBaselineTables.get(parent);
    }
    return wholes;
  }

  /** Those that cannot change while a view or the like uses them. */
  private Map<TableName, Set<String>> changingColumns(List<TableName> tables) {
    var changing = new HashMap<TableName, Set<String>>();
    for (TableName name : tables) {
      var after = byKey(sourceTables.get(name).columns(), Column::name);
      for (Column old : baselineTables.get(name).columns()) {
        Column now = after.get(old.name());
        if (now == null
            || !now.type().equals(old.type())
            || !Objects.equals(now.collation(), old.collation())
            || isAddedAgain(name, now, old)) {
          SchemaChanges.add(changing, name, old.name());
        }
      }
    }
    return changing;
  }

  private static boolean isGeneratedAnew(Column now, Column old) {
    return !Objects.equals(now.generated(), old.generated())
        || (now.generated() != null && !Objects.equals(now.defaultValue(), old.defaultValue()));
  }

  /** True if a column has to go and come back because of what it is worked out from. */
  private boolean isAddedAgain(TableName table, Column now, Column old) {
    if (isGeneratedAnew(now, old) && !canSetExpression(now, old)) {
      return true;
    }
    if (old.generated() == null) {
      return false;
    }
    var after = byKey(sourceTables.get(table).columns(), Column::name);
    return baselineTables.get(table).columns().stream()
        .filter(c -> c != old && after.containsKey(c.name()))
        .filter(c ->
            !after.get(c.name()).type().equals(c.type())
                || !Objects.equals(after.get(c.name()).collation(), c.collation()))
        .anyMatch(c -> named(c.name()).matcher(old.defaultValue()).find());
  }

  private static Pattern named(String column) {
    return Pattern.compile("(?<![\\w\"])" + Pattern.quote(Renames.quoted(column)) + "(?![\\w\"])");
  }

  private boolean canSetExpression(Column now, Column old) {
    return now.generated() != null
        && now.generated().equals(old.generated())
        && now.type().equals(old.type())
        && context.targetVersion() >= 17;
  }

  private int depth(TableName name) {
    Table table = sourceTables.get(name);
    return table == null
        ? 0
        : table.parents().stream().mapToInt(parent -> depth(parent) + 1).max().orElse(0);
  }

  private void change(String text, Locks locks) {
    out.changes.add(new Change(text, locks, null, null));
  }

  private void change(String text, Locks locks, String destructive) {
    out.changes.add(new Change(text, locks, destructive, null));
  }

  private void impossible(String text, String why) {
    out.changes.add(new Change(text, Locks.NONE, null, why));
  }

  private static String label(TableName table) {
    return "table " + table.full();
  }

  private static String text(Object value) {
    return value == null ? "none" : value.toString();
  }

  static String differs(String object, String property, Object source, Object baseline) {
    return "%s: %s is %s on the source, %s on the baseline"
        .formatted(object, property, text(source), text(baseline));
  }

  private void renames() {
    for (Renamed rename : context.renames().list()) {
      out.renames.add(rename);
      if (rename.column() != null) {
        change(
            "%s: column %s gets the name %s"
                .formatted(label(rename.table()), rename.column(), rename.to()),
            Locks.BRIEF);
      } else {
        change(label(rename.table()) + " gets the name " + rename.to(), Locks.BRIEF);
      }
      out.altered.add(context.renames().after(rename.table()));
    }
  }

  // Enums

  private void enums() {
    var before = byKey(baseline.enums(), e -> new TableName(e.schema(), e.name()));
    var after = byKey(source.enums(), e -> new TableName(e.schema(), e.name()));
    after.forEach((name, type) -> {
      String label = "type " + name.full();
      EnumType old = before.get(name);
      if (old != null && !old.labels().equals(type.labels())) {
        changeEnum(label, name, old, type.labels());
      }
    });
  }

  private void changeEnum(String label, TableName name, EnumType before, List<String> labels) {
    var old = before.labels();
    String text = differs(label, "the list of values", labels, old);
    var kept = labels.stream().filter(old::contains).toList();
    if (!kept.equals(old)) {
      impossible(text, "PostgreSQL cannot remove or reorder the values of an enum.");
      return;
    }
    change(text, Locks.NONE);
    out.addValues(before, labels.stream().filter(value -> !old.contains(value)).toList());
    for (int i = 0; i < labels.size(); i++) {
      if (old.contains(labels.get(i))) {
        continue;
      }
      String place =
          i > 0
              ? " AFTER " + SqlText.literal(labels.get(i - 1))
              : old.isEmpty() ? "" : " BEFORE " + SqlText.literal(old.getFirst());
      out.enumValues.add(
          "ALTER TYPE %s ADD VALUE IF NOT EXISTS %s%s;"
              .formatted(name.sql(), SqlText.literal(labels.get(i)), place));
    }
  }

  private void left(String label) {
    out.notes.add(label + " is no longer needed, but stays on the baseline: its kind is off.");
  }

  /** True for the kinds that are compared whether or not another object needs them. */
  private boolean isOn(String kind) {
    String setting = context.settingOfKind().get(kind);
    return setting == null || config.include().isOn(setting);
  }

  private void created(String label, ObjectKey key, Locks locks) {
    change(label + ": only on the source", locks);
    out.created.add(key);
  }

  // Tables

  private void newTable(Table table) {
    String label = label(table.id());
    ObjectKey key = new ObjectKey("table", table.schema(), table.name(), null);
    if (table.partitionBound() != null
        && table.parents().stream().anyMatch(baselineTables::containsKey)) {
      out.attached.add(table.id());
      if (remade.contains(table.id())) {
        // Reported with the drop.
        out.created.add(key);
        return;
      }
      created(label, key, attachLocks(table.parents().getFirst()));
      return;
    }
    created(label, key, Locks.NONE);
  }

  /** What it takes to attach an empty partition. */
  private Locks attachLocks(TableName parent) {
    boolean hasDefault =
        baselineTables.values().stream()
            .anyMatch(t -> "DEFAULT".equals(t.partitionBound()) && t.parents().contains(parent));
    if (hasDefault) {
      // PostgreSQL looks there for rows that belong to the new one.
      return Locks.ANY;
    }
    return context.relations().foreignKeys().stream()
            .anyMatch(k -> k.child().equals(parent) || k.parent().equals(parent))
        ? Locks.BRIEF
        : Locks.NONE;
  }

  private void dropTables(List<TableName> dropped) {
    var names = new ArrayList<String>();
    for (TableName name : dropped) {
      Table table = allBaselineTables.get(name);
      String label = label(name) + ": only on the baseline";
      if (remade.contains(name)) {
        label =
            sourceTables.containsKey(name)
                ? differs(
                        label(name),
                        "partition bound",
                        sourceTables.get(name).partitionBound(),
                        table.partitionBound())
                    + ", so it is made anew"
                : label;
      }
      if (table.partitionBound() != null) {
        out.droppedPartitions.add(name);
      }
      // PostgreSQL leaves the columns to a table that no longer inherits them.
      baselineTables.values().stream()
          .filter(child -> child.partitionBound() == null && child.parents().contains(name))
          .filter(child -> !dropped.contains(child.id()))
          .forEach(child -> alter(out.drops, child.id(), "NO INHERIT " + name.sql()));
      var users = new TreeSet<String>();
      baseline.dependents().stream()
          .filter(d -> d.table().equals(name) && !d.generated())
          .filter(d -> !objects.isDropped(d.key()))
          .map(CatalogModel.Dependent::object)
          .filter(object -> !belongsTo(object, dropped))
          .forEach(users::add);
      context.relations().foreignKeys().stream()
          .filter(key -> key.parent().equals(name) || wholes(name).contains(key.parent()))
          .filter(key -> !out.droppedTables.contains(key.child()))
          .filter(key -> !isDropped(key.child(), key.name()))
          .forEach(key -> users.add("foreign key " + key.name() + " of " + key.child().full()));
      if (users.isEmpty()) {
        Table now = remade.contains(name) ? sourceTables.get(name) : null;
        boolean waits =
            now != null
                && now.partitionBound() != null
                && attachLocks(now.parents().getFirst()) == Locks.ANY;
        change(label, waits ? Locks.ANY : Locks.BRIEF, "drop");
        names.add(name.sql());
      } else {
        impossible(label, "It is used by " + String.join(", ", users) + ".");
      }
    }
    if (!names.isEmpty()) {
      // In one command, because they can refer to each other.
      out.drops.add("DROP TABLE " + String.join(", ", names) + ";");
    }
  }

  /** Such as "trigger x on table app.t", which goes with the table. */
  private static boolean belongsTo(String object, List<TableName> tables) {
    return tables.stream().anyMatch(table -> object.endsWith(" on table " + Renames.quoted(table)));
  }

  private boolean isDropped(TableName table, String constraint) {
    return out.droppedConstraints.getOrDefault(table, Set.of()).contains(constraint);
  }

  /** One ALTER TABLE for each action: easy to read, and PostgreSQL has rules for combining them. */
  private void alter(List<String> phase, TableName table, String action) {
    out.altered.add(table);
    phase.add("ALTER TABLE " + table.sql() + " " + action + ";");
  }

  private void alterOnly(List<String> phase, TableName table, String action) {
    out.altered.add(table);
    phase.add("ALTER TABLE ONLY " + table.sql() + " " + action + ";");
  }

  private void compareTable(Table a, Table b) {
    TableName id = a.id();
    String label = label(id);
    if (!Objects.equals(a.partitionKey(), b.partitionKey())) {
      impossible(
          differs(label, "partition key", a.partitionKey(), b.partitionKey()),
          "PostgreSQL cannot change it.");
    }
    if (isRebound(a, b)) {
      rebind(a, b, label);
    } else if (!Set.copyOf(a.parents()).equals(Set.copyOf(b.parents()))) {
      String text =
          differs(
              label,
              "parent tables",
              a.parents().stream().map(TableName::full).toList(),
              b.parents().stream().map(TableName::full).toList());
      change(text, Locks.BRIEF);
      b.parents().stream()
          .filter(p -> !a.parents().contains(p) && sourceTables.containsKey(p))
          .forEach(p -> alter(out.drops, id, "NO INHERIT " + p.sql()));
      a.parents().stream()
          .filter(p -> !b.parents().contains(p))
          .forEach(p -> alter(out.constraints, id, "INHERIT " + p.sql()));
    }
    columns(a, b);
    constraints(a, b);
    details(a, b);
  }

  /** Without copied rows, a partition keeps those it has, and they must fit the new bound. */
  private void rebind(Table a, Table b, String label) {
    TableName id = a.id();
    String text = differs(label, "partition bound", bound(a), bound(b));
    if (context.rowsCopied().containsKey(id) && !a.parents().equals(b.parents())) {
      impossible(text, "Its rows are copied with a filter. Move it by hand.");
      return;
    }
    change(text, Locks.ANY);
    detached.add(id);
    if (b.partitionBound() != null && !out.droppedTables.contains(b.parents().getFirst())) {
      out.altered.add(b.parents().getFirst());
      alter(out.drops, b.parents().getFirst(), "DETACH PARTITION " + id.sql());
    }
    if (a.partitionBound() != null) {
      alter(
          out.attach,
          a.parents().getFirst(),
          "ATTACH PARTITION " + id.sql() + " " + a.partitionBound());
    }
  }

  private static String bound(Table table) {
    return table.partitionBound() == null
        ? null
        : table.partitionBound() + " of " + table.parents().getFirst().full();
  }

  private void details(Table a, Table b) {
    TableName id = a.id();
    String label = label(id);
    if (!Objects.equals(a.persistence(), b.persistence())) {
      change(differs(label, "persistence", a.persistence(), b.persistence()), Locks.ANY);
      alter(out.alters, id, "SET " + (a.persistence().equals("unlogged") ? "UNLOGGED" : "LOGGED"));
    }
    if (!Objects.equals(a.accessMethod(), b.accessMethod())) {
      String text = differs(label, "access method", a.accessMethod(), b.accessMethod());
      if (a.partitionKey() != null) {
        impossible(text, "Change it by hand; it only counts for new partitions.");
      } else {
        change(text, Locks.ANY);
        alter(out.alters, id, "SET ACCESS METHOD " + SqlText.name(a.accessMethod()));
      }
    }
    if (!a.options().equals(b.options())) {
      var values = options(a.options());
      var old = options(b.options());
      boolean catalog =
          !Objects.equals(values.get("user_catalog_table"), old.get("user_catalog_table"));
      change(
          differs(label, "options", a.options(), b.options()), catalog ? Locks.BRIEF : Locks.NONE);
      var set =
          values.entrySet().stream()
              .filter(o -> !o.getValue().equals(old.get(o.getKey())))
              .map(o -> o.getKey() + " = " + SqlText.literal(o.getValue()))
              .toList();
      var reset = old.keySet().stream().filter(o -> !values.containsKey(o)).toList();
      if (!set.isEmpty()) {
        alter(out.alters, id, "SET (" + String.join(", ", set) + ")");
      }
      if (!reset.isEmpty()) {
        alter(out.alters, id, "RESET (" + String.join(", ", reset) + ")");
      }
    }
    if (config.include().isOn("policies")) {
      if (a.rowSecurity() != b.rowSecurity()) {
        change(differs(label, "row-level security", a.rowSecurity(), b.rowSecurity()), Locks.BRIEF);
        alter(out.last, id, (a.rowSecurity() ? "ENABLE" : "DISABLE") + " ROW LEVEL SECURITY");
      }
      if (a.forceRowSecurity() != b.forceRowSecurity()) {
        change(
            differs(label, "forced row-level security", a.forceRowSecurity(), b.forceRowSecurity()),
            Locks.BRIEF);
        alter(out.last, id, (a.forceRowSecurity() ? "FORCE" : "NO FORCE") + " ROW LEVEL SECURITY");
      }
    }
    // An index that is off is not copied, so the table cannot be marked with it.
    if (!Objects.equals(a.replicaIdentity(), b.replicaIdentity())) {
      String text = differs(label, "replica identity", a.replicaIdentity(), b.replicaIdentity());
      String index =
          a.replicaIdentity().startsWith("index ") ? a.replicaIdentity().substring(6) : null;
      change(text, Locks.BRIEF);
      alterOnly(
          index != null && isConcurrent(id, index) ? out.concurrently : out.last,
          id,
          "REPLICA IDENTITY "
              + (index != null
                  ? "USING INDEX " + SqlText.name(index)
                  : a.replicaIdentity().toUpperCase()));
    }
    if (!Objects.equals(a.clustered(), b.clustered())) {
      change(differs(label, "index to cluster on", a.clustered(), b.clustered()), Locks.NONE);
      alterOnly(
          a.clustered() != null && isConcurrent(id, a.clustered()) ? out.concurrently : out.last,
          id,
          a.clustered() == null
              ? "SET WITHOUT CLUSTER"
              : "CLUSTER ON " + SqlText.name(a.clustered()));
    }
  }

  private static Map<String, String> options(List<String> options) {
    var map = new LinkedHashMap<String, String>();
    options.forEach(option -> {
      int equals = option.indexOf('=');
      map.put(option.substring(0, equals), option.substring(equals + 1));
    });
    return map;
  }

  // Columns

  /** True if a parent of the table gets the same change, which PostgreSQL passes on. */
  private boolean comesFromParent(Table table, String change) {
    boolean parent = parentHas(table, change);
    done.add(table.id().full() + " " + change);
    return parent;
  }

  private void columns(Table a, Table b) {
    TableName id = a.id();
    var after = new LinkedHashMap<String, Column>();
    a.columns().forEach(column -> after.put(column.name(), column));
    var before = new LinkedHashMap<String, Column>();
    b.columns().forEach(column -> before.put(column.name(), column));
    // A generated column goes before the columns it is made of, and comes after them.
    b.columns().stream()
        .filter(column -> !after.containsKey(column.name()))
        .sorted(Comparator.comparing(column -> column.generated() == null))
        .forEach(column -> dropColumn(a, column));
    var again =
        a.columns().stream()
            .filter(c -> before.containsKey(c.name()))
            .filter(c -> isAddedAgain(id, c, before.get(c.name())))
            .toList();
    var dropped = new HashSet<Column>();
    again.stream()
        .sorted(Comparator.comparing(c -> before.get(c.name()).generated() == null))
        .filter(c -> dropGenerated(a, c, before.get(c.name())))
        .forEach(dropped::add);
    a.columns().stream()
        .filter(column -> column.generated() == null && !before.containsKey(column.name()))
        .forEach(column -> addColumn(a, column, true));
    for (Column column : a.columns()) {
      Column old = before.get(column.name());
      if (old != null && !again.contains(column)) {
        compareColumn(a, column, old);
      }
    }
    again.stream()
        .filter(dropped::contains)
        .sorted(Comparator.comparing(c -> c.generated() != null))
        .forEach(c -> addColumn(a, c, false));
    a.columns().stream()
        .filter(column -> column.generated() != null && !before.containsKey(column.name()))
        .forEach(column -> addColumn(a, column, true));
  }

  private void dropColumn(Table table, Column column) {
    TableName id = table.id();
    SchemaChanges.add(out.droppedColumns, id, column.name());
    if (comesFromParent(table, "drop " + column.name())) {
      return;
    }
    String text = label(id) + ": column " + column.name() + ": only on the baseline";
    var users = users(id, column.name(), true);
    if (!users.isEmpty()) {
      impossible(text, "It is used by " + String.join(", ", users) + ".");
      return;
    }
    // The values of a generated column can be worked out again.
    change(text, Locks.BRIEF, column.generated() == null ? "drop" : null);
    alter(out.alters, id, "DROP COLUMN " + SqlText.name(column.name()));
  }

  /**
   * Views and the like that use a column.
   *
   * @param goes true if the column is dropped, which foreign keys of other tables prevent too
   */
  private Set<String> users(TableName table, String column, boolean goes) {
    var users = new TreeSet<String>();
    baseline.dependents().stream()
        .filter(d -> d.table().equals(table) && column.equals(d.column()))
        .filter(d -> !d.generated())
        .filter(d -> !objects.isDropped(d.key()))
        .forEach(d -> users.add(d.object()));
    context.relations().foreignKeys().stream()
        .filter(key -> key.parent().equals(table) && key.parentColumns().contains(column))
        .filter(key -> goes && !out.droppedTables.contains(key.child()))
        .filter(key -> !isDropped(key.child(), key.name()))
        .forEach(key -> users.add("foreign key " + key.name() + " of " + key.child().full()));
    return users;
  }

  private static final String TYPE_CAST = "(::[\\w .,\"\\[\\]()]+)?";

  private static final Pattern CONSTANT =
      Pattern.compile(
          "(NULL|true|false|-?\\d+(\\.\\d+)?|\\(-\\d+(\\.\\d+)?\\)|E?'([^']|'')*')" + TYPE_CAST);

  /**
   * @param isNew false if the column replaces one with the same name
   */
  private void addColumn(Table table, Column column, boolean isNew) {
    TableName id = table.id();
    String name = SqlText.name(column.name());
    String text =
        label(id)
            + ": column "
            + column.name()
            + (isNew ? ": only on the source" : " is added again");
    // The values of an ignored column are not copied either.
    Boolean filtered =
        config.table(id.full()).ignoreColumns().contains(column.name())
            ? Boolean.TRUE
            : context.rowsCopied().get(id);
    boolean constant =
        column.defaultValue() == null || CONSTANT.matcher(column.defaultValue()).matches();
    boolean plain = column.generated() == null && column.identity() == null;
    // Without a default of its own, a column takes that of its domain. The domain can change before
    // or after, so the script says which value it is.
    Domain domain = domain(source, column.type());
    Domain oldDomain = domain(baseline, column.type());
    String domainDefault =
        plain && column.defaultValue() == null && domain != null ? domain.defaultValue() : null;
    boolean fromDomain = domainDefault != null && CONSTANT.matcher(domainDefault).matches();
    boolean hidesDomain =
        (domain != null && domain.defaultValue() != null)
            || (oldDomain != null && oldDomain.defaultValue() != null);
    constant &= domainDefault == null || fromDomain;
    var fill = out.newColumns.computeIfAbsent(id, key -> new HashMap<>());
    fill.put(
        column.name(),
        !plain || !constant ? null : fromDomain ? domainDefault : column.defaultValue());
    if (comesFromParent(table, "add " + column.name())) {
      return;
    }
    out.altered.add(id);
    String type = name + " " + column.type() + collate(column);
    if (column.generated() != null) {
      boolean stored = column.generated().equals("s");
      change(text, stored ? Locks.ANY : Locks.BRIEF);
      alter(
          out.alters,
          id,
          "ADD COLUMN %s GENERATED ALWAYS AS (%s) %s%s"
              .formatted(
                  type,
                  column.defaultValue(),
                  stored ? "STORED" : "VIRTUAL",
                  column.notNull() ? " NOT NULL" : ""));
    } else if (fromDomain) {
      change(text, Locks.ANY);
      alter(
          out.alters,
          id,
          "ADD COLUMN "
              + type
              + " DEFAULT "
              + domainDefault
              + (column.notNull() ? " NOT NULL" : ""));
      alter(out.alters, id, "ALTER COLUMN " + name + " DROP DEFAULT");
    } else if (domain != null && domain.notNull() && column.defaultValue() == null) {
      impossible(
          text + ", of a domain that is NOT NULL",
          "Existing rows would have no value. Add the column by hand.");
    } else if (plain && constant && (column.defaultValue() != null || !column.notNull())) {
      change(text, isDomain(column.type()) ? Locks.ANY : Locks.BRIEF);
      alter(
          out.alters,
          id,
          "ADD COLUMN "
              + type
              + (column.defaultValue() != null
                  ? " DEFAULT " + column.defaultValue()
                  : hidesDomain ? " DEFAULT NULL" : "")
              + (column.notNull() ? " NOT NULL" : ""));
      if (column.defaultValue() == null && hidesDomain) {
        alter(out.alters, id, "ALTER COLUMN " + name + " DROP DEFAULT");
      }
    } else if (filtered != null && !filtered) {
      // Every row gets its value from the source, and what the column demands comes after that.
      change(text, column.notNull() || column.identity() != null ? Locks.ANY : Locks.BRIEF);
      alter(out.alters, id, "ADD COLUMN " + type + (hidesDomain ? " DEFAULT NULL" : ""));
      if (hidesDomain && column.defaultValue() == null) {
        alter(out.alters, id, "ALTER COLUMN " + name + " DROP DEFAULT");
      }
      if (column.defaultValue() != null) {
        alter(
            out.constraints, id, "ALTER COLUMN " + name + " SET DEFAULT " + column.defaultValue());
      }
      if (column.notNull()) {
        alter(out.constraints, id, "ALTER COLUMN " + name + " SET NOT NULL");
      }
      if (column.identity() != null) {
        SchemaChanges.add(out.writableIdentity, id, column.name());
        addIdentity(out.constraints, id, column);
      }
    } else if (plain && column.defaultValue() == null) {
      impossible(
          text + ", NOT NULL and without a default",
          "Existing rows would have no value. Copy all rows of the table, or add the column by hand.");
    } else if (filtered != null) {
      impossible(
          text,
          "Rows that the filter leaves out would get a value of their own. Add the column by hand.");
    } else {
      change(text, Locks.ANY);
      alter(
          out.alters,
          id,
          "ADD COLUMN "
              + type
              + (column.identity() == null
                  ? " DEFAULT " + column.defaultValue()
                  : " " + identity(id, column))
              + (column.notNull() ? " NOT NULL" : ""));
    }
    columnDetails(id, column, null);
  }

  private static String collate(Column column) {
    return collate(column.collation());
  }

  static String collate(String collation) {
    return collation == null ? "" : " COLLATE " + collation;
  }

  private boolean isDomain(String type) {
    return domain(source, type) != null;
  }

  private static Domain domain(CatalogModel model, String type) {
    return model.domains().stream()
        .filter(d -> Renames.quoted(d.id()).equals(type))
        .findFirst()
        .orElse(null);
  }

  private Sequence identitySequence(TableName table, String column) {
    return source.sequences().stream()
        .filter(s -> s.identity() && table.equals(s.owner()) && column.equals(s.ownerColumn()))
        .findFirst()
        .orElse(null);
  }

  private String identity(TableName table, Column column) {
    Sequence sequence = identitySequence(table, column.name());
    String options = "";
    if (sequence != null) {
      var name = new TableName(sequence.schema(), sequence.name());
      out.newSequences.add(name);
      options = " (SEQUENCE NAME " + name.sql() + " " + sequence.options() + ")";
    }
    return "GENERATED "
        + (column.identity().equals("a") ? "ALWAYS" : "BY DEFAULT")
        + " AS IDENTITY"
        + options;
  }

  private void addIdentity(List<String> phase, TableName table, Column column) {
    alter(
        phase,
        table,
        "ALTER COLUMN " + SqlText.name(column.name()) + " ADD " + identity(table, column));
  }

  private void compareColumn(Table table, Column a, Column b) {
    TableName id = table.id();
    String label = label(id) + ": column " + a.name();
    String column = "ALTER COLUMN " + SqlText.name(a.name()) + " ";
    if (isGeneratedAnew(a, b)) {
      // Only the expression differs. Otherwise the column is added again.
      if (!comesFromParent(table, "generated " + a.name())) {
        change(
            differs(label, "generated", a.defaultValue(), b.defaultValue()),
            a.generated().equals("s") ? Locks.ANY : Locks.BRIEF);
        alter(out.alters, id, column + "SET EXPRESSION AS (" + a.defaultValue() + ")");
      }
      columnDetails(id, a, b);
      return;
    }
    boolean type = !a.type().equals(b.type()) || !Objects.equals(a.collation(), b.collation());
    if (type) {
      type(table, a, b, label, column);
    }
    if (a.generated() == null
        && (type
            ? a.defaultValue() != null
            : !Objects.equals(a.defaultValue(), b.defaultValue()))) {
      if (!Objects.equals(a.defaultValue(), b.defaultValue())) {
        change(differs(label, "default", a.defaultValue(), b.defaultValue()), Locks.BRIEF);
      }
      alterOnly(
          out.alters,
          id,
          column + (a.defaultValue() == null ? "DROP DEFAULT" : "SET DEFAULT " + a.defaultValue()));
    }
    if (a.notNull() != b.notNull()) {
      String key = (a.notNull() ? "set" : "drop") + " not null " + a.name();
      if (!comesFromParent(table, key)) {
        change(
            differs(label, "NOT NULL", a.notNull(), b.notNull()),
            a.notNull() ? Locks.ANY : Locks.BRIEF);
      }
      // Partitions follow; in older versions, other child tables do not always.
      if (table.partitionBound() == null || !parentHas(table, key)) {
        if (a.notNull()) {
          alter(out.constraints, id, column + "SET NOT NULL");
        }
      }
    }
    if (!Objects.equals(a.identity(), b.identity())) {
      identity(table, a, b, label, column);
    }
    if (a.notNull() != b.notNull() && !a.notNull()) {
      String key = "drop not null " + a.name();
      if (table.partitionBound() == null || !parentHas(table, key)) {
        alter(out.alters, id, column + "DROP NOT NULL");
      }
    }
    columnDetails(id, a, b);
  }

  private boolean parentHas(Table table, String change) {
    return !detached.contains(table.id())
        && table.parents().stream().anyMatch(p -> done.contains(p.full() + " " + change));
  }

  /**
   * @return false if the column stays, or goes with that of the parent
   */
  private boolean dropGenerated(Table table, Column a, Column b) {
    TableName id = table.id();
    String label = label(id) + ": column " + a.name();
    String text =
        isGeneratedAnew(a, b)
            ? differs(
                label,
                "generated",
                a.generated() == null ? null : a.defaultValue(),
                b.generated() == null ? null : b.defaultValue())
            : label + " is worked out again, because what it is made of changes";
    if (comesFromParent(table, "generated " + a.name())) {
      SchemaChanges.add(out.droppedColumns, id, a.name());
      return true;
    }
    var users = users(id, a.name(), true);
    context.relations().uniqueKeys().stream()
        .filter(key -> key.table().equals(id) && key.columns().contains(a.name()))
        .forEach(key -> users.add("unique key " + key.name()));
    mentions(id, a.name()).forEach(users::add);
    if (!users.isEmpty()) {
      impossible(
          text,
          "The column has to be made anew, but it is used by " + String.join(", ", users) + ".");
      return false;
    }
    change(text, Locks.ANY, b.generated() == null ? "drop" : null);
    SchemaChanges.add(out.droppedColumns, id, a.name());
    alter(out.alters, id, "DROP COLUMN " + SqlText.name(a.name()));
    return true;
  }

  /** Constraints and indexes of the baseline that name a column. */
  private List<String> mentions(TableName table, String column) {
    var pattern = named(column);
    var found = new ArrayList<String>();
    baselineTables.get(table).constraints().stream()
        .filter(c -> !c.type().equals("n") && pattern.matcher(c.definition()).find())
        .forEach(c -> found.add("constraint " + c.name()));
    baseline.indexes().stream()
        .filter(i -> i.table().equals(table) && pattern.matcher(i.definition()).find())
        .forEach(i -> found.add("index " + i.name()));
    return found;
  }

  private static final List<String> INTEGERS = List.of("smallint", "integer", "bigint", "numeric");
  private static final Pattern VARCHAR = Pattern.compile("character varying(?:\\((\\d+)\\))?");

  /** True if every old value also exists in the new type. */
  static boolean isLossless(String from, String to) {
    if (from.equals(to)) {
      return true;
    }
    int old = INTEGERS.indexOf(from);
    if (old >= 0 && INTEGERS.indexOf(to) > old) {
      return true;
    }
    return isWiderText(from, to);
  }

  /** PostgreSQL makes these changes without touching the rows. */
  private static boolean isWiderText(String from, String to) {
    var before = VARCHAR.matcher(from);
    if (from.equals("text") && to.equals("character varying")) {
      return true;
    }
    if (!before.matches()) {
      return false;
    }
    if (to.equals("text")) {
      return true;
    }
    var after = VARCHAR.matcher(to);
    return after.matches()
        && (after.group(1) == null
            || (before.group(1) != null
                && Integer.parseInt(after.group(1)) >= Integer.parseInt(before.group(1))));
  }

  private void type(Table table, Column a, Column b, String label, String column) {
    TableName id = table.id();
    out.oldTypes.computeIfAbsent(id, key -> new HashMap<>()).put(a.name(), b.type());
    boolean fromParent = comesFromParent(table, "type " + a.name());
    if (b.defaultValue() != null && b.generated() == null) {
      // The old default may not convert. The new one is set after.
      alterOnly(out.alters, id, column + "DROP DEFAULT");
    }
    if (fromParent) {
      return;
    }
    String text =
        a.type().equals(b.type())
            ? differs(label, "collation", a.collation(), b.collation())
            : differs(label, "type", a.type(), b.type());
    var users = users(id, a.name(), false);
    if (!users.isEmpty()) {
      impossible(text, "The column is used by " + String.join(", ", users) + ".");
      return;
    }
    boolean cheap = isWiderText(b.type(), a.type()) && Objects.equals(a.collation(), b.collation());
    change(
        text, cheap ? Locks.BRIEF : Locks.ANY, isLossless(b.type(), a.type()) ? null : "rewrite");
    alter(
        out.alters,
        id,
        "%sTYPE %s%s%s"
            .formatted(
                column,
                a.type(),
                collate(a),
                a.generated() == null ? " USING " + SqlText.name(a.name()) + "::" + a.type() : ""));
  }

  private void identity(Table table, Column a, Column b, String label, String column) {
    TableName id = table.id();
    if (comesFromParent(table, "identity " + a.name()) && table.partitionBound() != null) {
      return;
    }
    change(
        differs(label, "identity", kind(a), kind(b)),
        a.identity() != null && !b.notNull() ? Locks.ANY : Locks.BRIEF);
    if (a.identity() == null) {
      // Early, because a new sequence can need the name of the one that goes.
      alter(out.drops, id, column + "DROP IDENTITY");
    } else if (b.identity() == null) {
      SchemaChanges.add(out.writableIdentity, id, a.name());
      addIdentity(out.constraints, id, a);
    } else if (a.identity().equals("a")) {
      SchemaChanges.add(out.writableIdentity, id, a.name());
      alter(out.constraints, id, column + "SET GENERATED ALWAYS");
    } else {
      alter(out.alters, id, column + "SET GENERATED BY DEFAULT");
    }
  }

  private static String kind(Column column) {
    return column.identity() == null
        ? null
        : column.identity().equals("a") ? "always" : "by default";
  }

  /**
   * @param b null for a new column
   */
  private void columnDetails(TableName id, Column a, Column b) {
    String label = label(id) + ": column " + a.name();
    String column = "ALTER COLUMN " + SqlText.name(a.name()) + " ";
    // Another type brings its own storage.
    String storage = b == null || !b.type().equals(a.type()) ? null : b.storage();
    if (!Objects.equals(a.storage(), storage)) {
      if (b != null) {
        change(differs(label, "storage", a.storage(), storage), Locks.BRIEF);
      }
      if (a.storage() == null && context.targetVersion() < 16) {
        out.altered.add(id);
        out.alters.add(defaultStorage(id, a.name()));
      } else {
        alterOnly(out.alters, id, column + "SET STORAGE " + storageName(a.storage()));
      }
    }
    String compression = b == null ? null : b.compression();
    if (!Objects.equals(a.compression(), compression)) {
      if (b != null) {
        change(differs(label, "compression", a.compression(), compression), Locks.BRIEF);
      }
      alterOnly(
          out.alters,
          id,
          column
              + "SET COMPRESSION "
              + (a.compression() == null
                  ? "default"
                  : a.compression().equals("p") ? "pglz" : "lz4"));
    }
    Integer statistics = b == null ? null : b.statistics();
    if (!Objects.equals(a.statistics(), statistics)) {
      if (b != null) {
        change(differs(label, "statistics target", a.statistics(), statistics), Locks.NONE);
      }
      alterOnly(
          out.alters,
          id,
          column + "SET STATISTICS " + (a.statistics() == null ? -1 : a.statistics()));
    }
  }

  /** Before version 16, there is no SET STORAGE DEFAULT. */
  private static String defaultStorage(TableName table, String column) {
    return Blocks.run(
            """
            BEGIN
              EXECUTE (SELECT format('ALTER TABLE ONLY %%s ALTER COLUMN %%I SET STORAGE %%s', a.attrelid::regclass,
                  a.attname, CASE t.typstorage WHEN 'p' THEN 'PLAIN' WHEN 'e' THEN 'EXTERNAL'
                    WHEN 'm' THEN 'MAIN' ELSE 'EXTENDED' END)
                FROM pg_attribute a JOIN pg_type t ON t.oid = a.atttypid
                WHERE a.attrelid = %s::regclass AND a.attname = %s);
            END\
            """
                .formatted(SqlText.literal(table.sql()), SqlText.literal(column)))
        .strip();
  }

  private static String storageName(String letter) {
    return letter == null
        ? "DEFAULT"
        : switch (letter) {
          case "p" -> "PLAIN";
          case "e" -> "EXTERNAL";
          case "m" -> "MAIN";
          default -> "EXTENDED";
        };
  }

  // Constraints

  private void constraints(Table a, Table b) {
    TableName id = a.id();
    var after = own(a);
    var before = own(b);
    before.forEach((name, old) -> {
      Constraint now = after.get(name);
      if (now == null || !now.definition().equals(old.definition())) {
        dropConstraint(id, name, old);
      }
    });
    after.forEach((name, now) -> {
      String label = label(id) + ": constraint " + name;
      Constraint old = before.get(name);
      if (old != null && now.definition().equals(old.definition())) {
        return;
      }
      change(
          old == null
              ? label + ": only on the source"
              : differs(label, "definition", now.definition(), old.definition()),
          Locks.ANY);
      SchemaChanges.add(out.addedConstraints, id, name);
      alter(out.constraints, id, "ADD CONSTRAINT " + SqlText.name(name) + " " + now.definition());
    });
    var notNull = notNullTexts(a);
    if (!notNull.equals(notNullTexts(b))) {
      impossible(
          differs(label(id), "NOT NULL constraints", notNull, notNullTexts(b)),
          "Change NO INHERIT or NOT VALID by hand.");
    }
  }

  /** Those with an option, which version 18 added; the rest is a property of the column. */
  private static Set<String> notNullTexts(Table table) {
    return table.constraints().stream()
        .filter(c -> c.type().equals("n") && c.local())
        .map(Constraint::definition)
        .filter(text -> text.endsWith(" NO INHERIT") || text.endsWith(" NOT VALID"))
        .collect(Collectors.toCollection(TreeSet::new));
  }

  private static Map<String, Constraint> own(Table table) {
    return table.constraints().stream()
        .filter(c -> !c.type().equals("n") && c.local())
        .collect(Collectors.toMap(Constraint::name, c -> c, (x, y) -> x, TreeMap::new));
  }

  private void dropConstraint(TableName id, String name, Constraint old) {
    Table now = sourceTables.get(id);
    if (own(now).get(name) == null) {
      change(label(id) + ": constraint " + name + ": only on the baseline", Locks.BRIEF);
    }
    // Foreign keys that rely on it were dropped with the others, or cannot be.
    var users =
        context.relations().foreignKeys().stream()
            .filter(key -> key.parent().equals(id) && name.equals(key.parentIndex()))
            .filter(key ->
                !isDropped(key.child(), key.name()) && !out.droppedTables.contains(key.child()))
            .map(key -> key.name() + " of " + key.child().full())
            .toList();
    if (!users.isEmpty()) {
      impossible(
          label(id) + ": constraint " + name + " has to go",
          "It is used by foreign key " + String.join(", ", users) + ".");
      return;
    }
    SchemaChanges.add(out.droppedConstraints, id, name);
    // It is gone already if one of its columns is dropped.
    alter(out.drops, id, "DROP CONSTRAINT " + SqlText.name(name));
  }

  private void foreignKeys() {
    if (!config.include().isOn("foreign_keys")) {
      return;
    }
    Map<ObjectKey, Definition> after = foreignKeys(source);
    Map<ObjectKey, Definition> before = foreignKeys(baseline);
    var changing = changingKeys();
    before.forEach((key, old) -> {
      Definition now = after.get(key);
      boolean same = now != null && now.definition().equals(old.definition());
      if (same && !changing.contains(key.table().full() + " " + key.name())) {
        return;
      }
      String label = "foreign key " + key.name() + " of " + key.table().full();
      SchemaChanges.add(out.droppedConstraints, key.table(), key.name());
      if (!sourceTables.containsKey(key.table())) {
        return;
      }
      if (now == null) {
        change(label + ": only on the baseline", Locks.BRIEF);
      }
      alter(out.drops, key.table(), "DROP CONSTRAINT " + SqlText.name(key.name()));
    });
    after.forEach((key, now) -> {
      Definition old = before.get(key);
      boolean same = old != null && now.definition().equals(old.definition());
      if (same && !changing.contains(key.table().full() + " " + key.name())) {
        return;
      }
      if (!baselineTables.containsKey(key.table())) {
        // Part of a new table. It locks the table it refers to for a moment.
        change(
            "foreign key " + key.name() + " of " + key.table().full() + ": only on the source",
            now.definition() != null && refersToExisting(now) ? Locks.BRIEF : Locks.NONE);
        out.created.add(key);
        return;
      }
      String label = "foreign key " + key.name() + " of " + key.table().full();
      boolean partitioned = sourceTables.get(key.table()).partitionKey() != null;
      change(
          old == null
              ? label + ": only on the source"
              : same
                  ? label + " is made anew, because what it relies on changes"
                  : differs(label, "definition", now.definition(), old.definition()),
          partitioned ? Locks.ANY : Locks.BRIEF);
      SchemaChanges.add(out.addedConstraints, key.table(), key.name());
      String add = "ADD CONSTRAINT " + SqlText.name(key.name()) + " " + now.definition();
      if (partitioned
          || now.definition().contains(" NOT VALID")
          || now.definition().contains(" NOT ENFORCED")) {
        alter(out.foreignKeys, key.table(), add);
      } else {
        alter(out.foreignKeys, key.table(), add + " NOT VALID");
        alter(out.foreignKeys, key.table(), "VALIDATE CONSTRAINT " + SqlText.name(key.name()));
      }
    });
  }

  private boolean refersToExisting(Definition key) {
    return baselineTables.keySet().stream()
        .anyMatch(table -> key.definition().contains(" REFERENCES " + Renames.quoted(table) + "("));
  }

  private static Map<ObjectKey, Definition> foreignKeys(CatalogModel model) {
    var keys = new LinkedHashMap<ObjectKey, Definition>();
    model.objects().stream()
        .filter(object -> object.kind().equals("foreign key"))
        .forEach(object -> keys.put(key(object), object));
    return keys;
  }

  /** Foreign keys whose columns get another type, or whose unique constraint is made anew. */
  private Set<String> changingKeys() {
    var changing = new HashSet<String>();
    var parted = new HashSet<TableName>();
    allBaselineTables.forEach((name, old) -> {
      Table now = sourceTables.get(name);
      if (old.partitionBound() != null && (now == null || isRebound(now, old))) {
        parted.addAll(wholes(name));
      }
    });
    for (var key : context.relations().foreignKeys()) {
      boolean types =
          key.childColumns().stream().anyMatch(column -> typeChanges(key.child(), column))
              || key.parentColumns().stream().anyMatch(column -> typeChanges(key.parent(), column));
      Table a = sourceTables.get(key.parent());
      Table b = baselineTables.get(key.parent());
      boolean unique = false;
      if (a != null && b != null) {
        Constraint now = own(a).get(key.parentIndex());
        Constraint old = own(b).get(key.parentIndex());
        unique = old != null && (now == null || !now.definition().equals(old.definition()));
        unique |= old == null && indexChanges(key.parent(), key.parentIndex());
      }
      // PostgreSQL drops or detaches no partition that a foreign key may refer to.
      if (types || unique || parted.contains(key.parent())) {
        changing.add(key.child().full() + " " + key.name());
      }
    }
    return changing;
  }

  private boolean typeChanges(TableName table, String column) {
    Table a = sourceTables.get(table);
    Table b = baselineTables.get(table);
    if (a == null || b == null) {
      return false;
    }
    var now = a.columns().stream().filter(c -> c.name().equals(column)).findFirst();
    var old = b.columns().stream().filter(c -> c.name().equals(column)).findFirst();
    return now.isPresent() && old.isPresent() && !now.get().type().equals(old.get().type());
  }

  private boolean indexChanges(TableName table, String name) {
    var now = source.indexes().stream().filter(i -> isIndex(i, table, name)).findFirst();
    var old = baseline.indexes().stream().filter(i -> isIndex(i, table, name)).findFirst();
    return old.isPresent()
        && (now.isEmpty() || !now.get().definition().equals(old.get().definition()));
  }

  private static boolean isIndex(Index index, TableName table, String name) {
    return index.table().equals(table) && index.name().equals(name);
  }

  // Indexes

  /** True if the index is built after the transaction. */
  private boolean isConcurrent(TableName table, String name) {
    if (!config.include().isOn("indexes") || !baselineTables.containsKey(table)) {
      return false;
    }
    var now = source.indexes().stream().filter(i -> isIndex(i, table, name)).findFirst();
    var old = baseline.indexes().stream().filter(i -> isIndex(i, table, name)).findFirst();
    boolean same =
        old.isPresent()
            && now.isPresent()
            && old.get().valid()
            && now.get().definition().equals(old.get().definition());
    return now.isPresent() && !same && !now.get().partitioned() && !isForKey(now.get());
  }

  private boolean isForKey(Index index) {
    return context.indexesForKeys().contains(new TableName(index.schema(), index.name()));
  }

  private void indexes() {
    if (!config.include().isOn("indexes")) {
      return;
    }
    // Those of partitions follow the index of the partitioned table.
    var after =
        byKey(
            source.indexes().stream().filter(i -> i.parent() == null).toList(),
            i -> new TableName(i.schema(), i.name()));
    var before =
        byKey(
            baseline.indexes().stream().filter(i -> i.parent() == null).toList(),
            i -> new TableName(i.schema(), i.name()));
    before.forEach((name, old) -> {
      Index now = after.get(name);
      if (now != null
          && now.table().equals(old.table())
          && old.valid()
          && now.definition().equals(old.definition())) {
        return;
      }
      if (out.droppedTables.contains(old.table())
          || !isTable(old.table()) && !isKept(old.table())) {
        return;
      }
      String label = "index " + old.name() + " of " + old.table().full();
      boolean rowsMatter = limitsRows(old, now);
      // Also if its name is needed for an index that comes with that of a partitioned table.
      boolean nameNeeded =
          now == null
              && source.indexes().stream()
                  .anyMatch(i -> i.schema().equals(name.schema()) && i.name().equals(name.name()));
      boolean inside =
          old.partitioned()
              || objects.needsDropInside(name)
              || rowsMatter
              || nameNeeded
              || (now != null && (now.partitioned() || isForKey(now)));
      if (now == null) {
        change(label + ": only on the baseline", inside ? Locks.BRIEF : Locks.NONE);
      }
      if (inside) {
        // The rows of the source may not fit it.
        SchemaChanges.add(out.droppedConstraints, old.table(), old.name());
        out.drops.add("DROP INDEX " + name.sql() + ";");
      } else {
        out.concurrently.add("DROP INDEX CONCURRENTLY IF EXISTS " + name.sql() + ";");
      }
    });
    after.forEach((name, now) -> {
      Index old = before.get(name);
      if (old != null
          && now.table().equals(old.table())
          && old.valid()
          && now.definition().equals(old.definition())) {
        if (!isTable(now.table()) && !isKept(now.table())) {
          // It goes and comes back with its view.
          out.created.add(new ObjectKey("index", now.schema(), now.name(), now.table()));
        }
        return;
      }
      String label = "index " + now.name() + " of " + now.table().full();
      String text =
          old == null
              ? label + ": only on the source"
              : !old.valid()
                  ? label + " is not valid on the baseline"
                  : differs(label, "definition", now.definition(), old.definition());
      ObjectKey key = new ObjectKey("index", now.schema(), now.name(), now.table());
      if (!isTable(now.table()) && !isKept(now.table())
          || isTable(now.table()) && !baselineTables.containsKey(now.table())) {
        // Part of a new table or materialized view.
        change(text, Locks.NONE);
        out.created.add(key);
        createIndexesBelow(name);
        return;
      }
      if (now.partitioned()) {
        change(text, Locks.ANY);
        out.created.add(key);
        createIndexesBelow(name);
      } else if (isForKey(now)) {
        change(text, Locks.ANY);
        out.constraints.add(now.definition() + ";");
        SchemaChanges.add(out.addedConstraints, now.table(), now.name());
      } else {
        change(
            text,
            old != null && (limitsRows(old, now) || objects.needsDropInside(name))
                ? Locks.BRIEF
                : Locks.NONE);
        out.builtLater.add(name);
        if (old == null) {
          out.newIndexes.add(name);
          // What is left if an earlier attempt failed.
          out.concurrently.add("DROP INDEX CONCURRENTLY IF EXISTS " + name.sql() + ";");
        }
        out.concurrently.add(
            now.definition()
                    .replaceFirst("^CREATE (UNIQUE )?INDEX ", "CREATE $1INDEX CONCURRENTLY ")
                + ";");
      }
    });
  }

  /** True if the copied rows may not fit the old index, so that it has to go before them. */
  private boolean limitsRows(Index old, Index now) {
    return old.unique()
        && context.rowsCopied().containsKey(old.table())
        && (now == null || !now.definition().equals(old.definition()));
  }

  /** Those of the partitions, which pg_dump creates one by one and then attaches. */
  private void createIndexesBelow(TableName name) {
    source.indexes().stream()
        .filter(i -> isBelow(i, name.full()))
        .forEach(i -> out.created.add(new ObjectKey("index", i.schema(), i.name(), i.table())));
  }

  private boolean isBelow(Index index, String ancestor) {
    for (Index at = index; at != null && at.parent() != null; ) {
      if (at.parent().equals(ancestor)) {
        return true;
      }
      String parent = at.parent();
      at =
          source.indexes().stream()
              .filter(i -> (i.schema() + "." + i.name()).equals(parent))
              .findFirst()
              .orElse(null);
    }
    return false;
  }

  private boolean isTable(TableName name) {
    return sourceTables.containsKey(name) || baselineTables.containsKey(name);
  }

  /** True for a materialized view on both sides. */
  private boolean isKept(TableName view) {
    return isObject(source, view)
        && isObject(baseline, view)
        && !objects.isDropped(new ObjectKey("materialized view", view.schema(), view.name(), null));
  }

  private static boolean isObject(CatalogModel model, TableName name) {
    return model.objects().stream()
        .anyMatch(object ->
            object.table() == null
                && object.name().equals(name.name())
                && name.schema().equals(object.schema())
                && object.kind().equals("materialized view"));
  }

  // Sequences

  private void sequences() {
    var after = byKey(source.sequences(), s -> new TableName(s.schema(), s.name()));
    var before = byKey(baseline.sequences(), s -> new TableName(s.schema(), s.name()));
    var renamed = new HashSet<TableName>();
    after.forEach((name, now) -> {
      Sequence old = before.get(name);
      if (old == null && now.owner() != null) {
        old =
            before.values().stream()
                .filter(s -> isSameOwned(s, now) && !after.containsKey(sequenceName(s)))
                .findFirst()
                .orElse(null);
        if (old != null) {
          TableName oldName = sequenceName(old);
          renamed.add(oldName);
          out.sequenceNames.put(name, oldName);
          change("sequence " + oldName.full() + " gets the name " + now.name(), Locks.BRIEF);
          out.drops.add(
              "ALTER SEQUENCE " + oldName.sql() + " RENAME TO " + SqlText.name(now.name()) + ";");
        }
      }
      boolean withTable = now.owner() != null && !baselineTables.containsKey(now.owner());
      String label = "sequence " + name.full();
      if (old == null || old.identity() != now.identity()) {
        out.newSequences.add(name);
        if (old != null && !old.identity()) {
          // Its name is needed for the sequence of the identity column.
          out.lateDrops.add(0, "DROP SEQUENCE " + name.sql() + ";");
        }
        if (withTable || !now.identity()) {
          created(label, new ObjectKey("sequence", name.schema(), name.name(), null), Locks.NONE);
        }
        return;
      }
      if (!now.type().equals(old.type()) || !now.options().equals(old.options())) {
        change(
            differs(
                label,
                "definition",
                now.type() + " " + now.options(),
                old.type() + " " + old.options()),
            Locks.BRIEF);
        // With the type first: PostgreSQL adapts the limits to it.
        String alter = "ALTER SEQUENCE " + name.sql() + " ";
        if (!now.type().equals(old.type()) && !now.identity()) {
          out.alters.add(alter + "AS " + now.type() + ";");
        }
        out.alters.add(alter + now.options() + ";");
      }
      if (!now.identity()
          && (!Objects.equals(now.owner(), old.owner())
              || !Objects.equals(now.ownerColumn(), old.ownerColumn()))) {
        change(differs(label, "owner", owner(now), owner(old)), Locks.BRIEF);
        out.alters.add(
            "ALTER SEQUENCE %s OWNED BY %s;"
                .formatted(
                    name.sql(),
                    now.owner() == null
                        ? "NONE"
                        : now.owner().sql() + "." + SqlText.name(now.ownerColumn())));
      }
    });
    before.forEach((name, old) -> {
      if (after.containsKey(name)
          || renamed.contains(name)
          || old.identity()
          || (old.owner() != null
              && (out.droppedTables.contains(old.owner())
                  || out.droppedColumns
                      .getOrDefault(old.owner(), Set.of())
                      .contains(old.ownerColumn())))) {
        return;
      }
      if (old.owner() == null && !isOn("sequence")) {
        left("sequence " + name.full());
        return;
      }
      change("sequence " + name.full() + ": only on the baseline", Locks.BRIEF, "drop");
      out.lateDrops.add("DROP SEQUENCE " + name.sql() + ";");
    });
  }

  private static TableName sequenceName(Sequence sequence) {
    return new TableName(sequence.schema(), sequence.name());
  }

  private static boolean isSameOwned(Sequence a, Sequence b) {
    return a.schema().equals(b.schema())
        && a.identity() == b.identity()
        && b.owner().equals(a.owner())
        && Objects.equals(a.ownerColumn(), b.ownerColumn());
  }

  private static String owner(Sequence sequence) {
    return sequence.owner() == null ? null : sequence.owner().full() + "." + sequence.ownerColumn();
  }

  private static ObjectKey key(Definition object) {
    return object.key();
  }
}
