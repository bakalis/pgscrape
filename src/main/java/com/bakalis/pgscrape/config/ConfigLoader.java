package com.bakalis.pgscrape.config;

import com.bakalis.pgscrape.PgscrapeException;
import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** Reads an input file: YAML, `--set` overrides, variables, the schema, then the other rules. */
public final class ConfigLoader {
  private static final String SCHEMA = "/schema/pgscrape.schema.json";
  private static final Pattern VARIABLE = Pattern.compile("\\$\\{([^}]*)}");
  private static final Set<String> LISTS =
      Set.of(
          "/select/schemas",
          "/select/exclude_schemas",
          "/select/tables",
          "/select/exclude_tables",
          "/data/tables",
          "/data/exclude_tables",
          "/diff/allow_destructive");
  private static final List<String> CONNECTIONS =
      List.of("source", "baseline", "target", "scratch");
  private static final Pattern LOGIN =
      Pattern.compile("/(source|baseline|target|scratch)/(username|password)");
  private static final Set<String> NOT_KINDS =
      Set.of("all", "secrets", "outside_foreign_keys", "expand_views");

  /** Kinds that `include: all` leaves off: they need roles, hold secrets or affect everything. */
  private static final Set<String> BY_NAME_ONLY =
      Set.of(
          "owner",
          "privileges",
          "default_privileges",
          "roles",
          "user_mappings",
          "publications",
          "subscriptions",
          "event_triggers",
          "tablespaces",
          "database_settings");

  private final Map<String, String> environment;

  public ConfigLoader(Map<String, String> environment) {
    this.environment = environment;
  }

  public JobConfig load(Path file, Map<String, String> overrides) {
    if (!Files.isRegularFile(file)) {
      throw new PgscrapeException("No input file at " + file, 2, null);
    }
    var problems = new ArrayList<String>();
    YamlSource yaml;
    ObjectNode root;
    try {
      yaml = new YamlSource(Files.readString(file));
      if (!(yaml.root() instanceof ObjectNode object)) {
        throw new PgscrapeException(file + ": the file has no settings", 2, null);
      }
      root = object;
    } catch (YamlSource.Invalid e) {
      throw new PgscrapeException(file + ":" + e.line + ": " + e.getMessage(), 2, e);
    } catch (IOException e) {
      throw new PgscrapeException("Cannot read " + file + ": " + e, 2, e);
    }
    var checks = new Checks(file, yaml, overrides, problems, new TreeMap<>());
    overrides.forEach((name, value) -> override(root, name, value));
    fillVariables(root, "", checks);
    fillRoleNames(root, checks);
    checks.stop();
    for (var error : schema().validate(root)) {
      String at = error.getInstanceLocation().toString();
      if ("additionalProperties".equals(error.getKeyword()) && error.getProperty() != null) {
        checks.add(at + "/" + YamlSource.escape(error.getProperty()), "unknown setting");
      } else if (!"if".equals(error.getKeyword())) {
        checks.add(at, error.getMessage());
      }
    }
    checks.stop();
    JobConfig config = bind(file, root, checks);
    checks.stop();
    return config;
  }

  /** Collects problems, so that one run shows all of them. */
  private record Checks(
      Path file,
      YamlSource yaml,
      Map<String, String> overrides,
      List<String> problems,
      Map<String, List<String>> unset) {
    void add(String pointer, String message) {
      String name = pointer.isEmpty() ? "" : describe(pointer) + ": ";
      boolean fromSwitch =
          overrides.keySet().stream()
              .anyMatch(key -> (describe(pointer) + ".").startsWith(key + "."));
      int line = yaml.line(pointer);
      String where = fromSwitch ? "--set" : line == 0 ? file.toString() : file + ":" + line;
      String problem = where + ": " + name + message;
      if (!problems.contains(problem)) {
        problems.add(problem);
      }
    }

    void stop() {
      if (!problems.isEmpty()) {
        throw new PgscrapeException(String.join("\n", problems), 2, null);
      }
    }
  }

  static String describe(String pointer) {
    return pointer.isEmpty()
        ? ""
        : pointer
            .substring(1)
            .replaceAll("/(\\d+)(?=/|$)", "[$1]")
            .replace('/', '.')
            .replace("~1", "/")
            .replace("~0", "~");
  }

  private static void override(ObjectNode root, String name, String value) {
    List<String> path = new ArrayList<>(List.of(name.split("\\.")));
    if (path.contains("") || path.isEmpty()) {
      throw new PgscrapeException("--set: '" + name + "' is not a setting", 2, null);
    }
    if (path.getFirst().equals("tables") && path.size() > 3) {
      // Table names contain a dot themselves: tables.<schema.table>.<setting>
      String table = String.join(".", path.subList(1, path.size() - 1));
      path = List.of("tables", table, path.getLast());
    }
    if (path.getFirst().equals("role_mappings") && path.size() > 2) {
      path = List.of(path.getFirst(), String.join(".", path.subList(1, path.size())));
    }
    JsonNode parsed;
    try {
      parsed = new YamlSource(value).root();
    } catch (YamlSource.Invalid e) {
      throw new PgscrapeException("--set " + name + ": " + e.getMessage(), 2, e);
    }
    if (LISTS.contains("/" + String.join("/", path)) && !parsed.isArray()) {
      parsed = JsonNodeFactory.instance.arrayNode().add(parsed);
    }
    boolean connection = CONNECTIONS.contains(path.getFirst());
    if (connection && (path.getLast().equals("password") || parsed.has("password"))) {
      throw new PgscrapeException(
          "--set "
              + path.getFirst()
              + ": a password in a command can be seen by others. Put it in the input file, or in"
              + " an environment variable.",
          2,
          null);
    }
    ObjectNode at = root;
    for (String key : path.subList(0, path.size() - 1)) {
      if (connection && at.path(key).isString()) {
        at.set(
            key, JsonNodeFactory.instance.objectNode().put("address", at.get(key).stringValue()));
      }
      if (key.equals("include") && at.path(key).isString()) {
        at.set(key, JsonNodeFactory.instance.objectNode().put("all", true));
      }
      if (!(at.get(key) instanceof ObjectNode)) {
        at.set(key, JsonNodeFactory.instance.objectNode());
      }
      at = (ObjectNode) at.get(key);
    }
    at.set(path.getLast(), parsed);
  }

  private void fillVariables(JsonNode node, String pointer, Checks checks) {
    if (node instanceof ObjectNode object) {
      for (String key : List.copyOf(object.propertyNames())) {
        String child = pointer + "/" + YamlSource.escape(key);
        if (object.get(key).isString()) {
          object.put(key, fill(object.get(key).stringValue(), child, checks));
        } else {
          fillVariables(object.get(key), child, checks);
        }
      }
    } else if (node instanceof ArrayNode array) {
      for (int i = 0; i < array.size(); i++) {
        if (array.get(i).isString()) {
          String text = fill(array.get(i).stringValue(), pointer + "/" + i, checks);
          array.set(i, JsonNodeFactory.instance.stringNode(text));
        } else {
          fillVariables(array.get(i), pointer + "/" + i, checks);
        }
      }
    }
  }

  /** Here the names are values as well. */
  private void fillRoleNames(ObjectNode root, Checks checks) {
    if (root.get("role_mappings") instanceof ObjectNode mappings) {
      var filled = JsonNodeFactory.instance.objectNode();
      for (String role : mappings.propertyNames()) {
        String at = "/role_mappings/" + YamlSource.escape(role);
        String name = fill(role, at, checks);
        if (filled.has(name)) {
          checks.add(at, "the role '" + name + "' is given twice");
        }
        filled.set(name, mappings.get(role));
      }
      root.set("role_mappings", filled);
    }
  }

  private String fill(String text, String pointer, Checks checks) {
    return VARIABLE
        .matcher(text)
        .replaceAll(match -> {
          String value = environment.get(match.group(1));
          if (value == null && LOGIN.matcher(pointer).matches()) {
            // Not every command connects to every database, and somebody may be there to ask.
            checks.unset().computeIfAbsent(pointer, key -> new ArrayList<>()).add(match.group(1));
            return "";
          }
          if (value == null) {
            checks.add(pointer, "the environment variable '" + match.group(1) + "' is not set");
            return "";
          }
          return Matcher.quoteReplacement(value);
        });
  }

  private static JobConfig bind(Path file, ObjectNode root, Checks checks) {
    Address source = address(root, "source", checks);
    Address target = address(root, "target", checks);
    Address scratch = address(root, "scratch", checks);
    String baseline = addressOf(root.path("baseline")).asString("");
    boolean live = baseline.contains("://");
    Address baselineAddress = live ? address(root, "baseline", checks) : null;
    Path baselineFolder =
        live || baseline.isEmpty()
            ? null
            : file.toAbsolutePath().resolveSibling(baseline).normalize();
    var accounts = new TreeMap<String, Account>();
    var addresses = new TreeMap<String, Address>();
    addresses.put("source", source);
    addresses.put("baseline", baselineAddress);
    addresses.put("target", target);
    addresses.put("scratch", scratch);
    addresses.forEach((name, address) -> {
      if (root.path(name).isObject()) {
        accounts.put(name, account(root.path(name), name, address, checks));
      }
    });
    if (baselineFolder != null && root.path("baseline").size() > 1) {
      checks.add("/baseline", "is a folder, so it has no username or password");
    }
    JsonNode select = root.path("select");
    if (list(select, "schemas").isEmpty() && list(select, "tables").isEmpty()) {
      checks.add("/select", "name at least one schema or table");
    }
    for (String section : List.of("select", "data")) {
      for (String setting : List.of("tables", "exclude_tables")) {
        JsonNode names = root.path(section).path(setting);
        for (int i = 0; i < names.size(); i++) {
          needSchema(names.get(i).stringValue(), "/" + section + "/" + setting + "/" + i, checks);
        }
      }
    }
    if (!list(root.path("data"), "exclude_tables").isEmpty()
        && list(root.path("data"), "tables").isEmpty()) {
      checks.add("/data/exclude_tables", "needs data.tables, or there are no rows to leave out");
    }
    var tableSettings = new TreeMap<String, JobConfig.TableSettings>();
    for (String table : root.path("tables").propertyNames()) {
      needSchema(table, "/tables/" + YamlSource.escape(table), checks);
      JsonNode settings = root.path("tables").path(table);
      tableSettings.put(
          table,
          new JobConfig.TableSettings(
              settings.path("where").asString(null),
              list(settings, "key"),
              list(settings, "ignore_columns"),
              list(settings, "redact_columns"),
              list(settings, "large_object_columns")));
    }
    var renames = new ArrayList<JobConfig.Rename>();
    for (JsonNode rename : root.path("renames")) {
      String at = "/renames/" + renames.size();
      String table = rename.path("table").stringValue();
      needSchema(table, at + "/table", checks);
      String to = rename.path("to").stringValue();
      String schema = table.substring(0, table.indexOf('.') + 1);
      if (!rename.has("column") && to.contains(".")) {
        if (!to.startsWith(schema)) {
          checks.add(at + "/to", "a table can only be renamed within its schema");
        }
        to = to.substring(to.indexOf('.') + 1);
      }
      renames.add(new JobConfig.Rename(table, rename.path("column").asString(null), to));
    }
    var roleMappings = new TreeMap<String, String>();
    for (var mapping : root.path("role_mappings").properties()) {
      roleMappings.put(mapping.getKey(), mapping.getValue().stringValue());
    }
    boolean copyFormat = root.path("output").path("format").asString("insert").equals("copy");
    boolean singleFile = root.path("output").path("single_file").asBoolean(false);
    if (copyFormat && singleFile) {
      checks.add("/output/format", "copy needs psql, so it cannot go with single_file: true");
    }
    if (!select.path("structure").asBoolean(true) && root.path("data").path("tables").isEmpty()) {
      checks.add("/select/structure", "false needs data.tables, or there is nothing to copy");
    }
    if (root.path("data").path("large_objects").asBoolean(false)
        && root.path("tables").findValue("large_object_columns") == null) {
      checks.add("/data/large_objects", "needs large_object_columns for at least one table");
    }
    JsonNode diff = root.path("diff");
    var locks = JobConfig.Locks.valueOf(diff.path("locks").asString("none").toUpperCase());
    boolean disableTriggers = diff.path("target_triggers").asString("fire").equals("disable");
    if (disableTriggers && locks == JobConfig.Locks.NONE) {
      checks.add("/diff/target_triggers", "disable needs diff.locks: brief");
    }
    JobConfig.Include include = include(root.path("include"));
    // Relative to the file, so that a job works from any folder.
    Path folder =
        file.toAbsolutePath()
            .resolveSibling(root.path("output").path("folder").stringValue())
            .normalize();
    if (file.toAbsolutePath().normalize().startsWith(folder)) {
      checks.add("/output/folder", "contains the input file; choose a folder of its own");
    }
    if (folder.equals(baselineFolder)) {
      checks.add("/output/folder", "is the baseline; choose another folder");
    }
    return new JobConfig(
        file,
        source,
        baselineAddress,
        baselineFolder,
        target,
        scratch,
        accounts,
        new JobConfig.Output(folder, singleFile, copyFormat),
        new JobConfig.Select(
            list(select, "schemas"),
            list(select, "exclude_schemas"),
            list(select, "tables"),
            list(select, "exclude_tables"),
            select.path("structure").asBoolean(true)),
        new JobConfig.Data(
            list(root.path("data"), "tables"),
            list(root.path("data"), "exclude_tables"),
            root.path("data").path("max_rows").asLong(100_000),
            JobConfig.NoKey.valueOf(
                root.path("data").path("no_key").asString("error").toUpperCase()),
            root.path("data").path("large_objects").asBoolean(false)),
        include,
        new JobConfig.Diff(
            locks,
            diff.path("lock_timeout").asString("2s"),
            disableTriggers,
            Set.copyOf(list(diff, "allow_destructive"))),
        Map.copyOf(tableSettings),
        renames,
        roleMappings,
        withoutConnections(root, include));
  }

  private static void needSchema(String table, String pointer, Checks checks) {
    if (!table.contains(".")) {
      checks.add(pointer, "'" + table + "' needs a schema, such as app." + table);
    }
  }

  private static JsonNode addressOf(JsonNode connection) {
    return connection.isObject() ? connection.path("address") : connection;
  }

  private static Account account(JsonNode node, String name, Address address, Checks checks) {
    // An empty variable is what many CI systems give for a secret that does not exist.
    String username = node.path("username").asString("");
    String password = node.path("password").asString("");
    if (!username.isBlank() && address != null && address.username() != null) {
      checks.add("/" + name + "/username", "is in the address too; give it once");
    }
    var unset = new ArrayList<String>();
    for (String setting : List.of("username", "password")) {
      unset.addAll(checks.unset().getOrDefault("/" + name + "/" + setting, List.of()));
    }
    return new Account(
        username.isBlank() ? null : username, password.isEmpty() ? null : password, unset);
  }

  private static Address address(ObjectNode root, String name, Checks checks) {
    if (!root.has(name)) {
      return null;
    }
    try {
      return Address.parse(addressOf(root.get(name)).stringValue());
    } catch (IllegalArgumentException e) {
      checks.add("/" + name, e.getMessage());
      return null;
    }
  }

  private static JobConfig.Include include(JsonNode node) {
    boolean all = node.isString() || node.path("all").asBoolean(false);
    var settings = new TreeSet<String>();
    for (String kind :
        schema().getSchemaNode().at("/properties/include/else/properties").propertyNames()) {
      if (!NOT_KINDS.contains(kind)
          && node.path(kind).asBoolean(all && !BY_NAME_ONLY.contains(kind))) {
        settings.add(kind);
      }
    }
    return new JobConfig.Include(
        settings,
        node.path("secrets").asString("redact").equals("keep"),
        JobConfig.OutsideForeignKeys.valueOf(
            node.path("outside_foreign_keys").asString("omit").toUpperCase()),
        node.path("expand_views").asBoolean(false));
  }

  private static Map<String, Object> withoutConnections(
      ObjectNode root, JobConfig.Include include) {
    var copy = root.deepCopy();
    copy.remove(CONNECTIONS);
    copy.remove("output");
    @SuppressWarnings("unchecked")
    var settings = new TreeMap<String, Object>(JsonMapper.shared().convertValue(copy, Map.class));
    settings.put("include", include);
    return settings;
  }

  private static List<String> list(JsonNode parent, String name) {
    var values = new ArrayList<String>();
    parent.path(name).forEach(value -> values.add(value.stringValue()));
    return List.copyOf(values);
  }

  private static Schema schema() {
    try (InputStream in = ConfigLoader.class.getResourceAsStream(SCHEMA)) {
      return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
          .getSchema(in, InputFormat.JSON);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
