package com.bakalis.pgscrape.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.bakalis.pgscrape.snapshot.Terminal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.MethodSource;

/** Exports rows and loads them into other databases. */
@ParameterizedClass
@MethodSource("versions")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DataExportIT extends ServerTests {
  private static final String ALL = "{ schemas: [cfg] }";
  private static final String RELATED =
      "{ foreign_keys: true, indexes: true, triggers: true, materialized_views: true }";

  @Override
  void prepare() throws Exception {
    execute("source", resource("/rows.sql"));
  }

  /** Every table with a checksum of its rows, as the server prints them. */
  private List<String> rows(String database) throws SQLException {
    var tables =
        query(
            database,
            "SELECT oid::regclass::text FROM pg_class WHERE relkind = 'r'"
                + " AND relnamespace = 'cfg'::regnamespace AND relname NOT IN ('orders', 'lines')"
                + " ORDER BY 1");
    var result = new ArrayList<String>();
    for (String table : tables) {
      result.add(
          table
              + " "
              + query(
                      database,
                      "SELECT count(*) || ' ' || coalesce(md5(string_agg(format('%s', t), '|'"
                          + " ORDER BY format('%s', t) COLLATE \"C\")), '') FROM ONLY "
                          + table
                          + " t")
                  .getFirst());
    }
    return result;
  }

  private void exportRows(String include, String... options) throws Exception {
    var args = new ArrayList<>(List.of(options));
    args.addAll(List.of("--set", "data.tables=cfg.*"));
    export(ALL, include, args.toArray(String[]::new));
  }

  @Test
  void rowsRoundTripInBothFormats() throws Exception {
    var expected = rows("source");
    assertThat(expected).hasSizeGreaterThan(15);
    for (String format : List.of("insert", "copy")) {
      exportRows(RELATED, "--set", "output.format=" + format);
      String target = emptyDatabase();
      assertThat(load(target)).as(format).isEmpty();
      assertThat(rows(target)).as(format).isEqualTo(expected);
      assertThat(query(target, "SELECT n::text FROM cfg.summary")).containsExactly("1202");
      assertThat(query(target, "SELECT nextval('cfg.tree_id_seq')::text")).containsExactly("1203");
    }
    exportRows(RELATED, "--set", "output.single_file=true");
    String target = emptyDatabase();
    execute(target, output("run.sql"));
    assertThat(rows(target)).isEqualTo(expected);
  }

  @Test
  void onlyTheNamedTablesHaveRows() throws Exception {
    export(ALL, "{}", "--set", "data.tables=cfg.part");
    String target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    assertThat(query(target, "SELECT count(*)::text FROM cfg.part")).containsExactly("20");
    assertThat(query(target, "SELECT count(*)::text FROM cfg.tree")).containsExactly("0");
    export(ALL, "{}");
    assertThat(folder.resolve("out/20_data")).doesNotExist();
    assertThat(folder.resolve("out/30_sequences.sql")).doesNotExist();
  }

  @Test
  void excludedTablesAreCreatedWithoutRows() throws Exception {
    String all = "data.tables=cfg.*";
    export(ALL, "{}", "--set", all, "--set", "data.exclude_tables=['cfg.t*', cfg.part_us]");
    String target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    assertThat(
            query(
                target,
                "SELECT (SELECT count(*) FROM cfg.tree) || ' ' || (SELECT count(*) FROM cfg.two) || ' '"
                    + " || (SELECT count(*) FROM cfg.nokey) || ' ' || (SELECT count(*) FROM cfg.part_eu)"
                    + " || ' ' || (SELECT count(*) FROM cfg.part)"))
        .containsExactly("0 0 4 10 10");
    assertThat(output("report.md")).contains("The rows of partition cfg.part_us are not copied.");

    // The exclusion also holds for tables that a foreign key adds, and for all partitions.
    String[] rules = {
      "{ tables: [cfg.rules] }", "{ foreign_keys: true, outside_foreign_keys: include }"
    };
    Run orphans =
        pgscrape(
            "export",
            rules[0],
            rules[1],
            "--force",
            "--set",
            "data.tables=cfg.rules",
            "--set",
            "data.exclude_tables=cfg.tenants");
    assertThat(orphans.code()).isEqualTo(1);
    assertThat(orphans.err()).contains("Take cfg.tenants out of data.exclude_tables");
    export(ALL, "{}", "--set", all, "--set", "data.exclude_tables=cfg.part");
    target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    assertThat(query(target, "SELECT count(*)::text FROM cfg.part")).containsExactly("0");

    Run unknown =
        pgscrape(
            "export", ALL, "{}", "--force", "--set", all, "--set", "data.exclude_tables=cfg.typo");
    assertThat(unknown.code()).isEqualTo(2);
    assertThat(unknown.err()).contains("data.exclude_tables: nothing matches 'cfg.typo'");
  }

  @Test
  void rowsOfAnExcludedPartitionCountAsMissing() throws Exception {
    execute(
        "source",
        """
        CREATE SCHEMA px; CREATE TABLE px.p (id int PRIMARY KEY) PARTITION BY RANGE (id);
        CREATE TABLE px.p1 PARTITION OF px.p FOR VALUES FROM (0) TO (10);
        CREATE TABLE px.p2 PARTITION OF px.p FOR VALUES FROM (10) TO (20);
        CREATE TABLE px.c (id int PRIMARY KEY, p int REFERENCES px.p);
        INSERT INTO px.p VALUES (1), (11); INSERT INTO px.c VALUES (1, 1), (2, 11);
        """);
    String[] options = {"--set", "data.tables=px.*", "--set", "data.exclude_tables=px.p2"};
    Run run = pgscrape("export", "{ schemas: [px] }", "{ foreign_keys: true }", options);
    assertThat(run.code()).isEqualTo(1);
    assertThat(run.err()).contains("1 rows of px.c refer to rows of px.p that are not copied");
    var fitting = new ArrayList<>(List.of(options));
    fitting.addAll(List.of("--set", "tables.px.c.where=p < 10"));
    export("{ schemas: [px] }", "{ foreign_keys: true }", fitting.toArray(String[]::new));
    String target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    assertThat(query(target, "SELECT id::text FROM px.p")).containsExactly("1");
  }

  @Test
  void exportsStayConsistentWhileOthersWrite() throws Exception {
    var stop = new AtomicBoolean();
    Callable<Integer> writer =
        () -> {
          int written = 0;
          try (var connection = DriverManager.getConnection(url("source"), "postgres", PASSWORD)) {
            connection.setAutoCommit(false);
            while (!stop.get()) {
              try (var statement = connection.createStatement()) {
                statement.execute(
                    """
                    WITH o AS (INSERT INTO cfg.orders (total) VALUES (10) RETURNING id)
                      INSERT INTO cfg.lines (order_id, amount) SELECT id, 5 FROM o, generate_series(1, 2)
                    """);
                // In two steps, so that a reader outside a snapshot would see the halves.
                statement.execute(
                    "UPDATE cfg.orders SET total = total + 5 WHERE id = currval('cfg.orders_id_seq')");
                statement.execute(
                    "INSERT INTO cfg.lines (order_id, amount) VALUES (currval('cfg.orders_id_seq'), 5)");
              }
              connection.commit();
              written++;
              Thread.sleep(1);
            }
          }
          return written;
        };
    try (var executor = Executors.newFixedThreadPool(3)) {
      var writers =
          List.of(executor.submit(writer), executor.submit(writer), executor.submit(writer));
      try {
        for (int i = 0; i < 4; i++) {
          long before =
              Long.parseLong(query("source", "SELECT count(*) FROM cfg.orders").getFirst());
          export(
              "{ tables: [cfg.orders, cfg.lines] }",
              "{ foreign_keys: true }",
              "--set",
              "data.tables=['cfg.orders', 'cfg.lines']");
          String target = emptyDatabase();
          assertThat(load(target)).isEmpty();
          assertThat(Long.parseLong(query(target, "SELECT count(*) FROM cfg.orders").getFirst()))
              .isGreaterThanOrEqualTo(before);
          // The first is a check of the test: the writers must keep the rule themselves.
          for (String database : List.of("source", target)) {
            assertThat(
                    query(
                        database,
                        "SELECT o.id::text FROM cfg.orders o WHERE total <>"
                            + " (SELECT sum(amount) FROM cfg.lines l WHERE l.order_id = o.id)"))
                .as(database)
                .isEmpty();
          }
          assertThat(
                  query(
                      target,
                      "SELECT (nextval('cfg.orders_id_seq') > coalesce(max(id), 0))::text FROM cfg.orders"))
              .containsExactly("true");
        }
      } finally {
        stop.set(true);
      }
      for (var done : writers) {
        assertThat(done.get()).isPositive();
      }
    }
  }

  @Test
  void aTableAboveTheLimitReturnsFiveAndWritesNothing() throws Exception {
    assumeFalse(LARGE);
    // 20 rows in two partitions of 10: the limit is for the whole table.
    Run above =
        pgscrape("export", ALL, "{}", "--set", "data.tables=cfg.part", "--set", "data.max_rows=19");
    assertThat(above.code()).as(above.err()).isEqualTo(5);
    assertThat(above.err()).contains("cfg.part");
    assertThat(folder.resolve("out")).doesNotExist();
    export(ALL, "{}", "--set", "data.tables=cfg.part", "--set", "data.max_rows=20");
  }

  @Test
  void aLargeTableNeedsAYes() throws Exception {
    assumeFalse(LARGE);
    String[] options = {"--set", "data.tables=cfg.part", "--set", "data.max_rows=19"};
    var questions = new ArrayList<String>();
    var open = new ArrayList<String>();
    var answers = new ArrayList<>(List.of("", "no", "y"));
    terminal =
        new Terminal() {
          @Override
          public boolean isInteractive() {
            return true;
          }

          @Override
          public String readLine(String prompt) {
            questions.add(prompt);
            try {
              open.addAll(
                  query(
                      "postgres",
                      "SELECT state FROM pg_stat_activity WHERE application_name = 'pgscrape'"
                          + " AND xact_start IS NOT NULL"));
            } catch (SQLException e) {
              throw new IllegalStateException(e);
            }
            return answers.removeFirst();
          }

          @Override
          public char[] readPassword(String prompt) {
            throw new UnsupportedOperationException();
          }
        };
    for (int i = 0; i < 2; i++) {
      Run refused = pgscrape("export", ALL, "{}", options);
      assertThat(refused.code()).as(refused.err()).isEqualTo(5);
      assertThat(folder.resolve("out")).doesNotExist();
    }
    Run confirmed = pgscrape("export", ALL, "{}", options);
    assertThat(confirmed.code()).as(confirmed.err()).isZero();
    assertThat(confirmed.err())
        .contains("warning: tables above data.max_rows (19)", "  cfg.part: ");
    assertThat(questions).hasSize(3).containsOnly("Read these tables anyway? [y/N] ");
    assertThat(open).as("transactions open during the question").isEmpty();
    String target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    assertThat(query(target, "SELECT count(*)::text FROM cfg.part")).containsExactly("20");
  }

  /**
   * Tables above the limit go through files, those below it do not. Nobody may see a difference.
   */
  @Test
  void largeTablesGiveTheSameFiles() throws Exception {
    execute(
        "source",
        "CREATE SCHEMA lt; CREATE TABLE lt.none (); INSERT INTO lt.none DEFAULT VALUES;"
            + "CREATE TABLE lt.loose (a text, b int); INSERT INTO lt.loose SELECT CASE WHEN g % 5 > 0"
            + " THEN chr(ascii('A') + g % 50) || chr(128512 + g % 7) END, g % 3 FROM generate_series(1, 1203) g;"
            + "INSERT INTO lt.loose VALUES (E'\\uffee', 1), (E'a\\r\\nb', 1), (E'a\\nb\\r', 1), ('', NULL)");
    String select = "{ schemas: [cfg, lt] }";
    for (String format : List.of("insert", "copy", "single")) {
      String[] options =
          format.equals("single")
              ? new String[] {"--set", "output.single_file=true"}
              : new String[] {"--set", "output.format=" + format};
      options = with(options, set("data.tables", "['*.*']"), set("data.large_objects", "false"));
      export(select, RELATED, with(options, set("data.max_rows", "100000")));
      var small = written();
      export(select, RELATED, with(options, set("data.max_rows", "0"), "--allow-large-tables"));
      var large = written();
      assertThat(large.keySet()).as(format).isEqualTo(small.keySet());
      for (String name : small.keySet()) {
        assertThat(large.get(name)).as(format + " " + name).isEqualTo(small.get(name));
      }
      String target = emptyDatabase();
      assertThat(load(target)).as(format).isEmpty();
      assertThat(rows(target)).as(format).isEqualTo(rows("source"));
    }
    try (var siblings = Files.list(folder)) {
      assertThat(siblings.map(path -> path.getFileName().toString()))
          .containsExactlyInAnyOrder("job.yaml", "out");
    }
  }

  @Test
  void aBadKeyOfALargeTableIsFound() throws Exception {
    String[] options = {
      set("data.tables", "cfg.nokey"), set("data.max_rows", "0"), "--allow-large-tables"
    };
    Run shared =
        pgscrape("export", ALL, "{}", with(options, "--force", set("tables.cfg.nokey.key", "[a]")));
    assertThat(shared.err()).contains("The key (a) of cfg.nokey", "some rows share it");
    Run missing =
        pgscrape("export", ALL, "{}", with(options, "--force", set("tables.cfg.nokey.key", "[b]")));
    assertThat(missing.err()).contains("The key (b) of cfg.nokey");
  }

  @Test
  void aSwitchAllowsLargeTablesWithoutAQuestion() throws Exception {
    assumeFalse(LARGE);
    String[] options = {"--set", "data.tables=cfg.part", "--set", "data.max_rows=19"};
    Run plan =
        pgscrape("export", ALL, "{}", options[0], options[1], options[2], options[3], "--dry-run");
    assertThat(plan.code()).isZero();
    assertThat(plan.out()).contains("  cfg.part: ", "Nothing was written.");
    Run stopped = pgscrape("export", ALL, "{}", options);
    assertThat(stopped.code()).isEqualTo(5);
    assertThat(stopped.err()).contains("--allow-large-tables");
    Run allowed =
        pgscrape(
            "export",
            ALL,
            "{}",
            options[0],
            options[1],
            options[2],
            options[3],
            "--allow-large-tables");
    assertThat(allowed.code()).as(allowed.err()).isZero();
    assertThat(allowed.err()).contains("  cfg.part: ");
    // The limit counts what the filter leaves.
    Run filtered =
        pgscrape(
            "export",
            ALL,
            "{}",
            options[0],
            options[1],
            options[2],
            options[3],
            "--force",
            "--set",
            "tables.cfg.part.where=id > 1");
    assertThat(filtered.code()).as(filtered.err()).isZero();
  }

  @Test
  void filtersMustNotLeaveOrphans() throws Exception {
    String both = "data.tables=['cfg.tenants', 'cfg.rules']";
    String active = "tables.cfg.tenants.where=active -- only these";
    Run orphans = pgscrape("export", ALL, "{ foreign_keys: true }", "--set", both, "--set", active);
    assertThat(orphans.code()).isEqualTo(1);
    assertThat(orphans.err()).contains("1 rows of cfg.rules refer to rows of cfg.tenants");

    export(
        ALL,
        "{ foreign_keys: true }",
        "--set",
        both,
        "--set",
        active,
        "--set",
        "tables.cfg.rules.where=tenant IS DISTINCT FROM 2");
    String target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    assertThat(query(target, "SELECT id::text FROM cfg.rules ORDER BY 1"))
        .containsExactly("1", "3");

    Run alone =
        pgscrape(
            "export", ALL, "{ foreign_keys: true }", "--force", "--set", "data.tables=cfg.rules");
    assertThat(alone.err()).contains("2 rows of cfg.rules", "Add cfg.tenants to data.tables");
  }

  @Test
  void aTableAddedForAForeignKeyBringsItsRows() throws Exception {
    export(
        "{ tables: [cfg.rules] }",
        "{ foreign_keys: true, outside_foreign_keys: include }",
        "--set",
        "data.tables=cfg.rules");
    String target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    assertThat(query(target, "SELECT count(*)::text FROM cfg.tenants")).containsExactly("2");
  }

  @Test
  void rowsAloneGoIntoExistingEmptyTables() throws Exception {
    String tables =
        "data.tables=['cfg.tree', 'cfg.rules', 'cfg.files', 'cfg.kinds', 'cfg.tenants']";
    export(ALL, "{ foreign_keys: true }");
    String target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    export(ALL, "{ foreign_keys: true }", "--set", tables, "--set", "select.structure=false");
    assertThat(folder.resolve("out/10_pre_data.sql")).doesNotExist();
    assertThat(load(target)).isEmpty();
    assertThat(rows(target))
        .containsAll(
            rows("source").stream().filter(r -> r.matches("cfg.(tree|kinds|rules) .*")).toList());
    assertThat(load(target)).contains("already has rows on the target");
    assertThat(load(emptyDatabase())).contains("The target lacks these tables");
  }

  @Test
  void largeObjectsComeAlongWhenNamed() throws Exception {
    export(ALL, "{}", "--set", "data.tables=cfg.files");
    assertThat(output("report.md")).contains("Column body of cfg.files holds object IDs");
    export(
        ALL,
        "{}",
        "--set",
        "data.tables=cfg.files",
        "--set",
        "data.large_objects=true",
        "--set",
        "tables.cfg.files.large_object_columns=[body]");
    assertThat(output("report.md")).doesNotContain("holds object IDs");
    String target = emptyDatabase();
    assertThat(load(target)).isEmpty();
    assertThat(query(target, "SELECT encode(lo_get(body), 'hex') FROM cfg.files WHERE id = 1"))
        .containsExactly("deadbeef");
  }

  @Test
  void theStateFolderHoldsRowsAndStructure() throws Exception {
    exportRows("{ operators: true }");
    assertThat(output("state/rows/cfg.nokey.jsonl"))
        .isEqualTo(
            """
            {"schema":"cfg","table":"nokey","whole":{"schema":"cfg","name":"nokey"},"columns":["a","b"],"types":["integer","text"],"key":[]}
            ["1",null]
            ["1","a"]
            ["1","a"]
            ["2","x"]
            """);
    assertThat(output("state/rows/cfg.empty.jsonl").lines()).hasSize(1);
    assertThat(output("state/rows/cfg.kinds.jsonl")).contains("\"high\"").doesNotContain("level!");
    assertThat(output("state/catalog.json"))
        .contains("\"partitionBound\" : \"FOR VALUES IN ('eu')\"", "\"generated\" : \"s\"");
    assertThat(output("state/definitions.json")).contains("CREATE CAST (cfg.level AS text)");
    assertThat(output("report.md")).contains("Table cfg.nokey has no key");
    try (var files = Files.walk(folder.resolve("out"))) {
      for (Path file : files.filter(Files::isRegularFile).toList()) {
        String name = folder.resolve("out").relativize(file).toString();
        assertThat(
                name.equals("manifest.json")
                    || output("manifest.json").contains("\"" + name + "\""))
            .as(name)
            .isTrue();
      }
    }
  }

  @Test
  void aConfiguredKeyMustIdentifyEveryRow() throws Exception {
    String tables = "data.tables=cfg.nokey";
    Run shared =
        pgscrape("export", ALL, "{}", "--set", tables, "--set", "tables.cfg.nokey.key=[a]");
    assertThat(shared.err()).contains("some rows share it");
    Run unknown =
        pgscrape("export", ALL, "{}", "--set", tables, "--set", "tables.cfg.nokey.key=[zz]");
    assertThat(unknown.code()).isEqualTo(2);
  }
}
