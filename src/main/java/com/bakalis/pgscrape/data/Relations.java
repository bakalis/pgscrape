package com.bakalis.pgscrape.data;

import com.bakalis.pgscrape.snapshot.Snapshot;
import com.bakalis.pgscrape.snapshot.SqlText;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * What limits the order of row changes: foreign keys and unique values. Tables are full names, and
 * the names of partitions are already replaced by that of the whole table.
 */
public record Relations(List<ForeignKey> foreignKeys, List<UniqueKey> uniqueKeys) {

  /**
   * The actions are PostgreSQL's letters: a no action, r restrict, c cascade, n null, d default.
   */
  public record ForeignKey(
      String name,
      TableName child,
      List<String> childColumns,
      TableName parent,
      List<String> parentColumns,
      char onDelete,
      char onUpdate,
      String parentIndex) {

    public static boolean changesRows(char action) {
      return action == 'c' || action == 'n' || action == 'd';
    }
  }

  /**
   * @param readable false for an index on expressions or part of the rows, which cannot be checked
   * @param constraint the definition if it is a constraint, else null
   * @param index the definition of the index
   * @param referenced true if it cannot be dropped: a foreign key relies on it, or it is that of
   *     one partition
   */
  public record UniqueKey(
      String name,
      TableName table,
      List<String> columns,
      boolean nullsEqual,
      boolean readable,
      String constraint,
      String index,
      boolean referenced) {}

  /** What a target made from this selection has of them. */
  public Relations copied(boolean foreignKeysOn, boolean indexesOn, Set<TableName> tables) {
    return new Relations(
        foreignKeys.stream()
            .filter(k -> foreignKeysOn && tables.contains(k.child()) && tables.contains(k.parent()))
            .toList(),
        uniqueKeys.stream()
            .filter(k -> tables.contains(k.table()) && (indexesOn || k.constraint() != null))
            .toList());
  }

  public record TableName(String schema, String name) implements Comparable<TableName> {
    @Override
    public int compareTo(TableName other) {
      return Comparator.comparing(TableName::schema)
          .thenComparing(TableName::name)
          .compare(this, other);
    }

    public String sql() {
      return SqlText.name(schema, name);
    }

    public String full() {
      return schema + "." + name;
    }
  }

  public static Relations read(Snapshot snapshot, UnaryOperator<TableName> whole) {
    var foreignKeys =
        snapshot.query(
            """
            SELECT k.conname, cn.nspname AS child_schema, c.relname AS child, pn.nspname AS parent_schema,
                p.relname AS parent, k.confdeltype::text AS on_delete, k.confupdtype::text AS on_update,
                (SELECT x.relname FROM pg_class x WHERE x.oid = k.conindid) AS parent_index,
                ARRAY(SELECT a.attname::text FROM unnest(k.conkey) WITH ORDINALITY u(n, i)
                  JOIN pg_attribute a ON a.attrelid = k.conrelid AND a.attnum = u.n ORDER BY u.i) AS child_columns,
                ARRAY(SELECT a.attname::text FROM unnest(k.confkey) WITH ORDINALITY u(n, i)
                  JOIN pg_attribute a ON a.attrelid = k.confrelid AND a.attnum = u.n ORDER BY u.i) AS parent_columns
              FROM pg_constraint k
                JOIN pg_class c ON c.oid = k.conrelid JOIN pg_namespace cn ON cn.oid = c.relnamespace
                JOIN pg_class p ON p.oid = k.confrelid JOIN pg_namespace pn ON pn.oid = p.relnamespace
              WHERE k.contype = 'f' AND k.conparentid = 0
              ORDER BY 2, 3, 1
            """,
            row ->
                new ForeignKey(
                    row.getString("conname"),
                    whole.apply(
                        new TableName(row.getString("child_schema"), row.getString("child"))),
                    List.of((String[]) row.getArray("child_columns").getArray()),
                    whole.apply(
                        new TableName(row.getString("parent_schema"), row.getString("parent"))),
                    List.of((String[]) row.getArray("parent_columns").getArray()),
                    row.getString("on_delete").charAt(0),
                    row.getString("on_update").charAt(0),
                    row.getString("parent_index")));
    var uniqueKeys =
        snapshot.query(
            """
            SELECT x.relname AS name, n.nspname, t.relname, i.indnullsnotdistinct,
                i.indpred IS NULL AND i.indexprs IS NULL AS readable, pg_get_constraintdef(k.oid) AS definition,
                pg_get_indexdef(i.indexrelid) AS index_definition,
                EXISTS (SELECT FROM pg_constraint f WHERE f.contype = 'f' AND f.conindid = i.indexrelid)
                  AS referenced,
                ARRAY(SELECT a.attname::text FROM unnest(i.indkey::int2[]) WITH ORDINALITY u(n, i2)
                  JOIN pg_attribute a ON a.attrelid = i.indrelid AND a.attnum = u.n
                  WHERE u.i2 <= i.indnkeyatts ORDER BY u.i2) AS columns
              FROM pg_index i JOIN pg_class x ON x.oid = i.indexrelid
                JOIN pg_class t ON t.oid = i.indrelid JOIN pg_namespace n ON n.oid = t.relnamespace
                LEFT JOIN pg_constraint k ON k.conindid = i.indexrelid AND k.contype IN ('p', 'u')
              WHERE NOT EXISTS (SELECT FROM pg_inherits h WHERE h.inhrelid = i.indexrelid)
                AND i.indisunique AND i.indimmediate AND i.indexrelid >= 16384 AND n.nspname <> 'pg_toast'
              ORDER BY 2, 3, 1
            """,
            row -> {
              var table = new TableName(row.getString("nspname"), row.getString("relname"));
              return new UniqueKey(
                  row.getString("name"),
                  whole.apply(table),
                  List.of((String[]) row.getArray("columns").getArray()),
                  row.getBoolean("indnullsnotdistinct"),
                  row.getBoolean("readable"),
                  row.getString("definition"),
                  row.getString("index_definition"),
                  row.getBoolean("referenced") || !whole.apply(table).equals(table));
            });
    return new Relations(foreignKeys, uniqueKeys);
  }
}
