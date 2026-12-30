package com.bakalis.pgscrape.schemadiff;

import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.selection.Selection;
import com.bakalis.pgscrape.snapshot.SqlText;
import com.bakalis.pgscrape.state.ObjectKey;
import com.bakalis.pgscrape.structure.ArchiveEntry;
import com.bakalis.pgscrape.structure.SecretRedactor;
import com.bakalis.pgscrape.structure.StructureExporter;
import com.bakalis.pgscrape.structure.StructureExporter.Part;
import com.bakalis.pgscrape.structure.StructureExporter.Structure;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * What pg_dump wrote for the objects that only the source has, that are made anew, or that get
 * another definition in place.
 *
 * @param early does not need any table that changes
 * @param late the rest of what comes before the rows
 * @param afterData constraints, indexes, triggers and the like
 * @param refresh fills the new materialized views
 * @param redacted names of objects whose passwords were replaced
 */
public record CreatedSql(
    String early,
    String late,
    String afterData,
    String refresh,
    String eventTriggers,
    List<String> redacted) {
  public static final CreatedSql NONE = new CreatedSql("", "", "", "", "", List.of());

  /** Entries of these types can be about a part of something else, without a name in the model. */
  private static final Set<String> PARTS =
      Set.of(
          "CHECK CONSTRAINT",
          "CONSTRAINT",
          "DEFAULT",
          "PUBLICATION TABLE",
          "PUBLICATION TABLES IN SCHEMA",
          "RULE");

  private static final Set<String> WITH_PARTS =
      Set.of(
          "DOMAIN", "FOREIGN TABLE", "MATERIALIZED VIEW", "PUBLICATION", "TABLE", "TYPE", "VIEW");

  public static CreatedSql of(
      StructureExporter exporter,
      Structure structure,
      Selection selection,
      SchemaChanges changes,
      int sourceVersion) {
    if (changes.created().isEmpty() && changes.replaced().isEmpty()) {
      return NONE;
    }
    var wanted = new HashSet<Integer>();
    var owners = new HashSet<Integer>();
    var waiting = new HashSet<Integer>();
    var early = new ArrayList<ArchiveEntry>();
    var late = new ArrayList<ArchiveEntry>();
    var after = new ArrayList<ArchiveEntry>();
    var triggers = new ArrayList<ArchiveEntry>();
    var replaced = new HashSet<Integer>();
    var publications = new HashSet<Integer>();
    var attached = new Attached(structure, selection, changes);
    var shells = shells(structure, selection, changes);
    // In the order of the archive, where an entry comes after what it depends on.
    for (Part part : Part.values()) {
      for (ArchiveEntry entry : structure.parts().getOrDefault(part, List.of())) {
        DbObject object = object(entry, selection);
        // The archive says that a sequence needs the table that owns it. Only an identity does.
        boolean free =
            object != null
                && object.kind() == Kind.SEQUENCE
                && ownerExists(object, selection, changes);
        boolean replaces = object != null && changes.replaced().contains(key(object, selection));
        boolean waits =
            !free
                && ((replaces && object.kind() == Kind.VIEW)
                    || entry.dependsOn().stream().anyMatch(waiting::contains)
                    || entry.type().equals("SEQUENCE OWNED BY")
                    || (object != null
                        && object.kind() == Kind.TABLE
                        && changes
                            .altered()
                            .contains(new TableName(object.schema(), object.name()))));
        if (waits) {
          waiting.add(entry.dumpId());
        }
        if (replaces) {
          // With what belongs to a view that pg_dump writes in two steps, but no comments or
          // grants.
          owners.add(entry.dumpId());
          replaced.add(entry.dumpId());
          (waits ? late : early).add(entry);
          continue;
        }
        if (!shells.contains(entry.dumpId())
            && !isWanted(entry, object, selection, changes, wanted, owners, publications)) {
          continue;
        }
        wanted.add(entry.dumpId());
        if (entry.type().equals("PUBLICATION")) {
          publications.add(entry.dumpId());
        }
        if (WITH_PARTS.contains(entry.type())) {
          owners.add(entry.dumpId());
        }
        if (attached.takes(entry)) {
          continue;
        }
        switch (part) {
          case PRE_DATA -> (waits ? late : early).add(entry);
          case POST_DATA -> after.add(entry);
          case EVENT_TRIGGERS -> triggers.add(entry);
        }
      }
    }
    late.addAll(attached.entries());
    var refresh = new StringBuilder();
    Stream.concat(early.stream(), late.stream())
        .filter(entry -> entry.type().equals("MATERIALIZED VIEW"))
        .map(entry -> object(entry, selection))
        // One that is empty on the source stays so.
        .filter(DbObject::flag)
        .forEach(view ->
            refresh.append(
                "REFRESH MATERIALIZED VIEW " + SqlText.name(view.schema(), view.name()) + ";\n"));
    var all = Stream.of(early, late, after, triggers).flatMap(List::stream).toList();
    return new CreatedSql(
        exporter.sql(structure, early, replaced, sourceVersion),
        exporter.sql(structure, late, replaced, sourceVersion),
        exporter.sql(structure, after, sourceVersion),
        refresh.toString(),
        exporter.sql(structure, triggers, sourceVersion),
        structure.redacted().isEmpty() ? List.of() : SecretRedactor.names(all));
  }

  /**
   * New partitions of tables that exist. PostgreSQL gives a partition its indexes when it is
   * attached, unless it has them already, so here they come first.
   */
  private static final class Attached {
    private final Set<Integer> tables = new HashSet<>();
    private final Set<Integer> moved = new HashSet<>();
    private final List<ArchiveEntry> indexes = new ArrayList<>();
    private final List<ArchiveEntry> attach = new ArrayList<>();

    Attached(Structure structure, Selection selection, SchemaChanges changes) {
      if (changes.attached().isEmpty()) {
        return;
      }
      var catalog = selection.catalog();
      for (ArchiveEntry entry : structure.parts().getOrDefault(Part.PRE_DATA, List.of())) {
        DbObject table = catalog.get(entry.object());
        for (DbObject at = table;
            entry.type().equals("TABLE") && at != null;
            at = catalog.get(catalog.partitionParent(at.id()))) {
          if (changes.attached().contains(new TableName(at.schema(), at.name()))) {
            tables.add(entry.dumpId());
          }
        }
      }
    }

    boolean takes(ArchiveEntry entry) {
      boolean ofTable = entry.dependsOn().stream().anyMatch(tables::contains);
      switch (entry.type()) {
        case "TABLE ATTACH" -> {
          if (ofTable) {
            attach.add(entry);
          }
          return ofTable;
        }
        case "CONSTRAINT", "INDEX" -> {
          if (ofTable) {
            indexes.add(entry);
            moved.add(entry.dumpId());
          }
          return ofTable;
        }
        case "INDEX ATTACH" -> {
          boolean inside = moved.containsAll(entry.dependsOn());
          if (inside) {
            indexes.add(entry);
          }
          return inside;
        }
        default -> {
          return false;
        }
      }
    }

    List<ArchiveEntry> entries() {
      return Stream.concat(indexes.stream(), attach.stream()).toList();
    }
  }

  /** The placeholders of new base types, which their functions need. */
  private static Set<Integer> shells(
      Structure structure, Selection selection, SchemaChanges changes) {
    var entries = structure.parts().getOrDefault(Part.PRE_DATA, List.of());
    var needed = new HashSet<Integer>();
    for (ArchiveEntry entry : entries) {
      DbObject object = object(entry, selection);
      if (object != null && changes.created().contains(key(object, selection))) {
        needed.addAll(entry.dependsOn());
      }
    }
    var shells = new HashSet<Integer>();
    entries.stream()
        .filter(entry -> entry.type().equals("SHELL TYPE") && needed.contains(entry.dumpId()))
        .forEach(entry -> shells.add(entry.dumpId()));
    return shells;
  }

  private static boolean isWanted(
      ArchiveEntry entry,
      DbObject object,
      Selection selection,
      SchemaChanges changes,
      Set<Integer> wanted,
      Set<Integer> owners,
      Set<Integer> publications) {
    if (object != null) {
      return changes.created().contains(key(object, selection));
    }
    if (entry.type().startsWith("PUBLICATION TABLE")) {
      // A publication that exists gets its new members from ObjectDiff.
      return entry.dependsOn().stream().anyMatch(publications::contains);
    }
    // The rest are comments, grants and other things that go with one entry.
    return entry.dependsOn().stream()
        .anyMatch(PARTS.contains(entry.type()) ? owners::contains : wanted::contains);
  }

  private static boolean ownerExists(
      DbObject sequence, Selection selection, SchemaChanges changes) {
    DbObject owner = sequence.parent() == null ? null : selection.catalog().get(sequence.parent());
    return owner == null || !changes.created().contains(key(owner, selection));
  }

  private static DbObject object(ArchiveEntry entry, Selection selection) {
    if (entry.isUserMapping()) {
      return selection.objects(Kind.USER_MAPPING).stream()
          .filter(mapping -> entry.isUserMapping(mapping.name()))
          .findFirst()
          .orElse(null);
    }
    return selection.catalog().get(entry.object());
  }

  /** As {@link SchemaDiff} makes them from the model. */
  private static ObjectKey key(DbObject object, Selection selection) {
    return ObjectKey.of(object, selection.catalog());
  }
}
