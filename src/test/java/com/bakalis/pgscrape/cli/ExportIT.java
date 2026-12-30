package com.bakalis.pgscrape.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.bakalis.pgscrape.structure.PgTools;
import com.bakalis.pgscrape.structure.SystemProcessRunner;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.MethodSource;

/** Exports structure and loads it into empty databases. */
@ParameterizedClass
@MethodSource("versions")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ExportIT extends ServerTests {
  @Override
  void prepare() throws Exception {
    execute("source", "CREATE ROLE reader; CREATE ROLE owner1 LOGIN");
    execute("source", resource("/every-kind.sql"));
  }

  private static final String RELATIONS =
      """
      SELECT c.relkind::text || ' ' || c.oid::regclass::text FROM pg_class c
        JOIN pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname !~ '^pg_' AND n.nspname <> 'information_schema' AND c.relkind <> 'i'
        ORDER BY 1
      """;

  @Test
  void aTableAloneBringsOnlyWhatItNeeds() throws Exception {
    export("{ tables: [app.t] }", "{}");
    String target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    assertThat(query(target, RELATIONS))
        .containsExactly("S app.t_id_seq", "S app.t_n_seq", "r app.t");
    assertThat(query(target, "SELECT tgname FROM pg_trigger WHERE NOT tgisinternal")).isEmpty();
    assertThat(query(target, "SELECT relrowsecurity FROM pg_class WHERE relname = 't'"))
        .containsExactly("f");
    assertThat(output("report.md"))
        .contains("setting views is off", "setting triggers is off", "setting indexes is off")
        .contains("row-level security on the source");
  }

  @Test
  void anExclusionAlwaysWins() throws Exception {
    export(
        "{ schemas: ['*'], exclude_schemas: [other], exclude_tables: [app.child], tables: [app.t, 'other.*'] }",
        "{ foreign_keys: true, views: true, outside_foreign_keys: include, expand_views: true }");
    String target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    assertThat(query(target, RELATIONS)).contains("r app.t").noneMatch(r -> r.contains(" other."));
    assertThat(output("report.md")).contains("| table | other.o | excluded |");

    export("{ schemas: [app], exclude_schemas: [typo], exclude_tables: ['app.t*'] }", "{}");
    target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    assertThat(query(target, RELATIONS)).doesNotContain("r app.t");
    assertThat(output("report.md"))
        .contains("| table | app.t | excluded |", "select.exclude_schemas: nothing matches 'typo'");

    // A table cannot be created without the one it inherits from.
    export("{ tables: [app.child], exclude_schemas: [other] }", "{}");
    assertThat(output("report.md")).contains("Table other.o is excluded, but a selected table");
  }

  @Test
  void aTableWithItsRelatedObjectsLoads() throws Exception {
    export("{ tables: [app.t] }", "{ views: true, triggers: true, indexes: true }");
    String target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    assertThat(query(target, RELATIONS)).contains("v app.v", "v app.v2", "v app.vg");
    assertThat(
            query(
                target, "SELECT tgname || tgenabled::text FROM pg_trigger WHERE NOT tgisinternal"))
        .containsExactly("trD");
    assertThat(output("report.md")).contains("| view | app.vo | needs other.o, not selected |");
    // The target is no longer empty.
    assertThat(load(target)).contains("The target already has: app.t");
  }

  @Test
  void everyKindRoundTrips() throws Exception {
    String everything =
        """
        { all: true, owner: true, privileges: true, default_privileges: true, roles: true,
          user_mappings: true, publications: true, subscriptions: true, event_triggers: true,
          tablespaces: true, database_settings: true, secrets: %s }\
        """;
    export("{ schemas: [app, other] }", everything.formatted("redact"));
    try (var files = Files.walk(folder.resolve("out"))) {
      for (Path file : files.filter(Files::isRegularFile).toList()) {
        assertThat(Files.readString(file)).doesNotContain("s3cr", "hid den", PASSWORD);
      }
    }
    assertThat(output("report.md"))
        .contains("- user mapping reader SERVER srv\n- subscription sub\n")
        .contains("Nothing related was left out");

    export("{ schemas: [app, other] }", everything.formatted("keep"));
    String target = emptyDatabase();
    assertThat(load(target)).doesNotContain("FAILED");
    assertThat(structure(target)).isEqualTo(structure("source"));
    String settings =
        "SELECT unnest(setconfig) FROM pg_db_role_setting s JOIN pg_database d"
            + " ON d.oid = s.setdatabase WHERE d.datname = '%s' ORDER BY 1";
    assertThat(query(target, settings.formatted(target)))
        .isEqualTo(query("postgres", settings.formatted("source")))
        .hasSize(2);
  }

  @Test
  void eachSettingAloneLoads() throws Exception {
    export("{ schemas: [app, other] }", "{}");
    String report = output("report.md");
    String starter = resource("/pgscrape-starter.yaml");
    var settings =
        starter
            .substring(starter.indexOf("\ninclude:"), starter.indexOf("\ndiff:"))
            .lines()
            .filter(line -> line.matches("  [a-z_]+: false.*"))
            .map(line -> line.strip().split(":")[0])
            .filter(name -> !name.equals("all") && !name.equals("expand_views"))
            .toList();
    assertThat(settings).hasSize(29);
    for (String setting : settings) {
      if (!List.of("owner", "roles", "tablespaces", "security_labels").contains(setting)) {
        assertThat(report).as("report with nothing on").contains(setting);
      }
      export("{ schemas: [app, other] }", "{ " + setting + ": true }");
      assertThat(load(emptyDatabase())).as(setting).doesNotContain("FAILED");
    }
  }

  @Test
  void outsideTablesFollowTheSettings() throws Exception {
    export("{ tables: [app.c] }", "{ foreign_keys: true }");
    assertThat(output("report.md")).contains("needs app.t, not selected");

    export("{ tables: [app.c] }", "{ foreign_keys: true, outside_foreign_keys: include }");
    String target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    assertThat(query(target, "SELECT conname FROM pg_constraint WHERE contype = 'f'"))
        .containsExactly("c_t_id_fkey");

    Run error =
        pgscrape(
            "export",
            "{ tables: [app.c] }",
            "{ foreign_keys: true, outside_foreign_keys: error }",
            "--force");
    assertThat(error.code()).isEqualTo(1);
    assertThat(error.err()).contains("app.t");

    export("{ tables: [app.t] }", "{ views: true, expand_views: true }");
    target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    assertThat(query(target, RELATIONS)).contains("v app.vo", "r other.o");
  }

  @Test
  void twoSchemasBringNothingElse() throws Exception {
    String from = emptyDatabase();
    execute(
        from,
        """
        CREATE SCHEMA one; CREATE SCHEMA two; CREATE SCHEMA three; CREATE TYPE three.needed AS ENUM ('a');
        CREATE TABLE one.a (id int PRIMARY KEY, e three.needed); CREATE TABLE two.b (id int PRIMARY KEY);
        CREATE TABLE three.c (id int PRIMARY KEY); CREATE TABLE public.d (id int); CREATE TYPE three.unused AS ENUM ('a');
        """);
    export("{ schemas: [one, two] }", "{}", set("source", address(from)));
    String target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    assertThat(query(target, RELATIONS)).containsExactly("r one.a", "r two.b");
    assertThat(
            query(target, "SELECT oid::regtype::text FROM pg_type WHERE typtype = 'e' ORDER BY 1"))
        .containsExactly("three.needed");
    assertThat(output("report.md")).contains("three.needed");
  }

  @Test
  void aPartitionBringsItsParentAndAParentItsPartitions() throws Exception {
    for (String table : List.of("app.part", "app.part1")) {
      export("{ tables: [" + table + "] }", "{ indexes: true }");
      String target = emptyDatabase();
      assertThat(load(target)).isEmpty();
      assertThat(query(target, "SELECT inhrelid::regclass::text FROM pg_inherits ORDER BY 1"))
          .contains("app.part1", "app.part1_id_idx");
    }
  }

  @Test
  void twoRunsWriteTheSameFiles() throws Exception {
    var texts = new ArrayList<Map<String, String>>();
    for (int i = 0; i < 2; i++) {
      export("{ schemas: ['*'] }", "all");
      var text = new HashMap<String, String>();
      try (var files = Files.walk(folder.resolve("out"))) {
        for (Path file : files.filter(Files::isRegularFile).toList()) {
          text.put(
              file.toString(),
              Files.readString(file)
                  .replaceAll("\\\\(un)?restrict \\w+", "")
                  .replaceAll("\"created\".*", ""));
        }
      }
      texts.add(text);
    }
    assertThat(texts.getFirst()).isEqualTo(texts.getLast());
  }

  @Test
  void aSingleFileNeedsNoPsql() throws Exception {
    export(
        "{ tables: [app.t] }",
        "{ views: true, triggers: true }",
        "--set",
        "output.single_file=true");
    assertThat(output("run.sql")).doesNotContain("\n\\");
    String target = emptyDatabase();
    execute(target, output("run.sql"));
    assertThat(query(target, RELATIONS)).contains("r app.t", "v app.v2");
  }

  @Test
  void inspectFindsIndirectViews() throws Exception {
    Run run = pgscrape("inspect", "{ tables: [app.t] }", "{}");
    assertThat(run.code()).as(run.err()).isZero();
    assertThat(run.out())
        .containsPattern("view +app.v +reads id, name +include.views")
        .containsPattern("view +app.v2 +through another view +include.views")
        .containsPattern("view +app.vo +reads id; also needs other.o")
        .containsPattern("trigger +tr +before update, app.trg\\(\\), disabled +include.triggers")
        .containsPattern("foreign key in +c_t_id_fkey +from app.c");
    assertThat(pgscrape("inspect", "{ tables: [app.t] }", "{}", "--json").out())
        .startsWith("{")
        .contains("\"alsoNeeds\" : [ \"other.o\" ]");
  }

  @Test
  void aDryRunWritesNothingAndAWrongPatternIsAnError() throws Exception {
    assertThat(pgscrape("export", "{ schemas: [app] }", "{}", "--dry-run").code()).isZero();
    assertThat(folder.resolve("out")).doesNotExist();
    Run wrong = pgscrape("export", "{ schemas: [app], tables: ['app.zz*'] }", "{}");
    assertThat(wrong.code()).isEqualTo(2);
    assertThat(wrong.err()).contains("no table matches 'app.zz*'");
  }

  @Test
  void aPlainRoleCanExportWhatItMayRead() throws Exception {
    execute(
        "source",
        "CREATE ROLE plain LOGIN PASSWORD '"
            + PASSWORD
            + "'; GRANT USAGE ON SCHEMA app, other TO plain;"
            + " GRANT SELECT ON ALL TABLES IN SCHEMA app, other TO plain;"
            + " GRANT SELECT ON ALL SEQUENCES IN SCHEMA app, other TO plain");
    try {
      String include = "{ views: true, triggers: true, policies: true, foreign_keys: true }";
      export("{ schemas: [app, other] }", include, "--source-username", "plain");
      assertThat(load(emptyDatabase())).doesNotContain("FAILED");
      assertThat(
              pgscrape("inspect", "{ schemas: [app] }", "{}", "--source-username", "plain").code())
          .isZero();
    } finally {
      execute("source", "DROP OWNED BY plain; DROP ROLE plain");
    }
  }

  @Test
  void aFailedLoginReturnsOneWithoutThePassword() throws Exception {
    Run run = pgscrape("inspect", "{ schemas: [app] }", "{}", "--source-username", "nobody");
    assertThat(run.code()).isEqualTo(1);
    assertThat(run.err()).contains("Cannot connect as nobody").doesNotContain(PASSWORD);
  }

  @Test
  void theClientToolsAreNewEnough() {
    var variables =
        System.getenv("PGSCRAPE_PG_BIN") == null
            ? Map.<String, String>of()
            : Map.of("PGSCRAPE_PG_BIN", System.getenv("PGSCRAPE_PG_BIN"));
    assertThat(new PgTools(new SystemProcessRunner(), variables).checkVersion(15))
        .isGreaterThanOrEqualTo(Integer.parseInt(version));
  }
}
