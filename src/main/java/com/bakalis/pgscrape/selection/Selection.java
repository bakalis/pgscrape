package com.bakalis.pgscrape.selection;

import com.bakalis.pgscrape.catalog.Catalog;
import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.catalog.ObjectId;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What one run copies.
 *
 * @param tables those the patterns match, with their partitions
 * @param data tables whose rows are copied; for a partitioned one, its partitions as well
 * @param kept every object to copy, including parts such as defaults and constraints
 * @param reasons why an object is copied that no pattern or setting asked for
 * @param omitted what was found but is not copied, with the reason
 */
public record Selection(
    Catalog catalog,
    Set<ObjectId> tables,
    Set<ObjectId> data,
    Set<ObjectId> kept,
    Map<ObjectId, String> reasons,
    List<Omitted> omitted,
    List<String> warnings) {

  public record Omitted(DbObject object, String reason) {}

  /** The copied objects that have a name of their own, in a fixed order. */
  public List<DbObject> objects() {
    return kept.stream()
        .map(catalog::get)
        .filter(object -> object != null)
        .sorted(DbObject.ORDER)
        .toList();
  }

  public List<DbObject> objects(Kind kind) {
    return objects().stream().filter(object -> object.kind() == kind).toList();
  }

  /** The data table that this one is a partition of, at the top; itself if it is no partition. */
  public DbObject whole(ObjectId table) {
    ObjectId at = table;
    while (catalog.partitionParent(at) != null && data.contains(catalog.partitionParent(at))) {
      at = catalog.partitionParent(at);
    }
    return catalog.get(at);
  }

  /** pg_dump leaves these out when it is limited to schemas. */
  public boolean needsWholeDatabase() {
    return objects().stream()
        .anyMatch(object ->
            object.kind() == Kind.CAST
                || (object.kind().scope() == Kind.Scope.DATABASE
                    && object.kind() != Kind.SCHEMA
                    && object.kind() != Kind.EXTENSION));
  }
}
