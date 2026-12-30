package com.bakalis.pgscrape.catalog;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** The objects of a database and what each one needs to exist. */
public final class Catalog {
  /** One row of pg_depend: {@code object} needs {@code needs}. */
  record Dependency(ObjectId object, ObjectId needs, char type) {}

  /** Table facts that are not objects of their own. */
  public record TableFacts(
      long estimatedRows, boolean rowSecurity, int comments, boolean grants, String tablespace) {}

  /**
   * One object that needs another.
   *
   * @param attached true if it goes when the other is dropped, such as a trigger with its table
   */
  public record Use(DbObject user, DbObject needs, boolean attached) {}

  /** A view or materialized view that reads columns of a relation. */
  public record Read(ObjectId view, ObjectId relation, List<String> columns) {}

  private final Map<ObjectId, DbObject> objects;
  private final Map<ObjectId, List<ObjectId>> needs = new HashMap<>();
  private final Map<ObjectId, List<ObjectId>> parts = new HashMap<>();
  private final Map<ObjectId, ObjectId> extensionOf = new HashMap<>();
  private final Map<ObjectId, List<Dependency>> dependencies = new HashMap<>();
  private final Map<ObjectId, List<ObjectId>> partitions;
  private final Map<ObjectId, ObjectId> partitionParents = new HashMap<>();
  private final Map<ObjectId, TableFacts> facts;
  private final List<Read> reads;
  private final Set<String> schemas;
  private final List<String> unknown;
  private final int databaseSettings;

  Catalog(
      Map<ObjectId, DbObject> objects,
      List<Dependency> dependencies,
      Set<ObjectId> foreignKeys,
      Set<ObjectId> sequences,
      Map<ObjectId, List<ObjectId>> partitions,
      Map<ObjectId, TableFacts> facts,
      List<Read> reads,
      Set<String> schemas,
      List<String> unknown,
      int databaseSettings) {
    this.objects = objects;
    this.partitions = partitions;
    partitions.forEach(
        (parent, children) -> children.forEach(child -> partitionParents.put(child, parent)));
    this.facts = facts;
    this.reads = reads;
    this.schemas = schemas;
    this.unknown = unknown;
    this.databaseSettings = databaseSettings;
    for (Dependency d : dependencies) {
      this.dependencies.computeIfAbsent(d.object(), key -> new ArrayList<>()).add(d);
      if (d.type() == 'e') {
        extensionOf.put(d.object(), d.needs());
        continue;
      }
      // A sequence without its table is fine: only the ownership is lost.
      if (!sequences.contains(d.object()) || d.needs().catalog() != ObjectId.CLASS) {
        needs.computeIfAbsent(d.object(), key -> new ArrayList<>()).add(d.needs());
      }
      if (isPart(d, foreignKeys, sequences)) {
        parts.computeIfAbsent(d.needs(), key -> new ArrayList<>()).add(d.object());
      }
    }
  }

  /** True if pg_dump writes the object as part of the other, or it makes no sense without it. */
  private static boolean isPart(Dependency d, Set<ObjectId> foreignKeys, Set<ObjectId> sequences) {
    if (foreignKeys.contains(d.object())) {
      return false;
    }
    if (d.type() == 'i') {
      return true;
    }
    long catalog = d.object().catalog();
    return switch (d.type()) {
      case 'a' ->
          catalog == ObjectId.ATTRDEF
              || catalog == ObjectId.CONSTRAINT
              || catalog == ObjectId.AMOP
              || catalog == ObjectId.AMPROC
              || sequences.contains(d.object());
      // The constraints of a partition, which come from its parent's.
      case 'S' -> catalog == ObjectId.CONSTRAINT;
      default -> false;
    };
  }

  /** The object with everything it needs, and everything those need. */
  public Set<ObjectId> closure(Collection<ObjectId> start) {
    var found = new LinkedHashSet<ObjectId>();
    var open = new ArrayDeque<>(start);
    while (!open.isEmpty()) {
      ObjectId id = open.pop();
      // CREATE EXTENSION creates its members.
      id = extensionOf.getOrDefault(id, id);
      if (id.isBuiltIn() || !found.add(id)) {
        continue;
      }
      open.addAll(needs.getOrDefault(id, List.of()));
      if (id.catalog() != ObjectId.EXTENSION && id.catalog() != ObjectId.NAMESPACE) {
        open.addAll(parts.getOrDefault(id, List.of()));
      }
    }
    return found;
  }

  /**
   * The object with a name of its own that this one is a part of, such as the table of a default. A
   * member of an extension belongs to that. Null for what comes with PostgreSQL.
   */
  public DbObject ownerOf(ObjectId id) {
    ObjectId at = id;
    // The deepest are an array of a row type, and an index of a constraint.
    for (int i = 0; i < 6 && at != null; i++) {
      if (objects.containsKey(at)) {
        return objects.get(at);
      }
      at = extensionOf.containsKey(at) ? extensionOf.get(at) : partOf(at);
    }
    return null;
  }

  private ObjectId partOf(ObjectId part) {
    var of = dependencies.getOrDefault(part, List.of());
    long catalog = part.catalog();
    if (catalog == ObjectId.PUBLICATION_REL || catalog == ObjectId.PUBLICATION_NAMESPACE) {
      return first(of, d -> d.needs().catalog() == ObjectId.PUBLICATION);
    }
    if (catalog == ObjectId.AMOP || catalog == ObjectId.AMPROC) {
      return first(
          of,
          d -> d.needs().catalog() == ObjectId.OPCLASS || d.needs().catalog() == ObjectId.OPFAMILY);
    }
    ObjectId inside = first(of, d -> d.type() == 'i');
    return inside != null ? inside : first(of, d -> d.type() == 'a');
  }

  private static ObjectId first(List<Dependency> of, java.util.function.Predicate<Dependency> is) {
    return of.stream().filter(is).map(Dependency::needs).findFirst().orElse(null);
  }

  /** What needs what, between objects with a name of their own. */
  public List<Use> uses() {
    // The same two can depend on each other in several ways; the strictest counts.
    var attached = new LinkedHashMap<List<DbObject>, Boolean>();
    dependencies.values().stream()
        .flatMap(List::stream)
        .filter(d -> d.type() == 'n' || d.type() == 'a' || d.type() == 'i')
        .forEach(d -> {
          DbObject user = ownerOf(d.object());
          DbObject needs = ownerOf(d.needs());
          if (user != null && needs != null && !user.equals(needs)) {
            attached.merge(List.of(user, needs), d.type() != 'n', Boolean::logicalAnd);
          }
        });
    return attached.entrySet().stream()
        .map(use -> new Use(use.getKey().getFirst(), use.getKey().getLast(), use.getValue()))
        .sorted(
            Comparator.comparing(Use::needs, DbObject.ORDER)
                .thenComparing(Use::user, DbObject.ORDER))
        .toList();
  }

  /** The tables and schemas a publication lists, by the id of the entry in the list. */
  public Map<ObjectId, ObjectId> publicationMembers(ObjectId publication) {
    var members = new TreeMap<ObjectId, ObjectId>();
    needs.forEach((entry, needed) -> {
      boolean isEntry =
          entry.catalog() == ObjectId.PUBLICATION_REL
              || entry.catalog() == ObjectId.PUBLICATION_NAMESPACE;
      if (isEntry && needed.contains(publication)) {
        needed.stream()
            .filter(id -> !id.equals(publication))
            .filter(id -> id.catalog() == ObjectId.CLASS || id.catalog() == ObjectId.NAMESPACE)
            .findFirst()
            .ifPresent(id -> members.put(entry, id));
      }
    });
    return members;
  }

  public DbObject table(String schema, String name) {
    return objects.values().stream()
        .filter(o -> o.kind() == Kind.TABLE && o.schema().equals(schema) && o.name().equals(name))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("no table " + schema + "." + name));
  }

  public DbObject get(ObjectId id) {
    return objects.get(id);
  }

  public List<DbObject> objects() {
    return objects.values().stream().sorted(DbObject.ORDER).toList();
  }

  /** The partitions directly below a table. */
  public List<ObjectId> partitionsOf(ObjectId table) {
    return partitions.getOrDefault(table, List.of());
  }

  /** Null if the table is not a partition. */
  public ObjectId partitionParent(ObjectId table) {
    return partitionParents.get(table);
  }

  /** The table with all partitions below it. */
  public List<ObjectId> withPartitions(ObjectId table) {
    var found = new ArrayList<>(List.of(table));
    for (int i = 0; i < found.size(); i++) {
      found.addAll(partitionsOf(found.get(i)));
    }
    return found;
  }

  public TableFacts facts(ObjectId relation) {
    return facts.getOrDefault(relation, new TableFacts(-1, false, 0, false, null));
  }

  /** Every view that reads one of these relations, directly or through other views. */
  public Set<ObjectId> viewsReading(Collection<ObjectId> relations) {
    var found = new TreeSet<ObjectId>();
    var open = new ArrayDeque<>(relations);
    while (!open.isEmpty()) {
      ObjectId relation = open.pop();
      for (Read read : reads) {
        if (read.relation().equals(relation) && found.add(read.view())) {
          open.add(read.view());
        }
      }
    }
    return found;
  }

  public List<Read> reads() {
    return reads;
  }

  public Set<String> schemas() {
    return schemas;
  }

  /** Relations of a kind this version of pgscrape does not know. */
  public List<String> unknown() {
    return unknown;
  }

  public int databaseSettings() {
    return databaseSettings;
  }
}
