package com.bakalis.pgscrape.catalog;

import java.util.Comparator;

/**
 * One object of the source database.
 *
 * @param schema null if it does not belong to one
 * @param name without the schema; for a function, with its argument types
 * @param parent the table or view it belongs to, or null; for a sequence, the table that owns it
 * @param target for a foreign key, the referenced table; otherwise null
 * @param detail one line about it for `inspect`
 * @param flag depends on the kind, see {@link CatalogReader}
 */
public record DbObject(
    ObjectId id,
    Kind kind,
    String schema,
    String name,
    ObjectId parent,
    ObjectId target,
    String detail,
    boolean flag) {
  public static final Comparator<DbObject> ORDER =
      Comparator.comparing(DbObject::kind)
          .thenComparing(object -> object.schema == null ? "" : object.schema)
          .thenComparing(DbObject::name)
          .thenComparing(DbObject::id);

  /** The kind in words. Objects of text search can share a name, so theirs says which one it is. */
  public String label() {
    return kind == Kind.TEXT_SEARCH ? "text search " + detail : kind.label();
  }

  public String fullName() {
    return schema == null ? name : schema + "." + name;
  }
}
