package com.bakalis.pgscrape.schemadiff;

import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.config.JobConfig.Locks;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.schemadiff.SchemaDiff.Side;
import com.bakalis.pgscrape.snapshot.SqlText;
import com.bakalis.pgscrape.state.CatalogModel;
import com.bakalis.pgscrape.state.CatalogModel.Definition;
import com.bakalis.pgscrape.state.CatalogModel.Domain;
import com.bakalis.pgscrape.state.CatalogModel.Foreign;
import com.bakalis.pgscrape.state.CatalogModel.Member;
import com.bakalis.pgscrape.state.CatalogModel.Publication;
import com.bakalis.pgscrape.state.CatalogModel.Use;
import com.bakalis.pgscrape.state.ObjectKey;
import com.bakalis.pgscrape.structure.StructureExporter.WholeDefinition;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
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
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Compares views, functions, triggers and every other kind that is no table or part of one. An
 * object is replaced in place if PostgreSQL can do that, and otherwise dropped and made anew, with
 * all that depends on it.
 */
final class ObjectDiff {
  /** Compared elsewhere, or by something other than one definition. */
  private static final Set<String> OWN_COMPARISON =
      Set.of(
          "default privileges",
          "foreign data wrapper",
          "foreign key",
          "foreign server",
          "publication",
          "user mapping");

  /** Nobody can tell what else on the target needs them. */
  private static final Set<String> NEVER_DROPPED =
      Set.of("access method", "extension", "language", "transform");

  /** They can stand in the way of a change to a table, and no table can need them. */
  private static final Set<String> DROPPED_FIRST =
      Set.of(
          "event trigger",
          "extended statistics",
          "foreign table",
          "materialized view",
          "policy",
          "rule",
          "trigger",
          "user mapping",
          "view");

  private final CatalogModel source;
  private final CatalogModel baseline;
  private final Map<String, String> wholeSource;
  private final Map<String, String> wholeBaseline;
  private final SchemaDiff.Context context;
  private final JobConfig.Include include;
  private final SchemaChanges out;

  private final Map<ObjectKey, Definition> after = new LinkedHashMap<>();
  private final Map<ObjectKey, Definition> before = new LinkedHashMap<>();
  private final Map<ObjectKey, List<Use>> uses;

  /** Dropped before anything else changes, with the change to report; some are made anew. */
  private final Map<ObjectKey, Change> early = new LinkedHashMap<>();

  /** Dropped at the end, because tables can still use them until then. */
  private final Set<ObjectKey> late = new LinkedHashSet<>();

  /** Indexes that use something that goes. */
  private final Set<TableName> indexes = new HashSet<>();

  /** Tables whose entry in a publication has to go before the table changes. */
  private final Map<String, Set<TableName>> members = new HashMap<>();

  ObjectDiff(
      Side source, Side baseline, SchemaDiff.Context context, JobConfig config, SchemaChanges out) {
    this.source = source.model();
    this.baseline = baseline.model();
    this.wholeSource = whole(source.definitions());
    this.wholeBaseline = whole(baseline.definitions());
    this.context = context;
    this.include = config.include();
    this.out = out;
    this.source.objects().forEach(object -> after.put(object.key(), object));
    this.baseline.objects().forEach(object -> before.put(object.key(), object));
    // An enum has a record of its own, but nothing else differs about dropping one.
    this.source.enums().forEach(e -> after.put(key(e), asObject(e)));
    this.baseline.enums().forEach(e -> before.put(key(e), asObject(e)));
    uses = this.baseline.rest().uses().stream().collect(Collectors.groupingBy(Use::needs));
  }

  private static ObjectKey key(CatalogModel.EnumType type) {
    return new ObjectKey("type", type.schema(), type.name(), null);
  }

  private static Definition asObject(CatalogModel.EnumType type) {
    String identity = Renames.quoted(new TableName(type.schema(), type.name()));
    return new Definition("type", type.schema(), type.name(), null, "enum", "TYPE", identity, null);
  }

  private static Map<String, String> whole(List<WholeDefinition> definitions) {
    // More than one entry of the archive can be about one object.
    return definitions.stream()
        .sorted(Comparator.comparing(WholeDefinition::create))
        .collect(
            Collectors.toMap(
                d -> d.kind() + " " + d.schema() + "." + d.name(),
                WholeDefinition::create,
                (a, b) -> a + "\n" + b));
  }

  private static String text(Definition object, Map<String, String> whole) {
    if (object.kind().equals("extended statistics") && object.definition() != null) {
      return ColumnOrder.statistics(object.definition());
    }
    return object.definition() != null
        ? object.definition()
        : whole.get(object.kind() + " " + object.schema() + "." + object.name());
  }

  private static String name(Definition object) {
    return object.key().full();
  }

  private boolean isOn(String kind) {
    String setting = context.settingOfKind().get(kind);
    return setting == null || include.isOn(setting);
  }

  private void change(String text, Locks locks, String destructive) {
    out.changes.add(new Change(text, locks, destructive, null));
  }

  private void impossible(String text, String why) {
    out.changes.add(new Change(text, Locks.NONE, null, why));
  }

  /** True if the object goes before the tables change. */
  boolean isDropped(ObjectKey key) {
    return key != null && (early.containsKey(key) || key.kind().equals("publication"));
  }

  boolean needsDropInside(TableName index) {
    return indexes.contains(index);
  }

  /**
   * @param columns those of existing tables that go or get another type
   * @param tables those that go
   */
  void compare(Map<TableName, Set<String>> columns, Collection<TableName> tables) {
    var domains = byName(source.domains(), Domain::id);
    var oldDomains = byName(baseline.domains(), Domain::id);
    after.forEach((key, now) -> {
      Definition old = before.get(key);
      if (OWN_COMPARISON.contains(key.kind())) {
        return;
      }
      if (old == null) {
        create(key);
      } else if (domains.containsKey(id(key)) && now.type().equals("DOMAIN")) {
        if (oldDomains.containsKey(id(key)) && old.type().equals("DOMAIN")) {
          domain(domains.get(id(key)), oldDomains.get(id(key)));
        } else {
          remake(key, name(now) + " is a domain on the source only");
        }
      } else {
        compare(key, now, old);
      }
    });
    foreign();
    publications();
    before.forEach((key, old) -> {
      if (!after.containsKey(key)
          && !(OWN_COMPARISON.contains(key.kind()) && !isForeign(key.kind()))) {
        remove(key, old, tables);
      }
    });
    for (var dependent : baseline.dependents()) {
      boolean touched =
          tables.contains(dependent.table())
              || (dependent.column() != null
                  && columns
                      .getOrDefault(dependent.table(), Set.of())
                      .contains(dependent.column()));
      if (!touched || dependent.generated() || dependent.key() == null) {
        continue;
      }
      if (dependent.key().kind().equals("publication")) {
        members
            .computeIfAbsent(dependent.key().name(), key -> new HashSet<>())
            .add(dependent.table());
      } else if (before.containsKey(dependent.key())) {
        dropFor(dependent.key());
      }
    }
    closure();
    members();
    drops();
  }

  private static <T> Map<TableName, T> byName(List<T> values, Function<T, TableName> name) {
    return values.stream().collect(Collectors.toMap(name, v -> v, (a, b) -> a, TreeMap::new));
  }

  private static TableName id(ObjectKey key) {
    return new TableName(key.schema() == null ? "" : key.schema(), key.name());
  }

  private static boolean isForeign(String kind) {
    return kind.equals("foreign data wrapper")
        || kind.equals("foreign server")
        || kind.equals("user mapping");
  }

  private void create(ObjectKey key) {
    boolean onExisting =
        key.table() != null
            && !key.kind().equals("extended statistics")
            && (baseline.tables().stream().anyMatch(table -> table.id().equals(key.table()))
                || before.keySet().stream().anyMatch(k -> isRelation(k, key.table())));
    change(key.full() + ": only on the source", onExisting ? Locks.BRIEF : Locks.NONE, null);
    out.created.add(key);
  }

  private static boolean isRelation(ObjectKey key, TableName name) {
    return key.table() == null
        && id(key).equals(name)
        && (key.kind().endsWith("view") || key.kind().equals("foreign table"));
  }

  private void compare(ObjectKey key, Definition now, Definition old) {
    String left = text(now, wholeSource);
    String right = text(old, wholeBaseline);
    if (Objects.equals(left, right)) {
      if (left == null) {
        out.byNameOnly.add(name(now));
      }
      return;
    }
    String text = name(now) + ": the definition differs";
    switch (key.kind()) {
      case "extension" -> {
        String versions =
            "%s: %s on the source, %s on the baseline".formatted(name(now), left, right);
        if (isOn(key.kind())) {
          impossible(versions, "Update the extension by hand.");
        } else {
          out.notes.add(versions + ". It is not updated.");
        }
      }
      case "access method", "language", "transform" ->
          impossible(text, "Other objects can need it. Change it by hand.");
      case "subscription" -> impossible(text, "Change it by hand.");
      default -> {
        if (canReplace(now, old)) {
          change(text, now.type().equals("VIEW") ? Locks.BRIEF : Locks.NONE, null);
          out.replaced.add(key);
          out.expected.add(old);
          storedValues(key);
        } else {
          remake(key, text);
        }
      }
    }
  }

  private static boolean canReplace(Definition now, Definition old) {
    if (now.shape() == null || old.shape() == null || !now.type().equals(old.type())) {
      return false;
    }
    if (now.type().equals("VIEW")) {
      // New columns can only come at the end.
      return old.shape().isEmpty() || (now.shape() + "\n").startsWith(old.shape() + "\n");
    }
    int a = now.shape().lastIndexOf('\n');
    int b = old.shape().lastIndexOf('\n');
    return now.shape().substring(0, a).equals(old.shape().substring(0, b))
        && Integer.parseInt(now.shape().substring(a + 1))
            >= Integer.parseInt(old.shape().substring(b + 1));
  }

  /** PostgreSQL does not work them out again when a function changes. */
  private void storedValues(ObjectKey function) {
    var users =
        uses.getOrDefault(function, List.of()).stream()
            .filter(use -> use.user() == null || use.user().kind().matches("index|table"))
            .map(Use::text)
            .toList();
    if (!users.isEmpty() && function.kind().equals("function")) {
      out.notes.add(
          function.full()
              + " changes. What was stored or checked with it before stays as it is: "
              + String.join(", ", users)
              + ".");
    }
  }

  private static Locks locks(ObjectKey key) {
    return switch (key.kind()) {
      // Nobody can read it until it is filled again.
      case "materialized view" -> Locks.ANY;
      case "view", "foreign table", "trigger", "policy", "rule" -> Locks.BRIEF;
      default -> Locks.NONE;
    };
  }

  private void remake(ObjectKey key, String text) {
    early.put(key, new Change(text, locks(key), null, null));
  }

  /** Because something that it needs changes. */
  private void dropFor(ObjectKey key) {
    if (early.containsKey(key)) {
      return;
    }
    if (after.containsKey(key)) {
      remake(key, key.full() + " is made anew, because what it relies on changes");
    } else {
      late.remove(key);
      early.put(key, gone(key));
    }
  }

  private static Change gone(ObjectKey key) {
    Locks locks = locks(key) == Locks.NONE ? Locks.NONE : Locks.BRIEF;
    return new Change(key.full() + ": only on the baseline", locks, "drop", null);
  }

  private void remove(ObjectKey key, Definition old, Collection<TableName> tables) {
    if (key.table() != null && tables.contains(key.table())) {
      return;
    }
    if (NEVER_DROPPED.contains(key.kind())) {
      if (isOn(key.kind())) {
        out.notes.add(name(old) + " is only on the baseline. It is never dropped.");
      }
    } else if (!isOn(key.kind())) {
      out.notes.add(
          name(old) + " is no longer needed, but stays on the baseline: its kind is off.");
    } else if (key.kind().equals("subscription")) {
      impossible(name(old) + ": only on the baseline", "Drop it by hand.");
    } else if (DROPPED_FIRST.contains(key.kind()) || isNameNeeded(key)) {
      early.put(key, gone(key));
    } else {
      late.add(key);
    }
  }

  /** A table or view has a type with its name. */
  private boolean isNameNeeded(ObjectKey key) {
    return key.kind().equals("type")
        && (source.tables().stream().anyMatch(table -> table.id().equals(id(key)))
            || after.keySet().stream().anyMatch(k -> isRelation(k, id(key))));
  }

  /** Follows what needs the objects that go. */
  private void closure() {
    var open = new ArrayDeque<>(early.keySet());
    var blocked = new LinkedHashMap<ObjectKey, Set<String>>();
    while (!open.isEmpty()) {
      ObjectKey key = open.pop();
      for (Use use : uses.getOrDefault(key, List.of())) {
        ObjectKey user = use.user();
        boolean remade = after.containsKey(key);
        if (user != null && before.containsKey(user) && !user.kind().equals("foreign key")) {
          if (!early.containsKey(user)) {
            if (NEVER_DROPPED.contains(user.kind()) || user.kind().equals("subscription")) {
              blocked.computeIfAbsent(key, k -> new TreeSet<>()).add(use.text());
            } else {
              dropFor(user);
              open.add(user);
            }
          }
        } else if (use.attached() && (!remade || isIndexOf(user, key))) {
          // It goes along. The index of a materialized view comes back with it.
          continue;
        } else if (user != null && user.table() != null && isGone(user.table())) {
          continue;
        } else if (user != null && user.kind().equals("table") && isGone(id(user))) {
          continue;
        } else if (user != null && user.kind().equals("index") && !remade) {
          indexes.add(id(user));
        } else {
          blocked.computeIfAbsent(key, k -> new TreeSet<>()).add(use.text());
        }
      }
    }
    keepWhatIsNeeded();
    for (ObjectKey key : late) {
      for (Use use : uses.getOrDefault(key, List.of())) {
        ObjectKey user = use.user();
        if (user == null && !use.attached()) {
          blocked.computeIfAbsent(key, k -> new TreeSet<>()).add(use.text());
        } else if (user != null && user.kind().equals("index")) {
          indexes.add(id(user));
        }
      }
    }
    blocked.forEach((key, users) -> {
      Change change = early.containsKey(key) ? early.get(key) : gone(key);
      impossible(
          change.text(),
          "It has to be dropped for that, but it is used by " + String.join(", ", users) + ".");
      early.remove(key);
      late.remove(key);
    });
  }

  /** What is never dropped, such as a language, holds on to what it needs. */
  private void keepWhatIsNeeded() {
    var kept = new HashSet<ObjectKey>();
    before.keySet().stream().filter(k -> NEVER_DROPPED.contains(k.kind())).forEach(kept::add);
    boolean more = true;
    while (more) {
      more = false;
      for (ObjectKey key : List.copyOf(late)) {
        var user =
            uses.getOrDefault(key, List.of()).stream()
                .filter(use -> use.user() != null && kept.contains(use.user()))
                .findFirst();
        if (user.isPresent()) {
          out.notes.add(
              key.full()
                  + " is only on the baseline, but stays, because "
                  + user.get().text()
                  + " needs it.");
          late.remove(key);
          kept.add(key);
          more = true;
        }
      }
    }
  }

  private static boolean isIndexOf(ObjectKey index, ObjectKey view) {
    return index != null && index.kind().equals("index") && id(view).equals(index.table());
  }

  private boolean isGone(TableName table) {
    return source.tables().stream().noneMatch(t -> t.id().equals(table));
  }

  private void drops() {
    early.forEach((key, change) -> {
      out.changes.add(change);
      // It could also have changed in place, but now it needs its grants and comments again.
      out.replaced.remove(key);
      if (after.containsKey(key)) {
        out.created.add(key);
      }
      if (before.containsKey(key)) {
        out.expected.add(before.get(key));
      }
    });
    late.forEach(key -> {
      out.changes.add(gone(key));
      out.expected.add(before.get(key));
    });
    for (ObjectKey key : usersFirst(early.keySet())) {
      out.drops.add(drop(key));
    }
    int renamed = 0;
    for (ObjectKey key : usersFirst(late)) {
      if (!hasOverload(key)) {
        out.finalDrops.add(drop(key));
        continue;
      }
      // New views and defaults must not find it, or it could be taken for the one they call.
      String identity = before.get(key).identity();
      String name = "pgscrape_dropped_" + ++renamed;
      out.drops.add("ALTER ROUTINE " + identity + " RENAME TO " + name + ";");
      out.finalDrops.add(
          "DROP ROUTINE "
              + SqlText.name(key.schema())
              + "."
              + name
              + identity.substring(ColumnOrder.end(identity, 0, "("))
              + ";");
    }
  }

  /** True if the source has another function with this name. */
  private boolean hasOverload(ObjectKey key) {
    if (!key.kind().equals("function")) {
      return false;
    }
    String name = routine(key);
    return after.keySet().stream()
        .anyMatch(k ->
            k.kind().equals("function")
                && k.schema().equals(key.schema())
                && routine(k).equals(name));
  }

  private static String routine(ObjectKey key) {
    return key.name().substring(0, key.name().indexOf('('));
  }

  private String drop(ObjectKey key) {
    Definition object = before.get(key);
    String identity = object.identity();
    if (key.kind().equals("user mapping")) {
      identity = mapping(key).identity();
    }
    boolean cascade = needsItself(key);
    return "DROP " + object.type() + " " + identity + (cascade ? " CASCADE" : "") + ";";
  }

  private Foreign mapping(ObjectKey key) {
    return baseline.rest().foreign().stream()
        .filter(f -> f.object().equals(key))
        .findFirst()
        .orElseThrow();
  }

  /** A base type and its functions need each other. */
  private boolean needsItself(ObjectKey type) {
    return type.kind().equals("type") && !ownFunctions(type).isEmpty();
  }

  private Set<ObjectKey> ownFunctions(ObjectKey type) {
    return uses.getOrDefault(type, List.of()).stream()
        .map(Use::user)
        .filter(user -> user != null && user.kind().equals("function"))
        .filter(user ->
            uses.getOrDefault(user, List.of()).stream().anyMatch(use -> type.equals(use.user())))
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  private List<ObjectKey> usersFirst(Set<ObjectKey> keys) {
    var order = new LinkedHashSet<ObjectKey>();
    var seen = new HashSet<ObjectKey>();
    keys.forEach(key -> visit(key, keys, seen, order));
    // They went with their type.
    keys.stream().filter(this::needsItself).map(this::ownFunctions).forEach(order::removeAll);
    return new ArrayList<>(order);
  }

  private void visit(
      ObjectKey key, Set<ObjectKey> keys, Set<ObjectKey> seen, Set<ObjectKey> order) {
    if (!keys.contains(key) || !seen.add(key)) {
      return;
    }
    if (needsItself(key)) {
      // Whatever else uses the functions has to go before the type.
      var functions = ownFunctions(key);
      seen.addAll(functions);
      functions.forEach(f ->
          uses.getOrDefault(f, List.of()).forEach(use -> visit(use.user(), keys, seen, order)));
    }
    uses.getOrDefault(key, List.of()).forEach(use -> visit(use.user(), keys, seen, order));
    order.add(key);
  }

  // Domains

  private void domain(Domain now, Domain old) {
    TableName name = now.id();
    var key = new ObjectKey("type", name.schema(), name.name(), null);
    String label = key.full();
    if (!now.type().equals(old.type()) || !Objects.equals(now.collation(), old.collation())) {
      remake(
          key,
          SchemaDiff.differs(
              label,
              "type",
              now.type() + SchemaDiff.collate(now.collation()),
              old.type() + SchemaDiff.collate(old.collation())));
      return;
    }
    String alter = "ALTER DOMAIN " + name.sql() + " ";
    if (!Objects.equals(now.defaultValue(), old.defaultValue())) {
      change(
          SchemaDiff.differs(label, "default", now.defaultValue(), old.defaultValue()),
          Locks.NONE,
          null);
      out.alters.add(
          alter
              + (now.defaultValue() == null ? "DROP DEFAULT" : "SET DEFAULT " + now.defaultValue())
              + ";");
    }
    if (now.notNull() != old.notNull()) {
      change(
          SchemaDiff.differs(label, "NOT NULL", now.notNull(), old.notNull()),
          now.notNull() ? Locks.ANY : Locks.NONE,
          null);
      (now.notNull() ? out.constraints : out.drops)
          .add(alter + (now.notNull() ? "SET" : "DROP") + " NOT NULL;");
    }
    var checks = checks(now);
    var oldChecks = checks(old);
    oldChecks.forEach((check, definition) -> {
      if (!definition.equals(checks.get(check))) {
        if (!checks.containsKey(check)) {
          change(label + ": constraint " + check + ": only on the baseline", Locks.NONE, null);
        }
        out.drops.add(alter + "DROP CONSTRAINT " + SqlText.name(check) + ";");
      }
    });
    checks.forEach((check, definition) -> {
      String was = oldChecks.get(check);
      if (!definition.equals(was)) {
        change(
            was == null
                ? label + ": constraint " + check + ": only on the source"
                : SchemaDiff.differs(
                    label + ": constraint " + check, "definition", definition, was),
            Locks.ANY,
            null);
        SchemaChanges.add(out.addedConstraints, name, check);
        out.constraints.add(
            alter + "ADD CONSTRAINT " + SqlText.name(check) + " " + definition + ";");
      }
    });
  }

  private static Map<String, String> checks(Domain domain) {
    var checks = new TreeMap<String, String>();
    domain.constraints().forEach(c -> checks.put(c.name(), c.definition()));
    return checks;
  }

  // Foreign data wrappers, servers and user mappings

  /** Their options are altered one by one, so that passwords on the target stay. */
  private void foreign() {
    var old = new LinkedHashMap<ObjectKey, Foreign>();
    baseline.rest().foreign().forEach(f -> old.put(f.object(), f));
    for (Foreign now : source.rest().foreign()) {
      ObjectKey key = now.object();
      Foreign was = old.get(key);
      if (was == null) {
        create(key);
        continue;
      }
      var options = options(now);
      var oldOptions = options(was);
      boolean secret = options.entrySet().stream().anyMatch(o -> o.getValue() == null);
      boolean same = options.equals(oldOptions) && Objects.equals(now.version(), was.version());
      if (!now.fixed().equals(was.fixed())) {
        remake(key, key.full() + ": the definition differs");
        continue;
      }
      if (secret) {
        out.notes.add("Passwords are not compared: " + key.full());
      }
      if (same) {
        continue;
      }
      if (secret && include.keepSecrets() && key.kind().equals("user mapping")) {
        remake(key, key.full() + ": the options differ");
        continue;
      }
      var actions = new ArrayList<String>();
      oldOptions.keySet().stream()
          .filter(name -> !options.containsKey(name))
          .forEach(name -> actions.add("DROP " + SqlText.name(name)));
      options.forEach((name, value) -> {
        if (!oldOptions.containsKey(name)) {
          String text = value == null ? "CHANGE_ME" : value;
          if (value == null) {
            out.notes.add("Set the password by hand: " + key.full() + ", option " + name);
          }
          actions.add("ADD " + SqlText.name(name) + " " + SqlText.literal(text));
        } else if (!Objects.equals(value, oldOptions.get(name))) {
          actions.add("SET " + SqlText.name(name) + " " + SqlText.literal(value));
        }
      });
      change(
          key.full()
              + (options.equals(oldOptions) ? ": the version differs" : ": the options differ"),
          Locks.NONE,
          null);
      out.alters.add(
          "ALTER "
              + now.type()
              + " "
              + now.identity()
              + (Objects.equals(now.version(), was.version())
                  ? ""
                  : " VERSION " + (now.version() == null ? "NULL" : SqlText.literal(now.version())))
              + (actions.isEmpty() ? "" : " OPTIONS (" + String.join(", ", actions) + ")")
              + ";");
    }
  }

  private static Map<String, String> options(Foreign foreign) {
    var options = new TreeMap<String, String>();
    foreign.options().forEach(option -> options.put(option.name(), option.value()));
    return options;
  }

  // Publications

  private static ObjectKey key(Publication publication) {
    return new ObjectKey("publication", null, publication.name(), null);
  }

  private void publications() {
    var old = new LinkedHashMap<String, Publication>();
    baseline.rest().publications().forEach(p -> old.put(p.name(), p));
    for (Publication now : source.rest().publications()) {
      Publication was = old.remove(now.name());
      ObjectKey key = key(now);
      if (was == null) {
        create(key);
        continue;
      }
      if (!now.scope().equals(was.scope())) {
        String text = SchemaDiff.differs(key.full(), "scope", scope(now), scope(was));
        if (was.outside() > 0) {
          impossible(text, "It also has tables that are not selected. Change it by hand.");
        } else {
          change(text, Locks.NONE, null);
          out.drops.add("DROP PUBLICATION " + SqlText.name(now.name()) + ";");
          out.created.add(key);
        }
        continue;
      }
      if (!now.options().equals(was.options())) {
        change(
            SchemaDiff.differs(key.full(), "options", now.options(), was.options()),
            Locks.NONE,
            null);
        out.last.add(
            "ALTER PUBLICATION %s SET (%s%s);"
                .formatted(
                    SqlText.name(now.name()),
                    now.options(),
                    // Only named if it is on, because older versions do not know it.
                    was.options().contains(GENERATED) && !now.options().contains(GENERATED)
                        ? ", " + GENERATED + " = none"
                        : ""));
      }
    }
    if (include.isOn("publications")) {
      old.values()
          .forEach(p -> {
            if (p.outside() > 0) {
              impossible(
                  key(p).full() + ": only on the baseline",
                  "It also has tables that are not selected. Drop it by hand.");
            } else {
              change(key(p).full() + ": only on the baseline", Locks.NONE, "drop");
              out.drops.add("DROP PUBLICATION " + SqlText.name(p.name()) + ";");
            }
          });
    }
  }

  private static final String GENERATED = "publish_generated_columns";

  private static String scope(Publication publication) {
    return publication.scope().isEmpty() ? "a list" : publication.scope();
  }

  /** After the closure, which knows the tables that a publication must let go for a while. */
  private void members() {
    for (Publication now : source.rest().publications()) {
      if (out.created.contains(key(now))) {
        continue;
      }
      var was =
          baseline.rest().publications().stream()
              .filter(p -> p.name().equals(now.name()))
              .findFirst()
              .orElse(null);
      if (was == null || !now.scope().equals(was.scope())) {
        continue;
      }
      String alter = "ALTER PUBLICATION " + SqlText.name(now.name()) + " ";
      var touched = members.getOrDefault(now.name(), Set.of());
      var wanted = now.members().stream().map(m -> ColumnOrder.member(m.definition())).toList();
      var present = new HashSet<String>();
      for (Member member : was.members()) {
        boolean stays = wanted.contains(ColumnOrder.member(member.definition()));
        if (stays && (member.table() == null || !touched.contains(member.table()))) {
          present.add(ColumnOrder.member(member.definition()));
          continue;
        }
        if (member.table() != null && isGone(member.table())) {
          // It leaves the publication when it is dropped.
          continue;
        }
        if (!stays) {
          change(
              key(now).full() + ": " + member.definition() + ": only on the baseline",
              Locks.NONE,
              null);
        }
        out.drops.add(
            alter
                + "DROP "
                + (member.table() != null
                    ? "TABLE " + member.table().sql()
                    : "TABLES IN SCHEMA " + SqlText.name(member.schema()))
                + ";");
      }
      for (Member member : now.members()) {
        if (present.contains(ColumnOrder.member(member.definition()))) {
          continue;
        }
        String text = ColumnOrder.member(member.definition());
        if (was.members().stream()
            .noneMatch(m -> ColumnOrder.member(m.definition()).equals(text))) {
          change(
              key(now).full() + ": " + member.definition() + ": only on the source",
              Locks.NONE,
              null);
        }
        out.last.add(alter + "ADD " + member.definition() + ";");
      }
    }
  }
}
