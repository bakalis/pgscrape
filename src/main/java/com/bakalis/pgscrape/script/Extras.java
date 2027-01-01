package com.bakalis.pgscrape.script;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.catalog.ObjectId;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.selection.Selection;
import com.bakalis.pgscrape.snapshot.Snapshot;
import com.bakalis.pgscrape.snapshot.SqlText;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** What pg_dump never puts in an archive, read from the catalogs instead. */
public record Extras(
    List<Role> roles,
    List<Setting> databaseSettings,
    List<String> tablespaces,
    List<SchemaOwner> schemas,
    String encoding) {

  /** {@code special} names rights such as SUPERUSER, which are reported but not copied. */
  public record Role(String name, boolean login, boolean inherit, List<String> special) {}

  public record Setting(String name, String value) {}

  public record SchemaOwner(String name, String owner) {}

  private record RoleUse(ObjectId object, String role, char type) {}

  public static Extras read(Snapshot snapshot, Selection selection, JobConfig.Include include) {
    var settings =
        include.isOn("database_settings")
            ? snapshot.query(
                """
                SELECT split_part(c, '=', 1), substr(c, strpos(c, '=') + 1)
                  FROM pg_db_role_setting s JOIN pg_database d ON d.oid = s.setdatabase,
                    unnest(s.setconfig) AS c
                  WHERE s.setrole = 0 AND d.datname = current_database() ORDER BY 1
                """,
                row -> new Setting(row.getString(1), row.getString(2)))
            : List.<Setting>of();
    Set<String> tablespaces = new TreeSet<>();
    if (include.isOn("tablespaces")) {
      for (DbObject object : selection.objects()) {
        String name = selection.catalog().facts(object.id()).tablespace();
        if (object.kind().isRelation() && name != null) {
          tablespaces.add(name);
        }
      }
    }
    var kept = selection.objects(Kind.SCHEMA).stream().map(DbObject::name).toList();
    var schemas =
        snapshot
            .query(
                "SELECT nspname, pgscrape_role(nspowner) FROM pg_namespace ORDER BY 1",
                row -> new SchemaOwner(row.getString(1), row.getString(2)))
            .stream()
            .filter(schema -> kept.contains(schema.name()))
            .toList();
    return new Extras(
        roles(snapshot, selection, include),
        settings,
        List.copyOf(tablespaces),
        schemas,
        snapshot.queryOne("SHOW server_encoding"));
  }

  /** The roles that the written SQL names. */
  private static List<Role> roles(
      Snapshot snapshot, Selection selection, JobConfig.Include include) {
    var uses =
        snapshot.query(
            """
            SELECT s.classid::bigint, s.objid::bigint, r.rolname, s.deptype::text
              FROM pg_shdepend s JOIN pg_database d ON d.oid = s.dbid
                JOIN pg_roles r ON r.oid = s.refobjid
              WHERE d.datname = current_database() AND s.refclassid = 'pg_authid'::regclass
            UNION
            -- The first superuser has no entry there.
            SELECT o.classid, o.oid, r.rolname, 'o'
              FROM (SELECT 'pg_class'::regclass::oid::bigint AS classid, oid::bigint, relowner AS owner
                  FROM pg_class
                UNION ALL SELECT 'pg_proc'::regclass::oid, oid, proowner FROM pg_proc
                UNION ALL SELECT 'pg_type'::regclass::oid, oid, typowner FROM pg_type
                UNION ALL SELECT 'pg_namespace'::regclass::oid, oid, nspowner FROM pg_namespace) o
                JOIN pg_roles r ON r.oid = o.owner
              WHERE o.oid >= 16384 AND o.owner < 16384
            """,
            row ->
                new RoleUse(
                    new ObjectId(row.getLong(1), row.getLong(2)),
                    row.getString(3),
                    row.getString(4).charAt(0)));
    Set<String> names = new TreeSet<>();
    for (RoleUse use : uses) {
      if (!selection.kept().contains(use.object()) || use.role().startsWith("pg_")) {
        continue;
      }
      DbObject object = selection.catalog().get(use.object());
      boolean always =
          object != null
              && (object.kind() == Kind.USER_MAPPING || object.kind() == Kind.DEFAULT_PRIVILEGES);
      boolean named =
          switch (use.type()) {
            case 'o' -> always || include.isOn("owner");
            case 'a' -> always || include.isOn("privileges");
            default -> true;
          };
      if (named) {
        names.add(use.role());
      }
    }
    if (names.isEmpty()) {
      return List.of();
    }
    String list = names.stream().map(SqlText::literal).collect(Collectors.joining(", "));
    var sources = new TreeMap<String, String>();
    var roles =
        snapshot.query(
            """
            SELECT rolname, pgscrape_role(r.oid) AS name, rolcanlogin, rolinherit, rolsuper, rolcreatedb, rolcreaterole,
                rolreplication, rolbypassrls,
                EXISTS (SELECT FROM pg_auth_members m WHERE m.member = r.oid) AS member
              FROM pg_roles r WHERE rolname IN (%s) ORDER BY 2
            """
                .formatted(list),
            row -> {
              var special = new ArrayList<String>();
              for (String right :
                  List.of("super", "createdb", "createrole", "replication", "bypassrls")) {
                if (row.getBoolean("rol" + right)) {
                  special.add(right.equals("super") ? "SUPERUSER" : right.toUpperCase());
                }
              }
              if (row.getBoolean("member")) {
                special.add("memberships in other roles");
              }
              String name = row.getString("name");
              String other = sources.putIfAbsent(name, row.getString("rolname"));
              if (other != null) {
                throw new PgscrapeException(
                    "role_mappings: %s and %s are both used, and would both be %s on the target"
                        .formatted(other, row.getString("rolname"), name),
                    2,
                    null);
              }
              return new Role(
                  name, row.getBoolean("rolcanlogin"), row.getBoolean("rolinherit"), special);
            });
    // Predefined ones exist on every server.
    return roles.stream().filter(role -> !role.name().startsWith("pg_")).toList();
  }
}
