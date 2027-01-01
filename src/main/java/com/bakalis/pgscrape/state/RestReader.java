package com.bakalis.pgscrape.state;

import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.catalog.ObjectId;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.script.Extras;
import com.bakalis.pgscrape.selection.Selection;
import com.bakalis.pgscrape.snapshot.Snapshot;
import com.bakalis.pgscrape.state.CatalogModel.Foreign;
import com.bakalis.pgscrape.state.CatalogModel.Grant;
import com.bakalis.pgscrape.state.CatalogModel.Grants;
import com.bakalis.pgscrape.state.CatalogModel.Property;
import com.bakalis.pgscrape.state.CatalogModel.Target;
import com.bakalis.pgscrape.structure.SecretRedactor;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** Reads what goes with the objects of a selection: owners, grants, comments, options and uses. */
final class RestReader {
  /** Each row names an object, or a part of one, and one property of it. */
  private static final String PROPERTIES =
      """
      SELECT q.classid::bigint, q.objid::bigint, q.name, q.value,
          CASE WHEN q.classid = 'pg_class'::regclass THEN (SELECT a.attname FROM pg_attribute a
              WHERE a.attrelid = q.objid AND a.attnum = q.sub AND q.sub > 0)
            WHEN q.classid = 'pg_constraint'::regclass THEN (SELECT k.conname FROM pg_constraint k
              WHERE k.oid = q.objid) END AS sub,
          CASE WHEN q.classid = 'pg_class'::regclass THEN q.objid::regclass::text END AS relation
        FROM (
          SELECT classoid AS classid, objoid AS objid, objsubid AS sub, 'comment' AS name,
              description AS value FROM pg_description
          UNION ALL SELECT classoid, objoid, objsubid, 'label ' || provider, label FROM pg_seclabel
          UNION ALL SELECT 'pg_class'::regclass, c.oid, 0, 'tablespace', t.spcname
            FROM pg_class c JOIN pg_tablespace t ON t.oid = c.reltablespace
          UNION ALL SELECT o.classid, o.objid, 0, 'owner', pgscrape_role(o.owner) FROM (
            SELECT 'pg_class'::regclass::oid AS classid, oid AS objid, relowner AS owner FROM pg_class
              WHERE relkind IN ('r', 'p', 'v', 'm', 'f', 'S')
            UNION ALL SELECT 'pg_proc'::regclass, oid, proowner FROM pg_proc
            UNION ALL SELECT 'pg_type'::regclass, oid, typowner FROM pg_type
            UNION ALL SELECT 'pg_namespace'::regclass, oid, nspowner FROM pg_namespace
              WHERE nspname <> 'public'
            UNION ALL SELECT 'pg_operator'::regclass, oid, oprowner FROM pg_operator
            UNION ALL SELECT 'pg_opclass'::regclass, oid, opcowner FROM pg_opclass
            UNION ALL SELECT 'pg_opfamily'::regclass, oid, opfowner FROM pg_opfamily
            UNION ALL SELECT 'pg_collation'::regclass, oid, collowner FROM pg_collation
            UNION ALL SELECT 'pg_conversion'::regclass, oid, conowner FROM pg_conversion
            UNION ALL SELECT 'pg_ts_dict'::regclass, oid, dictowner FROM pg_ts_dict
            UNION ALL SELECT 'pg_ts_config'::regclass, oid, cfgowner FROM pg_ts_config
            UNION ALL SELECT 'pg_statistic_ext'::regclass, oid, stxowner FROM pg_statistic_ext
            UNION ALL SELECT 'pg_foreign_data_wrapper'::regclass, oid, fdwowner
              FROM pg_foreign_data_wrapper
            UNION ALL SELECT 'pg_foreign_server'::regclass, oid, srvowner FROM pg_foreign_server
            UNION ALL SELECT 'pg_language'::regclass, oid, lanowner FROM pg_language
            UNION ALL SELECT 'pg_publication'::regclass, oid, pubowner FROM pg_publication
            UNION ALL SELECT 'pg_subscription'::regclass, oid, subowner FROM pg_subscription
            UNION ALL SELECT 'pg_event_trigger'::regclass, oid, evtowner FROM pg_event_trigger) o) q
        WHERE q.objid >= 16384 OR q.classid = 'pg_namespace'::regclass
        ORDER BY q.classid, q.objid, q.sub, q.name
      """;

  /** Without the grantor, which only matters if others may pass on their rights. */
  private static final String GRANTS =
      """
      SELECT q.classid::bigint, q.objid::bigint, q.attname, pgscrape_role(q.owner) AS owner,
          x.grantee = q.owner AS to_owner,
          CASE WHEN x.grantee = 0 THEN '' ELSE pgscrape_role(x.grantee) END AS role,
          x.privilege_type, x.is_grantable, x.grantee IS NOT NULL AS found,
          NOT EXISTS (SELECT FROM aclexplode(acldefault(q.type, q.owner)) d
            WHERE d.grantee = q.owner AND d.privilege_type <> 'MAINTAIN'
              AND NOT EXISTS (SELECT FROM aclexplode(q.acl) e
                WHERE e.grantee = q.owner AND e.privilege_type = d.privilege_type)) AS owner_has_all
        FROM (
          SELECT 'pg_class'::regclass::oid AS classid, oid AS objid, NULL::name AS attname,
              relowner AS owner, relacl AS acl,
              CASE relkind WHEN 'S' THEN 's' ELSE 'r' END::"char" AS type FROM pg_class
          UNION ALL SELECT 'pg_class'::regclass, c.oid, a.attname, c.relowner, a.attacl, 'c'
            FROM pg_attribute a JOIN pg_class c ON c.oid = a.attrelid
          UNION ALL SELECT 'pg_proc'::regclass, oid, NULL, proowner, proacl, 'f' FROM pg_proc
          UNION ALL SELECT 'pg_type'::regclass, oid, NULL, typowner, typacl, 'T' FROM pg_type
          UNION ALL SELECT 'pg_namespace'::regclass, oid, NULL, nspowner, nspacl, 'n'
            FROM pg_namespace
          UNION ALL SELECT 'pg_language'::regclass, oid, NULL, lanowner, lanacl, 'l' FROM pg_language
          UNION ALL SELECT 'pg_foreign_data_wrapper'::regclass, oid, NULL, fdwowner, fdwacl, 'F'
            FROM pg_foreign_data_wrapper
          UNION ALL SELECT 'pg_foreign_server'::regclass, oid, NULL, srvowner, srvacl, 'S'
            FROM pg_foreign_server
          UNION ALL SELECT 'pg_default_acl'::regclass, oid, NULL, defaclrole, defaclacl,
              CASE defaclobjtype WHEN 'S' THEN 's' ELSE defaclobjtype END FROM pg_default_acl) q
          LEFT JOIN LATERAL aclexplode(q.acl) x ON true
        WHERE q.acl IS NOT NULL AND (q.objid >= 16384 OR q.classid = 'pg_namespace'::regclass)
        ORDER BY 1, 2, 3, 6, 7
      """;

  private static final String DEFAULT_PRIVILEGES =
      """
      SELECT a.oid::bigint, 'FOR ROLE ' || quote_ident(pgscrape_role(a.defaclrole))
            || coalesce(' IN SCHEMA ' || quote_ident(n.nspname), ''),
          CASE a.defaclobjtype WHEN 'r' THEN 'TABLES' WHEN 'S' THEN 'SEQUENCES'
            WHEN 'f' THEN 'FUNCTIONS' WHEN 'T' THEN 'TYPES' WHEN 'n' THEN 'SCHEMAS'
            ELSE 'LARGE OBJECTS' END
        FROM pg_default_acl a LEFT JOIN pg_namespace n ON n.oid = a.defaclnamespace
      """;

  /** The options that newer versions added are read by name. */
  private static final String PUBLICATIONS =
      """
      SELECT p.oid::bigint, p.pubname,
          concat_ws(' ', CASE WHEN p.puballtables THEN 'all tables' END,
            CASE WHEN (to_jsonb(p) ->> 'puballsequences')::bool THEN 'all sequences' END,
            (SELECT 'except ' || string_agg(r.prrelid::regclass::text, ', '
                ORDER BY r.prrelid::regclass::text COLLATE "C")
              FROM pg_publication_rel r
              WHERE r.prpubid = p.oid AND (to_jsonb(r) ->> 'prexcept')::bool)) AS scope,
          format('publish = %L, publish_via_partition_root = %s', concat_ws(', ',
              CASE WHEN p.pubinsert THEN 'insert' END, CASE WHEN p.pubupdate THEN 'update' END,
              CASE WHEN p.pubdelete THEN 'delete' END, CASE WHEN p.pubtruncate THEN 'truncate' END),
            p.pubviaroot::text)
            || CASE to_jsonb(p) ->> 'pubgencols' WHEN 's' THEN ', publish_generated_columns = stored' ELSE '' END AS options
        FROM pg_publication p ORDER BY 2
      """;

  private static final String MEMBERS =
      """
      SELECT 'pg_publication_rel'::regclass::oid::bigint AS catalog, r.oid::bigint AS oid,
          r.prpubid::bigint AS publication, n.nspname, c.relname,
          'TABLE ' || r.prrelid::regclass || coalesce(' (' || (SELECT string_agg(quote_ident(a.attname),
              ', ' ORDER BY a.attnum) FROM pg_attribute a
            WHERE a.attrelid = r.prrelid AND a.attnum = ANY (r.prattrs)) || ')', '')
            || coalesce(' WHERE (' || pg_get_expr(r.prqual, r.prrelid) || ')', '') AS definition
        FROM pg_publication_rel r JOIN pg_class c ON c.oid = r.prrelid
          JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE (to_jsonb(r) ->> 'prexcept')::bool IS NOT TRUE
      UNION ALL
      SELECT 'pg_publication_namespace'::regclass::oid, m.oid, m.pnpubid, n.nspname, NULL,
          'TABLES IN SCHEMA ' || quote_ident(n.nspname)
        FROM pg_publication_namespace m JOIN pg_namespace n ON n.oid = m.pnnspid
      ORDER BY 6
      """;

  private static final String FOREIGN =
      """
      SELECT 'pg_foreign_data_wrapper'::regclass::oid::bigint AS catalog, w.oid::bigint AS oid,
          'FOREIGN DATA WRAPPER' AS type, quote_ident(w.fdwname) AS identity,
          concat_ws(' ', w.fdwhandler::regproc, w.fdwvalidator::regproc) AS fixed,
          NULL AS version, o.option_name, o.option_value
        FROM pg_foreign_data_wrapper w LEFT JOIN LATERAL pg_options_to_table(w.fdwoptions) o ON true
      UNION ALL
      SELECT 'pg_foreign_server'::regclass::oid, s.oid, 'SERVER', quote_ident(s.srvname),
          concat_ws(' ', 'type', s.srvtype, 'wrapper', w.fdwname), s.srvversion,
          o.option_name, o.option_value
        FROM pg_foreign_server s JOIN pg_foreign_data_wrapper w ON w.oid = s.srvfdw
          LEFT JOIN LATERAL pg_options_to_table(s.srvoptions) o ON true
      UNION ALL
      SELECT 'pg_user_mapping'::regclass::oid, m.umid, 'USER MAPPING',
          'FOR ' || CASE WHEN m.umuser = 0 THEN 'PUBLIC' ELSE quote_ident(pgscrape_role(m.umuser)) END
            || ' SERVER ' || quote_ident(m.srvname), '', NULL, o.option_name, o.option_value
        FROM pg_user_mappings m LEFT JOIN LATERAL pg_options_to_table(m.umoptions) o ON true
      ORDER BY 3, 4, 7
      """;

  private final Snapshot snapshot;
  private final Selection selection;
  private final Map<ObjectId, String> identities;

  RestReader(Snapshot snapshot, Selection selection, Map<ObjectId, String> identities) {
    this.snapshot = snapshot;
    this.selection = selection;
    this.identities = identities;
  }

  /** The names that SQL needs, by PostgreSQL's own function. */
  static Map<ObjectId, String> identities(Snapshot snapshot, Selection selection) {
    var objects = selection.objects();
    var identities = new HashMap<ObjectId, String>();
    snapshot
        .query(
            """
            SELECT k.classid::bigint, k.objid::bigint,
                CASE WHEN m.umuser <> 0 THEN pgscrape_role(m.umuser) || substr(i.identity, length(m.usename) + 1)
                  WHEN a.oid IS NOT NULL THEN 'for role ' || quote_ident(pgscrape_role(a.defaclrole))
                    || substr(i.identity, length('for role ' || quote_ident(pg_get_userbyid(a.defaclrole))) + 1)
                  ELSE i.identity END
              FROM unnest('{%s}'::oid[], '{%s}'::oid[]) AS k(classid, objid)
                CROSS JOIN LATERAL pg_identify_object(k.classid, k.objid, 0) i
                LEFT JOIN pg_user_mappings m ON k.classid = 'pg_user_mapping'::regclass AND m.umid = k.objid
                LEFT JOIN pg_default_acl a ON k.classid = 'pg_default_acl'::regclass AND a.oid = k.objid
            """
                .formatted(
                    objects.stream()
                        .map(o -> String.valueOf(o.id().catalog()))
                        .collect(Collectors.joining(",")),
                    objects.stream()
                        .map(o -> String.valueOf(o.id().oid()))
                        .collect(Collectors.joining(","))),
            row -> Map.entry(id(row), String.valueOf(row.getString(3))))
        .forEach(entry -> identities.put(entry.getKey(), entry.getValue()));
    return identities;
  }

  /** The kind as DROP, COMMENT ON and ALTER ... OWNER TO want it. */
  static String type(DbObject object) {
    return switch (object.kind()) {
      case FUNCTION ->
          switch (object.detail()) {
            case "procedure" -> "PROCEDURE";
            // For an aggregate, only this takes a plain list of types.
            case "aggregate" -> "ROUTINE";
            default -> "FUNCTION";
          };
      case TYPE -> object.detail().equals("domain") ? "DOMAIN" : "TYPE";
      case TEXT_SEARCH -> "TEXT SEARCH " + object.detail().toUpperCase();
      case STATISTICS -> "STATISTICS";
      case FOREIGN_SERVER -> "SERVER";
      case FOREIGN_KEY -> "CONSTRAINT";
      default -> object.kind().label().toUpperCase();
    };
  }

  CatalogModel.Rest read(JobConfig.Include include) {
    var extras = Extras.read(snapshot, selection, include);
    return new CatalogModel.Rest(
        selection.objects(Kind.SCHEMA).stream().map(DbObject::name).sorted().toList(),
        uses(),
        properties(),
        grants(),
        publications(),
        foreign(),
        extras.databaseSettings().stream()
            .map(s -> new CatalogModel.Setting(s.name(), s.value()))
            .toList(),
        extras.roles().stream().map(Extras.Role::name).toList(),
        snapshot.queryOne("SELECT EXISTS (SELECT FROM pg_default_acl)").equals("t"));
  }

  private static ObjectId id(ResultSet row) throws SQLException {
    return new ObjectId(row.getLong(1), row.getLong(2));
  }

  private ObjectKey key(DbObject object) {
    return ObjectKey.of(object, selection.catalog());
  }

  private boolean isKept(DbObject object) {
    return object != null && selection.kept().contains(object.id());
  }

  private List<CatalogModel.Use> uses() {
    return selection.catalog().uses().stream()
        .filter(use -> isKept(use.needs()))
        .map(use ->
            new CatalogModel.Use(
                key(use.needs()),
                isKept(use.user()) ? key(use.user()) : null,
                key(use.user()).full(),
                use.attached()))
        .toList();
  }

  /**
   * Null for what is not copied, or has no name in SQL.
   *
   * @param sub name of a column or constraint, or null
   * @param relation name of the table, view or index if it is one
   */
  private Target target(ObjectId id, String sub, String relation) {
    DbObject object = selection.catalog().get(id);
    DbObject owner = selection.catalog().ownerOf(id);
    if (id.catalog() == ObjectId.CONSTRAINT) {
      if (object != null) {
        owner = selection.catalog().get(object.parent());
        if (!isKept(object)) {
          return null;
        }
      }
      return isKept(owner)
          ? new Target(
              object == null ? key(owner) : key(object),
              "CONSTRAINT",
              (owner.kind() == Kind.TYPE ? "DOMAIN " : "") + identities.get(owner.id()),
              sub)
          : null;
    }
    if (!isKept(owner)) {
      return null;
    }
    if (sub != null) {
      return new Target(key(owner), "COLUMN", identities.get(owner.id()), sub);
    }
    if (object == null) {
      // The index of a constraint, which has the same name.
      return owner.kind() == Kind.TABLE && relation != null
          ? new Target(key(owner), "INDEX", relation, null)
          : null;
    }
    // CREATE EXTENSION brings the comment. The others have no name that SQL could use.
    if (object.kind() == Kind.EXTENSION || object.kind() == Kind.USER_MAPPING) {
      return null;
    }
    return new Target(key(object), type(object), identities.get(id), null);
  }

  private List<Property> properties() {
    var properties = new ArrayList<Property>();
    snapshot
        .query(
            PROPERTIES,
            row -> {
              ObjectId id = id(row);
              String name = row.getString("name");
              Target target = target(id, row.getString("sub"), row.getString("relation"));
              DbObject object = selection.catalog().get(id);
              boolean follows =
                  name.equals("owner")
                      && (object == null
                          || (object.kind() == Kind.SEQUENCE
                              && object.parent() != null
                              && selection.kept().contains(object.parent())));
              return target == null || follows
                  ? List.<Property>of()
                  : List.of(new Property(target, name, row.getString("value")));
            })
        .forEach(properties::addAll);
    properties.sort(
        Comparator.comparing((Property p) -> p.target().toString()).thenComparing(Property::name));
    return properties;
  }

  private List<Grants> grants() {
    var defaults = new HashMap<ObjectId, Target>();
    long catalog = Long.parseLong(snapshot.queryOne("SELECT 'pg_default_acl'::regclass::oid"));
    snapshot.query(
        DEFAULT_PRIVILEGES,
        row -> {
          var id = new ObjectId(catalog, row.getLong(1));
          DbObject object = selection.catalog().get(id);
          return isKept(object)
              ? defaults.put(
                  id,
                  new Target(key(object), "DEFAULT " + row.getString(3), row.getString(2), null))
              : null;
        });
    var found = new LinkedHashMap<Target, List<Grant>>();
    var owners = new HashMap<Target, String>();
    snapshot.query(
        GRANTS,
        row -> {
          ObjectId id = id(row);
          Target target =
              id.catalog() == catalog
                  ? defaults.get(id)
                  : target(id, row.getString("attname"), null);
          if (target == null || (selection.catalog().get(id) == null && target.sub() == null)) {
            return null;
          }
          owners.put(target, row.getString("owner"));
          var list = found.computeIfAbsent(target, key -> new ArrayList<>());
          boolean all = row.getBoolean("owner_has_all") && target.sub() == null;
          if (!row.getBoolean("found")) {
            return null;
          }
          Grant grant =
              row.getBoolean("to_owner")
                  ? new Grant(null, all ? "ALL" : row.getString("privilege_type"), false)
                  : new Grant(
                      row.getString("role"),
                      row.getString("privilege_type"),
                      row.getBoolean("is_grantable"));
          if (!list.contains(grant)) {
            list.add(grant);
          }
          return null;
        });
    return found.entrySet().stream()
        .map(entry -> new Grants(entry.getKey(), owners.get(entry.getKey()), entry.getValue()))
        .sorted(Comparator.comparing(grants -> grants.target().toString()))
        .toList();
  }

  private List<CatalogModel.Publication> publications() {
    var members = new HashMap<Long, List<CatalogModel.Member>>();
    var outside = new HashMap<Long, Integer>();
    snapshot.query(
        MEMBERS,
        row -> {
          long publication = row.getLong("publication");
          if (selection.kept().contains(id(row))) {
            boolean table = row.getString("relname") != null;
            members
                .computeIfAbsent(publication, key -> new ArrayList<>())
                .add(
                    new CatalogModel.Member(
                        table
                            ? new TableName(row.getString("nspname"), row.getString("relname"))
                            : null,
                        table ? null : row.getString("nspname"),
                        row.getString("definition")));
          } else {
            outside.merge(publication, 1, Integer::sum);
          }
          return null;
        });
    var kept =
        selection.objects(Kind.PUBLICATION).stream()
            .map(DbObject::name)
            .collect(Collectors.toSet());
    return snapshot
        .query(
            PUBLICATIONS,
            row ->
                new CatalogModel.Publication(
                    row.getString("pubname"),
                    row.getString("scope"),
                    row.getString("options"),
                    members.getOrDefault(row.getLong(1), List.of()),
                    outside.getOrDefault(row.getLong(1), 0)))
        .stream()
        .filter(publication -> kept.contains(publication.name()))
        .toList();
  }

  private List<Foreign> foreign() {
    var found = new LinkedHashMap<ObjectId, Foreign>();
    snapshot.query(
        FOREIGN,
        row -> {
          DbObject object = selection.catalog().get(id(row));
          if (!isKept(object)) {
            return null;
          }
          var foreign =
              found.computeIfAbsent(
                  object.id(),
                  id -> {
                    try {
                      return new Foreign(
                          key(object),
                          row.getString("type"),
                          row.getString("identity"),
                          row.getString("fixed"),
                          row.getString("version"),
                          new ArrayList<>());
                    } catch (SQLException e) {
                      throw new IllegalStateException(e);
                    }
                  });
          String option = row.getString("option_name");
          if (option != null) {
            boolean secret = SecretRedactor.isSecret(object.kind() == Kind.USER_MAPPING, option);
            foreign
                .options()
                .add(
                    new CatalogModel.Option(option, secret ? null : row.getString("option_value")));
          }
          return null;
        });
    return List.copyOf(found.values());
  }
}
