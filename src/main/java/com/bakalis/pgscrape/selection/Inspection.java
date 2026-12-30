package com.bakalis.pgscrape.selection;

import com.bakalis.pgscrape.catalog.Catalog;
import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.catalog.ObjectId;
import com.bakalis.pgscrape.config.JobConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * What there is around the selected tables, whatever the settings under `include`.
 *
 * @param other objects of the selected schemas and the database that belong to no table
 */
public record Inspection(List<Table> tables, List<Related> other, List<String> unknown) {

  /** The estimate is null for a table that was never analyzed. */
  public record Table(
      String name, Long estimatedRows, boolean aboveMaxRows, List<Related> related) {}

  public record Related(
      String kind, String name, String detail, List<String> alsoNeeds, String setting) {}

  public static Inspection of(Catalog catalog, JobConfig config) {
    var matched = Selector.match(catalog, config);
    var tables = new ArrayList<Table>();
    var shown = new TreeSet<ObjectId>();
    matched.tables().stream()
        .map(catalog::get)
        .sorted(DbObject.ORDER)
        .forEach(table -> {
          long rows = catalog.facts(table.id()).estimatedRows();
          tables.add(
              new Table(
                  table.fullName(),
                  rows < 0 ? null : rows,
                  rows > config.data().maxRows(),
                  related(catalog, table, matched.tables(), shown)));
        });
    var other = new ArrayList<Related>();
    for (DbObject object : catalog.objects()) {
      boolean relevant =
          switch (object.kind()) {
            case TABLE, SCHEMA -> false;
            case SEQUENCE -> !object.flag() && matched.schemas().contains(object.schema());
            case DEFAULT_PRIVILEGES ->
                object.schema() == null || matched.schemas().contains(object.schema());
            default ->
                switch (object.kind().scope()) {
                  case RELATION -> shown.contains(object.parent());
                  case SCHEMA -> matched.schemas().contains(object.schema());
                  case DATABASE -> true;
                };
          };
      if (relevant && !shown.contains(object.id())) {
        String detail =
            object.kind().scope() == Kind.Scope.RELATION
                ? "on " + catalog.get(object.parent()).fullName()
                : object.detail();
        other.add(describe(catalog, object, detail, matched.tables()));
      }
    }
    if (catalog.databaseSettings() > 0) {
      other.add(
          new Related(
              "database settings",
              String.valueOf(catalog.databaseSettings()),
              "",
              List.of(),
              "database_settings"));
    }
    return new Inspection(tables, other, catalog.unknown());
  }

  private static List<Related> related(
      Catalog catalog, DbObject table, Set<ObjectId> selected, Set<ObjectId> shown) {
    var found = new ArrayList<Related>();
    Map<ObjectId, Catalog.Read> direct = new TreeMap<>();
    for (var read : catalog.reads()) {
      if (read.relation().equals(table.id())) {
        direct.put(read.view(), read);
      }
    }
    for (ObjectId id : catalog.viewsReading(List.of(table.id()))) {
      DbObject view = catalog.get(id);
      if (view == null) {
        // It belongs to an extension.
        continue;
      }
      shown.add(id);
      String detail =
          direct.containsKey(id)
              ? "reads "
                  + (direct.get(id).columns().isEmpty()
                      ? "no single column"
                      : String.join(", ", direct.get(id).columns()))
              : "through another view";
      found.add(describe(catalog, view, detail, selected));
    }
    for (DbObject object : catalog.objects()) {
      boolean attached = object.kind().scope() == Kind.Scope.RELATION;
      if (attached && table.id().equals(object.parent())) {
        shown.add(object.id());
        found.add(describe(catalog, object, object.detail(), selected));
      } else if (object.kind() == Kind.FOREIGN_KEY && table.id().equals(object.target())) {
        shown.add(object.id());
        DbObject from = catalog.get(object.parent());
        found.add(
            new Related(
                "foreign key in",
                object.name(),
                "from " + (from == null ? "an extension" : from.fullName()),
                List.of(),
                object.kind().setting()));
      }
    }
    var facts = catalog.facts(table.id());
    if (facts.rowSecurity()) {
      found.add(new Related("row security", "on", "", List.of(), "policies"));
    }
    if (facts.comments() > 0) {
      found.add(
          new Related("comments", String.valueOf(facts.comments()), "", List.of(), "comments"));
    }
    if (facts.grants()) {
      found.add(new Related("grants", "yes", "", List.of(), "privileges"));
    }
    if (facts.tablespace() != null) {
      found.add(new Related("tablespace", facts.tablespace(), "", List.of(), "tablespaces"));
    }
    return found;
  }

  private static Related describe(
      Catalog catalog, DbObject object, String detail, Set<ObjectId> selected) {
    var needs =
        catalog.closure(List.of(object.id())).stream()
            .filter(id -> !selected.contains(id) && !id.equals(object.id()))
            .map(catalog::get)
            .filter(needed -> needed != null && needed.kind().isTable())
            .map(DbObject::fullName)
            .sorted()
            .toList();
    boolean attached = object.kind().scope() == Kind.Scope.RELATION;
    return new Related(
        object.kind().label(),
        attached ? object.name() : object.fullName(),
        detail,
        needs,
        object.kind().setting());
  }

  public String text() {
    var rows = new ArrayList<String[]>();
    for (Table table : tables) {
      rows.add(
          new String[] {
            table.name(),
            (table.estimatedRows() == null
                    ? "rows not known"
                    : "~" + table.estimatedRows() + " rows")
                + (table.aboveMaxRows() ? ", above max_rows" : ""),
            null,
            null
          });
      table.related().forEach(related -> rows.add(row(related)));
    }
    if (!other.isEmpty()) {
      rows.add(new String[] {"Not tied to one table", "", null, null});
      other.forEach(related -> rows.add(row(related)));
    }
    int kind = width(rows, 0);
    int name = width(rows, 1);
    int detail = width(rows, 2);
    var out = new StringBuilder();
    for (String[] row : rows) {
      if (row[3] == null) {
        out.append(out.isEmpty() ? "" : "\n").append(row[0] + "   " + row[1]).append('\n');
      } else {
        String line =
            "  "
                + pad(row[0], kind)
                + "  "
                + pad(row[1], name)
                + "  "
                + pad(row[2], detail)
                + "  "
                + row[3];
        out.append(line.stripTrailing()).append('\n');
      }
    }
    if (!unknown.isEmpty()) {
      out.append("\nNot supported by this version of pgscrape:\n");
      unknown.forEach(text -> out.append("  ").append(text).append('\n'));
    }
    return out.toString().stripTrailing();
  }

  private static String[] row(Related related) {
    String detail = related.detail().replaceAll("\\s+", " ");
    if (!related.alsoNeeds().isEmpty()) {
      detail +=
          (detail.isEmpty() ? "" : "; ") + "also needs " + String.join(", ", related.alsoNeeds());
    }
    return new String[] {related.kind(), related.name(), detail, "include." + related.setting()};
  }

  /** Long texts stick out rather than push every line apart. */
  private static int width(List<String[]> rows, int column) {
    return rows.stream()
        .filter(row -> row[3] != null)
        .mapToInt(row -> row[column].length())
        .filter(length -> length <= 60)
        .max()
        .orElse(0);
  }

  private static String pad(String text, int width) {
    return text + " ".repeat(Math.max(0, width - text.length()));
  }
}
