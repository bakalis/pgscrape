package com.bakalis.pgscrape.script;

import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.data.DataScripts;
import com.bakalis.pgscrape.data.RowReader;
import com.bakalis.pgscrape.data.TableRows;
import com.bakalis.pgscrape.selection.Selection;
import com.bakalis.pgscrape.snapshot.SqlText;
import com.bakalis.pgscrape.structure.ArchiveEntry;
import com.bakalis.pgscrape.structure.StructureExporter.Part;
import com.bakalis.pgscrape.structure.StructureExporter.Structure;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** The SQL files of an export. */
public final class ExportScripts {
  static final String PREFLIGHT = "00_preflight.sql";
  static final String VERIFY = "90_verify.sql";
  public static final String ROLES = "02_roles.sql";
  public static final String ENUM_VALUES = "05_enum_values.sql";

  /** Runs after the transaction, and is always the last file. */
  public static final String INDEXES = "60_indexes.sql";

  private static final Set<String> BEFORE_TRANSACTION = Set.of(PREFLIGHT, ROLES, ENUM_VALUES);

  /** Settings whose value is a list of names, which must not be quoted as one. */
  private static final Set<String> LIST_SETTINGS =
      Set.of(
          "local_preload_libraries",
          "search_path",
          "session_preload_libraries",
          "shared_preload_libraries",
          "temp_tablespaces",
          "unix_socket_directories");

  private static final Set<Kind> SUPERUSER_KINDS =
      Set.of(
          Kind.ACCESS_METHOD,
          Kind.EVENT_TRIGGER,
          Kind.FOREIGN_DATA_WRAPPER,
          Kind.LANGUAGE,
          Kind.OPERATOR_CLASS,
          Kind.OPERATOR_FAMILY);

  private final Selection selection;
  private final Structure structure;
  private final RowReader.Data data;
  private final Extras extras;
  private final JobConfig config;
  private final int majorVersion;

  public ExportScripts(
      Selection selection,
      Structure structure,
      RowReader.Data data,
      Extras extras,
      JobConfig config,
      int majorVersion) {
    this.selection = selection;
    this.structure = structure;
    this.data = data;
    this.extras = extras;
    this.config = config;
    this.majorVersion = majorVersion;
  }

  /** The files by name, in the order they run. Files with nothing to do are missing. */
  public Map<String, Content> files() {
    var files = new LinkedHashMap<String, Content>();
    if (!config.select().structure()) {
      put(files, PREFLIGHT, rowsOnlyPreflight());
      addData(files);
      put(files, VERIFY, verify());
      return files;
    }
    put(files, PREFLIGHT, preflight());
    if (config.include().isOn("roles")) {
      put(files, ROLES, roles());
    }
    put(files, "10_pre_data.sql", schemas() + structure.sql().getOrDefault(Part.PRE_DATA, ""));
    addData(files);
    put(files, "40_post_data.sql", structure.sql().getOrDefault(Part.POST_DATA, ""));
    put(files, "50_refresh.sql", refresh());
    put(
        files,
        "60_database.sql",
        structure.sql().getOrDefault(Part.EVENT_TRIGGERS, "") + databaseSettings());
    put(files, VERIFY, verify());
    return files;
  }

  private static void put(Map<String, Content> files, String name, String sql) {
    if (!sql.isBlank()) {
      files.put(name, Content.of(sql));
    }
  }

  private void addData(Map<String, Content> files) {
    int number = 0;
    for (TableRows table : data.tables()) {
      number++;
      if (!table.rows().isEmpty()) {
        files.put(
            "20_data/%04d_%s.sql".formatted(number, FileNames.of(table.table().fullName())),
            config.output().copyFormat()
                ? out -> DataScripts.copy(table, out)
                : out -> DataScripts.insert(table, out));
      }
    }
    // Inside DO, so that psql prints no result for each.
    var largeObjects = new StringBuilder();
    data.largeObjects()
        .forEach((oid, content) ->
            largeObjects.append(
                "DO $pgscrape$ BEGIN PERFORM pg_catalog.lo_from_bytea(%d, '\\x%s'); END $pgscrape$;\n"
                    .formatted(oid, content)));
    put(files, "25_large_objects.sql", largeObjects.toString());
    var sequences = new StringBuilder();
    for (var sequence : data.sequences()) {
      String name = SqlText.name(sequence.sequence().schema(), sequence.sequence().name());
      sequences.append(
          Blocks.run(
              "BEGIN PERFORM pg_catalog.setval(%s, %d, %s); END"
                  .formatted(SqlText.literal(name), sequence.value(), sequence.called())));
    }
    put(files, "30_sequences.sql", sequences.toString());
  }

  /** Inside the transaction, so that a mismatch undoes everything. */
  private String verify() {
    var sql = new StringBuilder();
    for (TableRows table : data.tables()) {
      sql.append(
          Blocks.stopIf(
              "(SELECT count(*) FROM ONLY %s) <> %d"
                  .formatted(DataScripts.name(table), table.rows().size()),
              "%s does not have the expected %d rows"
                  .formatted(table.table().fullName(), table.rows().size())));
    }
    return sql.toString();
  }

  private String rowsOnlyPreflight() {
    var sql = new StringBuilder("-- Stops if the target is not fit. Changes nothing.\n");
    sql.append(
        Blocks.stopIfMissing(
            data.tables().stream()
                .map(t -> new String[] {t.table().schema(), t.table().name()})
                .toList()));
    for (TableRows table : data.tables()) {
      sql.append(
          Blocks.stopIf(
              "EXISTS (SELECT FROM ONLY " + DataScripts.name(table) + ")",
              table.table().fullName() + " already has rows on the target"));
    }
    return sql.toString();
  }

  /** One file without psql commands. */
  static Content singleFile(Map<String, Content> files, String session) {
    return out -> {
      out.write(session);
      boolean open = false;
      for (var file : files.entrySet()) {
        if (open && file.getKey().equals(INDEXES)) {
          out.write("\nCOMMIT;\n");
          open = false;
        } else if (!open && startsTransaction(file.getKey())) {
          out.write("\nBEGIN;\n");
          open = true;
        }
        out.write("\n-- " + file.getKey() + "\n\n");
        file.getValue().writeTo(out);
      }
      out.write(open ? "\nCOMMIT;\n" : "");
    };
  }

  static String runner(Set<String> files) {
    var sql =
        new StringBuilder(
            """
            -- Runs the files in order: psql -X -v ON_ERROR_STOP=1 -d "$TARGET" -f run.sql
            \\set ON_ERROR_STOP on
            """);
    boolean open = false;
    for (String file : files) {
      if (open && file.equals(INDEXES)) {
        sql.append("COMMIT;\n");
        open = false;
      } else if (!open && startsTransaction(file)) {
        sql.append("BEGIN;\n");
        open = true;
      }
      sql.append("\\ir ").append(file).append('\n');
    }
    return sql.append(open ? "COMMIT;\n" : "").toString();
  }

  private static boolean startsTransaction(String file) {
    return !BEFORE_TRANSACTION.contains(file) && !file.equals(INDEXES);
  }

  private String schemas() {
    var sql = new StringBuilder();
    for (var schema : extras.schemas()) {
      sql.append("CREATE SCHEMA IF NOT EXISTS " + SqlText.name(schema.name()) + ";\n");
      if (config.include().isOn("owner") && !schema.name().equals("public")) {
        sql.append(
            "ALTER SCHEMA %s OWNER TO %s;\n"
                .formatted(SqlText.name(schema.name()), SqlText.name(schema.owner())));
      }
    }
    return sql.append('\n').toString();
  }

  private String roles() {
    return roles(extras.roles());
  }

  public static String roles(List<Extras.Role> roles) {
    var sql = new StringBuilder();
    for (var role : roles) {
      String create =
          "CREATE ROLE "
              + SqlText.name(role.name())
              + (role.login() ? " LOGIN" : " NOLOGIN")
              + (role.inherit() ? " INHERIT" : " NOINHERIT");
      sql.append(
          Blocks.run(
              """
              BEGIN
                IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = %s) THEN
                  EXECUTE %s;
                END IF;
              END\
              """
                  .formatted(SqlText.literal(role.name()), SqlText.literal(create))));
    }
    return sql.toString();
  }

  /** In the archive's order, in which one view comes after those it reads. */
  private String refresh() {
    var sql = new StringBuilder();
    for (ArchiveEntry entry : structure.entries().entries()) {
      DbObject view = selection.catalog().get(entry.object());
      // One that is empty on the source stays so.
      if (entry.type().equals("MATERIALIZED VIEW") && view.flag()) {
        sql.append(
            "REFRESH MATERIALIZED VIEW %s.%s;\n"
                .formatted(SqlText.name(view.schema()), SqlText.name(view.name())));
      }
    }
    return sql.toString();
  }

  private String databaseSettings() {
    var sql = new StringBuilder();
    for (var setting : extras.databaseSettings()) {
      sql.append(databaseSetting(setting.name(), setting.value()));
    }
    return sql.toString();
  }

  /** {@code value} is null to remove the setting. */
  public static String databaseSetting(String name, String value) {
    String alter = " RESET " + name;
    if (value != null) {
      String literals =
          LIST_SETTINGS.contains(name)
              ? names(value).stream().map(SqlText::literal).collect(Collectors.joining(", "))
              : SqlText.literal(value);
      alter = " SET " + name + " TO " + (literals.isEmpty() ? "''" : literals);
    }
    return Blocks.run(
        "BEGIN EXECUTE format('ALTER DATABASE %%I', current_database()) || %s; END"
            .formatted(SqlText.literal(alter)));
  }

  private static List<String> names(String list) {
    var names = new ArrayList<String>();
    Matcher matcher = Pattern.compile("\"((?:[^\"]|\"\")*)\"|([^,\\s]+)").matcher(list);
    while (matcher.find()) {
      names.add(
          matcher.group(1) != null ? matcher.group(1).replace("\"\"", "\"") : matcher.group(2));
    }
    return names;
  }

  private String preflight() {
    var sql = new StringBuilder("-- Stops if the target is not fit. Changes nothing.\n");
    sql.append(
        Blocks.stopIf(
            "current_setting('server_version_num')::int / 10000 < " + majorVersion + "",
            "The target must be PostgreSQL " + majorVersion + " or newer"));
    if (!extras.encoding().equals("SQL_ASCII")) {
      sql.append(
          Blocks.stopIf(
              "current_setting('server_encoding') NOT IN ('UTF8', "
                  + SqlText.literal(extras.encoding())
                  + ")",
              "The target's encoding must be UTF8 or " + extras.encoding()));
    }
    sql.append(
        missing(
            "extensions that are not installed on the target server",
            selection.objects(Kind.EXTENSION).stream().map(DbObject::name).toList(),
            "SELECT FROM pg_available_extensions e WHERE e.name = v.a"));
    if (!config.include().isOn("roles")) {
      sql.append(missingRoles(extras.roles().stream().map(Extras.Role::name).toList()));
    }
    sql.append(
        missing(
            "tablespaces that do not exist",
            extras.tablespaces(),
            "SELECT FROM pg_tablespace t WHERE t.spcname = v.a"));
    sql.append(
        existing(
            List.of(
                Kind.TABLE, Kind.VIEW, Kind.MATERIALIZED_VIEW, Kind.SEQUENCE, Kind.FOREIGN_TABLE),
            "pg_class o JOIN pg_namespace n ON n.oid = o.relnamespace",
            "o.relname"));
    sql.append(
        existing(
            List.of(Kind.TYPE),
            "pg_type o JOIN pg_namespace n ON n.oid = o.typnamespace AND o.typisdefined",
            "o.typname"));
    sql.append(
        existing(
            List.of(Kind.FUNCTION),
            "pg_proc o JOIN pg_namespace n ON n.oid = o.pronamespace",
            "o.proname || '(' || oidvectortypes(o.proargtypes) || ')'"));
    if (selection.objects().stream().anyMatch(ExportScripts::mayNeedSuperuser)) {
      sql.append(
          """
          DO $pgscrape$
          BEGIN
            IF NOT (SELECT rolsuper FROM pg_roles WHERE rolname = current_user) THEN
              RAISE WARNING 'Some of these objects usually need a superuser to create them';
            END IF;
          END $pgscrape$;
          """);
    }
    return sql.toString();
  }

  private static boolean mayNeedSuperuser(DbObject object) {
    return SUPERUSER_KINDS.contains(object.kind())
        || (Set.of(Kind.PUBLICATION, Kind.TYPE, Kind.TEXT_SEARCH).contains(object.kind())
            && object.flag());
  }

  public static String missingRoles(List<String> roles) {
    return missing(
        "roles that do not exist (create them, or turn on include.roles)",
        roles,
        "SELECT FROM pg_roles r WHERE r.rolname = v.a");
  }

  private static String missing(String what, List<String> names, String exists) {
    if (names.isEmpty()) {
      return "";
    }
    String values =
        names.stream()
            .map(name -> "(" + SqlText.literal(name) + ")")
            .collect(Collectors.joining(",\n      "));
    return Blocks.stopIfAny(
        "The target lacks " + what,
        "SELECT v.a AS name FROM (VALUES\n      "
            + values
            + ") AS v(a)\n    WHERE NOT EXISTS ("
            + exists
            + ")");
  }

  private String existing(List<Kind> kinds, String from, String name) {
    String values =
        selection.objects().stream()
            .filter(object -> kinds.contains(object.kind()))
            .map(o -> "(%s, %s)".formatted(SqlText.literal(o.schema()), SqlText.literal(o.name())))
            .collect(Collectors.joining(",\n      "));
    if (values.isEmpty()) {
      return "";
    }
    return Blocks.stopIfAny(
        "The target already has",
        "SELECT v.a || '.' || v.b AS name FROM (VALUES\n      "
            + values
            + ") AS v(a, b)\n    WHERE EXISTS (SELECT FROM "
            + from
            + " WHERE n.nspname = v.a AND "
            + name
            + " = v.b)");
  }
}
