package com.bakalis.pgscrape.cli;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.catalog.CatalogReader;
import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.data.Relations;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.data.RowReader;
import com.bakalis.pgscrape.schemadiff.CreatedSql;
import com.bakalis.pgscrape.schemadiff.Renames;
import com.bakalis.pgscrape.schemadiff.SchemaChanges;
import com.bakalis.pgscrape.schemadiff.SchemaDiff;
import com.bakalis.pgscrape.script.Extras;
import com.bakalis.pgscrape.selection.Selection;
import com.bakalis.pgscrape.selection.Selector;
import com.bakalis.pgscrape.snapshot.Login;
import com.bakalis.pgscrape.snapshot.Snapshot;
import com.bakalis.pgscrape.state.CatalogModel;
import com.bakalis.pgscrape.state.CatalogModelReader;
import com.bakalis.pgscrape.state.ObjectKey;
import com.bakalis.pgscrape.structure.PgTools;
import com.bakalis.pgscrape.structure.StructureExporter;
import com.bakalis.pgscrape.structure.StructureExporter.Structure;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** What a job selects in one database, as one snapshot sees it. */
final class LiveState implements AutoCloseable {
  private static final int ATTEMPTS = 3;

  final Snapshot snapshot;
  final Selection selection;

  /** 0 if pg_dump was not needed. */
  final int pgDump;

  final Structure structure;
  private final StructureExporter exporter;

  /** Only for the baseline: the names it has that the source has no more. */
  final Renames renames;

  final CatalogModel model;
  final Relations relations;
  final RowReader rows;
  private final Login login;

  /** Only for the source: the baseline has the other names already. */
  private final Map<String, String> roleMappings;

  private final Set<ObjectKey> keys = new HashSet<>();
  private final String before;
  private List<RowReader.Large> above = List.of();

  /**
   * @param baseline true for the side that is changed, where objects can be missing
   */
  static LiveState open(
      Login login, JobConfig config, Environment environment, LargeTables large, boolean baseline) {
    return open(login, config, environment, large, baseline, null);
  }

  /** The side that is changed, with everything that the source has. */
  static LiveState baseline(
      Login login, JobConfig config, Environment environment, LargeTables large, LiveState source) {
    return open(login, config, environment, large, true, source);
  }

  private static LiveState open(
      Login login,
      JobConfig config,
      Environment environment,
      LargeTables large,
      boolean baseline,
      LiveState source) {
    var snapshot = Snapshot.open(login, baseline ? Map.of() : config.roleMappings());
    try {
      return new LiveState(snapshot, login, config, environment, large, baseline, source);
    } catch (RuntimeException e) {
      snapshot.close();
      throw e;
    }
  }

  private LiveState(
      Snapshot snapshot,
      Login login,
      JobConfig config,
      Environment environment,
      LargeTables large,
      boolean baseline,
      LiveState source) {
    this.snapshot = snapshot;
    this.login = login;
    this.roleMappings = baseline ? Map.of() : config.roleMappings();
    checkRoles();
    var tools = new PgTools(environment.processes(), environment.variables());
    pgDump = config.select().structure() ? tools.checkVersion(snapshot.majorVersion()) : 0;
    var catalog = CatalogReader.read(snapshot);
    var names =
        catalog.objects().stream()
            .filter(object -> object.kind() == Kind.TABLE)
            .map(LiveState::name)
            .collect(Collectors.toSet());
    renames = new Renames(config, table -> baseline && names.contains(table));
    selection =
        baseline
            ? Selector.selectBaseline(
                catalog,
                renames.before(config),
                object -> source != null && source.keys.contains(ObjectKey.of(object, catalog)))
            : Selector.select(catalog, config);
    selection.objects().forEach(object -> keys.add(ObjectKey.of(object, catalog)));
    if (!baseline) {
      // Before pg_dump, which can take a while.
      above = new RowReader(snapshot, selection, config).aboveLimit();
      large.check(login, above);
    }
    before = CatalogReader.fingerprint(snapshot, selection.kept());
    exporter = new StructureExporter(tools, config.include(), roleMappings);
    structure =
        config.select().structure()
            ? exporter.export(snapshot, selection, baseline)
            : Structure.none();
    model = CatalogModelReader.read(snapshot, selection, config.include());
    if (baseline) {
      renames.readColumns(model);
    }
    var wholes = new HashMap<TableName, TableName>();
    for (var id : selection.data()) {
      wholes.put(name(selection.catalog().get(id)), name(selection.whole(id)));
    }
    relations = Relations.read(snapshot, table -> wholes.getOrDefault(table, table));
    rows = new RowReader(snapshot, selection, renames.before(config));
    if (baseline) {
      // Only now are renamed columns known, which a filter can use.
      above = rows.aboveLimit();
      large.check(login, above);
    }
  }

  SchemaDiff.Side side() {
    return new SchemaDiff.Side(model, structure.definitions());
  }

  CreatedSql created(SchemaChanges changes) {
    return CreatedSql.of(exporter, structure, selection, changes, snapshot.majorVersion());
  }

  /** What somebody allowed to be read all the same. */
  Set<String> aboveLimit() {
    return above.stream().map(RowReader.Large::table).collect(Collectors.toSet());
  }

  /** All roles of the server. */
  Set<String> roles() {
    return Set.copyOf(snapshot.query("SELECT rolname FROM pg_roles", row -> row.getString(1)));
  }

  /** A misspelled name would leave the real one as it is. */
  private void checkRoles() {
    var unknown = new TreeSet<>(roleMappings.keySet());
    if (!unknown.isEmpty()) {
      unknown.removeAll(roles());
    }
    if (!unknown.isEmpty()) {
      throw new PgscrapeException(
          "role_mappings: not a role on the source: " + String.join(", ", unknown), 2, null);
    }
  }

  List<Extras.Role> roles(JobConfig config, Set<String> names) {
    return config.include().isOn("roles") && !names.isEmpty()
        ? Extras.read(snapshot, selection, config.include()).roles().stream()
            .filter(role -> names.contains(role.name()))
            .toList()
        : List.of();
  }

  Set<TableName> dataTables() {
    return selection.data().stream()
        .map(id -> name(selection.catalog().get(id)))
        .collect(Collectors.toSet());
  }

  /** What a target has that was made from this one. */
  Relations copiedRelations(JobConfig config) {
    var tables =
        selection.objects(Kind.TABLE).stream()
            .flatMap(table -> List.of(name(table), whole(table)).stream())
            .collect(Collectors.toSet());
    return relations.copied(
        config.include().isOn("foreign_keys"), config.include().isOn("indexes"), tables);
  }

  private TableName whole(DbObject table) {
    return selection.data().contains(table.id()) ? name(selection.whole(table.id())) : name(table);
  }

  private static TableName name(DbObject table) {
    return new TableName(table.schema(), table.name());
  }

  /**
   * True if the structure changed since the snapshot, or a table was truncated. Neither pg_dump nor
   * the functions that write definitions look at the snapshot for everything. Ask after reading.
   */
  boolean hasChanged() {
    try (var later = Snapshot.open(login, roleMappings)) {
      return !CatalogReader.fingerprint(later, selection.kept()).equals(before);
    }
  }

  /**
   * @param attempt returns null if a structure changed meanwhile
   * @param confirm throws if the tables may not be read
   */
  static <T> T untilStable(Supplier<T> attempt, Consumer<LargeTables.Found> confirm) {
    int changed = 0;
    while (changed < ATTEMPTS) {
      try {
        T result = attempt.get();
        if (result != null) {
          return result;
        }
        changed++;
      } catch (LargeTables.Found found) {
        // Each is confirmed once, or the run ends.
        confirm.accept(found);
      }
    }
    throw new PgscrapeException(
        "The structure of the database keeps changing. Try again when that has finished.");
  }

  @Override
  public void close() {
    snapshot.close();
  }
}
