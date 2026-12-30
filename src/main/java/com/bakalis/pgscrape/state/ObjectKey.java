package com.bakalis.pgscrape.state;

import com.bakalis.pgscrape.catalog.Catalog;
import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.data.Relations.TableName;

/**
 * What identifies an object in two databases.
 *
 * @param schema null if it does not belong to one
 * @param table the table or view it belongs to, or null
 */
public record ObjectKey(String kind, String schema, String name, TableName table) {
  public static ObjectKey of(DbObject object, Catalog catalog) {
    boolean alone = object.kind() == Kind.TABLE || object.kind() == Kind.SEQUENCE;
    DbObject parent = alone || object.parent() == null ? null : catalog.get(object.parent());
    return new ObjectKey(
        object.label(),
        object.schema(),
        object.name(),
        parent == null ? null : new TableName(parent.schema(), parent.name()));
  }

  public static ObjectKey table(TableName table) {
    return new ObjectKey(Kind.TABLE.label(), table.schema(), table.name(), null);
  }

  public static ObjectKey schema(String name) {
    return new ObjectKey(Kind.SCHEMA.label(), null, name, null);
  }

  /** For messages. */
  public String full() {
    return kind
        + " "
        + (schema == null ? name : schema + "." + name)
        + (table == null ? "" : " of " + table.full());
  }
}
