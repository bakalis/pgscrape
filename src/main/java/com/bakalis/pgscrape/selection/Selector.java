package com.bakalis.pgscrape.selection;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.catalog.Catalog;
import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.catalog.ObjectId;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.config.JobConfig.OutsideForeignKeys;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/** Decides what to copy: the matched tables, the kinds that are on, and what those need. */
public final class Selector {
  private final Catalog catalog;
  private final JobConfig config;
  private final Set<String> schemas = new TreeSet<>();

  /** What an exclusion matches is left out, whatever else asks for it. */
  private final Set<ObjectId> excluded = new HashSet<>();

  /** Those that would have been selected. */
  private final Set<ObjectId> leftOut = new HashSet<>();

  private final Set<ObjectId> withoutRows = new HashSet<>();
  private final Set<ObjectId> tables = new TreeSet<>();
  private final Set<ObjectId> data = new TreeSet<>();
  private final Set<ObjectId> addedByForeignKey = new TreeSet<>();
  private final Set<ObjectId> kept = new LinkedHashSet<>();
  private final Map<ObjectId, String> reasons = new TreeMap<>();
  private boolean lenient;
  private Predicate<DbObject> onSource = object -> false;
  private Set<ObjectId> relatedViews = Set.of();
  private final List<String> warnings = new ArrayList<>();

  private Selector(Catalog catalog, JobConfig config) {
    this.catalog = catalog;
    this.config = config;
  }

  /** What the patterns match, before looking at anything related. */
  public record Matched(Set<String> schemas, Set<ObjectId> tables) {}

  public static Matched match(Catalog catalog, JobConfig config) {
    var selector = new Selector(catalog, config);
    selector.matchTables();
    return new Matched(selector.schemas, selector.tables);
  }

  public static Selection select(Catalog catalog, JobConfig config) {
    return new Selector(catalog, config).select();
  }

  /**
   * For the database that is compared: what is missing there is a difference, not a mistake.
   *
   * @param onSource true for what the source copies; it counts here as well, needed or not
   */
  public static Selection selectBaseline(
      Catalog catalog, JobConfig config, Predicate<DbObject> onSource) {
    var selector = new Selector(catalog, config);
    selector.onSource = onSource;
    selector.lenient = true;
    return selector.select();
  }

  private Selection select() {
    matchTables();
    checkNamedTables();
    matchDataTables();
    keep(
        catalog.objects().stream()
            .filter(object -> object.kind() == Kind.SCHEMA && schemas.contains(object.name()))
            .map(DbObject::id)
            .toList(),
        null);
    keep(tables, null);
    int before;
    do {
      before = kept.size();
      addForeignKeyTargets();
      relatedViews = catalog.viewsReading(tables);
      for (DbObject object : catalog.objects()) {
        if (!kept.contains(object.id()) && isCompared(object) && isRelated(object)) {
          addIfComplete(object);
        }
      }
    } while (kept.size() > before);
    addForeignKeyData();
    addPublicationMembers();
    var omitted = findOmitted();
    addWarnings();
    return new Selection(catalog, tables, data, kept, reasons, omitted, warnings);
  }

  private void matchTables() {
    var select = config.select();
    var problems = new ArrayList<String>();
    for (String text : select.schemas()) {
      var pattern = NamePattern.of(text);
      var found = catalog.schemas().stream().filter(pattern::matches).toList();
      if (found.isEmpty()) {
        problems.add("select.schemas: nothing matches '" + text + "'");
      }
      found.stream().filter(name -> !isExcludedSchema(name)).forEach(schemas::add);
    }
    var all = catalog.objects().stream().filter(object -> object.kind() == Kind.TABLE).toList();
    for (String text : select.excludeSchemas()) {
      // Not an error: the schema can be one that only the other database has.
      if (catalog.schemas().stream().noneMatch(NamePattern.of(text)::matches)) {
        warnings.add("select.exclude_schemas: nothing matches '" + text + "'.");
      }
    }
    excluded.addAll(matching(all, "select.exclude_tables", select.excludeTables(), problems));
    all.stream()
        .filter(table -> isExcludedSchema(table.schema()))
        .forEach(table -> excluded.add(table.id()));
    all.stream()
        .filter(table -> schemas.contains(table.schema()))
        .forEach(table -> tables.add(table.id()));
    for (String text : select.tables()) {
      var pattern = NamePattern.of(text);
      var found = all.stream().filter(table -> pattern.matches(table.fullName())).toList();
      if (found.isEmpty()) {
        problems.add("select.tables: no table matches '" + text + "'");
      }
      found.forEach(table -> tables.add(table.id()));
    }
    tables.stream().filter(excluded::contains).forEach(leftOut::add);
    tables.removeAll(excluded);
    var open = new ArrayDeque<>(tables);
    while (!open.isEmpty()) {
      for (ObjectId partition : catalog.partitionsOf(open.pop())) {
        // A foreign table can be a partition too; it is copied under its own setting.
        if (catalog.get(partition) != null && catalog.get(partition).kind() == Kind.TABLE) {
          if (excluded.contains(partition)) {
            leftOut.add(partition);
          } else if (tables.add(partition)) {
            open.add(partition);
          }
        }
      }
    }
    fail(problems);
  }

  private static Set<ObjectId> matching(
      List<DbObject> all, String setting, List<String> patterns, List<String> problems) {
    var matched = new HashSet<ObjectId>();
    for (String text : patterns) {
      var pattern = NamePattern.of(text);
      var found = all.stream().filter(table -> pattern.matches(table.fullName())).toList();
      if (found.isEmpty()) {
        problems.add(setting + ": nothing matches '" + text + "'");
      }
      found.forEach(table -> matched.add(table.id()));
    }
    return matched;
  }

  private void checkNamedTables() {
    var names = tables.stream().map(id -> catalog.get(id).fullName()).collect(Collectors.toSet());
    var problems = new ArrayList<String>();
    for (String text : config.data().tables()) {
      if (names.stream().noneMatch(NamePattern.of(text)::matches)) {
        problems.add("data.tables: no selected table matches '" + text + "'");
      }
    }
    for (String name : config.tableSettings().keySet()) {
      if (!names.contains(name)) {
        problems.add("tables: '" + name + "' is not a selected table");
      }
    }
    fail(problems);
  }

  private void matchDataTables() {
    var all = catalog.objects().stream().filter(object -> object.kind() == Kind.TABLE).toList();
    var problems = new ArrayList<String>();
    matching(all, "data.exclude_tables", config.data().excludeTables(), problems)
        .forEach(table -> withoutRows.addAll(catalog.withPartitions(table)));
    fail(problems);
    var patterns = config.data().tables().stream().map(NamePattern::of).toList();
    for (ObjectId id : List.copyOf(tables)) {
      if (!withoutRows.contains(id)
          && patterns.stream().anyMatch(p -> p.matches(catalog.get(id).fullName()))) {
        addData(id);
      }
    }
  }

  private void addData(ObjectId table) {
    for (ObjectId id : catalog.withPartitions(table)) {
      DbObject part = catalog.get(id);
      if (part != null
          && part.kind() == Kind.TABLE
          && !excluded.contains(id)
          && !withoutRows.contains(id)) {
        data.add(id);
      } else if (part != null) {
        warnings.add("The rows of partition " + part.fullName() + " are not copied.");
      }
    }
  }

  private void fail(List<String> problems) {
    if (!lenient && !problems.isEmpty()) {
      throw new PgscrapeException(String.join("\n", problems), 2, null);
    }
  }

  /** Adds objects with everything they need. The reason is for those nobody asked for. */
  private void keep(Collection<ObjectId> start, String reason) {
    for (ObjectId id : catalog.closure(start)) {
      if (!kept.add(id) || catalog.get(id) == null) {
        continue;
      }
      if (reason != null) {
        reasons.put(id, reason);
      } else if (!start.contains(id) && catalog.get(id).kind() != Kind.SCHEMA) {
        reasons.put(id, "needed by a copied object");
      }
    }
  }

  private boolean isCompared(DbObject object) {
    return isWanted(object)
        || (object.parent() == null && object.kind().setting() != null && onSource.test(object));
  }

  private boolean isWanted(DbObject object) {
    return object.kind().setting() != null && config.include().isOn(object.kind().setting());
  }

  /** True if the object concerns the selection, whether or not its setting is on. */
  private boolean isRelated(DbObject object) {
    return switch (object.kind()) {
      case TABLE, SCHEMA -> false;
      case VIEW, MATERIALIZED_VIEW ->
          schemas.contains(object.schema())
              || (!isExcludedSchema(object.schema()) && relatedViews.contains(object.id()));
      case PUBLICATION -> object.flag() || !membersOf(object).isEmpty();
      case DEFAULT_PRIVILEGES -> object.schema() == null || schemas.contains(object.schema());
      case SEQUENCE -> !object.flag() && schemas.contains(object.schema());
      default ->
          switch (object.kind().scope()) {
            case RELATION -> kept.contains(object.parent());
            case SCHEMA -> schemas.contains(object.schema());
            case DATABASE -> true;
          };
    };
  }

  private boolean isExcludedSchema(String schema) {
    return config.select().excludeSchemas().stream()
        .map(NamePattern::of)
        .anyMatch(pattern -> pattern.matches(schema));
  }

  private void addIfComplete(DbObject object) {
    List<DbObject> missing = missingTables(object);
    boolean expand =
        config.include().expandViews()
            && (object.kind() == Kind.VIEW || object.kind() == Kind.MATERIALIZED_VIEW)
            && missing.stream().allMatch(t -> t.kind() == Kind.TABLE && !excluded.contains(t.id()));
    if (expand) {
      missing.forEach(
          table -> keep(List.of(table.id()), "structure only, for view " + object.fullName()));
    } else if (!missing.isEmpty()) {
      return;
    }
    keep(List.of(object.id()), null);
  }

  /** Tables the object needs that are not copied. */
  private List<DbObject> missingTables(DbObject object) {
    return catalog.closure(List.of(object.id())).stream()
        .filter(id -> !kept.contains(id) && !id.equals(object.id()))
        .map(catalog::get)
        .filter(needed -> needed != null && needed.kind().isTable())
        .sorted(DbObject.ORDER)
        .toList();
  }

  private void addForeignKeyTargets() {
    if (!config.include().isOn("foreign_keys")
        || config.include().outsideForeignKeys() == OutsideForeignKeys.OMIT) {
      return;
    }
    var outside = new TreeMap<String, DbObject>();
    for (DbObject object : catalog.objects()) {
      if (object.kind() == Kind.FOREIGN_KEY
          && tables.contains(object.parent())
          && !kept.contains(object.target())
          && catalog.get(object.target()) != null) {
        outside.put(catalog.get(object.target()).fullName(), object);
      }
    }
    if (outside.isEmpty()) {
      return;
    }
    if (config.include().outsideForeignKeys() == OutsideForeignKeys.ERROR) {
      if (lenient) {
        return;
      }
      throw new PgscrapeException(
          "Foreign keys refer to tables that are not selected. Add them under select.tables: "
              + String.join(", ", outside.keySet()));
    }
    for (DbObject foreignKey : outside.values()) {
      if (!excluded.contains(foreignKey.target())) {
        tables.add(foreignKey.target());
        addedByForeignKey.add(foreignKey.target());
        keep(List.of(foreignKey.target()), "for foreign key " + describe(foreignKey));
      }
    }
  }

  /** A table added for a foreign key brings its rows if a table with rows refers to it. */
  private void addForeignKeyData() {
    int before;
    do {
      before = data.size();
      for (DbObject key : catalog.objects()) {
        if (key.kind() == Kind.FOREIGN_KEY
            && data.contains(key.parent())
            && addedByForeignKey.contains(key.target())
            && !withoutRows.contains(key.target())
            && !data.contains(key.target())) {
          addData(key.target());
        }
      }
    } while (data.size() > before);
  }

  private String describe(DbObject attached) {
    return attached.name() + " of " + catalog.get(attached.parent()).fullName();
  }

  private List<ObjectId> membersOf(DbObject publication) {
    return catalog.publicationMembers(publication.id()).entrySet().stream()
        .filter(member ->
            kept.contains(member.getValue())
                && (member.getValue().catalog() != ObjectId.NAMESPACE
                    || schemas.contains(catalog.get(member.getValue()).name())))
        .map(Map.Entry::getKey)
        .toList();
  }

  private void addPublicationMembers() {
    for (DbObject publication : catalog.objects()) {
      if (publication.kind() != Kind.PUBLICATION || !kept.contains(publication.id())) {
        continue;
      }
      if (publication.flag()) {
        warnings.add(
            "Publication "
                + publication.name()
                + " covers all tables, also those the target already has.");
      }
      var members = membersOf(publication);
      kept.addAll(members);
      int left = catalog.publicationMembers(publication.id()).size() - members.size();
      if (left > 0) {
        warnings.add(
            "Publication "
                + publication.name()
                + ": "
                + left
                + " tables or schemas that are not selected were left out.");
      }
    }
  }

  private List<Selection.Omitted> findOmitted() {
    var omitted = new ArrayList<Selection.Omitted>();
    for (DbObject object : catalog.objects()) {
      if (kept.contains(object.id())) {
        continue;
      }
      if (object.kind() == Kind.TABLE) {
        if (leftOut.contains(object.id())) {
          omitted.add(new Selection.Omitted(object, "excluded"));
        }
      } else if (object.kind() == Kind.FOREIGN_KEY
          && !kept.contains(object.parent())
          && kept.contains(object.target())
          && catalog.get(object.parent()) != null) {
        String table = catalog.get(object.parent()).fullName();
        omitted.add(new Selection.Omitted(object, "belongs to " + table + ", not selected"));
      } else if (isRelated(object)) {
        String needed =
            missingTables(object).stream()
                .map(DbObject::fullName)
                .collect(Collectors.joining(", "));
        omitted.add(
            new Selection.Omitted(
                object,
                !isWanted(object)
                    ? "setting " + object.kind().setting() + " is off"
                    : "needs " + needed + ", not selected"));
      }
    }
    return omitted;
  }

  private void addWarnings() {
    for (ObjectId id : kept) {
      if (excluded.contains(id)) {
        warnings.add(
            "Table "
                + catalog.get(id).fullName()
                + " is excluded, but a selected table is built on it. It is copied without rows.");
      }
    }
    if (!config.include().isOn("policies")) {
      for (ObjectId id : kept) {
        if (catalog.get(id) != null && catalog.facts(id).rowSecurity()) {
          warnings.add(
              "Table "
                  + catalog.get(id).fullName()
                  + " has row-level security on the source. The copy has none, because"
                  + " include.policies is off.");
        }
      }
    }
    var unchecked =
        kept.stream()
            .map(catalog::get)
            .filter(object -> object != null && object.kind() == Kind.FUNCTION && object.flag())
            .map(DbObject::fullName)
            .sorted()
            .toList();
    if (!unchecked.isEmpty()) {
      warnings.add(
          "Not checked for tables they use, because PostgreSQL does not record it: "
              + String.join(", ", unchecked)
              + ".");
    }
    for (ObjectId id : tables) {
      String name = catalog.facts(id).tablespace();
      if (name != null && !config.include().isOn("tablespaces")) {
        warnings.add(
            "Table " + catalog.get(id).fullName() + " is not placed in tablespace " + name + ".");
      }
    }
    if (catalog.databaseSettings() > 0 && !config.include().isOn("database_settings")) {
      warnings.add(
          catalog.databaseSettings()
              + " database settings were not copied: include.database_settings is off.");
    }
    warnings.sort(null);
  }
}
