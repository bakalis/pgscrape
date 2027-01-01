package com.bakalis.pgscrape.catalog;

import com.bakalis.pgscrape.snapshot.Snapshot;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/** Reads the system catalogs. It never reads a table's rows, a password or a connection string. */
public final class CatalogReader {
  /**
   * Every object in one shape. The flag means: for a table, that it is partitioned; for a sequence,
   * that a table owns it; for a function, that its body is text, so PostgreSQL does not know what
   * it uses; for a publication, that it is for all tables; for a type, that it is a base type; for
   * a materialized view, that it is filled.
   */
  private static final String OBJECTS =
      """
      SELECT 'pg_class'::regclass::oid::bigint AS catalog, c.oid::bigint AS oid,
          CASE c.relkind WHEN 'v' THEN 'VIEW' WHEN 'm' THEN 'MATERIALIZED_VIEW'
            WHEN 'f' THEN 'FOREIGN_TABLE' WHEN 'S' THEN 'SEQUENCE' ELSE 'TABLE' END AS kind,
          n.nspname AS schema, c.relname::text AS name,
          (SELECT d.refobjid::bigint FROM pg_depend d WHERE c.relkind = 'S'
            AND d.classid = 'pg_class'::regclass AND d.objid = c.oid
            AND d.refclassid = 'pg_class'::regclass AND d.deptype IN ('a', 'i') LIMIT 1) AS parent,
          NULL::bigint AS target, '' AS detail,
          CASE c.relkind WHEN 'm' THEN c.relispopulated WHEN 'p' THEN true
            WHEN 'S' THEN EXISTS (SELECT FROM pg_depend d WHERE d.classid = 'pg_class'::regclass
              AND d.objid = c.oid AND d.refclassid = 'pg_class'::regclass AND d.deptype IN ('a', 'i'))
            ELSE false END AS flag
        FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE c.relkind IN ('r', 'p', 'v', 'm', 'f', 'S') AND c.relpersistence <> 't'
      UNION ALL
      SELECT 'pg_namespace'::regclass::oid, oid, 'SCHEMA', NULL, nspname, NULL, NULL, '', false
        FROM pg_namespace WHERE nspname !~ '^pg_' AND nspname <> 'information_schema'
      UNION ALL
      SELECT 'pg_class'::regclass::oid, c.oid, 'INDEX', n.nspname, c.relname, i.indrelid, NULL,
          CASE WHEN i.indisunique THEN 'unique ' ELSE '' END
            || regexp_replace(pg_get_indexdef(c.oid), '^.*? USING ', '')
            || ', ' || pg_size_pretty(pg_relation_size(c.oid)), i.indisunique
        FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
          JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE c.relpersistence <> 't' AND n.nspname <> 'pg_toast'
          AND NOT EXISTS (SELECT FROM pg_constraint k
          WHERE k.conindid = c.oid AND k.contype IN ('p', 'u', 'x'))
      UNION ALL
      SELECT 'pg_constraint'::regclass::oid, k.oid, 'FOREIGN_KEY', n.nspname, k.conname,
          k.conrelid, k.confrelid, pg_get_constraintdef(k.oid), false
        FROM pg_constraint k JOIN pg_namespace n ON n.oid = k.connamespace
        WHERE k.contype = 'f' AND k.conparentid = 0
      UNION ALL
      SELECT 'pg_trigger'::regclass::oid, t.oid, 'TRIGGER', n.nspname, t.tgname, t.tgrelid, NULL,
          lower(regexp_replace(regexp_replace(pg_get_triggerdef(t.oid),
              '^CREATE (CONSTRAINT )?TRIGGER ("([^"]|"")+"|\\S+) ', ''), ' ON .*$', ''))
            || ', ' || t.tgfoid::regproc::text || '()'
            || CASE t.tgenabled WHEN 'D' THEN ', disabled' WHEN 'R' THEN ', replica only'
                 WHEN 'A' THEN ', always' ELSE '' END, false
        FROM pg_trigger t JOIN pg_class c ON c.oid = t.tgrelid
          JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE NOT t.tgisinternal AND t.tgparentid = 0
      UNION ALL
      SELECT 'pg_rewrite'::regclass::oid, r.oid, 'RULE', n.nspname, r.rulename, r.ev_class, NULL,
          '', false
        FROM pg_rewrite r JOIN pg_class c ON c.oid = r.ev_class
          JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE r.rulename <> '_RETURN'
      UNION ALL
      SELECT 'pg_policy'::regclass::oid, p.oid, 'POLICY', n.nspname, p.polname, p.polrelid, NULL,
          CASE p.polcmd WHEN 'r' THEN 'select' WHEN 'a' THEN 'insert' WHEN 'w' THEN 'update'
              WHEN 'd' THEN 'delete' ELSE 'all commands' END
            || ' for ' || CASE WHEN p.polroles = '{0}' THEN 'everyone' ELSE
              (SELECT string_agg(pgscrape_role(r.oid), ', ' ORDER BY pgscrape_role(r.oid)) FROM pg_roles r
                WHERE r.oid = ANY (p.polroles)) END
            || coalesce(' using ' || pg_get_expr(p.polqual, p.polrelid), '')
            || coalesce(' check ' || pg_get_expr(p.polwithcheck, p.polrelid), ''), false
        FROM pg_policy p JOIN pg_class c ON c.oid = p.polrelid
          JOIN pg_namespace n ON n.oid = c.relnamespace
      UNION ALL
      SELECT 'pg_statistic_ext'::regclass::oid, s.oid, 'STATISTICS', n.nspname, s.stxname,
          s.stxrelid, NULL, '', false
        FROM pg_statistic_ext s JOIN pg_namespace n ON n.oid = s.stxnamespace
      UNION ALL
      SELECT 'pg_proc'::regclass::oid, p.oid, 'FUNCTION', n.nspname,
          p.proname || '(' || oidvectortypes(p.proargtypes) || ')', NULL, NULL,
          CASE p.prokind WHEN 'p' THEN 'procedure' WHEN 'a' THEN 'aggregate'
            WHEN 'w' THEN 'window function' ELSE 'function' END,
          p.prosqlbody IS NULL AND p.prokind <> 'a' AND l.lanname NOT IN ('c', 'internal')
        FROM pg_proc p JOIN pg_namespace n ON n.oid = p.pronamespace
          JOIN pg_language l ON l.oid = p.prolang
        WHERE NOT EXISTS (SELECT FROM pg_depend d WHERE d.classid = 'pg_proc'::regclass
          AND d.objid = p.oid AND d.deptype = 'i')
      UNION ALL
      SELECT 'pg_type'::regclass::oid, t.oid, 'TYPE', n.nspname, t.typname, NULL, NULL,
          CASE t.typtype WHEN 'e' THEN 'enum' WHEN 'd' THEN 'domain' WHEN 'c' THEN 'composite'
            WHEN 'r' THEN 'range' ELSE 'base type' END, t.typtype = 'b'
        FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace
          LEFT JOIN pg_class c ON c.oid = t.typrelid
        WHERE t.typtype IN ('b', 'c', 'd', 'e', 'r') AND t.typisdefined
          AND (t.typrelid = 0 OR c.relkind = 'c')
          AND NOT EXISTS (SELECT FROM pg_type e WHERE e.typarray = t.oid)
      UNION ALL
      SELECT 'pg_operator'::regclass::oid, o.oid, 'OPERATOR', n.nspname,
          o.oprname || ' (' || CASE WHEN o.oprleft = 0 THEN '' ELSE
            format_type(o.oprleft, NULL) || ', ' END || format_type(o.oprright, NULL) || ')',
          NULL, NULL, '', false
        FROM pg_operator o JOIN pg_namespace n ON n.oid = o.oprnamespace WHERE o.oprcode <> 0
      UNION ALL
      SELECT 'pg_opclass'::regclass::oid, o.oid, 'OPERATOR_CLASS', n.nspname,
          o.opcname || ' using ' || a.amname, NULL, NULL, '', false
        FROM pg_opclass o JOIN pg_namespace n ON n.oid = o.opcnamespace
          JOIN pg_am a ON a.oid = o.opcmethod
      UNION ALL
      SELECT 'pg_opfamily'::regclass::oid, o.oid, 'OPERATOR_FAMILY', n.nspname,
          o.opfname || ' using ' || a.amname, NULL, NULL, '', false
        FROM pg_opfamily o JOIN pg_namespace n ON n.oid = o.opfnamespace
          JOIN pg_am a ON a.oid = o.opfmethod
      UNION ALL
      SELECT 'pg_cast'::regclass::oid, k.oid, 'CAST',
          coalesce(CASE WHEN s.typnamespace >= 16384 OR ns.nspname = 'public' THEN ns.nspname END,
            nt.nspname),
          '(' || format_type(s.oid, NULL) || ' as ' || format_type(t.oid, NULL) || ')',
          NULL, NULL, '', false
        FROM pg_cast k JOIN pg_type s ON s.oid = k.castsource JOIN pg_type t ON t.oid = k.casttarget
          JOIN pg_namespace ns ON ns.oid = s.typnamespace JOIN pg_namespace nt ON nt.oid = t.typnamespace
        WHERE NOT EXISTS (SELECT FROM pg_depend d WHERE d.classid = 'pg_cast'::regclass
          AND d.objid = k.oid AND d.deptype = 'i')
      UNION ALL
      SELECT 'pg_collation'::regclass::oid, c.oid, 'COLLATION', n.nspname, c.collname, NULL, NULL,
          '', false
        FROM pg_collation c JOIN pg_namespace n ON n.oid = c.collnamespace
      UNION ALL
      SELECT 'pg_conversion'::regclass::oid, c.oid, 'CONVERSION', n.nspname, c.conname, NULL, NULL,
          '', false
        FROM pg_conversion c JOIN pg_namespace n ON n.oid = c.connamespace
      UNION ALL
      SELECT 'pg_ts_config'::regclass::oid, c.oid, 'TEXT_SEARCH', n.nspname, c.cfgname, NULL, NULL,
          'configuration', false
        FROM pg_ts_config c JOIN pg_namespace n ON n.oid = c.cfgnamespace
      UNION ALL
      SELECT 'pg_ts_dict'::regclass::oid, c.oid, 'TEXT_SEARCH', n.nspname, c.dictname, NULL, NULL,
          'dictionary', false
        FROM pg_ts_dict c JOIN pg_namespace n ON n.oid = c.dictnamespace
      UNION ALL
      SELECT 'pg_ts_parser'::regclass::oid, c.oid, 'TEXT_SEARCH', n.nspname, c.prsname, NULL, NULL,
          'parser', true
        FROM pg_ts_parser c JOIN pg_namespace n ON n.oid = c.prsnamespace
      UNION ALL
      SELECT 'pg_ts_template'::regclass::oid, c.oid, 'TEXT_SEARCH', n.nspname, c.tmplname, NULL,
          NULL, 'template', true
        FROM pg_ts_template c JOIN pg_namespace n ON n.oid = c.tmplnamespace
      UNION ALL
      SELECT 'pg_extension'::regclass::oid, oid, 'EXTENSION', NULL, extname, NULL, NULL,
          'version ' || extversion, false FROM pg_extension
      UNION ALL
      SELECT 'pg_language'::regclass::oid, oid, 'LANGUAGE', NULL, lanname, NULL, NULL, '', false
        FROM pg_language
      UNION ALL
      SELECT 'pg_transform'::regclass::oid, t.oid, 'TRANSFORM', NULL,
          'for ' || format_type(t.trftype, NULL) || ' language ' || l.lanname, NULL, NULL, '', false
        FROM pg_transform t JOIN pg_language l ON l.oid = t.trflang
      UNION ALL
      SELECT 'pg_am'::regclass::oid, oid, 'ACCESS_METHOD', NULL, amname, NULL, NULL, '', false
        FROM pg_am
      UNION ALL
      SELECT 'pg_foreign_data_wrapper'::regclass::oid, oid, 'FOREIGN_DATA_WRAPPER', NULL, fdwname,
          NULL, NULL, '', false FROM pg_foreign_data_wrapper
      UNION ALL
      SELECT 'pg_foreign_server'::regclass::oid, oid, 'FOREIGN_SERVER', NULL, srvname, NULL, NULL,
          '', false FROM pg_foreign_server
      UNION ALL
      SELECT 'pg_user_mapping'::regclass::oid, umid, 'USER_MAPPING', NULL,
          CASE WHEN umuser = 0 THEN 'public' ELSE pgscrape_role(umuser) END || ' SERVER ' || srvname, NULL, NULL,
          '', false FROM pg_user_mappings
      UNION ALL
      SELECT 'pg_publication'::regclass::oid, oid, 'PUBLICATION', NULL, pubname, NULL, NULL,
          CASE WHEN puballtables THEN 'for all tables' ELSE '' END, puballtables
        FROM pg_publication
      UNION ALL
      SELECT 'pg_subscription'::regclass::oid, s.oid, 'SUBSCRIPTION', NULL, s.subname, NULL, NULL,
          '', false
        FROM pg_subscription s JOIN pg_database d ON d.oid = s.subdbid
        WHERE d.datname = current_database()
      UNION ALL
      SELECT 'pg_event_trigger'::regclass::oid, oid, 'EVENT_TRIGGER', NULL, evtname, NULL, NULL,
          evtevent, false FROM pg_event_trigger
      UNION ALL
      SELECT 'pg_default_acl'::regclass::oid, a.oid, 'DEFAULT_PRIVILEGES', n.nspname,
          'of ' || pgscrape_role(a.defaclrole) || ' for ' || CASE a.defaclobjtype
            WHEN 'r' THEN 'tables' WHEN 'S' THEN 'sequences' WHEN 'f' THEN 'functions'
            WHEN 'T' THEN 'types' WHEN 'n' THEN 'schemas' ELSE 'other objects' END,
          NULL, NULL, '', false
        FROM pg_default_acl a LEFT JOIN pg_namespace n ON n.oid = a.defaclnamespace
      """;

  private static final String READS =
      """
      SELECT r.ev_class::bigint AS view, d.refobjid::bigint AS relation,
          array_remove(array_agg(DISTINCT a.attname::text ORDER BY a.attname::text), NULL) AS columns
        FROM pg_rewrite r
          JOIN pg_depend d ON d.classid = 'pg_rewrite'::regclass AND d.objid = r.oid
            AND d.refclassid = 'pg_class'::regclass AND d.refobjid <> r.ev_class
          LEFT JOIN pg_attribute a ON a.attrelid = d.refobjid AND a.attnum = d.refobjsubid
            AND d.refobjsubid > 0
        WHERE r.rulename = '_RETURN' AND r.ev_class >= 16384
        GROUP BY 1, 2 ORDER BY 1, 2
      """;

  private static final String FACTS =
      """
      SELECT c.oid::bigint AS oid, c.reltuples::bigint AS rows, c.relrowsecurity,
          (SELECT count(*) FROM pg_description d
            WHERE d.classoid = 'pg_class'::regclass AND d.objoid = c.oid)::int AS comments,
          c.relacl IS NOT NULL OR EXISTS (SELECT FROM pg_attribute a
            WHERE a.attrelid = c.oid AND a.attacl IS NOT NULL) AS grants,
          (SELECT t.spcname FROM pg_tablespace t WHERE t.oid = c.reltablespace) AS tablespace
        FROM pg_class c WHERE c.relkind IN ('r', 'p', 'v', 'm', 'f') AND c.oid >= 16384
      """;

  private CatalogReader() {}

  public static Catalog read(Snapshot snapshot) {
    var dependencies =
        snapshot.query(
            """
            SELECT DISTINCT classid::bigint, objid::bigint, refclassid::bigint, refobjid::bigint,
                deptype::text
              FROM pg_depend WHERE objid >= 16384 AND (classid, objid) <> (refclassid, refobjid)
              ORDER BY 1, 2, 3, 4, 5
            """,
            row ->
                new Catalog.Dependency(
                    new ObjectId(row.getLong(1), row.getLong(2)),
                    new ObjectId(row.getLong(3), row.getLong(4)),
                    row.getString(5).charAt(0)));
    var members = new HashSet<ObjectId>();
    dependencies.stream().filter(d -> d.type() == 'e').forEach(d -> members.add(d.object()));
    Map<ObjectId, DbObject> objects = new HashMap<>();
    for (DbObject object : snapshot.query(OBJECTS, CatalogReader::object)) {
      if (!object.id().isBuiltIn() && !members.contains(object.id())) {
        objects.put(object.id(), object);
      }
    }
    Map<ObjectId, List<ObjectId>> partitions = new HashMap<>();
    snapshot
        .query(
            """
            SELECT i.inhparent::bigint, i.inhrelid::bigint
              FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
              WHERE c.relispartition AND c.relkind IN ('r', 'p', 'f') ORDER BY 1, 2
            """,
            row -> List.of(relation(row.getLong(1)), relation(row.getLong(2))))
        .forEach(pair ->
            partitions
                .computeIfAbsent(pair.getFirst(), key -> new ArrayList<>())
                .add(pair.getLast()));
    Map<ObjectId, Catalog.TableFacts> facts = new HashMap<>();
    snapshot.query(
        FACTS,
        row ->
            facts.put(
                relation(row.getLong("oid")),
                new Catalog.TableFacts(
                    row.getLong("rows"),
                    row.getBoolean("relrowsecurity"),
                    row.getInt("comments"),
                    row.getBoolean("grants"),
                    row.getString("tablespace"))));
    var reads =
        snapshot.query(
            READS,
            row ->
                new Catalog.Read(
                    relation(row.getLong("view")),
                    relation(row.getLong("relation")),
                    List.of((String[]) row.getArray("columns").getArray())));
    Set<String> schemas =
        new TreeSet<>(
            snapshot.query(
                """
                SELECT nspname FROM pg_namespace
                  WHERE nspname !~ '^pg_' AND nspname <> 'information_schema'
                """,
                row -> row.getString(1)));
    var unknown =
        snapshot.query(
            """
            SELECT format('%s.%s (relation kind %s)', n.nspname, c.relname, c.relkind)
              FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
              WHERE c.relkind NOT IN ('r', 'p', 'v', 'm', 'i', 'I', 'S', 't', 'f', 'c')
                AND c.oid >= 16384 ORDER BY 1
            """,
            row -> row.getString(1));
    int settings =
        Integer.parseInt(
            snapshot.queryOne(
                """
                SELECT coalesce(sum(cardinality(s.setconfig)), 0)
                  FROM pg_db_role_setting s JOIN pg_database d ON d.oid = s.setdatabase
                  WHERE s.setrole = 0 AND d.datname = current_database()
                """));
    return new Catalog(
        objects,
        dependencies,
        ids(
            snapshot,
            ObjectId.CONSTRAINT,
            "SELECT oid::bigint FROM pg_constraint WHERE contype = 'f'"),
        ids(snapshot, ObjectId.CLASS, "SELECT oid::bigint FROM pg_class WHERE relkind = 'S'"),
        partitions,
        facts,
        reads,
        schemas,
        unknown,
        settings);
  }

  private static Set<ObjectId> ids(Snapshot snapshot, long catalog, String sql) {
    return new HashSet<>(snapshot.query(sql, row -> new ObjectId(catalog, row.getLong(1))));
  }

  private static ObjectId relation(long oid) {
    return new ObjectId(ObjectId.CLASS, oid);
  }

  private static DbObject object(ResultSet row) throws SQLException {
    return new DbObject(
        new ObjectId(row.getLong("catalog"), row.getLong("oid")),
        Kind.valueOf(row.getString("kind")),
        row.getString("schema"),
        row.getString("name"),
        relationOrNull(row, "parent"),
        relationOrNull(row, "target"),
        row.getString("detail"),
        row.getBoolean("flag"));
  }

  private static ObjectId relationOrNull(ResultSet row, String column) throws SQLException {
    long oid = row.getLong(column);
    return row.wasNull() ? null : relation(oid);
  }

  /**
   * Changes whenever the definition of one of these objects does. Read on its own connection: the
   * snapshot cannot see later changes, but pg_dump partly can.
   */
  public static String fingerprint(Snapshot snapshot, Set<ObjectId> objects) {
    String oids =
        String.join(",", objects.stream().map(id -> String.valueOf(id.oid())).sorted().toList());
    return snapshot.queryOne(
        """
        WITH ids AS (SELECT unnest('{%s}'::oid[]) AS oid),
          versions AS (
            SELECT 'c' AS k, c.oid AS a, 0 AS b, c.xmin::text AS x FROM pg_class c JOIN ids USING (oid)
            UNION ALL SELECT 'a', attrelid, attnum, a.xmin::text FROM pg_attribute a
              JOIN ids ON ids.oid = attrelid
            UNION ALL SELECT 'p', p.oid, 0, p.xmin::text FROM pg_proc p JOIN ids USING (oid)
            UNION ALL SELECT 't', t.oid, 0, t.xmin::text FROM pg_type t JOIN ids USING (oid)
            UNION ALL SELECT 'k', k.oid, 0, k.xmin::text FROM pg_constraint k
              JOIN ids ON ids.oid = k.conrelid
            UNION ALL SELECT 'g', g.oid, 0, g.xmin::text FROM pg_trigger g
              JOIN ids ON ids.oid = g.tgrelid
            UNION ALL SELECT 'r', r.oid, 0, r.xmin::text FROM pg_rewrite r
              JOIN ids ON ids.oid = r.ev_class
            UNION ALL SELECT 'i', i.indexrelid, 0, i.xmin::text FROM pg_index i
              JOIN ids ON ids.oid = i.indrelid
            UNION ALL SELECT 'l', l.oid, 0, l.xmin::text FROM pg_policy l
              JOIN ids ON ids.oid = l.polrelid)
        SELECT coalesce(md5(string_agg(concat_ws(':', k, a, b, x), ',' ORDER BY k, a, b, x)), '')
          FROM versions
        """
            .formatted(oids));
  }
}
