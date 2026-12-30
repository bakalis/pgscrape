package com.bakalis.pgscrape.schemadiff;

import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.config.JobConfig.Locks;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.script.Blocks;
import com.bakalis.pgscrape.script.ExportScripts;
import com.bakalis.pgscrape.snapshot.SqlText;
import com.bakalis.pgscrape.state.CatalogModel;
import com.bakalis.pgscrape.state.CatalogModel.Grant;
import com.bakalis.pgscrape.state.CatalogModel.Grants;
import com.bakalis.pgscrape.state.CatalogModel.Property;
import com.bakalis.pgscrape.state.CatalogModel.Target;
import com.bakalis.pgscrape.state.ObjectKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Compares comments, labels, owners, tablespaces and grants. Runs last: an object that is made anew
 * has lost all of them, so they are written again, those of the baseline if their setting is off.
 */
final class PropertyDiff {
  private final CatalogModel source;
  private final CatalogModel baseline;
  private final JobConfig.Include include;
  private final SchemaChanges out;
  private final Set<ObjectKey> sourceKeys;
  private final Set<ObjectKey> baselineKeys;
  private final Map<ObjectKey, String> sourceOwners;
  private final Map<ObjectKey, String> baselineOwners;

  PropertyDiff(CatalogModel source, CatalogModel baseline, JobConfig config, SchemaChanges out) {
    this.source = source;
    this.baseline = baseline;
    this.include = config.include();
    this.out = out;
    this.sourceKeys = keys(source);
    this.baselineKeys = keys(baseline);
    this.sourceOwners = owners(source);
    this.baselineOwners = owners(baseline);
  }

  private static Set<ObjectKey> keys(CatalogModel model) {
    var keys = new HashSet<ObjectKey>();
    model.tables().forEach(t -> keys.add(ObjectKey.table(t.id())));
    model.indexes().forEach(i -> keys.add(new ObjectKey("index", i.schema(), i.name(), i.table())));
    model.sequences().forEach(s -> keys.add(new ObjectKey("sequence", s.schema(), s.name(), null)));
    model.enums().forEach(e -> keys.add(new ObjectKey("type", e.schema(), e.name(), null)));
    model.objects().forEach(o -> keys.add(o.key()));
    model.rest().schemas().forEach(name -> keys.add(ObjectKey.schema(name)));
    return keys;
  }

  private static Map<ObjectKey, String> owners(CatalogModel model) {
    return model.rest().properties().stream()
        .filter(p -> p.name().equals("owner"))
        .collect(Collectors.toMap(p -> p.target().object(), Property::value, (a, b) -> a));
  }

  void compare() {
    for (String name : names()) {
      properties(name);
    }
    grants();
  }

  /** Owners first, because grants of the old one move to the new one. */
  private Set<String> names() {
    var names = new LinkedHashSet<>(List.of("owner", "tablespace", "comment"));
    names.addAll(
        source.rest().properties().stream()
            .map(Property::name)
            .collect(Collectors.toCollection(TreeSet::new)));
    names.addAll(
        baseline.rest().properties().stream()
            .map(Property::name)
            .collect(Collectors.toCollection(TreeSet::new)));
    return names;
  }

  private static String setting(String name) {
    return switch (name) {
      case "owner" -> "owner";
      case "tablespace" -> "tablespaces";
      case "comment" -> "comments";
      default -> "security_labels";
    };
  }

  private static TableName id(ObjectKey key) {
    return new TableName(key.schema() == null ? "" : key.schema(), key.name());
  }

  /** True if the script creates the object, so that it starts with nothing. */
  private boolean isNew(Target target) {
    ObjectKey key = target.object();
    if (out.created.contains(key) || !baselineKeys.contains(key)) {
      return true;
    }
    TableName owner = key.table() != null ? key.table() : id(key);
    return switch (target.type()) {
      case "COLUMN" -> out.newColumns(id(key)).containsKey(target.sub());
      case "CONSTRAINT" ->
          out.addedConstraints.getOrDefault(owner, Set.of()).contains(target.sub());
      case "INDEX" ->
          isBuiltLater(target)
              || out.addedConstraints.values().stream()
                  .anyMatch(names -> names.contains(indexName(target)));
      case "SEQUENCE" -> out.newSequences.contains(id(key));
      default -> false;
    };
  }

  /** The name of the index of a constraint, which has no key of its own. */
  private static String indexName(Target target) {
    String identity = target.identity();
    return identity.substring(identity.lastIndexOf('.') + 1).replace("\"", "");
  }

  private boolean isBuiltLater(Target target) {
    return target.object().kind().equals("index") && out.builtLater.contains(id(target.object()));
  }

  /** The archive has what goes with new objects, except for schemas and constraints of old ones. */
  private boolean isInArchive(Target target) {
    return out.created.contains(target.object()) && !target.type().startsWith("DEFAULT ");
  }

  /** True if the source has the object as well, with the column or constraint. */
  private boolean remains(Target target) {
    ObjectKey key = target.object();
    if (!sourceKeys.contains(key)) {
      return false;
    }
    if (target.sub() == null) {
      return true;
    }
    for (var table : source.tables()) {
      if (ObjectKey.table(table.id()).equals(key)) {
        return target.type().equals("COLUMN")
            ? table.columns().stream().anyMatch(c -> c.name().equals(target.sub()))
            : table.constraints().stream().anyMatch(c -> c.name().equals(target.sub()));
      }
    }
    for (var domain : source.domains()) {
      if (key.kind().equals("type") && domain.id().equals(id(key))) {
        return domain.constraints().stream().anyMatch(c -> c.name().equals(target.sub()));
      }
    }
    return source.objects().stream()
        .filter(object -> object.key().equals(key))
        .anyMatch(object ->
            object.shape() == null
                || (object.shape() + "\n").contains(Renames.quoted(target.sub()) + " "));
  }

  private List<String> phase(Target target) {
    if (target.type().equals("EVENT TRIGGER")) {
      return out.database;
    }
    return isBuiltLater(target) ? out.concurrently : out.last;
  }

  private static String label(Target target) {
    String sub = target.sub() == null ? "" : ": " + target.type().toLowerCase() + " ";
    return target.object().full()
        + (target.sub() == null || target.object().kind().equals("foreign key")
            ? ""
            : sub + target.sub());
  }

  /** With the names that the script needs after its changes. */
  private static String sql(Target target) {
    return switch (target.type()) {
      case "COLUMN" -> "COLUMN " + target.identity() + "." + SqlText.name(target.sub());
      case "CONSTRAINT" -> "CONSTRAINT " + SqlText.name(target.sub()) + " ON " + target.identity();
      default -> target.type() + " " + target.identity();
    };
  }

  private static Map<Target, String> values(CatalogModel model, String name) {
    return model.rest().properties().stream()
        .filter(p -> p.name().equals(name))
        .collect(
            Collectors.toMap(Property::target, Property::value, (a, b) -> a, LinkedHashMap::new));
  }

  private void properties(String name) {
    boolean on = include.isOn(setting(name));
    var after = values(source, name);
    var before = values(baseline, name);
    var targets = new LinkedHashSet<>(after.keySet());
    targets.addAll(before.keySet());
    for (Target target : targets) {
      boolean isNew = isNew(target);
      if ((on && isInArchive(target)) || !remains(target)) {
        continue;
      }
      String old = before.get(target);
      String wanted = on ? after.get(target) : old;
      if (Objects.equals(wanted, isNew ? null : old)) {
        continue;
      }
      if (on && !Objects.equals(wanted, old)) {
        change(
            SchemaDiff.differs(label(target), name, quoted(name, wanted), quoted(name, old)),
            locks(name, target));
      }
      if (name.equals("tablespace") && !on) {
        out.notes.add(label(target) + " was in tablespace " + old + ". It is made anew elsewhere.");
        continue;
      }
      phase(target).add(statement(name, target, wanted));
    }
  }

  private void change(String text, Locks locks) {
    out.changes.add(new Change(text, locks, null, null));
  }

  private static String quoted(String name, String value) {
    boolean isName = name.equals("owner") || name.equals("tablespace");
    return value == null || isName ? value : "'" + value + "'";
  }

  private static Locks locks(String name, Target target) {
    boolean relation = target.type().matches("TABLE|VIEW|MATERIALIZED VIEW|FOREIGN TABLE|SEQUENCE");
    return switch (name) {
      case "tablespace" -> Locks.ANY;
      case "owner" -> relation ? Locks.BRIEF : Locks.NONE;
      default -> Locks.NONE;
    };
  }

  private static String statement(String name, Target target, String value) {
    String literal = value == null ? "NULL" : SqlText.literal(value);
    return switch (name) {
      case "comment" -> "COMMENT ON " + sql(target) + " IS " + literal + ";";
      case "owner" -> "ALTER " + sql(target) + " OWNER TO " + SqlText.name(value) + ";";
      case "tablespace" ->
          value != null
              ? "ALTER " + sql(target) + " SET TABLESPACE " + SqlText.name(value) + ";"
              : defaultTablespace(sql(target));
      default ->
          "SECURITY LABEL FOR "
              + SqlText.name(name.substring("label ".length()))
              + " ON "
              + sql(target)
              + " IS "
              + literal
              + ";";
    };
  }

  private static String defaultTablespace(String object) {
    return Blocks.run(
            """
            BEGIN
              EXECUTE (SELECT format('ALTER %%s SET TABLESPACE %%I', %s, t.spcname)
                FROM pg_database d JOIN pg_tablespace t ON t.oid = d.dattablespace
                WHERE d.datname = current_database());
            END\
            """
                .formatted(SqlText.literal(object)))
        .strip();
  }

  // Grants

  private static final Set<String> USABLE_BY_ALL =
      Set.of("TYPE", "DOMAIN", "LANGUAGE", "DEFAULT TYPES");
  private static final Set<String> FUNCTIONS =
      Set.of("FUNCTION", "PROCEDURE", "ROUTINE", "DEFAULT FUNCTIONS");

  /** What PostgreSQL gives if nobody says otherwise. */
  private static Set<Grant> byDefault(Target target) {
    var grants = new LinkedHashSet<Grant>();
    if (target.sub() != null || target.identity().contains(" IN SCHEMA ")) {
      return grants;
    }
    grants.add(new Grant(null, "ALL", false));
    if (USABLE_BY_ALL.contains(target.type())) {
      grants.add(new Grant("", "USAGE", false));
    } else if (FUNCTIONS.contains(target.type())) {
      grants.add(new Grant("", "EXECUTE", false));
    }
    return grants;
  }

  private static Map<Target, Grants> grants(CatalogModel model) {
    return model.rest().grants().stream()
        .collect(Collectors.toMap(Grants::target, g -> g, (a, b) -> a, LinkedHashMap::new));
  }

  private void grants() {
    var after = grants(source);
    var before = grants(baseline);
    var targets = new LinkedHashSet<>(after.keySet());
    targets.addAll(before.keySet());
    if (baseline.rest().defaultPrivileges()) {
      // Even an object without grants gets some there.
      for (var property : source.rest().properties()) {
        if (property.name().equals("owner")
            && hasGrants(property.target())
            && out.created.contains(property.target().object())) {
          targets.add(property.target());
        }
      }
    }
    // Revoking a right on a table takes the same right on its columns along. So the columns come
    // after the tables, and all grants after that.
    var taken = new HashMap<ObjectKey, Set<Grant>>();
    var given = new ArrayList<String>();
    var ordered =
        targets.stream().sorted(Comparator.comparing((Target t) -> t.sub() != null)).toList();
    for (Target target : ordered) {
      boolean defaults = target.type().startsWith("DEFAULT ");
      boolean on = include.isOn(defaults ? "default_privileges" : "privileges");
      if (!defaults && !remains(target)) {
        continue;
      }
      if (defaults && !on) {
        continue;
      }
      boolean isNew = !defaults && isNew(target);
      boolean existed = baselineKeys.contains(target.object());
      boolean surprising = isNew && baseline.rest().defaultPrivileges() && target.sub() == null;
      var lost = target.sub() == null ? null : taken.get(target.object());
      if (lost == null
          && ((on && isInArchive(target) && !surprising) || (!on && !(isNew && existed)))) {
        continue;
      }
      var old = set(before.get(target), target);
      var wanted = on ? set(after.get(target), target) : old;
      String owner = owner(target, after.get(target), before.get(target));
      // Rights that a role has as the owner on one side only.
      wanted = wanted.stream().filter(g -> !owner.equals(g.role())).collect(ordered());
      old.removeIf(g -> owner.equals(g.role()));
      if (on && !wanted.equals(old) && !isInArchive(target)) {
        change(label(target) + ": " + inWords(wanted, old), Locks.NONE);
      }
      var statements = phase(target);
      if (surprising || (isNew && !on)) {
        if (target.sub() == null) {
          statements.add(revokeAll(target));
          taken.put(target.object(), Set.of());
        }
        grant(given, target, owner, wanted);
        continue;
      }
      var start = isNew ? byDefault(target) : new LinkedHashSet<>(old);
      if (lost != null) {
        start.removeIf(g -> lost.isEmpty() || lost.stream().anyMatch(l -> isTaken(g, l)));
      }
      var present = wanted;
      var gone = start.stream().filter(g -> !present.contains(g)).collect(ordered());
      revoke(statements, target, owner, gone);
      if (target.sub() == null && !gone.isEmpty()) {
        taken.put(target.object(), gone);
      }
      grant(
          given, target, owner, wanted.stream().filter(g -> !start.contains(g)).collect(ordered()));
    }
    out.last.addAll(given);
  }

  private static boolean isTaken(Grant onColumn, Grant onTable) {
    return Objects.equals(onColumn.role(), onTable.role())
        && (onTable.privilege().equals("ALL") || onTable.privilege().equals(onColumn.privilege()));
  }

  private static java.util.stream.Collector<Grant, ?, Set<Grant>> ordered() {
    return Collectors.toCollection(LinkedHashSet::new);
  }

  private static Set<Grant> set(Grants grants, Target target) {
    return grants == null ? byDefault(target) : new LinkedHashSet<>(grants.list());
  }

  /** Who owns the object once the script has run. */
  private String owner(Target target, Grants after, Grants before) {
    ObjectKey key = target.object();
    boolean moved = include.isOn("owner") || !baselineKeys.contains(key);
    String owner = (moved ? sourceOwners : baselineOwners).get(key);
    if (owner == null) {
      Grants known = moved && after != null || before == null ? after : before;
      owner = known == null ? "" : known.owner();
    }
    return owner;
  }

  private static String inWords(Set<Grant> wanted, Set<Grant> old) {
    var words = new ArrayList<String>();
    byRole(wanted, old).forEach((role, list) -> words.add(role + " gets " + list));
    byRole(old, wanted).forEach((role, list) -> words.add(role + " loses " + list));
    return "privileges: " + String.join("; ", words);
  }

  private static Map<String, String> byRole(Set<Grant> of, Set<Grant> without) {
    var roles = new TreeMap<String, String>();
    of.stream()
        .filter(g -> !without.contains(g))
        .forEach(g ->
            roles.merge(
                g.role() == null ? "the owner" : g.role().isEmpty() ? "everyone" : g.role(),
                g.privilege() + (g.grantable() ? " with grant option" : ""),
                (a, b) -> a + ", " + b));
    return roles;
  }

  private static void grant(
      List<String> statements, Target target, String owner, Set<Grant> grants) {
    grouped(grants, owner)
        .forEach((role, privileges) -> {
          boolean option = role.startsWith("+");
          statements.add(
              prefix(target)
                  + "GRANT "
                  + privileges(target, privileges)
                  + " ON "
                  + place(target)
                  + " TO "
                  + role.substring(1)
                  + (option ? " WITH GRANT OPTION;" : ";"));
        });
  }

  private static void revoke(
      List<String> statements, Target target, String owner, Set<Grant> grants) {
    grouped(grants, owner)
        .forEach((role, privileges) ->
            statements.add(
                prefix(target)
                    + "REVOKE "
                    + privileges(target, privileges)
                    + " ON "
                    + place(target)
                    + " FROM "
                    + role.substring(1)
                    + ";"));
  }

  /** By the role in SQL, with a plus in front if it may pass the rights on, or else a minus. */
  private static Map<String, List<String>> grouped(Set<Grant> grants, String owner) {
    var groups = new TreeMap<String, List<String>>();
    for (Grant grant : grants) {
      String role = grant.role() == null ? owner : grant.role();
      groups
          .computeIfAbsent(
              (grant.grantable() ? "+" : "-") + (role.isEmpty() ? "PUBLIC" : SqlText.name(role)),
              key -> new ArrayList<>())
          .add(grant.privilege());
    }
    return groups;
  }

  private static String privileges(Target target, List<String> privileges) {
    if (target.sub() == null) {
      return String.join(", ", privileges);
    }
    return privileges.stream()
        .map(p -> p + " (" + SqlText.name(target.sub()) + ")")
        .collect(Collectors.joining(", "));
  }

  private static String prefix(Target target) {
    return target.type().startsWith("DEFAULT ")
        ? "ALTER DEFAULT PRIVILEGES " + target.identity() + " "
        : "";
  }

  private static String place(Target target) {
    return switch (target.type()) {
      case "TABLE", "VIEW", "MATERIALIZED VIEW", "FOREIGN TABLE", "COLUMN" ->
          "TABLE " + target.identity();
      case "SERVER" -> "FOREIGN SERVER " + target.identity();
      default ->
          target.type().startsWith("DEFAULT ")
              ? target.type().substring("DEFAULT ".length())
              : target.type() + " " + target.identity();
    };
  }

  /** Whatever a new object got from default privileges, and its usual grants. */
  private static String revokeAll(Target target) {
    String type = place(target).substring(0, place(target).indexOf(target.identity()) - 1);
    return Blocks.run(
            """
            DECLARE
              found record;
            BEGIN
              FOR found IN
                SELECT DISTINCT CASE WHEN x.grantee = 0 THEN 'PUBLIC'
                    ELSE quote_ident(pg_get_userbyid(x.grantee)) END AS role
                  FROM (%s) o(acl), aclexplode(o.acl) x ORDER BY 1
              LOOP
                EXECUTE 'REVOKE ALL ON ' || %s || ' FROM ' || found.role;
              END LOOP;
            END\
            """
                .formatted(
                    acl(type, SqlText.literal(target.identity())), SqlText.literal(place(target))))
        .strip();
  }

  private static String acl(String type, String name) {
    return switch (type) {
      case "TABLE", "SEQUENCE" ->
          "SELECT coalesce(relacl, acldefault('%s', relowner)) FROM pg_class WHERE oid = %s::regclass"
              .formatted(type.equals("TABLE") ? "r" : "s", name);
      case "FUNCTION", "PROCEDURE", "ROUTINE" ->
          "SELECT coalesce(proacl, acldefault('f', proowner)) FROM pg_proc WHERE oid = %s::regprocedure"
              .formatted(name);
      case "TYPE", "DOMAIN" ->
          "SELECT coalesce(typacl, acldefault('T', typowner)) FROM pg_type WHERE oid = %s::regtype"
              .formatted(name);
      case "SCHEMA" ->
          "SELECT coalesce(nspacl, acldefault('n', nspowner)) FROM pg_namespace WHERE oid = %s::regnamespace"
              .formatted(name);
      case "LANGUAGE" ->
          "SELECT coalesce(lanacl, acldefault('l', lanowner)) FROM pg_language WHERE quote_ident(lanname) = %s"
              .formatted(name);
      case "FOREIGN DATA WRAPPER" ->
          "SELECT coalesce(fdwacl, acldefault('F', fdwowner)) FROM pg_foreign_data_wrapper WHERE quote_ident(fdwname) = %s"
              .formatted(name);
      case "FOREIGN SERVER" ->
          "SELECT coalesce(srvacl, acldefault('S', srvowner)) FROM pg_foreign_server WHERE quote_ident(srvname) = %s"
              .formatted(name);
      // Other kinds have no grants.
      default -> throw new IllegalStateException(type);
    };
  }

  static boolean hasGrants(Target target) {
    return target
        .type()
        .matches(
            "TABLE|VIEW|MATERIALIZED VIEW|FOREIGN TABLE|SEQUENCE|FUNCTION|PROCEDURE|ROUTINE|TYPE"
                + "|DOMAIN|SCHEMA|LANGUAGE|FOREIGN DATA WRAPPER|SERVER");
  }

  /** The settings of the database itself. */
  void settings() {
    if (!include.isOn("database_settings")) {
      return;
    }
    var after = new TreeMap<String, String>();
    source.rest().settings().forEach(s -> after.put(s.name(), s.value()));
    var before = new TreeMap<String, String>();
    baseline.rest().settings().forEach(s -> before.put(s.name(), s.value()));
    var names = new TreeSet<>(after.keySet());
    names.addAll(before.keySet());
    for (String name : names) {
      String now = after.get(name);
      if (Objects.equals(now, before.get(name))) {
        continue;
      }
      change(
          SchemaDiff.differs("database setting " + name, "value", now, before.get(name)),
          Locks.NONE);
      out.database.add(ExportScripts.databaseSetting(name, now).strip());
    }
  }
}
