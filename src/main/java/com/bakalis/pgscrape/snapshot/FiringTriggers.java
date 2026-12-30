package com.bakalis.pgscrape.snapshot;

import java.util.ArrayList;
import java.util.List;

/** Finds what else happens on a database when rows of a table change. */
public final class FiringTriggers {
  private FiringTriggers() {}

  /** One line for each enabled trigger and rule that the changes set off. */
  public static List<String> of(
      Snapshot snapshot,
      String schema,
      String table,
      boolean inserts,
      boolean updates,
      boolean deletes) {
    // The bits of pg_trigger.tgtype, and the numbers of pg_rewrite.ev_type.
    int bits = (inserts ? 4 : 0) + (deletes ? 8 : 0) + (updates ? 16 : 0);
    var events = new ArrayList<String>(List.of("'0'"));
    if (updates) {
      events.add("'2'");
    }
    if (inserts) {
      events.add("'3'");
    }
    if (deletes) {
      events.add("'4'");
    }
    return snapshot.query(
        """
        WITH target AS (
          SELECT c.oid FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
            WHERE n.nspname = %1$s AND c.relname = %2$s),
        parts AS (
          SELECT oid FROM target UNION SELECT p.relid FROM target, pg_partition_tree(target.oid) p)
        SELECT DISTINCT 'trigger ' || t.tgname || ' of ' || %3$s || ', which runs '
              || t.tgfoid::regprocedure AS line
            FROM pg_trigger t JOIN parts ON parts.oid = t.tgrelid
            WHERE NOT t.tgisinternal AND t.tgenabled IN ('O', 'A') AND t.tgtype & %4$d <> 0
          UNION SELECT 'rule ' || r.rulename || ' of ' || %3$s
            FROM pg_rewrite r JOIN parts ON parts.oid = r.ev_class
            WHERE r.ev_enabled IN ('O', 'A') AND r.ev_type::text IN (%5$s)
          ORDER BY 1
        """
            .formatted(
                SqlText.literal(schema),
                SqlText.literal(table),
                SqlText.literal(schema + "." + table),
                bits,
                String.join(", ", events)),
        row -> row.getString("line"));
  }
}
