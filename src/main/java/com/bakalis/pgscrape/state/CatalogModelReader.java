package com.bakalis.pgscrape.state;

import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.catalog.ObjectId;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.selection.Selection;
import com.bakalis.pgscrape.snapshot.Snapshot;
import com.bakalis.pgscrape.snapshot.SqlText;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** Reads the model of a selection. Definitions come from PostgreSQL's own functions. */
public final class CatalogModelReader {
  private static final String COLUMNS =
      """
      SELECT a.attrelid::bigint AS relation, a.attname, format_type(a.atttypid, a.atttypmod) AS type,
          a.attnotnull, pg_get_expr(d.adbin, d.adrelid) AS default_value,
          nullif(a.attidentity::text, '') AS identity, nullif(a.attgenerated::text, '') AS generated,
          CASE WHEN a.attcollation <> t.typcollation THEN a.attcollation::regcollation::text END
            AS collation,
          CASE WHEN a.attstorage <> t.typstorage THEN a.attstorage::text END AS storage,
          nullif(a.attcompression::text, '') AS compression,
          nullif(a.attstattarget, -1)::int AS statistics, a.attislocal
        FROM pg_attribute a JOIN pg_type t ON t.oid = a.atttypid
          LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
        WHERE a.attrelid = ANY ('{%s}'::oid[]) AND a.attnum > 0 AND NOT a.attisdropped
        ORDER BY a.attrelid, a.attnum
      """;

  private static final String CONSTRAINTS =
      """
      SELECT conrelid::bigint AS relation, conname, contype::text, pg_get_constraintdef(oid) AS definition,
          conislocal AND conparentid = 0 AS local
        FROM pg_constraint
        WHERE conrelid = ANY ('{%s}'::oid[]) AND contype IN ('p', 'u', 'c', 'x', 'n')
        ORDER BY conrelid, conname
      """;

  private static final String TABLES =
      """
      SELECT c.oid::bigint AS relation, c.relpersistence::text, pg_get_partkeydef(c.oid) AS partition_key,
          CASE WHEN c.relispartition THEN pg_get_expr(c.relpartbound, c.oid) END AS bound,
          ARRAY(SELECT n.nspname::text FROM pg_inherits i JOIN pg_class p ON p.oid = i.inhparent
            JOIN pg_namespace n ON n.oid = p.relnamespace WHERE i.inhrelid = c.oid
            ORDER BY i.inhseqno) AS parent_schemas,
          ARRAY(SELECT p.relname::text FROM pg_inherits i JOIN pg_class p ON p.oid = i.inhparent
            WHERE i.inhrelid = c.oid ORDER BY i.inhseqno) AS parents,
          ARRAY(SELECT unnest(c.reloptions) UNION ALL SELECT 'toast.' || unnest(t.reloptions)
            FROM pg_class t WHERE t.oid = c.reltoastrelid ORDER BY 1) AS options,
          (SELECT x.relname FROM pg_index i JOIN pg_class x ON x.oid = i.indexrelid
            WHERE i.indrelid = c.oid AND i.indisclustered) AS clustered,
          CASE c.relreplident WHEN 'd' THEN 'default' WHEN 'n' THEN 'nothing' WHEN 'f' THEN 'full'
            ELSE 'index ' || (SELECT x.relname FROM pg_index i JOIN pg_class x ON x.oid = i.indexrelid
              WHERE i.indrelid = c.oid AND i.indisreplident) END AS replica_identity,
          c.relrowsecurity, c.relforcerowsecurity, m.amname
        FROM pg_class c LEFT JOIN pg_am m ON m.oid = c.relam
        WHERE c.oid = ANY ('{%s}'::oid[])
      """;

  private static final String INDEXES =
      """
      SELECT n.nspname, c.relname, tn.nspname AS table_schema, t.relname AS table_name,
          pg_get_indexdef(c.oid) AS definition, i.indisunique, i.indisvalid,
          c.relkind = 'I' AS partitioned,
          (SELECT pn.nspname || '.' || p.relname FROM pg_inherits h
            JOIN pg_class p ON p.oid = h.inhparent JOIN pg_namespace pn ON pn.oid = p.relnamespace
            WHERE h.inhrelid = c.oid) AS parent
        FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
          JOIN pg_namespace n ON n.oid = c.relnamespace JOIN pg_class t ON t.oid = i.indrelid
          JOIN pg_namespace tn ON tn.oid = t.relnamespace
        WHERE c.oid = ANY ('{%s}'::oid[]) ORDER BY 1, 2
      """;

  private static final String SEQUENCES =
      """
      SELECT n.nspname, c.relname, format_type(s.seqtypid, NULL) AS type, s.seqstart::text,
          s.seqincrement::text, s.seqmin::text, s.seqmax::text, s.seqcache::text, s.seqcycle,
          CASE WHEN t.oid = ANY ('{%2$s}'::oid[]) THEN tn.nspname END AS table_schema,
          t.relname AS table_name, a.attname, coalesce(d.deptype = 'i', false) AS identity
        FROM pg_sequence s JOIN pg_class c ON c.oid = s.seqrelid
          JOIN pg_namespace n ON n.oid = c.relnamespace
          LEFT JOIN pg_depend d ON d.classid = 'pg_class'::regclass AND d.objid = c.oid
            AND d.refclassid = 'pg_class'::regclass AND d.deptype IN ('a', 'i')
          LEFT JOIN pg_class t ON t.oid = d.refobjid LEFT JOIN pg_namespace tn ON tn.oid = t.relnamespace
          LEFT JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = d.refobjsubid
        WHERE c.oid = ANY ('{%1$s}'::oid[]) ORDER BY 1, 2
      """;

  private static final String ENUMS =
      """
      SELECT n.nspname, t.typname,
          ARRAY(SELECT e.enumlabel::text FROM pg_enum e WHERE e.enumtypid = t.oid
            ORDER BY e.enumsortorder) AS labels
        FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace
        WHERE t.oid = ANY ('{%s}'::oid[]) AND t.typtype = 'e' ORDER BY 1, 2
      """;

  private static final String DOMAINS =
      """
      SELECT t.oid::bigint AS relation, n.nspname, t.typname,
          format_type(t.typbasetype, t.typtypmod) AS base, t.typnotnull, t.typdefault,
          CASE WHEN t.typcollation <> b.typcollation THEN t.typcollation::regcollation::text END
            AS collation
        FROM pg_type t JOIN pg_namespace n ON n.oid = t.typnamespace
          JOIN pg_type b ON b.oid = t.typbasetype
        WHERE t.oid = ANY ('{%s}'::oid[]) AND t.typtype = 'd' ORDER BY 2, 3
      """;

  private static final String DOMAIN_CONSTRAINTS =
      """
      SELECT contypid::bigint AS relation, conname, contype::text,
          pg_get_constraintdef(oid) AS definition, true AS local
        FROM pg_constraint WHERE contypid = ANY ('{%s}'::oid[]) AND contype = 'c'
        ORDER BY contypid, conname
      """;

  /** The objects of these catalogs block a change; indexes and constraints follow it. */
  private static final String DEPENDENTS =
      """
      SELECT DISTINCT d.refobjid::bigint AS relation, a.attname, d.classid::bigint, d.objid::bigint,
          CASE WHEN g.attname IS NOT NULL THEN 'generated column ' || g.attname
            WHEN r.rulename = '_RETURN' THEN pg_describe_object('pg_class'::regclass, r.ev_class, 0)
            ELSE pg_describe_object(d.classid, d.objid, 0) END AS object,
          g.attname IS NOT NULL AS generated
        FROM (SELECT classid, objid, objsubid, refobjid, refobjsubid, deptype FROM pg_depend
              WHERE refclassid = 'pg_class'::regclass
            UNION ALL SELECT d.classid, d.objid, d.objsubid, c.oid, 0, d.deptype FROM pg_depend d
              JOIN pg_class c ON c.reltype = d.refobjid
              WHERE d.refclassid = 'pg_type'::regclass AND d.classid <> 'pg_type'::regclass
                AND d.objid <> c.oid AND c.reltype <> 0) d
          LEFT JOIN pg_attribute a ON a.attrelid = d.refobjid AND a.attnum = d.refobjsubid
            AND d.refobjsubid > 0
          LEFT JOIN pg_rewrite r ON d.classid = 'pg_rewrite'::regclass AND r.oid = d.objid
          LEFT JOIN pg_attribute g ON d.classid = 'pg_class'::regclass AND g.attrelid = d.objid
            AND g.attnum = d.objsubid AND g.attgenerated <> '' AND d.objid = d.refobjid
        WHERE d.refobjid = ANY ('{%s}'::oid[])
          AND (g.attname IS NOT NULL OR (d.deptype = 'n' AND d.classid IN ('pg_rewrite'::regclass,
            'pg_policy'::regclass, 'pg_trigger'::regclass, 'pg_proc'::regclass,
            'pg_publication_rel'::regclass)))
          AND (r.oid IS NULL OR r.ev_class <> d.refobjid OR a.attname IS NOT NULL)
        ORDER BY 1, 2, 5
      """;

  /** With what a view has apart from its query; for most, that is nothing. */
  private static final String VIEW_DETAILS =
      """
      SELECT c.oid::bigint, pg_get_viewdef(c.oid) || concat_ws(' ', '',
          'with ' || c.reloptions::text,
          (SELECT 'using ' || m.amname FROM pg_am m WHERE m.oid = c.relam AND m.amname <> 'heap'),
          (SELECT 'clustered on ' || x.relname FROM pg_index i JOIN pg_class x ON x.oid = i.indexrelid
            WHERE i.indrelid = c.oid AND i.indisclustered),
          (SELECT string_agg(concat_ws(' ', a.attname, 'default ' || pg_get_expr(d.adbin, d.adrelid),
                'statistics ' || nullif(a.attstattarget, -1)::text,
                'storage ' || CASE WHEN c.relkind = 'm' THEN nullif(a.attstorage, t.typstorage)::text END,
                'compression ' || nullif(a.attcompression::text, '')), ', ' ORDER BY a.attnum)
            FROM pg_attribute a JOIN pg_type t ON t.oid = a.atttypid
              LEFT JOIN pg_attrdef d ON d.adrelid = a.attrelid AND d.adnum = a.attnum
            WHERE a.attrelid = c.oid AND a.attnum > 0 AND (d.oid IS NOT NULL
              OR nullif(a.attstattarget, -1) IS NOT NULL OR a.attcompression <> ''
              OR (c.relkind = 'm' AND a.attstorage <> t.typstorage)))) FROM pg_class c\
      """;

  /** What CREATE OR REPLACE has to keep, one item in a line. */
  private static final Map<Kind, String> SHAPES =
      Map.of(
          Kind.VIEW,
          """
          SELECT c.oid::bigint, CASE WHEN NOT EXISTS (SELECT FROM pg_attrdef d WHERE d.adrelid = c.oid)
              THEN (SELECT coalesce(string_agg(concat_ws(' ', quote_ident(a.attname),
                  format_type(a.atttypid, a.atttypmod), a.attcollation::regcollation), E'\\n'
                  ORDER BY a.attnum), '')
                FROM pg_attribute a WHERE a.attrelid = c.oid AND a.attnum > 0) END FROM pg_class c\
          """,
          Kind.FUNCTION,
          """
          SELECT oid::bigint, CASE WHEN prokind <> 'a' THEN concat_ws(E'\\n', prokind,
              pg_get_function_result(oid), proallargtypes::regtype[]::text, proargmodes::text,
              proargnames::text, pronargdefaults) END FROM pg_proc\
          """);

  /** Null for the kinds that PostgreSQL has no such function for. */
  private static final Map<Kind, String> DEFINITIONS =
      Map.ofEntries(
          Map.entry(Kind.VIEW, VIEW_DETAILS),
          Map.entry(Kind.MATERIALIZED_VIEW, VIEW_DETAILS),
          Map.entry(
              Kind.FOREIGN_KEY, "SELECT oid::bigint, pg_get_constraintdef(oid) FROM pg_constraint"),
          Map.entry(
              Kind.TRIGGER,
              "SELECT oid::bigint, pg_get_triggerdef(oid) || CASE tgenabled WHEN 'O' THEN ''"
                  + " ELSE ' -- enabled: ' || tgenabled::text END FROM pg_trigger"),
          Map.entry(
              Kind.RULE,
              "SELECT oid::bigint, pg_get_ruledef(oid) || CASE ev_enabled WHEN 'O' THEN ''"
                  + " ELSE ' -- enabled: ' || ev_enabled::text END FROM pg_rewrite"),
          Map.entry(
              Kind.STATISTICS,
              "SELECT oid::bigint, pg_get_statisticsobjdef(oid) || coalesce(' target '"
                  + " || nullif(stxstattarget, -1), '') FROM pg_statistic_ext"),
          Map.entry(
              Kind.POLICY,
              """
              SELECT oid::bigint, concat_ws(' ', CASE WHEN polpermissive THEN 'permissive' ELSE 'restrictive' END,
                  polcmd::text, ARRAY(SELECT CASE WHEN r = 0 THEN 'public' ELSE pgscrape_role(r)::text END COLLATE "C"
                    FROM unnest(polroles) r ORDER BY 1)::text,
                  'using ' || pg_get_expr(polqual, polrelid),
                  'check ' || pg_get_expr(polwithcheck, polrelid)) FROM pg_policy\
              """),
          Map.entry(
              Kind.FUNCTION,
              "SELECT oid::bigint, CASE WHEN prokind <> 'a' THEN pg_get_functiondef(oid) END"
                  + " FROM pg_proc"),
          Map.entry(
              Kind.EXTENSION, "SELECT oid::bigint, 'version ' || extversion FROM pg_extension"));

  private CatalogModelReader() {}

  private record On<T>(long relation, T value) {}

  public static CatalogModel read(
      Snapshot snapshot, Selection selection, JobConfig.Include include) {
    var tables = selection.objects(Kind.TABLE);
    String oids = oids(tables);
    var columns = byRelation(snapshot.query(COLUMNS.formatted(oids), CatalogModelReader::column));
    var constraints =
        byRelation(snapshot.query(CONSTRAINTS.formatted(oids), CatalogModelReader::constraint));
    var models =
        snapshot
            .query(
                TABLES.formatted(oids),
                row -> {
                  long oid = row.getLong("relation");
                  DbObject table = selection.catalog().get(new ObjectId(ObjectId.CLASS, oid));
                  return new CatalogModel.Table(
                      table.schema(),
                      table.name(),
                      switch (row.getString("relpersistence")) {
                        case "u" -> "unlogged";
                        default -> "permanent";
                      },
                      row.getString("partition_key"),
                      row.getString("bound"),
                      parents(row),
                      strings(row.getArray("options")),
                      row.getString("replica_identity"),
                      row.getString("clustered"),
                      row.getBoolean("relrowsecurity"),
                      row.getBoolean("relforcerowsecurity"),
                      row.getString("amname"),
                      columns.getOrDefault(oid, List.of()),
                      constraints.getOrDefault(oid, List.of()));
                })
            .stream()
            .sorted(
                Comparator.comparing(CatalogModel.Table::schema)
                    .thenComparing(CatalogModel.Table::name))
            .toList();
    var enums =
        snapshot.query(
            ENUMS.formatted(oids(selection.objects(Kind.TYPE))),
            row ->
                new CatalogModel.EnumType(
                    row.getString("nspname"),
                    row.getString("typname"),
                    strings(row.getArray("labels"))));
    String types = oids(selection.objects(Kind.TYPE));
    var domainConstraints =
        byRelation(
            snapshot.query(DOMAIN_CONSTRAINTS.formatted(types), CatalogModelReader::constraint));
    var domains =
        snapshot.query(
            DOMAINS.formatted(types),
            row ->
                new CatalogModel.Domain(
                    row.getString("nspname"),
                    row.getString("typname"),
                    row.getString("base"),
                    row.getString("collation"),
                    row.getBoolean("typnotnull"),
                    row.getString("typdefault"),
                    domainConstraints.getOrDefault(row.getLong("relation"), List.of())));
    var identities = RestReader.identities(snapshot, selection);
    var others =
        selection.objects().stream()
            .filter(object -> !OWN_RECORD.contains(object.kind()))
            .filter(object -> object.kind() != Kind.TYPE || !object.detail().equals("enum"))
            .toList();
    return new CatalogModel(
        CatalogModel.FORMAT,
        snapshot.majorVersion(),
        models,
        snapshot.query(
            INDEXES.formatted(oids(selection.objects(Kind.INDEX))),
            row ->
                new CatalogModel.Index(
                    row.getString("nspname"),
                    row.getString("relname"),
                    new TableName(row.getString("table_schema"), row.getString("table_name")),
                    row.getString("definition"),
                    row.getBoolean("indisunique"),
                    row.getBoolean("indisvalid"),
                    row.getBoolean("partitioned"),
                    row.getString("parent"))),
        snapshot.query(
            SEQUENCES.formatted(oids(selection.objects(Kind.SEQUENCE)), oids),
            CatalogModelReader::sequence),
        enums,
        domains,
        definitions(snapshot, selection, others, identities),
        dependents(snapshot, selection, oids),
        new RestReader(snapshot, selection, identities).read(include));
  }

  private static final Set<Kind> OWN_RECORD =
      Set.of(Kind.TABLE, Kind.SCHEMA, Kind.INDEX, Kind.SEQUENCE);

  private static CatalogModel.Sequence sequence(ResultSet row) throws SQLException {
    boolean owned = row.getString("table_schema") != null;
    return new CatalogModel.Sequence(
        row.getString("nspname"),
        row.getString("relname"),
        row.getString("type"),
        row.getString("seqstart"),
        row.getString("seqincrement"),
        row.getString("seqmin"),
        row.getString("seqmax"),
        row.getString("seqcache"),
        row.getBoolean("seqcycle"),
        owned ? new TableName(row.getString("table_schema"), row.getString("table_name")) : null,
        owned ? row.getString("attname") : null,
        row.getBoolean("identity"));
  }

  private static List<CatalogModel.Dependent> dependents(
      Snapshot snapshot, Selection selection, String oids) {
    return snapshot.query(
        DEPENDENTS.formatted(oids),
        row -> {
          DbObject table =
              selection.catalog().get(new ObjectId(ObjectId.CLASS, row.getLong("relation")));
          DbObject user =
              selection
                  .catalog()
                  .ownerOf(new ObjectId(row.getLong("classid"), row.getLong("objid")));
          return new CatalogModel.Dependent(
              new TableName(table.schema(), table.name()),
              row.getString("attname"),
              row.getString("object"),
              row.getBoolean("generated"),
              user == null || !selection.kept().contains(user.id())
                  ? null
                  : ObjectKey.of(user, selection.catalog()));
        });
  }

  private static List<TableName> parents(ResultSet row) throws SQLException {
    var schemas = strings(row.getArray("parent_schemas"));
    var names = strings(row.getArray("parents"));
    return IntStream.range(0, names.size())
        .mapToObj(i -> new TableName(schemas.get(i), names.get(i)))
        .toList();
  }

  private static List<CatalogModel.Definition> definitions(
      Snapshot snapshot,
      Selection selection,
      List<DbObject> objects,
      Map<ObjectId, String> identities) {
    var texts = texts(snapshot, objects, DEFINITIONS);
    var shapes = texts(snapshot, objects, SHAPES);
    var definitions = new ArrayList<CatalogModel.Definition>();
    for (DbObject object : objects) {
      var key = ObjectKey.of(object, selection.catalog());
      definitions.add(
          new CatalogModel.Definition(
              key.kind(),
              key.schema(),
              key.name(),
              key.table(),
              texts.get(object.id()),
              RestReader.type(object),
              identities.get(object.id()),
              shapes.get(object.id())));
    }
    return definitions;
  }

  private static Map<ObjectId, String> texts(
      Snapshot snapshot, List<DbObject> objects, Map<Kind, String> queries) {
    var texts = new HashMap<ObjectId, String>();
    var byKind = objects.stream().collect(Collectors.groupingBy(DbObject::kind));
    byKind.forEach((kind, ofKind) -> {
      String sql = queries.get(kind);
      if (sql != null) {
        long catalog = ofKind.getFirst().id().catalog();
        // The id has another name in some catalogs, and is always the first column.
        snapshot
            .query(
                "SELECT id, definition FROM ("
                    + filtered(sql, oids(ofKind))
                    + ") AS q(id, definition)",
                row -> Map.entry(row.getLong(1), java.util.Optional.ofNullable(row.getString(2))))
            .forEach(entry ->
                texts.put(new ObjectId(catalog, entry.getKey()), entry.getValue().orElse(null)));
      }
    });
    return texts;
  }

  /** The functions fail or are slow on other objects, so the filter goes inside. */
  private static String filtered(String sql, String oids) {
    return sql + " WHERE " + id(sql) + " = ANY ('{" + oids + "}'::oid[])";
  }

  private static final Map<Kind, String> CATALOGS =
      Map.of(
          Kind.VIEW, "pg_class",
          Kind.MATERIALIZED_VIEW, "pg_class",
          Kind.TRIGGER, "pg_trigger",
          Kind.RULE, "pg_rewrite",
          Kind.STATISTICS, "pg_statistic_ext",
          Kind.POLICY, "pg_policy",
          Kind.FUNCTION, "pg_proc");

  /** Queries for the names of those that a target does not have with the same definition. */
  public static List<String> changed(List<CatalogModel.Definition> expected) {
    var queries = new ArrayList<String>();
    for (Kind kind : Kind.values()) {
      var values =
          expected.stream()
              .filter(d -> d.kind().equals(kind.label()) && d.definition() != null)
              .map(d ->
                  "(%s, md5(convert_to(%s, 'UTF8')))"
                      .formatted(SqlText.literal(d.identity()), SqlText.literal(d.definition())))
              .toList();
      if (values.isEmpty() || !CATALOGS.containsKey(kind)) {
        continue;
      }
      // This runs on the target, where roles have their own names.
      String sql = Snapshot.plain(DEFINITIONS.get(kind));
      queries.add(
          """
          SELECT v.a AS name FROM (VALUES
                %s) AS v(a, b)
              LEFT JOIN (SELECT (pg_identify_object('%s'::regclass, id::oid, 0)).identity,
                  md5(convert_to(definition, 'UTF8')) FROM (
                    %s WHERE %s >= 16384
                  ) AS o(id, definition)) AS q(a, b) ON q.a = v.a AND q.b = v.b
              WHERE q.a IS NULL\
          """
              .formatted(String.join(",\n      ", values), CATALOGS.get(kind), sql, id(sql)));
    }
    return queries;
  }

  private static String id(String sql) {
    return sql.contains("SELECT c.oid::bigint") ? "c.oid" : "oid";
  }

  private static On<CatalogModel.Constraint> constraint(ResultSet row) throws SQLException {
    return new On<>(
        row.getLong("relation"),
        new CatalogModel.Constraint(
            row.getString("conname"),
            row.getString("contype"),
            row.getString("definition"),
            row.getBoolean("local")));
  }

  private static On<CatalogModel.Column> column(ResultSet row) throws SQLException {
    int statistics = row.getInt("statistics");
    Integer target = row.wasNull() ? null : statistics;
    return new On<>(
        row.getLong("relation"),
        new CatalogModel.Column(
            row.getString("attname"),
            row.getString("type"),
            row.getBoolean("attnotnull"),
            row.getString("default_value"),
            row.getString("identity"),
            row.getString("generated"),
            row.getString("collation"),
            row.getString("storage"),
            row.getString("compression"),
            target,
            row.getBoolean("attislocal")));
  }

  private static <T> Map<Long, List<T>> byRelation(List<On<T>> values) {
    return values.stream()
        .collect(
            Collectors.groupingBy(
                On::relation, Collectors.mapping(On::value, Collectors.toList())));
  }

  private static String oids(List<DbObject> objects) {
    return objects.stream()
        .map(object -> String.valueOf(object.id().oid()))
        .collect(Collectors.joining(","));
  }

  private static List<String> strings(Array array) throws SQLException {
    return List.of((String[]) array.getArray());
  }
}
