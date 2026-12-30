package com.bakalis.pgscrape.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.MethodSource;

/** Brings the rows of one database into line with another. */
@ParameterizedClass
@MethodSource("versions")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DiffIT extends ServerTests {
  private static final String ALL = "{ schemas: [cfg] }";
  private static final String KEYS = "{ foreign_keys: true, indexes: true, triggers: true }";
  private static final String[] EVERY_ROW = {
    "--set", "data.tables=cfg.*",
    "--set", "data.no_key=replace",
    "--set", "diff.allow_destructive=[delete]"
  };

  /** Rows that a copy of the source gets wrong, in as many ways as the tables allow. */
  private static final String OTHER_ROWS =
      """
      ALTER TABLE cfg.tenants DISABLE TRIGGER noisy;
      DELETE FROM cfg.kinds WHERE id = 1;
      UPDATE cfg.kinds SET t = 'x', c = 'zz', n = 1.5, f8 = 1, b = NULL, by = '\\x01', i = '1 day',
          j = '{"a":1}', jb = '[]', x = '<b/>', ip = NULL, m = 5, ia = '{9}', ta = NULL, r = '[7,8)',
          p = '(3,4)', bits = B'1', l = 'high', la = '{high}', pr = '(5,)', v2 = 'z:9' WHERE id = 2;
      INSERT INTO cfg.kinds (t) VALUES ('extra');
      UPDATE cfg.tree SET parent = 1 WHERE parent > 1100;
      DELETE FROM cfg.tree WHERE id > 1100;
      UPDATE cfg.tree SET parent = NULL, name = name || '!' WHERE id BETWEEN 5 AND 20;
      INSERT INTO cfg.nokey VALUES (7, 'new');
      ALTER TABLE cfg.one DROP CONSTRAINT one_two;
      DELETE FROM cfg.two; DELETE FROM cfg.one;
      INSERT INTO cfg.one VALUES (5, 5); INSERT INTO cfg.two VALUES (5, 5);
      ALTER TABLE cfg.one ADD CONSTRAINT one_two FOREIGN KEY (two) REFERENCES cfg.two;
      DELETE FROM cfg.part WHERE id < 4; INSERT INTO cfg.part VALUES (50, 'us'), (51, 'eu');
      UPDATE cfg.derived SET extra = 'other'; INSERT INTO cfg.base VALUES (9);
      INSERT INTO cfg.nothing DEFAULT VALUES;
      DELETE FROM cfg."Mixed Case"; INSERT INTO cfg."mixed case" VALUES (3);
      INSERT INTO cfg.empty VALUES (1);
      UPDATE cfg.rules SET tenant = 1 WHERE id = 2;
      DELETE FROM cfg.tenants WHERE id = 2;
      SELECT setval('cfg.tree_id_seq', 5);
      """;

  @Override
  void prepare() throws Exception {
    execute("source", resource("/rows.sql"));
    execute("source", "DROP TABLE cfg.files; ALTER TABLE cfg.tenants DISABLE TRIGGER noisy");
  }

  /** Every table with its rows, as the server prints them. */
  private List<String> rows(String database) throws SQLException {
    var result = new ArrayList<String>();
    for (String table :
        query(
            database,
            "SELECT oid::regclass::text FROM pg_class WHERE relkind = 'r'"
                + " AND relnamespace = 'cfg'::regnamespace ORDER BY 1")) {
      query(database, "SELECT format('%s', t) FROM ONLY " + table + " t ORDER BY 1")
          .forEach(row -> result.add(table + " " + row));
    }
    return result;
  }

  @Test
  void aDatabaseGetsTheRowsOfTheSource() throws Exception {
    String target = copyOf("source");
    execute(target, OTHER_ROWS);
    var options = with(EVERY_ROW, set("baseline", address(target)), set("target", address(target)));
    assertThat(rows(target)).isNotEqualTo(rows("source"));
    assertThat(run("verify", ALL, KEYS, options).code()).isEqualTo(4);

    succeeds(run("diff", ALL, KEYS, options));
    assertThat(output("report.md"))
        .contains("~ id=2   t: x -> \"ünï — 漢字 😀\"", "- id=5   two=5", "cfg.tree_id_seq to 1202");
    assertThat(folder.resolve("out/10_before_data.sql")).doesNotExist();
    succeeds(run("apply", ALL, KEYS, with(options, "--yes")));

    assertThat(rows(target)).isEqualTo(rows("source"));
    assertThat(query(target, "SELECT nextval('cfg.tree_id_seq')::text")).containsExactly("1203");
    Run verified = run("verify", ALL, KEYS, options);
    succeeds(verified);
    assertThat(verified.out()).contains("The target matches the source");
    Run again = run("diff", ALL, KEYS, options);
    succeeds(again);
    assertThat(again.out()).contains("Nothing differs.");
    Run nothing = run("apply", ALL, KEYS, with(options, "--yes"));
    succeeds(nothing);
    assertThat(nothing.out()).contains("Nothing to do.");
  }

  @Test
  void aFolderCanBeTheBaseline() throws Exception {
    String old = copyOf("source");
    execute(old, OTHER_ROWS);
    var v1 = set("output.folder", "./v1");
    succeeds(run("export", ALL, KEYS, with(EVERY_ROW, set("source", address(old)), v1, "--force")));
    String target = emptyDatabase();
    execute(target, "CREATE SCHEMA cfg");
    succeeds(run("apply", ALL, KEYS, with(EVERY_ROW, set("target", address(target)), v1, "--yes")));
    assertThat(rows(target)).isEqualTo(rows(old));

    var options = with(EVERY_ROW, set("baseline", "./v1"), set("target", address(target)));
    succeeds(run("diff", ALL, KEYS, options));
    succeeds(run("apply", ALL, KEYS, with(options, "--yes")));
    assertThat(rows(target)).isEqualTo(rows("source"));
    succeeds(run("verify", ALL, KEYS, options));

    // The new state is the next baseline.
    var chained = with(EVERY_ROW, set("baseline", "./out"), set("output.folder", "./v3"));
    Run third = run("diff", ALL, KEYS, chained);
    succeeds(third);
    assertThat(third.out()).contains("Nothing differs.");

    Run other = run("diff", ALL, "{ views: true }", options);
    assertThat(other.code()).isEqualTo(2);
    assertThat(other.err()).contains("made with other settings", "include.settings");
    Files.writeString(folder.resolve("v1/state/sequences.json"), "[]");
    assertThat(run("diff", ALL, KEYS, options).err()).contains("sequences.json was changed");
  }

  /** Two tables that refer to each other and themselves, with two unique columns. */
  private static final String KNOT =
      """
      CREATE SCHEMA cfg;
      CREATE TABLE cfg.a (id int PRIMARY KEY, name text UNIQUE, up int REFERENCES cfg.a ON DELETE CASCADE,
        b int, note text);
      CREATE TABLE cfg.b (id int PRIMARY KEY, sort int NOT NULL, a int REFERENCES cfg.a ON DELETE CASCADE);
      CREATE UNIQUE INDEX b_sort ON cfg.b (sort);
      ALTER TABLE cfg.a ADD FOREIGN KEY (b) REFERENCES cfg.b ON DELETE SET NULL;
      """;

  private static String randomRows(Random random) {
    var ids = new ArrayList<Integer>();
    var others = new ArrayList<Integer>();
    var values = new ArrayList<Integer>();
    for (int i = 1; i <= 9; i++) {
      if (random.nextInt(3) > 0) {
        ids.add(i);
      }
      if (random.nextInt(3) > 0) {
        others.add(i);
      }
      values.add(i);
    }
    var sql = new StringBuilder("DELETE FROM cfg.a; DELETE FROM cfg.b;\n");
    Collections.shuffle(values, random);
    for (int i = 0; i < others.size(); i++) {
      sql.append("INSERT INTO cfg.b VALUES (%d, %d);\n".formatted(others.get(i), values.get(i)));
    }
    Collections.shuffle(values, random);
    for (int i = 0; i < ids.size(); i++) {
      String name = random.nextInt(4) == 0 ? "NULL" : "'n" + values.get(i) + "'";
      sql.append(
          "INSERT INTO cfg.a VALUES (%d, %s, NULL, NULL, 'v%d');\n"
              .formatted(ids.get(i), name, random.nextInt(3)));
    }
    for (int id : ids) {
      if (random.nextBoolean()) {
        int up = ids.get(random.nextInt(ids.size()));
        sql.append("UPDATE cfg.a SET up = %d WHERE id = %d;\n".formatted(up, id));
      }
      if (random.nextBoolean() && !others.isEmpty()) {
        int b = others.get(random.nextInt(others.size()));
        sql.append("UPDATE cfg.a SET b = %d WHERE id = %d;\n".formatted(b, id));
      }
    }
    for (int id : others) {
      if (random.nextBoolean() && !ids.isEmpty()) {
        int a = ids.get(random.nextInt(ids.size()));
        sql.append("UPDATE cfg.b SET a = %d WHERE id = %d;\n".formatted(a, id));
      }
    }
    return sql.toString();
  }

  @Test
  void randomRowsAlwaysFindAnOrder() throws Exception {
    String left = emptyDatabase();
    String right = emptyDatabase();
    execute(left, KNOT);
    execute(right, KNOT);
    var options =
        with(
            EVERY_ROW,
            set("source", address(left)),
            set("baseline", address(right)),
            set("target", address(right)),
            set("select.structure", "false"));
    int withoutLocks = 0;
    for (int seed = 0; seed < 40; seed++) {
      var random = new Random(seed);
      String before = randomRows(random);
      String after = randomRows(random);
      execute(right, before);
      execute(left, after);
      Run diff = run("diff", ALL, KEYS, options);
      if (diff.code() == 3) {
        assertThat(diff.out()).contains("needs diff.locks: any");
        diff = run("diff", ALL, KEYS, with(options, set("diff.locks", "any")));
      } else {
        withoutLocks++;
      }
      assertThat(diff.code()).as("seed " + seed + diff.out() + diff.err()).isZero();
      Run apply = run("apply", ALL, KEYS, with(options, "--yes"));
      assertThat(apply.code()).as("seed " + seed + apply.err()).isZero();
      assertThat(rows(right)).as("seed " + seed).isEqualTo(rows(left));
    }
    assertThat(withoutLocks).isBetween(5, 39);
    assertThat(query(right, "SELECT indexdef FROM pg_indexes WHERE schemaname = 'cfg' ORDER BY 1"))
        .isEqualTo(
            query(left, "SELECT indexdef FROM pg_indexes WHERE schemaname = 'cfg' ORDER BY 1"));
  }

  private static final String FLAGS = "CREATE TABLE cfg.flags (id int PRIMARY KEY, v text);";

  @Test
  void whatIsNotAllowedWritesOnlyTheReport() throws Exception {
    var options =
        pair(
            FLAGS,
            "INSERT INTO cfg.flags VALUES (1, 'a'), (2, 'b')",
            "INSERT INTO cfg.flags VALUES (1, 'c')");
    Run diff = run("diff", ALL, "{}", options);
    assertThat(diff.code()).isEqualTo(3);
    try (var files = Files.list(folder.resolve("out"))) {
      assertThat(files.map(f -> f.getFileName().toString()).toList())
          .containsExactlyInAnyOrder("report.md", "manifest.json");
    }
    assertThat(output("report.md"))
        .contains("Deleting 1 rows of cfg.flags", "~ id=1   v: a -> c", "- id=2   v=b");
    assertThat(run("apply", ALL, "{}", with(options, "--yes")).err()).contains("no SQL files");
    assertThat(run("diff", ALL, "{}", with(options, "--dry-run")).code()).isEqualTo(3);
  }

  @Test
  void anEditAfterTheDiffStopsTheScript() throws Exception {
    var options =
        with(
            pair(
                FLAGS + "CREATE TABLE cfg.gone (id int PRIMARY KEY, v json);",
                "INSERT INTO cfg.flags VALUES (1, 'a'), (2, 'b'); INSERT INTO cfg.gone VALUES (1, '{}')",
                "INSERT INTO cfg.flags VALUES (1, 'c'), (2, 'b'), (3, 'd')"),
            set("diff.allow_destructive", "delete"));
    succeeds(run("diff", ALL, "{}", options));
    execute(right, "UPDATE cfg.gone SET v = '[]'");
    var before = rows(right);
    Run apply = run("apply", ALL, "{}", with(options, "--yes"));
    assertThat(apply.code()).isEqualTo(1);
    assertThat(apply.err())
        .contains("Expected 1 deletes of cfg.gone, got 0", "The target is as it was");
    assertThat(rows(right)).isEqualTo(before);

    execute(right, "UPDATE cfg.gone SET v = '{}'; UPDATE cfg.flags SET v = 'mine' WHERE id = 1");
    assertThat(run("apply", ALL, "{}", with(options, "--yes")).err())
        .contains("Expected 1 updates of cfg.flags, got 0");
    // A row the diff does not touch is free to change.
    execute(right, "UPDATE cfg.flags SET v = CASE id WHEN 1 THEN 'a' ELSE 'mine' END");
    succeeds(run("apply", ALL, "{}", with(options, "--yes")));

    Files.writeString(folder.resolve("out/20_data.sql"), "DROP TABLE cfg.flags;");
    assertThat(run("apply", ALL, "{}", with(options, "--yes")).err()).contains("was changed");
  }

  @Test
  void aSecondSessionNeverWaits() throws Exception {
    String tables =
        """
        CREATE TABLE cfg.p (id int PRIMARY KEY, code text UNIQUE, v text);
        CREATE TABLE cfg.c (id serial PRIMARY KEY, p int REFERENCES cfg.p ON DELETE CASCADE, v text);
        CREATE FUNCTION cfg.touch() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN new; END';
        CREATE TRIGGER touch BEFORE UPDATE ON cfg.c FOR EACH ROW EXECUTE FUNCTION cfg.touch();
        """;
    var options =
        pair(
            tables,
            "INSERT INTO cfg.p VALUES (1, 'x', 'a'), (2, 'y', 'a'), (3, 'z', 'a');"
                + " INSERT INTO cfg.c (p, v) VALUES (1, 'a'), (2, 'a'), (3, 'a');",
            "INSERT INTO cfg.p VALUES (4, 'x', 'a'), (2, 'y', 'b'), (3, 'z', 'a');"
                + " INSERT INTO cfg.c (p, v) VALUES (4, 'a'), (2, 'b'), (3, 'a'), (2, 'n');");
    // The value x moves to a new parent, and the child with it: no order without a rebuild.
    assertThat(
            run("diff", ALL, KEYS, with(options, set("diff.allow_destructive", "delete"))).code())
        .isEqualTo(3);
    execute(right, "UPDATE cfg.p SET code = 'free' WHERE id = 1");
    succeeds(
        run(
            "diff",
            ALL,
            KEYS,
            with(
                options,
                set("diff.allow_destructive", "delete"),
                set("output.single_file", "true"))));
    String script = output("run.sql").replace("\nCOMMIT;\n", "\n");
    try (var writer =
            DriverManager.getConnection(
                url(right) + "?preferQueryMode=simple", "postgres", PASSWORD);
        var other = DriverManager.getConnection(url(right), "postgres", PASSWORD)) {
      writer.createStatement().execute(script);
      try (var statement = other.createStatement()) {
        // The script is done but not committed, so it holds every lock it ever takes.
        statement.execute("SET lock_timeout = '200ms'");
        statement.execute("SELECT * FROM cfg.p, cfg.c");
        assertThat(statement.executeUpdate("UPDATE cfg.p SET v = 'mine' WHERE id = 3")).isOne();
        assertThat(statement.executeUpdate("UPDATE cfg.c SET v = 'mine' WHERE p = 3")).isOne();
        statement.execute("INSERT INTO cfg.p VALUES (10, 'new', 'mine')");
        statement.execute("INSERT INTO cfg.c (id, p) VALUES (100, 3), (101, 10)");
        statement.execute("DELETE FROM cfg.c WHERE id = 100");
      }
      writer.createStatement().execute("COMMIT");
    }
    assertThat(query(right, "SELECT concat_ws(' ', id, code, v) FROM cfg.p ORDER BY id"))
        .containsExactly("2 y b", "3 z mine", "4 x a", "10 new mine");
  }

  @Test
  void cascadesOutsideTheSelectionNeedPermission() throws Exception {
    var options =
        with(
            pair(
                FLAGS
                    + "CREATE SCHEMA app; CREATE TABLE app.uses (id int PRIMARY KEY,"
                    + " flag int CONSTRAINT uses_flag REFERENCES cfg.flags ON DELETE CASCADE);",
                "INSERT INTO cfg.flags VALUES (1, 'a'), (2, 'b'); INSERT INTO app.uses VALUES (1, 2);",
                "INSERT INTO cfg.flags VALUES (1, 'a')"),
            set("diff.allow_destructive", "delete"));
    Run stopped = run("diff", ALL, "{}", options);
    assertThat(stopped.code()).isEqualTo(3);
    assertThat(stopped.out()).contains("uses_flag of app.uses", "[cascade]");
    var allowed = with(options, set("diff.allow_destructive", "[delete, cascade]"));
    succeeds(run("diff", ALL, "{}", allowed));
    // A foreign key that is newer than the diff.
    execute(
        right,
        "CREATE TABLE app.more (flag int CONSTRAINT more_flag REFERENCES cfg.flags ON DELETE SET NULL)");
    assertThat(run("apply", ALL, "{}", with(allowed, "--yes")).err())
        .contains("the diff did not know of", "more_flag of app.more");
    execute(right, "DROP TABLE app.more");
    succeeds(run("apply", ALL, "{}", with(allowed, "--yes")));
    assertThat(query(right, "SELECT id::text FROM app.uses")).isEmpty();
  }

  @Test
  void triggersAreNamedAndCanBeDisabled() throws Exception {
    var options =
        pair(
            FLAGS
                + """
                CREATE FUNCTION cfg.shout() RETURNS trigger LANGUAGE plpgsql AS
                  'BEGIN new.v = upper(new.v); RETURN new; END';
                """,
            "INSERT INTO cfg.flags VALUES (1, 'a')",
            "INSERT INTO cfg.flags VALUES (1, 'b'), (2, 'c')");
    execute(
        right,
        """
        CREATE TRIGGER shout BEFORE INSERT OR UPDATE ON cfg.flags FOR EACH ROW EXECUTE FUNCTION cfg.shout();
        CREATE TRIGGER always BEFORE UPDATE ON cfg.flags FOR EACH ROW EXECUTE FUNCTION cfg.shout();
        CREATE TRIGGER off BEFORE UPDATE ON cfg.flags FOR EACH ROW EXECUTE FUNCTION cfg.shout();
        ALTER TABLE cfg.flags ENABLE ALWAYS TRIGGER always; ALTER TABLE cfg.flags DISABLE TRIGGER off;
        """);
    succeeds(run("diff", ALL, "{}", options));
    assertThat(output("report.md"))
        .contains("trigger shout of cfg.flags", "trigger always")
        .doesNotContain("trigger off");
    Run apply = run("apply", ALL, "{}", with(options, "--yes"));
    assertThat(apply.code()).isEqualTo(1);
    assertThat(apply.out()).contains("sets off trigger shout of cfg.flags");
    assertThat(apply.err()).contains("do not have the values of the source");
    assertThat(query(right, "SELECT v FROM cfg.flags")).containsExactly("a");

    var disabled =
        with(options, set("diff.locks", "brief"), set("diff.target_triggers", "disable"));
    String enabled = "SELECT tgname || ' ' || tgenabled::text FROM pg_trigger ORDER BY 1";
    var before = query(right, enabled);
    succeeds(run("diff", ALL, "{}", disabled));
    succeeds(run("apply", ALL, "{}", with(disabled, "--yes")));
    assertThat(query(right, "SELECT v FROM cfg.flags ORDER BY id")).containsExactly("b", "c");
    assertThat(query(right, enabled)).isEqualTo(before);
  }

  @Test
  void ignoredColumnsStayAndRedactedOnesAreHidden() throws Exception {
    var options =
        with(
            pair(
                "CREATE TABLE cfg.t (id int PRIMARY KEY, secret text, seen int, v int);",
                "INSERT INTO cfg.t VALUES (1, 'old-secret', 1, 1), (2, 'same', 1, 1)",
                "INSERT INTO cfg.t VALUES (1, 'new-secret', 2, 2), (2, 'same', 2, 1), (3, 'third-secret', 3, 3)"),
            set("tables.cfg.t.ignore_columns", "[seen]"),
            set("tables.cfg.t.redact_columns", "[secret]"));
    succeeds(run("diff", ALL, "{}", options));
    assertThat(output("report.md"))
        .contains("~ id=1   secret: (changed, hidden)   v: 1 -> 2", "1 insert, 1 update")
        .doesNotContain("old-secret", "new-secret", "third-secret");
    succeeds(run("apply", ALL, "{}", with(options, "--yes")));
    assertThat(query(right, "SELECT concat_ws(' ', id, secret, seen, v) FROM cfg.t ORDER BY id"))
        .containsExactly("1 new-secret 1 2", "2 same 1 1", "3 third-secret 3 3");
    succeeds(run("verify", ALL, "{}", options));
  }

  @Test
  void rowsOutsideAFilterStay() throws Exception {
    var options =
        with(
            pair(
                "CREATE TABLE cfg.t (id int PRIMARY KEY, tenant int, v text);",
                "INSERT INTO cfg.t VALUES (1, NULL, 'a'), (2, 7, 'theirs'), (3, 8, 'theirs')",
                "INSERT INTO cfg.t VALUES (1, NULL, 'b'), (2, NULL, 'shared'), (4, 9, 'not copied')"),
            set("tables.cfg.t.where", "tenant IS NULL -- shared"));
    succeeds(run("diff", ALL, "{}", options));
    succeeds(run("apply", ALL, "{}", with(options, "--yes")));
    assertThat(query(right, "SELECT concat_ws(' ', id, tenant, v) FROM cfg.t ORDER BY id"))
        .containsExactly("1 b", "2 shared", "3 8 theirs");
  }

  @Test
  void otherIdsStopTheDiff() throws Exception {
    var options =
        with(
            pair(
                "CREATE TABLE cfg.t (id int PRIMARY KEY, name text NOT NULL UNIQUE, v int);"
                    + "CREATE TABLE cfg.u (id int PRIMARY KEY, t int CONSTRAINT u_t REFERENCES cfg.t);",
                "INSERT INTO cfg.t VALUES (5, 'late_fee', 1); INSERT INTO cfg.u VALUES (1, 5);",
                "INSERT INTO cfg.t VALUES (17, 'late_fee', 1); INSERT INTO cfg.u VALUES (1, 17);"),
            set("tables.cfg.t.key", "[name]"));
    Run diff = run("diff", ALL, "{}", options);
    assertThat(diff.code()).isEqualTo(4);
    assertThat(diff.out()).contains("u_t of cfg.u", "does not translate IDs");
  }

  @Test
  void aTableWithoutAKeyFollowsTheSetting() throws Exception {
    var options =
        pair(
            "CREATE TABLE cfg.t (a int, b text);",
            "INSERT INTO cfg.t VALUES (1, NULL), (1, NULL)",
            "INSERT INTO cfg.t VALUES (1, NULL), (2, 'x')");
    Run error = run("diff", ALL, "{}", options);
    assertThat(error.code()).isEqualTo(1);
    assertThat(error.err()).contains("cfg.t", "data.no_key");
    succeeds(run("diff", ALL, "{}", with(options, set("data.no_key", "skip"))));
    assertThat(output("report.md")).contains("The rows of cfg.t");
    var replace =
        with(options, set("data.no_key", "replace"), set("diff.allow_destructive", "delete"));
    succeeds(run("diff", ALL, "{}", replace));
    execute(right, "UPDATE cfg.t SET b = 'edited'");
    assertThat(run("apply", ALL, "{}", with(replace, "--yes")).err())
        .contains("not those expected");
    execute(right, "UPDATE cfg.t SET b = NULL");
    succeeds(run("apply", ALL, "{}", with(replace, "--yes")));
    succeeds(run("verify", ALL, "{}", options));
  }

  @Test
  void largeObjectsAreCreatedAndChanged() throws Exception {
    String table = "CREATE TABLE cfg.files (id int PRIMARY KEY, body oid);";
    var options =
        with(
            pair(
                table,
                "INSERT INTO cfg.files VALUES (1, lo_from_bytea(70001, '\\xaabbcc'))",
                "INSERT INTO cfg.files VALUES (1, lo_from_bytea(70001, '\\x01')),"
                    + " (2, lo_from_bytea(70002, '\\x02'))"),
            set("data.large_objects", "true"),
            set("tables.cfg.files.large_object_columns", "[body]"));
    succeeds(run("diff", ALL, "{}", options));
    succeeds(run("apply", ALL, "{}", with(options, "--yes")));
    assertThat(query(right, "SELECT encode(lo_get(body), 'hex') FROM cfg.files ORDER BY id"))
        .containsExactly("01", "02");
    succeeds(run("verify", ALL, "{}", options));
  }

  @Test
  void theSourceIsOnlyReadAndNoPasswordIsWritten() throws Exception {
    String target = copyOf("source");
    execute(target, OTHER_ROWS);
    var before = rows("source");
    var options = with(EVERY_ROW, set("baseline", address(target)), set("target", address(target)));
    succeeds(run("diff", ALL, KEYS, options));
    var first = files();
    succeeds(run("diff", ALL, KEYS, options));
    assertThat(files()).isEqualTo(first);
    succeeds(run("apply", ALL, KEYS, with(options, "--yes")));
    assertThat(rows("source")).isEqualTo(before);
    assertThat(String.join("", first)).doesNotContain(PASSWORD);
  }
}
