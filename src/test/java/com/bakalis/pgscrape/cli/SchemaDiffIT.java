package com.bakalis.pgscrape.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.nio.file.Files;
import java.sql.DriverManager;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Brings the tables of one database into line with another. */
@ParameterizedClass
@MethodSource("versions")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SchemaDiffIT extends ServerTests {
  private static final String ALL = "{ schemas: [cfg] }";
  private static final String KINDS =
      "{ foreign_keys: true, indexes: true, types: true, sequences: true, functions: true }";
  private static final String[] EVERYTHING = {
    "--set", "diff.locks=any",
    "--set", "diff.allow_destructive=[drop, delete, rewrite]",
    "--set", "data.no_key=replace"
  };

  @Override
  void prepare() {}

  /**
   * One difference, in tables of its own.
   *
   * @param both what the two databases start with
   * @param expected lines of the report, with the lock and what is lost
   */
  private record Case(String both, String baseline, String source, String... expected) {}

  private static final List<Case> CASES =
      List.of(
          new Case(
              "",
              "",
              """
              CREATE TYPE cfg.color AS ENUM ('red', 'blue');
              CREATE TABLE cfg.n1 (id serial PRIMARY KEY, c cfg.color DEFAULT 'red', v text UNIQUE CHECK (v <> ''));
              CREATE TABLE cfg.n2 (id int GENERATED ALWAYS AS IDENTITY PRIMARY KEY, n1 int REFERENCES cfg.n1);
              CREATE INDEX n2_n1 ON cfg.n2 (n1);
              INSERT INTO cfg.n1 (c, v) VALUES ('blue', 'a'), ('red', 'b'); INSERT INTO cfg.n2 (n1) VALUES (2), (1);
              CREATE TABLE cfg.np (id int, k int, PRIMARY KEY (id, k)) PARTITION BY LIST (k);
              CREATE TABLE cfg.np1 PARTITION OF cfg.np FOR VALUES IN (1); CREATE INDEX np_k ON cfg.np (k);
              INSERT INTO cfg.np VALUES (1, 1);
              CREATE SEQUENCE cfg.alone START 5;
              """,
              "- table cfg.n1: only on the source\n",
              "- type cfg.color: only on the source\n",
              "- foreign key n2_n1_fkey of cfg.n2: only on the source\n",
              "- sequence cfg.alone: only on the source\n"),
          new Case(
              "",
              "CREATE TYPE cfg.old AS ENUM ('x'); CREATE TABLE cfg.d1 (id int PRIMARY KEY, o cfg.old);"
                  + " CREATE TABLE cfg.d2 (id int REFERENCES cfg.d1); INSERT INTO cfg.d1 VALUES (1, 'x');"
                  + " CREATE SEQUENCE cfg.gone;",
              "",
              "- table cfg.d1: only on the baseline (brief lock, drop)",
              "- type cfg.old: only on the baseline (drop)",
              "- sequence cfg.gone: only on the baseline (brief lock, drop)"),
          new Case(
              "CREATE TABLE cfg.a1 (id int PRIMARY KEY, gone text, v text);"
                  + "INSERT INTO cfg.a1 VALUES (1, 'x', 'same'), (2, 'y', 'same');",
              "INSERT INTO cfg.a1 VALUES (3, 'z', 'mine');",
              """
              ALTER TABLE cfg.a1 DROP gone;
              ALTER TABLE cfg.a1 ADD note text, ADD on_ bool NOT NULL DEFAULT false, ADD tag text DEFAULT 'it''s'
                , ADD must int, ADD made timestamptz DEFAULT now(), ADD twice int GENERATED ALWAYS AS (id * 2) STORED;
              UPDATE cfg.a1 SET must = id * 10, made = '2024-01-02'; ALTER TABLE cfg.a1 ALTER must SET NOT NULL;
              UPDATE cfg.a1 SET on_ = true, tag = 'other', note = 'n' WHERE id = 2;
              """,
              "column gone: only on the baseline (brief lock, drop)",
              "column note: only on the source (brief lock)",
              "column on_: only on the source (brief lock)",
              "column must: only on the source (long lock)",
              "column twice: only on the source (long lock)"),
          new Case(
              """
              CREATE TABLE cfg.t1 (id int PRIMARY KEY, a varchar(5) DEFAULT 'x', b text DEFAULT '7', c int, d numeric,
                e text CHECK (e <> 'no'), f int[]);
              CREATE TABLE cfg.t2 (id int PRIMARY KEY, t1 int CONSTRAINT t2_t1 REFERENCES cfg.t1);
              CREATE INDEX t1_c ON cfg.t1 (c);
              INSERT INTO cfg.t1 VALUES (1, 'abc', '12', 3, 1.6, 'yes', '{1}'), (2, NULL, NULL, NULL, NULL, NULL, NULL);
              INSERT INTO cfg.t2 VALUES (1, 1);
              """,
              "",
              """
              ALTER TABLE cfg.t2 DROP CONSTRAINT t2_t1;
              ALTER TABLE cfg.t1 ALTER id TYPE bigint, ALTER a TYPE text, ALTER b DROP DEFAULT, ALTER b TYPE int USING b::int,
                ALTER c TYPE bigint, ALTER d TYPE int, ALTER e TYPE varchar(3), ALTER f TYPE text[];
              ALTER TABLE cfg.t1 ALTER b SET DEFAULT 7;
              ALTER TABLE cfg.t2 ALTER t1 TYPE bigint;
              ALTER TABLE cfg.t2 ADD CONSTRAINT t2_t1 FOREIGN KEY (t1) REFERENCES cfg.t1;
              INSERT INTO cfg.t1 VALUES (3, 'much longer', 5, 5000000000, 9, 'abc', '{x}');
              """,
              "column a: type is text on the source, character varying(5) on the baseline (brief lock)",
              "column c: type is bigint on the source, integer on the baseline (long lock)\n",
              "column d: type is integer on the source, numeric on the baseline (long lock, rewrite)",
              "foreign key t2_t1 of cfg.t2 is made anew"),
          new Case(
              """
              CREATE FUNCTION cfg.seven() RETURNS int LANGUAGE sql AS 'select 7';
              CREATE TABLE cfg.p1 (id int PRIMARY KEY, a int, b int NOT NULL DEFAULT 1, c text, d int DEFAULT 3);
              INSERT INTO cfg.p1 VALUES (1, 1, 1, 'x', 1);
              """,
              "INSERT INTO cfg.p1 VALUES (2, NULL, 5, 'x', 1);",
              """
              INSERT INTO cfg.p1 VALUES (2, 4, 5, 'x', 1);
              ALTER TABLE cfg.p1 ALTER a SET NOT NULL, ALTER b DROP NOT NULL, ALTER b SET DEFAULT cfg.seven(),
                ALTER d DROP DEFAULT, ALTER c SET STORAGE EXTERNAL, ALTER c SET COMPRESSION pglz, ALTER d SET STATISTICS 50,
                SET (autovacuum_enabled = off, fillfactor = 70, toast.autovacuum_enabled = off);
              ALTER TABLE cfg.p1 REPLICA IDENTITY FULL; ALTER TABLE cfg.p1 CLUSTER ON p1_pkey;
              """,
              "column a: NOT NULL is true on the source, false on the baseline (long lock)",
              "column b: NOT NULL is false on the source, true on the baseline (brief lock)",
              "column b: default is cfg.seven() on the source, 1 on the baseline (brief lock)",
              "table cfg.p1: replica identity is full on the source, default on the baseline (brief lock)",
              "column d: statistics target is 50 on the source, none on the baseline\n"),
          new Case(
              """
              CREATE TABLE cfg.k0 (id int PRIMARY KEY, code int); INSERT INTO cfg.k0 VALUES (1, 1), (2, 2);
              CREATE UNIQUE INDEX k0_code ON cfg.k0 (code);
              CREATE TABLE cfg.k1 (id int PRIMARY KEY, a int, b int CONSTRAINT k1_same CHECK (b > 0));
              CREATE TABLE cfg.k2 (id int PRIMARY KEY, a int);
              INSERT INTO cfg.k1 VALUES (1, 1, 1), (2, 1, 2); INSERT INTO cfg.k2 VALUES (1, 9);
              """,
              """
              ALTER TABLE cfg.k1 ADD CONSTRAINT k1_changed CHECK (a > 0), ADD CONSTRAINT k1_gone UNIQUE (b),
                ADD CONSTRAINT k1_fk FOREIGN KEY (a) REFERENCES cfg.k0;
              ALTER TABLE cfg.k2 ADD CONSTRAINT k2_old UNIQUE (a);
              """,
              """
              UPDATE cfg.k1 SET a = id;
              ALTER TABLE cfg.k1 ADD CONSTRAINT k1_changed CHECK (a < 100), ADD CONSTRAINT k1_new UNIQUE (a, b),
                ADD CONSTRAINT k1_fk FOREIGN KEY (a) REFERENCES cfg.k0 ON DELETE CASCADE,
                ADD CONSTRAINT k1_code FOREIGN KEY (b) REFERENCES cfg.k0 (code),
                ADD CONSTRAINT k1_ex EXCLUDE (a WITH =);
              ALTER TABLE cfg.k2 DROP CONSTRAINT k2_pkey; ALTER TABLE cfg.k2 ADD PRIMARY KEY (id, a);
              """,
              "constraint k1_changed: definition is CHECK ((a < 100)) on the source",
              "constraint k1_gone: only on the baseline (brief lock)",
              "constraint k1_new: only on the source (long lock)",
              "foreign key k1_code of cfg.k1: only on the source (brief lock)"),
          new Case(
              "CREATE TABLE cfg.i1 (id int PRIMARY KEY, a int, b text); CREATE INDEX i1_same ON cfg.i1 (a, b);"
                  + "INSERT INTO cfg.i1 VALUES (1, 1, 'x');",
              "CREATE INDEX i1_gone ON cfg.i1 (a); CREATE INDEX i1_changed ON cfg.i1 (a);",
              "CREATE INDEX i1_changed ON cfg.i1 (b DESC) WHERE a > 0; CREATE INDEX i1_new ON cfg.i1 (lower(b));"
                  + "CREATE UNIQUE INDEX i1_u ON cfg.i1 (a); ALTER TABLE cfg.i1 ALTER a SET NOT NULL;"
                  + "ALTER TABLE cfg.i1 REPLICA IDENTITY USING INDEX i1_u;",
              "index i1_gone of cfg.i1: only on the baseline\n",
              "index i1_new of cfg.i1: only on the source\n",
              "index i1_changed of cfg.i1: definition is"),
          new Case(
              "CREATE TYPE cfg.size AS ENUM ('m', 'xl'); CREATE TABLE cfg.e1 (id int PRIMARY KEY, s cfg.size);"
                  + "INSERT INTO cfg.e1 VALUES (1, 'm');",
              "",
              "ALTER TYPE cfg.size ADD VALUE 's' BEFORE 'm'; ALTER TYPE cfg.size ADD VALUE 'l' AFTER 'm';"
                  + "ALTER TYPE cfg.size ADD VALUE 'x''xl'; COMMIT; ALTER TABLE cfg.e1 ALTER s SET DEFAULT 'l';",
              "type cfg.size: the list of values is [s, m, l, xl, x'xl] on the source, [m, xl] on the baseline\n"),
          new Case(
              """
              CREATE TABLE cfg.s1 (id serial PRIMARY KEY, v int);
              CREATE TABLE cfg.s2 (id int GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY);
              CREATE TABLE cfg.s3 (id int PRIMARY KEY, n int GENERATED ALWAYS AS IDENTITY);
              CREATE SEQUENCE cfg.s4 AS int; CREATE TABLE cfg.s5 (id int PRIMARY KEY);
              INSERT INTO cfg.s1 (v) VALUES (1), (2); INSERT INTO cfg.s2 DEFAULT VALUES;
              INSERT INTO cfg.s3 (id) VALUES (1); INSERT INTO cfg.s5 VALUES (4);
              """,
              "",
              """
              ALTER TABLE cfg.s1 ALTER id DROP DEFAULT; DROP SEQUENCE cfg.s1_id_seq;
              ALTER TABLE cfg.s1 ALTER id ADD GENERATED ALWAYS AS IDENTITY (START 100);
              ALTER TABLE cfg.s2 ALTER id SET GENERATED ALWAYS; ALTER TABLE cfg.s3 ALTER n DROP IDENTITY;
              ALTER SEQUENCE cfg.s4 AS bigint INCREMENT 5 CACHE 3 CYCLE; ALTER SEQUENCE cfg.s4 OWNED BY cfg.s5.id;
              ALTER TABLE cfg.s5 ADD n int GENERATED BY DEFAULT AS IDENTITY;
              INSERT INTO cfg.s1 (v) VALUES (9);
              """,
              "column id: identity is always on the source, none on the baseline (brief lock)",
              "sequence cfg.s4: owner is cfg.s5.id on the source, none on the baseline (brief lock)"),
          new Case(
              """
              CREATE TABLE cfg.h (id int, k int, v text) PARTITION BY LIST (k);
              CREATE TABLE cfg.h1 PARTITION OF cfg.h FOR VALUES IN (1);
              CREATE TABLE cfg.h2 PARTITION OF cfg.h FOR VALUES IN (2); INSERT INTO cfg.h VALUES (1, 1, '5'), (2, 2, '6');
              CREATE TABLE cfg.b1 (id int PRIMARY KEY, v int); CREATE TABLE cfg.b2 (x int) INHERITS (cfg.b1);
              INSERT INTO cfg.b2 VALUES (1, 1, 1);
              """,
              "",
              """
              ALTER TABLE cfg.h ADD n int NOT NULL DEFAULT 3; ALTER TABLE cfg.h ALTER v TYPE int USING v::int;
              ALTER TABLE cfg.h ALTER id SET NOT NULL; CREATE INDEX h_id ON cfg.h (id);
              ALTER TABLE cfg.h ADD CONSTRAINT h_ck CHECK (v > 0);
              ALTER TABLE cfg.b1 ADD w int DEFAULT 1; ALTER TABLE cfg.b1 ALTER v TYPE bigint;
              CREATE TABLE cfg.b3 (y int) INHERITS (cfg.b1);
              """,
              "index h_id of cfg.h: only on the source (long lock)",
              "table cfg.b3: only on the source\n"));

  private static String all(java.util.function.Function<Case, String> part) {
    return CASES.stream().map(part).collect(Collectors.joining("\n"));
  }

  private void isInLine(String[] options, String include) throws Exception {
    Run verified = run("verify", ALL, include, options);
    succeeds(verified);
    Run again = run("diff", ALL, include, options);
    succeeds(again);
    assertThat(again.out()).contains("Nothing differs.");
    String left =
        options[0].startsWith("--set=source=")
            ? options[0].substring(options[0].lastIndexOf('/') + 1)
            : "source";
    assertThat(structure(right)).isEqualTo(structure(left));
  }

  @Test
  void everyDifferenceIsRemoved() throws Exception {
    var pair = pair(all(Case::both), all(Case::baseline), all(Case::source));
    var options = with(pair, EVERYTHING);
    Run diff = run("diff", ALL, KINDS, options);
    succeeds(diff);
    String report = output("report.md");
    for (Case one : CASES) {
      assertThat(report).contains(one.expected());
    }
    var files = files();
    succeeds(run("diff", ALL, KINDS, options));
    assertThat(files()).isEqualTo(files);
    Run apply = run("apply", ALL, KINDS, with(options, "--yes"));
    succeeds(apply);
    assertThat(apply.out()).contains("table cfg.n1: only on the source");
    isInLine(options, KINDS);
    assertThat(query(right, "SELECT count(*)::text FROM pg_index WHERE NOT indisvalid"))
        .containsExactly("0");
    assertThat(query(right, "SELECT nextval('cfg.s1_id_seq')::text")).containsExactly("101");
  }

  @Test
  void everyDifferenceIsRemovedFromAFolder() throws Exception {
    var pair = pair(all(Case::both), all(Case::baseline), all(Case::source));
    var v1 = set("output.folder", "./v1");
    succeeds(
        run(
            "export",
            ALL,
            KINDS,
            with(with(pair, EVERYTHING), set("source", address(right)), v1, "--force")));
    var options = with(with(pair, EVERYTHING), set("baseline", "./v1"));
    succeeds(run("diff", ALL, KINDS, with(options, set("output.single_file", "true"))));
    succeeds(run("apply", ALL, KINDS, with(options, "--yes")));
    isInLine(with(pair, EVERYTHING), KINDS);
  }

  @Test
  void theOtherWayRoundWorksToo() throws Exception {
    // Without the enum values, which cannot be removed.
    var some = CASES.stream().filter(one -> !one.both().contains("cfg.size")).toList();
    var parts =
        List.<java.util.function.Function<Case, String>>of(
            Case::both, Case::source, Case::baseline);
    var texts =
        parts.stream()
            .map(part ->
                some.stream()
                    .map(part)
                    .collect(Collectors.joining("\n"))
                    .replace("5000000000", "5")
                    .replace("{x}", "{8}"))
            .toList();
    var options = with(pair(texts.get(0), texts.get(1), texts.get(2)), EVERYTHING);
    Run diff = run("diff", ALL, KINDS, options);
    succeeds(diff);
    succeeds(run("apply", ALL, KINDS, with(options, "--yes")));
    succeeds(run("verify", ALL, KINDS, options));
    assertThat(run("diff", ALL, KINDS, options).out()).contains("Nothing differs.");
  }

  private static final String T = "CREATE TABLE cfg.t (id int PRIMARY KEY, v text);";

  @Test
  void whatIsNotAllowedIsNamed() throws Exception {
    var options =
        pair(
            T,
            "ALTER TABLE cfg.t ADD gone int;",
            "ALTER TABLE cfg.t ADD n int, ALTER v TYPE int USING v::int;");
    Run none = run("diff", ALL, KINDS, options);
    assertThat(none.code()).isEqualTo(3);
    assertThat(none.out())
        .contains(
            "column gone: only on the baseline. It needs diff.locks: brief and diff.allow_destructive: [drop].",
            "column n: only on the source. It needs diff.locks: brief.",
            "It needs diff.locks: any and diff.allow_destructive: [rewrite].");
    assertThat(folder.resolve("out/run.sql")).doesNotExist();
    Run brief =
        run(
            "diff",
            ALL,
            KINDS,
            with(options, set("diff.locks", "brief"), set("diff.allow_destructive", "all")));
    assertThat(brief.code()).isEqualTo(3);
    assertThat(brief.out()).doesNotContain("column gone").contains("column v");
  }

  @Test
  void whatIsNotPossibleIsNamed() throws Exception {
    var options =
        with(
            pair(
                T
                    + "CREATE TYPE cfg.e AS ENUM ('a', 'b'); CREATE TABLE cfg.u (id int PRIMARY KEY, v int);"
                    + "INSERT INTO cfg.u VALUES (1);",
                "CREATE SCHEMA app; CREATE VIEW app.seen AS SELECT v FROM cfg.t;"
                    + "CREATE TABLE cfg.p (id int) PARTITION BY LIST (id);",
                "ALTER TABLE cfg.t ALTER v TYPE varchar(5); DROP TYPE cfg.e; CREATE TYPE cfg.e AS ENUM ('b', 'a');"
                    + "CREATE TABLE cfg.p (id int) PARTITION BY HASH (id);"
                    + "ALTER TABLE cfg.u ADD must int NOT NULL DEFAULT 1; ALTER TABLE cfg.u ALTER must DROP DEFAULT;"),
            EVERYTHING);
    Run diff =
        run(
            "diff",
            ALL,
            "{ views: true, types: true }",
            with(options, set("data.tables", "[cfg.t]"), set("select.exclude_schemas", "[app]")));
    assertThat(diff.code()).as(diff.err()).isEqualTo(4);
    assertThat(diff.out())
        .contains(
            "The column is used by view app.seen",
            "cannot remove or reorder the values of an enum",
            "table cfg.p: partition key is HASH (id) on the source, LIST (id) on the baseline",
            "column must: only on the source, NOT NULL and without a default");
    assertThat(folder.resolve("out/run.sql")).doesNotExist();
    assertThat(run("verify", ALL, "{ views: true, types: true }", options).code()).isEqualTo(4);
  }

  @Test
  void valuesThatDoNotConvertStopTheDiff() throws Exception {
    var options =
        with(
            pair(
                T,
                "INSERT INTO cfg.t VALUES (1, 'word');",
                "ALTER TABLE cfg.t ALTER v TYPE int USING v::int;"),
            EVERYTHING);
    Run diff = run("diff", ALL, KINDS, options);
    assertThat(diff.code()).isEqualTo(4);
    assertThat(diff.out()).contains("cannot turn every value from text into integer");
  }

  @Test
  void withoutLocksOthersReadAndWriteAllTheTime() throws Exception {
    var options =
        with(
            pair(
                T + "CREATE TYPE cfg.e AS ENUM ('a'); INSERT INTO cfg.t VALUES (1, 'a'), (2, 'b');",
                "CREATE INDEX t_old ON cfg.t (v);",
                "CREATE INDEX t_new ON cfg.t (lower(v)); ALTER TYPE cfg.e ADD VALUE 'b'; COMMIT;"
                    + "CREATE TABLE cfg.more (id int PRIMARY KEY, e cfg.e); INSERT INTO cfg.more VALUES (1, 'b');"
                    + "UPDATE cfg.t SET v = 'c' WHERE id = 2; CREATE TABLE cfg.child () INHERITS (cfg.t);"
                    + "ALTER TABLE cfg.t SET (fillfactor = 50); ALTER TABLE cfg.t ALTER v SET STATISTICS 7;"
                    + "CREATE SEQUENCE cfg.s OWNED BY cfg.t.id; CREATE STATISTICS cfg.st ON id, v FROM cfg.t;"
                    + "ALTER TABLE cfg.t CLUSTER ON t_pkey; CREATE VIEW cfg.w AS SELECT * FROM cfg.t;"),
            set("output.single_file", "true"),
            set("data.tables", "[cfg.t, cfg.more]"));
    succeeds(
        run(
            "diff",
            ALL,
            KINDS.replace(" }", ", views: true, extended_statistics: true }"),
            options));
    var script = output("run.sql").split("\nBEGIN;\n|\nCOMMIT;\n");
    assertThat(script).hasSize(3);
    try (var writer =
            DriverManager.getConnection(
                url(right) + "?preferQueryMode=simple", "postgres", PASSWORD);
        var other = DriverManager.getConnection(url(right), "postgres", PASSWORD)) {
      writer.createStatement().execute(script[0].replaceAll("(?m)^ALTER TYPE.*", ""));

      execute(right, "ALTER TYPE cfg.e ADD VALUE 'b'");
      writer.createStatement().execute("BEGIN;" + script[1]);
      try (var statement = other.createStatement()) {
        statement.execute("SET lock_timeout = '200ms'");
        statement.execute("SELECT * FROM cfg.t");
        assertThat(statement.executeUpdate("UPDATE cfg.t SET v = 'mine' WHERE id = 1")).isOne();
        statement.execute("INSERT INTO cfg.t VALUES (3, 'mine')");
      }
      writer.createStatement().execute("COMMIT");
    }
    assertThat(script[2]).contains("CREATE INDEX CONCURRENTLY t_new", "DROP INDEX CONCURRENTLY");
  }

  @Test
  void aChangedTargetStopsTheScript() throws Exception {
    var options =
        with(
            pair(
                T,
                "",
                "ALTER TABLE cfg.t ADD n int; CREATE TABLE cfg.new (id int PRIMARY KEY); CREATE INDEX t_v ON cfg.t (v);"),
            EVERYTHING);
    succeeds(run("diff", ALL, KINDS, options));
    execute(right, "ALTER TABLE cfg.t ADD other int");
    assertThat(run("apply", ALL, KINDS, with(options, "--yes")).err())
        .contains("do not have the expected columns", "cfg.t", "The target is as it was");
    execute(right, "ALTER TABLE cfg.t DROP other; CREATE TABLE cfg.new ()");
    assertThat(run("apply", ALL, KINDS, with(options, "--yes")).err())
        .contains("The target already has: cfg.new");
    execute(right, "DROP TABLE cfg.new; CREATE INDEX t_v ON cfg.t (id)");
    assertThat(run("apply", ALL, KINDS, with(options, "--yes")).err())
        .contains("The target already has: cfg.t_v");
    execute(right, "DROP INDEX cfg.t_v");
    succeeds(run("apply", ALL, KINDS, with(options, "--yes")));
    isInLine(options, KINDS);
  }

  @Test
  void anIndexThatFailsIsLeftForTheNextDiff() throws Exception {
    var options =
        with(
            pair(
                "CREATE TABLE cfg.t (id int PRIMARY KEY, tenant int, v text);",
                "INSERT INTO cfg.t VALUES (8, 1, 'same'), (9, 1, 'same');",
                "CREATE UNIQUE INDEX t_v ON cfg.t (v); INSERT INTO cfg.t VALUES (1, NULL, 'a');"),
            set("tables.cfg.t.where", "tenant IS NULL"));
    for (String single : List.of("false", "true")) {
      succeeds(run("diff", ALL, KINDS, with(options, set("output.single_file", single))));
      Run apply = run("apply", ALL, KINDS, with(options, "--yes"));
      assertThat(apply.code()).isEqualTo(1);
      assertThat(apply.err()).contains("t_v", "Everything but the indexes was changed");
      assertThat(query(right, "SELECT v FROM cfg.t WHERE id = 1")).containsExactly("a");
    }
    execute(right, "UPDATE cfg.t SET v = 'other' WHERE id = 9");
    succeeds(run("diff", ALL, KINDS, options));
    assertThat(output("report.md")).contains("index t_v of cfg.t is not valid on the baseline");
    succeeds(run("apply", ALL, KINDS, with(options, "--yes")));
    isInLine(options, KINDS);
  }

  private static final String OLD_NAMES =
      """
      CREATE TABLE cfg.flags (id int GENERATED ALWAYS AS IDENTITY PRIMARY KEY, "Key" text UNIQUE, up int REFERENCES cfg.flags,
        tenant int, CHECK ("Key" <> 'Key'));
      CREATE TABLE cfg.uses (id int PRIMARY KEY, flag int REFERENCES cfg.flags);
      CREATE INDEX flags_lower ON cfg.flags (lower("Key"));
      INSERT INTO cfg.flags ("Key") VALUES ('a'), ('b'); INSERT INTO cfg.uses VALUES (1, 2);
      """;

  @Test
  void excludedRowsAreNotComparedAlsoUnderAnOldName() throws Exception {
    var options =
        pair(
            "CREATE TABLE cfg.log (id int PRIMARY KEY); CREATE TABLE cfg.a (id int PRIMARY KEY);",
            "INSERT INTO cfg.log VALUES (7);",
            "ALTER TABLE cfg.log RENAME TO events; INSERT INTO cfg.events VALUES (1), (2); INSERT INTO cfg.a VALUES (1);");
    options =
        with(
            options,
            set("renames", "[{ table: cfg.log, to: events }]"),
            set("diff.locks", "brief"));
    var excluded = with(options, set("data.exclude_tables", "cfg.events"));
    succeeds(run("diff", ALL, KINDS, excluded));
    succeeds(run("apply", ALL, KINDS, with(excluded, "--yes")));
    assertThat(query(right, "SELECT id::text FROM cfg.events")).containsExactly("7");
    assertThat(query(right, "SELECT id::text FROM cfg.a")).containsExactly("1");
    succeeds(run("verify", ALL, KINDS, excluded));
  }

  @Test
  void bothSidesOfADiffCanBeAboveTheLimit() throws Exception {
    assumeFalse(LARGE);
    var options =
        pair(
            "CREATE TABLE cfg.a (id int PRIMARY KEY, old text);",
            "INSERT INTO cfg.a VALUES (1, 'x'), (2, 'x');",
            "ALTER TABLE cfg.a RENAME old TO new; INSERT INTO cfg.a VALUES (1, 'x'), (2, 'y'), (3, 'z');");
    options =
        with(
            options,
            set("renames", "[{ table: cfg.a, column: old, to: new }]"),
            set("tables.cfg.a.where", "new IS NOT NULL"),
            set("diff.locks", "brief"),
            set("data.max_rows", "1"));
    assertThat(run("diff", ALL, KINDS, options).code()).isEqualTo(5);
    var allowed = with(options, "--allow-large-tables");
    Run diff = run("diff", ALL, KINDS, allowed);
    succeeds(diff);
    assertThat(diff.err().split("  cfg\\.a: ", -1)).as(diff.err()).hasSize(3);
    succeeds(run("apply", ALL, KINDS, with(options, "--yes")));
    assertThat(query(right, "SELECT new FROM cfg.a ORDER BY id")).containsExactly("x", "y", "z");
    succeeds(run("verify", ALL, KINDS, allowed));
  }

  /** With a new type, a new column, a partition, a filter and a table without a key. */
  @Test
  void largeTablesGiveTheSameDiff() throws Exception {
    var options =
        pair(
            """
            CREATE TABLE cfg.p (id int PRIMARY KEY, v int, f bool) PARTITION BY RANGE (id);
            CREATE TABLE cfg.p1 PARTITION OF cfg.p FOR VALUES FROM (0) TO (2000);
            CREATE TABLE cfg.p2 (f bool, v int, id int NOT NULL);
            ALTER TABLE cfg.p ATTACH PARTITION cfg.p2 FOR VALUES FROM (2000) TO (9000);
            CREATE TABLE cfg.c (code text PRIMARY KEY, p int REFERENCES cfg.p, u int UNIQUE);
            CREATE TABLE cfg.n (a text, b int);
            """,
            """
            INSERT INTO cfg.p SELECT g, g % 7, g % 5 > 0 FROM generate_series(1, 3000) g;
            INSERT INTO cfg.c SELECT chr(60 + g % 60) || g, g, g FROM generate_series(1, 2500) g;
            INSERT INTO cfg.n SELECT 'x' || g, g FROM generate_series(1, 1500) g;
            """,
            """
            INSERT INTO cfg.p SELECT g, g % 7 + (g % 100 = 0)::int, g % 5 > 0 OR g = 2995
              FROM generate_series(40, 3100) g;
            INSERT INTO cfg.c SELECT chr(60 + g % 60) || g, g + 40, 5000 - g FROM generate_series(1, 2600) g;
            INSERT INTO cfg.n SELECT 'x' || g, g FROM generate_series(1500, 1, -1) g;
            ALTER TABLE cfg.p ALTER v TYPE numeric(9, 2); ALTER TABLE cfg.p ADD w text DEFAULT 'new';
            """);
    options =
        with(
            options,
            set("tables.cfg.p.where", "f OR id < 2990"),
            set("diff.locks", "any"),
            set("data.no_key", "replace"),
            set("diff.allow_destructive", "[all]"));
    var small = with(options, set("data.max_rows", "100000"));
    var large = with(options, set("data.max_rows", "0"), "--allow-large-tables");
    succeeds(run("diff", ALL, KINDS, small));
    var expected = written();
    succeeds(run("diff", ALL, KINDS, large));
    sameFiles(expected);

    // The same with the state folder of an export as the baseline.
    succeeds(
        run(
            "export",
            ALL,
            KINDS,
            with(small, "--force", set("source", address(right)), set("output.folder", "./v1"))));
    var folders = set("baseline", "./v1");
    succeeds(run("diff", ALL, KINDS, with(small, folders)));
    expected = written();
    succeeds(run("diff", ALL, KINDS, with(large, folders)));
    sameFiles(expected);
    // A folder does not know the rows outside the filter, so this takes the one from the database.
    succeeds(run("diff", ALL, KINDS, large));
    succeeds(run("apply", ALL, KINDS, with(options, "--yes")));
    succeeds(run("verify", ALL, KINDS, large));
    execute(right, "UPDATE cfg.p SET v = -1 WHERE id = 77; INSERT INTO cfg.n VALUES ('y', 1);");
    assertThat(run("verify", ALL, KINDS, large).out())
        .isEqualTo(run("verify", ALL, KINDS, small).out())
        .contains("~ id=77   v: -1.00 -> ", "cfg.n   1500 inserts, 0 updates, 1501 deletes");
    try (var siblings = Files.list(folder)) {
      assertThat(siblings.map(path -> path.getFileName().toString()))
          .containsExactlyInAnyOrder("job.yaml", "out", "v1");
    }
  }

  @Test
  void anExclusionMustNotMatchOnlyTheOldName() throws Exception {
    var options =
        pair(
            "CREATE TABLE cfg.old_log (id int PRIMARY KEY); CREATE TABLE cfg.old_b (id int);",
            "",
            "ALTER TABLE cfg.old_log RENAME TO events;");
    Run run =
        run(
            "diff",
            ALL,
            KINDS,
            with(
                options,
                set("renames", "[{ table: cfg.old_log, to: events }]"),
                set("data.exclude_tables", "cfg.old_*")));
    assertThat(run.code()).isEqualTo(2);
    assertThat(run.err()).contains("'cfg.old_*' matches the old name cfg.old_log");
  }

  @Test
  void renamesKeepTheRows() throws Exception {
    var pair =
        pair(
            OLD_NAMES,
            "INSERT INTO cfg.flags (\"Key\", tenant) VALUES ('theirs', 5);",
            "ALTER TABLE cfg.flags RENAME \"Key\" TO code; ALTER TABLE cfg.flags RENAME TO switches;"
                + "UPDATE cfg.switches SET code = 'c' WHERE id = 2; SELECT nextval('cfg.flags_id_seq');");
    var names =
        "[{ table: cfg.flags, to: switches }, { table: cfg.switches, column: Key, to: code }]";
    var options =
        with(
            pair,
            set("renames", names),
            set("diff.locks", "brief"),
            set("tables.cfg.switches.where", "tenant IS NULL AND code IS NOT NULL"),
            set("data.tables", "[cfg.switches, cfg.uses]"));
    String old = right;
    succeeds(
        run(
            "export",
            ALL,
            KINDS,
            with(
                pair,
                set("source", address(old)),
                set("tables.cfg.flags.where", "tenant IS NULL AND \"Key\" IS NOT NULL"),
                set("data.tables", "[cfg.flags, cfg.uses]"),
                set("output.folder", "./v1"),
                "--force")));
    String second = copyOf(old);
    succeeds(run("diff", ALL, KINDS, options));
    assertThat(output("report.md"))
        .contains("table cfg.flags gets the name switches", "column Key gets the name code")
        .contains("~ id=2   code: b -> c")
        .doesNotContain("only on the", "definition");
    succeeds(run("apply", ALL, KINDS, with(options, "--yes")));
    assertThat(query(right, "SELECT code FROM cfg.switches ORDER BY id"))
        .containsExactly("a", "c", "theirs");
    isInLine(options, KINDS);

    right = second;
    var folderOptions = with(options, set("baseline", "./v1"), set("target", address(second)));
    succeeds(run("diff", ALL, KINDS, folderOptions));
    succeeds(run("apply", ALL, KINDS, with(folderOptions, "--yes")));
    isInLine(
        with(options, set("baseline", address(second)), set("target", address(second))), KINDS);
  }

  @Test
  void twoVersionsMeetOnTheScratchServer() throws Exception {
    String other = version.equals("19") ? "15" : "19";
    var pair =
        with(
            pair(
                all(Case::both),
                "",
                all(Case::source) + "CREATE VIEW cfg.v AS SELECT id FROM cfg.n1;"),
            EVERYTHING);
    try (var server =
        new PostgreSQLContainer("postgres:" + other + "-alpine")
            .withUsername("postgres")
            .withPassword(PASSWORD)
            .withDatabaseName("old")) {
      server.start();
      String place = "postgresql://" + server.getHost() + ":" + server.getMappedPort(5432) + "/";
      String jdbc = "jdbc:" + place + "old";
      try (var connection = DriverManager.getConnection(jdbc, "postgres", PASSWORD);
          var statement = connection.createStatement()) {
        statement.execute("CREATE SCHEMA cfg;" + all(Case::both) + all(Case::baseline));
        var options = with(pair, set("baseline", place + "old"), set("target", place + "old"));
        String include = KINDS.replace(" }", ", views: true }");
        Run without = run("diff", ALL, include, options);
        assertThat(without.code()).isEqualTo(2);
        assertThat(without.err()).contains("Set scratch to a server");
        assertThat(
                run("diff", ALL, include, with(options, set("scratch", pair[0].substring(13))))
                    .err())
            .contains("is the server of the source");

        var scratch = with(options, set("scratch", place + "postgres"));
        succeeds(run("diff", ALL, include, scratch));
        succeeds(run("apply", ALL, include, with(scratch, "--yes")));
        succeeds(run("verify", ALL, include, scratch));
        assertThat(run("diff", ALL, include, scratch).out()).contains("Nothing differs.");
        var databases =
            statement.executeQuery(
                "SELECT string_agg(datname, ' ' ORDER BY datname) FROM pg_database");
        databases.next();
        assertThat(databases.getString(1)).isEqualTo("old postgres template0 template1");
      }
    }
  }

  @Test
  void aNewSchemaAndTheTablesThatChangeInItWork() throws Exception {
    var options =
        with(
            pair(
                T,
                "",
                "CREATE SCHEMA app; CREATE TABLE app.a (id int PRIMARY KEY, t int REFERENCES cfg.t);"
                    + "ALTER TABLE cfg.t ADD n int; CREATE VIEW app.v AS SELECT n FROM cfg.t;"
                    + "CREATE MATERIALIZED VIEW app.m AS SELECT count(*) FROM cfg.t; INSERT INTO cfg.t VALUES (1);"
                    + "REFRESH MATERIALIZED VIEW app.m; CREATE FUNCTION app.f() RETURNS trigger LANGUAGE plpgsql AS"
                    + " 'BEGIN RAISE EXCEPTION ''fired''; END'; ALTER TABLE cfg.t ADD c int;"
                    + "CREATE TRIGGER f BEFORE INSERT ON cfg.t FOR EACH ROW EXECUTE FUNCTION app.f();"),
            EVERYTHING);
    String select = "{ schemas: [cfg, app*] }";
    // The pattern must match something, on the source only.
    String include = "{ all: true }";
    succeeds(run("diff", select, include, options));
    succeeds(run("apply", select, include, with(options, "--yes")));
    succeeds(run("verify", select, include, options));
    assertThat(query(right, "SELECT count::text FROM app.m")).containsExactly("1");
    assertThat(Files.exists(folder.resolve("out/50_refresh.sql"))).isTrue();
  }

  @Test
  void namesThatNeedQuotesWork() throws Exception {
    String tables =
        """
        CREATE TABLE cfg."Order" ("select" int PRIMARY KEY, "a b" text, "user" int UNIQUE, "it's" int);
        CREATE TABLE cfg.between ("Order" int CONSTRAINT "fk ""1" REFERENCES cfg."Order", id serial PRIMARY KEY);
        CREATE TYPE cfg."Mood" AS ENUM ('a'); INSERT INTO cfg."Order" VALUES (1, 'x\\y', 5, 1), (2, NULL, 6, 1);
        INSERT INTO cfg.between VALUES (1);
        """;
    var options =
        with(
            pair(
                tables,
                "",
                """
                ALTER TABLE cfg."Order" RENAME "a b" TO "table"; ALTER TABLE cfg.between RENAME TO "all";
                ALTER TABLE cfg."Order" ALTER "select" TYPE bigint, ALTER "user" TYPE text, DROP "it's",
                  ADD "new ""col" text NOT NULL DEFAULT E'it''s \\\\ {x}', ADD CHECK ("table" <> 'a b');
                ALTER TABLE cfg."all" ALTER "Order" TYPE bigint; ALTER TYPE cfg."Mood" ADD VALUE 'B''c'; COMMIT;
                CREATE INDEX "I x" ON cfg."Order" ("table"); UPDATE cfg."Order" SET "user" = '7' WHERE "select" = 1;
                """),
            with(
                EVERYTHING,
                set(
                    "renames",
                    "[{ table: cfg.Order, column: a b, to: table }, { table: cfg.between, to: all }]")));
    succeeds(run("diff", ALL, KINDS, options));
    succeeds(run("apply", ALL, KINDS, with(options, "--yes")));
    isInLine(options, KINDS);
  }

  @Test
  void structureAloneAndForeignKeysThatAreNotComparedWork() throws Exception {
    var options =
        with(
            pair(
                T
                    + "CREATE SCHEMA app; CREATE TABLE app.uses (t int CONSTRAINT uses_t REFERENCES cfg.t);"
                    + "INSERT INTO cfg.t VALUES (1, 'a'), (2, 'b'); INSERT INTO app.uses VALUES (2);",
                "",
                "ALTER TABLE cfg.t ALTER id TYPE bigint, ADD made timestamptz NOT NULL DEFAULT now(),"
                    + "ADD n int GENERATED ALWAYS AS IDENTITY, ADD s serial;"),
            with(EVERYTHING, set("data.tables", "[]")));
    succeeds(run("diff", ALL, "{}", options));
    assertThat(output("report.md")).contains("column n: only on the source (long lock)");
    succeeds(run("apply", ALL, "{}", with(options, "--yes")));
    succeeds(run("verify", ALL, "{}", options));
    assertThat(
            query(right, "SELECT concat_ws(' ', id, v, n, s, made IS NULL) FROM cfg.t ORDER BY id"))
        .containsExactly("1 a 1 1 f", "2 b 2 2 f");
    // The table that is not selected still refers to it, so it stays.
    var without = with(options, set("select.schemas", "[app]"), set("source", address("source")));
    assertThat(run("diff", ALL, "{}", without).code()).isEqualTo(2);
    execute(
        options[0].substring(options[0].lastIndexOf('/') + 1),
        "DROP TABLE app.uses; ALTER TABLE cfg.t DROP CONSTRAINT t_pkey");
    Run diff = run("diff", ALL, "{}", options);
    assertThat(diff.code()).as(diff.out() + diff.err()).isEqualTo(4);
    assertThat(diff.out()).contains("It is used by foreign key uses_t of app.uses");
  }

  @Test
  void rowsAndStructureThatNeedEachOtherWork() throws Exception {
    var options =
        with(
            pair(
                """
                CREATE TABLE cfg.t (id int PRIMARY KEY, sort int CONSTRAINT t_sort UNIQUE, v text);
                CREATE FUNCTION cfg.stop() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''fired''; END';
                CREATE TRIGGER stop BEFORE UPDATE ON cfg.t FOR EACH ROW EXECUTE FUNCTION cfg.stop();
                INSERT INTO cfg.t VALUES (1, 1, 'a'), (2, 2, 'b'), (3, 3, 'gone');
                """,
                "",
                """
                ALTER TABLE cfg.t DISABLE TRIGGER stop; DELETE FROM cfg.t WHERE id = 3;
                ALTER TABLE cfg.t DROP CONSTRAINT t_sort; UPDATE cfg.t SET sort = 3 - sort;
                ALTER TABLE cfg.t ADD CONSTRAINT t_sort UNIQUE (sort);
                CREATE TABLE cfg.kind (id int PRIMARY KEY, name text); INSERT INTO cfg.kind VALUES (7, 'seven');
                ALTER TABLE cfg.t ADD kind int REFERENCES cfg.kind; UPDATE cfg.t SET kind = 7;
                ALTER TABLE cfg.t ALTER kind SET NOT NULL; ALTER TABLE cfg.t ENABLE TRIGGER stop;
                """),
            with(EVERYTHING, set("diff.target_triggers", "disable")));
    succeeds(run("diff", ALL, KINDS, options));
    succeeds(run("apply", ALL, KINDS, with(options, "--yes")));
    isInLine(options, KINDS);
  }
}
