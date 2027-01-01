package com.bakalis.pgscrape.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Brings views, functions, grants and all other kinds of one database into line with another. */
@ParameterizedClass
@MethodSource("versions")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ObjectDiffIT extends ServerTests {
  private static final String ALL = "{ schemas: [cfg, app*] }";
  static final String KINDS =
      """
      { foreign_keys: true, indexes: true, views: true, materialized_views: true, triggers: true, functions: true,
        policies: true, comments: true, privileges: true, owner: true, rules: true, extended_statistics: true,
        types: true, sequences: true, operators: true, collations: true, text_search: true, extensions: true,
        languages: true, foreign_data: true, user_mappings: true, publications: true, event_triggers: true,
        default_privileges: true, database_settings: true }\
      """;
  static final String[] EVERYTHING = {
    "--set", "diff.locks=any",
    "--set", "diff.allow_destructive=[drop, delete, rewrite]",
    "--set", "data.no_key=replace"
  };

  @Override
  void prepare() throws Exception {
    execute(
        "postgres",
        "CREATE ROLE reader; CREATE ROLE writer; CREATE ROLE owner1; CREATE ROLE \"Zed\"");
  }

  /**
   * @param both what the two databases start with
   * @param expected lines of the report, with the lock and what is lost
   */
  private record Case(String both, String baseline, String source, String... expected) {}

  private static final List<Case> CASES =
      List.of(
          new Case(
              """
              CREATE TABLE cfg.v (id int PRIMARY KEY, a int, b text, gone int); INSERT INTO cfg.v VALUES (1, 2, '3', 4);
              CREATE VIEW cfg.v_same AS SELECT id FROM cfg.v;
              CREATE VIEW cfg.v_more AS SELECT id FROM cfg.v;
              CREATE VIEW cfg.v_top AS SELECT id FROM cfg.v_more;
              CREATE VIEW cfg.v_type AS SELECT id, b FROM cfg.v; COMMENT ON VIEW cfg.v_type IS 'kept';
              GRANT SELECT ON cfg.v_type TO reader; COMMENT ON COLUMN cfg.v_type.b IS 'col';
              CREATE VIEW cfg.v_above AS SELECT b FROM cfg.v_type WHERE id > 0;
              CREATE VIEW cfg.v_group AS SELECT id, a FROM cfg.v GROUP BY id;
              CREATE MATERIALIZED VIEW cfg.v_mat AS SELECT b, count(*) AS n FROM cfg.v GROUP BY b;
              CREATE UNIQUE INDEX v_mat_b ON cfg.v_mat (b);
              CREATE VIEW cfg.v_both AS SELECT n FROM cfg.v_mat; GRANT SELECT ON cfg.v_both TO reader; COMMENT ON VIEW cfg.v_both IS 'both';
              CREATE FUNCTION cfg.v_trg() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN new; END';
              CREATE TRIGGER v_ins INSTEAD OF INSERT ON cfg.v_type FOR EACH ROW EXECUTE FUNCTION cfg.v_trg();
              """,
              "CREATE VIEW cfg.v_gone AS SELECT gone FROM cfg.v; CREATE VIEW cfg.v_gone2 AS SELECT * FROM cfg.v_gone;",
              """
              CREATE OR REPLACE VIEW cfg.v_more WITH (security_barrier) AS SELECT id, a AS extra FROM cfg.v;
              DROP VIEW cfg.v_above; DROP VIEW cfg.v_type; DROP VIEW cfg.v_both; DROP MATERIALIZED VIEW cfg.v_mat;
              ALTER TABLE cfg.v ALTER b TYPE int USING b::int, DROP gone;
              CREATE VIEW cfg.v_type AS SELECT id, b FROM cfg.v; COMMENT ON VIEW cfg.v_type IS 'kept';
              GRANT SELECT ON cfg.v_type TO reader; COMMENT ON COLUMN cfg.v_type.b IS 'col';
              CREATE TRIGGER v_ins INSTEAD OF INSERT ON cfg.v_type FOR EACH ROW EXECUTE FUNCTION cfg.v_trg();
              CREATE VIEW cfg.v_above AS SELECT b FROM cfg.v_type WHERE id > 0;
              CREATE MATERIALIZED VIEW cfg.v_mat AS SELECT b, count(*) AS n FROM cfg.v GROUP BY b;
              CREATE UNIQUE INDEX v_mat_b ON cfg.v_mat (b);
              CREATE VIEW cfg.v_both AS SELECT n, 1 AS more FROM cfg.v_mat; GRANT SELECT ON cfg.v_both TO reader; COMMENT ON VIEW cfg.v_both IS 'both';
              CREATE OR REPLACE VIEW cfg.v_group AS SELECT id, a FROM cfg.v WHERE a > 0 GROUP BY id;
              CREATE VIEW cfg.v_new AS SELECT extra FROM cfg.v_more;
              """,
              "- view cfg.v_more: the definition differs (brief lock)",
              "- view cfg.v_type is made anew, because what it relies on changes (brief lock)",
              "- view cfg.v_above is made anew, because what it relies on changes (brief lock)",
              "- trigger cfg.v_ins of cfg.v_type is made anew",
              "- materialized view cfg.v_mat is made anew, because what it relies on changes (long lock)",
              "- view cfg.v_gone: only on the baseline (brief lock, drop)",
              "- view cfg.v_new: only on the source\n"),
          new Case(
              """
              CREATE FUNCTION cfg.f_body(a int) RETURNS int LANGUAGE sql AS 'SELECT 1';
              CREATE FUNCTION cfg.f_ret() RETURNS int LANGUAGE sql AS 'SELECT 1'; GRANT EXECUTE ON FUNCTION cfg.f_ret() TO reader;
              CREATE FUNCTION cfg.f_name(a int) RETURNS int LANGUAGE sql AS 'SELECT 1';
              CREATE PROCEDURE cfg.f_proc(a int) LANGUAGE sql AS 'SELECT 1';
              CREATE AGGREGATE cfg.f_agg(int) (SFUNC = int4pl, STYPE = int, INITCOND = '0');
              CREATE TABLE cfg.f (id int PRIMARY KEY, a int DEFAULT cfg.f_body(1)); CREATE VIEW cfg.f_v AS SELECT cfg.f_ret() AS r;
              CREATE FUNCTION cfg.f_t() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN new; END';
              CREATE TRIGGER f_same BEFORE INSERT ON cfg.f FOR EACH ROW EXECUTE FUNCTION cfg.f_t();
              CREATE TRIGGER f_changed BEFORE INSERT ON cfg.f FOR EACH ROW EXECUTE FUNCTION cfg.f_t();
              CREATE TRIGGER f_off BEFORE UPDATE ON cfg.f FOR EACH ROW EXECUTE FUNCTION cfg.f_t();
              COMMENT ON TRIGGER f_changed ON cfg.f IS 'x';
              """,
              """
              CREATE FUNCTION cfg.f_gone() RETURNS int LANGUAGE sql IMMUTABLE AS 'SELECT 1';
              ALTER TABLE cfg.f ADD CHECK (cfg.f_gone() > 0); CREATE INDEX f_i ON cfg.f ((a + cfg.f_gone()));
              ALTER TABLE cfg.f ALTER a SET DEFAULT cfg.f_gone(); CREATE TRIGGER f_gone BEFORE DELETE ON cfg.f EXECUTE FUNCTION cfg.f_t();
              """,
              """
              CREATE OR REPLACE FUNCTION cfg.f_body(a int) RETURNS int LANGUAGE sql STABLE AS 'SELECT 2';
              DROP VIEW cfg.f_v; DROP FUNCTION cfg.f_ret();
              CREATE FUNCTION cfg.f_ret() RETURNS text LANGUAGE sql AS 'SELECT ''1'''; GRANT EXECUTE ON FUNCTION cfg.f_ret() TO reader;
              CREATE VIEW cfg.f_v AS SELECT cfg.f_ret() AS r;
              DROP FUNCTION cfg.f_name(int); CREATE FUNCTION cfg.f_name(b int DEFAULT 1) RETURNS int LANGUAGE sql AS 'SELECT 1';
              CREATE OR REPLACE PROCEDURE cfg.f_proc(a int) LANGUAGE sql AS 'SELECT 3';
              DROP AGGREGATE cfg.f_agg(int); CREATE AGGREGATE cfg.f_agg(int) (SFUNC = int4pl, STYPE = int, INITCOND = '5');
              DROP TRIGGER f_changed ON cfg.f; COMMENT ON FUNCTION cfg.f_t() IS 'new';
              CREATE TRIGGER f_changed AFTER UPDATE OF a ON cfg.f FOR EACH ROW WHEN (new.a > 1) EXECUTE FUNCTION cfg.f_t();
              ALTER TABLE cfg.f DISABLE TRIGGER f_off;
              """,
              "- function cfg.f_body(integer): the definition differs\n",
              "- function cfg.f_ret(): the definition differs\n",
              "- view cfg.f_v is made anew, because what it relies on changes (brief lock)",
              "- trigger cfg.f_changed of cfg.f: the definition differs (brief lock)",
              "- function cfg.f_gone(): only on the baseline (drop)",
              "function cfg.f_t(): comment is 'new' on the source, none on the baseline\n"),
          new Case(
              """
              CREATE TABLE cfg.r (id int PRIMARY KEY, a int, b int); ALTER TABLE cfg.r ENABLE ROW LEVEL SECURITY;
              CREATE POLICY r_same ON cfg.r TO reader, "Zed" USING (true); CREATE POLICY r_changed ON cfg.r TO reader USING (id > 1);
              CREATE RULE r_changed AS ON UPDATE TO cfg.r DO ALSO NOTHING; CREATE STATISTICS cfg.r_s ON id, a FROM cfg.r;
              """,
              """
              CREATE POLICY r_gone ON cfg.r USING (b > 1); CREATE RULE r_gone AS ON INSERT TO cfg.r DO ALSO NOTHING;
              CREATE STATISTICS cfg.r_gone ON a, b FROM cfg.r;
              """,
              """
              DROP POLICY r_changed ON cfg.r; CREATE POLICY r_changed ON cfg.r FOR INSERT TO writer WITH CHECK (id > 2);
              CREATE POLICY r_new ON cfg.r AS RESTRICTIVE FOR SELECT USING (a > 1);
              CREATE OR REPLACE RULE r_changed AS ON UPDATE TO cfg.r WHERE old.a > 1 DO INSTEAD NOTHING;
              DROP STATISTICS cfg.r_s; CREATE STATISTICS cfg.r_s (ndistinct) ON id, b FROM cfg.r; ALTER STATISTICS cfg.r_s SET STATISTICS 7;
              """,
              "- policy cfg.r_changed of cfg.r: the definition differs (brief lock)",
              "- rule cfg.r_gone of cfg.r: only on the baseline (brief lock, drop)",
              "- extended statistics cfg.r_s of cfg.r: the definition differs\n"),
          new Case(
              """
              CREATE DOMAIN cfg.d AS int CONSTRAINT d_a CHECK (value > 0) CONSTRAINT d_b CHECK (value < 100);
              CREATE DOMAIN cfg.d_type AS int; CREATE TABLE cfg.dt (id int PRIMARY KEY, d cfg.d); INSERT INTO cfg.dt VALUES (1, 5);
              CREATE TYPE cfg.pair AS (x int, y int); CREATE FUNCTION cfg.uses_pair(cfg.pair) RETURNS int LANGUAGE sql AS 'SELECT 1';
              CREATE TYPE cfg.span AS RANGE (subtype = float8);
              CREATE COLLATION cfg.co (provider = icu, locale = 'und');
              CREATE CONVERSION cfg.conv FOR 'LATIN1' TO 'UTF8' FROM iso8859_1_to_utf8;
              """,
              "CREATE DOMAIN cfg.d_gone AS text; CREATE TYPE cfg.t_gone AS (d cfg.d_gone);",
              """
              ALTER DOMAIN cfg.d DROP CONSTRAINT d_a; ALTER DOMAIN cfg.d DROP CONSTRAINT d_b;
              INSERT INTO cfg.dt VALUES (2, 1000); ALTER DOMAIN cfg.d ADD CONSTRAINT d_b CHECK (value < 2000);
              ALTER DOMAIN cfg.d SET DEFAULT 3; ALTER DOMAIN cfg.d SET NOT NULL;
              COMMENT ON CONSTRAINT d_b ON DOMAIN cfg.d IS 'limit';
              DROP DOMAIN cfg.d_type; CREATE DOMAIN cfg.d_type AS bigint;
              DROP FUNCTION cfg.uses_pair; DROP TYPE cfg.pair; CREATE TYPE cfg.pair AS (x int, y text);
              CREATE FUNCTION cfg.uses_pair(cfg.pair) RETURNS int LANGUAGE sql AS 'SELECT 1';
              DROP TYPE cfg.span; CREATE TYPE cfg.span AS RANGE (subtype = int4);
              DROP COLLATION cfg.co; CREATE COLLATION cfg.co (provider = icu, locale = 'de');
              DROP CONVERSION cfg.conv; CREATE DEFAULT CONVERSION cfg.conv FOR 'LATIN1' TO 'UTF8' FROM iso8859_1_to_utf8;
              CREATE TYPE cfg.t_new AS (p cfg.pair);
              """,
              "- type cfg.d: constraint d_a: only on the baseline\n",
              "- type cfg.d: NOT NULL is true on the source, false on the baseline (long lock)",
              "- type cfg.d_type: type is bigint on the source, integer on the baseline\n",
              "- function cfg.uses_pair(cfg.pair) is made anew, because what it relies on changes\n",
              "- type cfg.t_gone: only on the baseline (drop)"),
          new Case(
              """
              CREATE TYPE cfg.o AS (x int); CREATE FUNCTION cfg.o_eq(cfg.o, cfg.o) RETURNS bool LANGUAGE sql IMMUTABLE AS 'SELECT ($1).x = ($2).x';
              CREATE FUNCTION cfg.o_h(cfg.o) RETURNS int LANGUAGE sql IMMUTABLE AS 'SELECT ($1).x';
              CREATE OPERATOR cfg.=== (LEFTARG = cfg.o, RIGHTARG = cfg.o, FUNCTION = cfg.o_eq);
              CREATE OPERATOR CLASS cfg.oc FOR TYPE cfg.o USING hash AS OPERATOR 1 cfg.===, FUNCTION 1 cfg.o_h(cfg.o);
              CREATE CAST (cfg.o AS int) WITH FUNCTION cfg.o_h(cfg.o);
              CREATE TEXT SEARCH DICTIONARY cfg.ts (TEMPLATE = simple); CREATE TEXT SEARCH CONFIGURATION cfg.ts (COPY = simple);
              """,
              "CREATE OPERATOR cfg.!== (LEFTARG = cfg.o, RIGHTARG = cfg.o, FUNCTION = cfg.o_eq); CREATE TEXT SEARCH DICTIONARY cfg.ts_gone (TEMPLATE = simple);",
              """
              DROP OPERATOR FAMILY cfg.oc USING hash; DROP OPERATOR cfg.=== (cfg.o, cfg.o);
              CREATE OPERATOR cfg.=== (LEFTARG = cfg.o, RIGHTARG = cfg.o, FUNCTION = cfg.o_eq, COMMUTATOR = OPERATOR(cfg.===), HASHES);
              CREATE OPERATOR CLASS cfg.oc FOR TYPE cfg.o USING hash AS OPERATOR 1 cfg.===, FUNCTION 1 cfg.o_h(cfg.o);
              DROP CAST (cfg.o AS int); CREATE CAST (cfg.o AS int) WITH FUNCTION cfg.o_h(cfg.o) AS ASSIGNMENT;
              ALTER TEXT SEARCH DICTIONARY cfg.ts (accept = false);
              ALTER TEXT SEARCH CONFIGURATION cfg.ts ALTER MAPPING FOR word WITH cfg.ts, simple;
              """,
              "- operator cfg.=== (cfg.o, cfg.o): the definition differs\n",
              "- operator class cfg.oc using hash is made anew",
              "- text search dictionary cfg.ts: the definition differs\n",
              "- text search configuration cfg.ts"),
          new Case(
              """
              CREATE EXTENSION postgres_fdw; CREATE SERVER s1 FOREIGN DATA WRAPPER postgres_fdw OPTIONS (host 'a', port '1');
              CREATE SERVER s2 FOREIGN DATA WRAPPER postgres_fdw;
              CREATE FOREIGN TABLE cfg.ft (id int) SERVER s1; CREATE VIEW cfg.ft_v AS SELECT id FROM cfg.ft;
              """,
              """
              CREATE USER MAPPING FOR reader SERVER s1 OPTIONS (user 'u', password 'on-target');
              CREATE USER MAPPING FOR writer SERVER s2; CREATE FOREIGN TABLE cfg.ft_gone (id int) SERVER s2;
              """,
              """
              ALTER SERVER s1 VERSION '9' OPTIONS (SET host 'b', DROP port, ADD dbname 'd');
              CREATE USER MAPPING FOR reader SERVER s1 OPTIONS (user 'other', password 'on-source');
              CREATE USER MAPPING FOR PUBLIC SERVER s2 OPTIONS (user 'p');
              DROP VIEW cfg.ft_v; DROP FOREIGN TABLE cfg.ft; CREATE FOREIGN TABLE cfg.ft (id int, a text OPTIONS (column_name 'z')) SERVER s2;
              CREATE VIEW cfg.ft_v AS SELECT id FROM cfg.ft;
              """,
              "- foreign server s1: the options differ\n",
              "- user mapping reader SERVER s1: the options differ\n",
              "- foreign table cfg.ft: the definition differs (brief lock)",
              "- user mapping writer SERVER s2: only on the baseline (drop)"),
          new Case(
              """
              CREATE TABLE cfg.pu1 (id int PRIMARY KEY, a int); CREATE TABLE cfg.pu2 (id int PRIMARY KEY, a int);
              CREATE TABLE cfg.pu3 (id int PRIMARY KEY); CREATE PUBLICATION p_list FOR TABLE cfg.pu1, cfg.pu2;
              CREATE PUBLICATION p_all FOR ALL TABLES;
              """,
              "CREATE PUBLICATION p_gone FOR TABLE cfg.pu1;",
              """
              ALTER PUBLICATION p_list SET (publish = 'insert', publish_via_partition_root);
              ALTER TABLE cfg.pu1 ALTER a TYPE bigint;
              ALTER PUBLICATION p_list SET TABLE cfg.pu1 WHERE (a > 1), cfg.pu3; ALTER PUBLICATION p_list ADD TABLES IN SCHEMA app;
              DROP PUBLICATION p_all; CREATE PUBLICATION p_all FOR TABLE cfg.pu3;
              """
                  .replace(
                      "(id, a), cfg.pu3; ALTER PUBLICATION p_list ADD TABLES IN SCHEMA app;",
                      "WHERE (a > 1), cfg.pu3; ALTER PUBLICATION p_list ADD TABLES IN SCHEMA app;"),
              "- publication p_list: options is publish = 'insert'",
              "- publication p_list: TABLE cfg.pu2: only on the baseline\n",
              "- publication p_all: scope is a list on the source, all tables on the baseline\n",
              "- publication p_gone: only on the baseline (drop)"),
          new Case(
              """
              CREATE TABLE cfg.g (id int CONSTRAINT g_pkey PRIMARY KEY, a int, b int); CREATE INDEX g_a ON cfg.g (a);
              CREATE SEQUENCE cfg.g_s; CREATE FUNCTION cfg.g_f() RETURNS int LANGUAGE sql AS 'SELECT 1'; CREATE TYPE cfg.g_t AS ENUM ('a');
              COMMENT ON TABLE cfg.g IS 'same'; COMMENT ON COLUMN cfg.g.a IS 'old'; COMMENT ON INDEX cfg.g_a IS 'index';
              GRANT SELECT, INSERT ON cfg.g TO reader; GRANT SELECT (a) ON cfg.g TO writer;
              """,
              """
              GRANT UPDATE, SELECT ON cfg.g TO writer; COMMENT ON COLUMN cfg.g.b IS 'gone'; REVOKE ALL ON FUNCTION cfg.g_f() FROM PUBLIC;
              REVOKE UPDATE ON cfg.g FROM postgres; ALTER DEFAULT PRIVILEGES IN SCHEMA cfg GRANT SELECT ON TABLES TO writer;
              ALTER DEFAULT PRIVILEGES REVOKE EXECUTE ON FUNCTIONS FROM PUBLIC;
              """,
              """
              REVOKE INSERT ON cfg.g FROM reader; GRANT DELETE ON cfg.g TO reader WITH GRANT OPTION; GRANT SELECT ON cfg.g TO PUBLIC;
              GRANT SELECT (b), UPDATE (b) ON cfg.g TO writer; COMMENT ON COLUMN cfg.g.a IS 'it''s new';
              GRANT USAGE ON SCHEMA cfg TO reader; COMMENT ON SCHEMA cfg IS 'schema'; GRANT USAGE ON SEQUENCE cfg.g_s TO reader;
              GRANT EXECUTE ON FUNCTION cfg.g_f() TO reader; REVOKE USAGE ON TYPE cfg.g_t FROM PUBLIC;
              DROP INDEX cfg.g_a; CREATE INDEX g_a ON cfg.g (a, b); COMMENT ON INDEX cfg.g_a IS 'index';
              ALTER TABLE cfg.g DROP CONSTRAINT g_pkey; ALTER TABLE cfg.g ADD CONSTRAINT g_pkey PRIMARY KEY (id, a);
              COMMENT ON CONSTRAINT g_pkey ON cfg.g IS 'key';
              ALTER TABLE cfg.g OWNER TO owner1; ALTER FUNCTION cfg.g_f() OWNER TO owner1; ALTER TYPE cfg.g_t OWNER TO owner1;
              ALTER DEFAULT PRIVILEGES IN SCHEMA cfg GRANT USAGE ON SEQUENCES TO reader;
              """,
              "- table cfg.g: owner is owner1 on the source, postgres on the baseline (brief lock)",
              "- table cfg.g: column a: comment is 'it's new' on the source, 'old' on the baseline\n",
              "privileges: everyone gets SELECT; reader gets DELETE with grant option; the owner gets ALL",
              "- schema cfg: comment is 'schema' on the source, none on the baseline\n",
              "- default privileges cfg.of postgres for tables: privileges: writer loses SELECT\n"),
          new Case(
              """
              CREATE TABLE cfg.h (id int, k int, v text, PRIMARY KEY (id, k)) PARTITION BY LIST (k); CREATE INDEX h_v ON cfg.h (v);
              CREATE TABLE cfg.h1 PARTITION OF cfg.h FOR VALUES IN (1); CREATE TABLE cfg.h2 PARTITION OF cfg.h FOR VALUES IN (2, 3);
              CREATE TABLE cfg.h_ref (id int PRIMARY KEY, h int, k int, CONSTRAINT h_fk FOREIGN KEY (h, k) REFERENCES cfg.h);
              INSERT INTO cfg.h VALUES (1, 1, 'a'), (2, 2, 'b'), (3, 3, 'c'); INSERT INTO cfg.h_ref VALUES (1, 3, 3);
              """,
              "CREATE TABLE cfg.h_gone PARTITION OF cfg.h FOR VALUES IN (9); INSERT INTO cfg.h VALUES (9, 9, 'z');",
              """
              ALTER TABLE cfg.h_ref DROP CONSTRAINT h_fk; ALTER TABLE cfg.h DETACH PARTITION cfg.h2; DELETE FROM cfg.h2 WHERE k = 3;
              ALTER TABLE cfg.h ATTACH PARTITION cfg.h2 FOR VALUES IN (2);
              CREATE TABLE cfg.h3 PARTITION OF cfg.h FOR VALUES IN (3, 4); INSERT INTO cfg.h VALUES (3, 3, 'c'), (4, 4, 'd');
              CREATE TABLE cfg.h5 PARTITION OF cfg.h FOR VALUES IN (5) PARTITION BY LIST (id);
              CREATE TABLE cfg.h5_1 PARTITION OF cfg.h5 FOR VALUES IN (1); INSERT INTO cfg.h VALUES (1, 5, 'e');
              ALTER TABLE cfg.h_ref ADD CONSTRAINT h_fk FOREIGN KEY (h, k) REFERENCES cfg.h;
              """,
              "- table cfg.h_gone: only on the baseline (brief lock, drop)",
              "- table cfg.h2: partition bound is FOR VALUES IN (2) on the source, FOR VALUES IN (2, 3) on the baseline, so it is made anew (brief lock, drop)",
              "- table cfg.h3: only on the source (brief lock)",
              "- foreign key h_fk of cfg.h_ref is made anew"),
          new Case(
              """
              CREATE FUNCTION cfg.et() RETURNS event_trigger LANGUAGE plpgsql AS 'BEGIN END';
              CREATE EVENT TRIGGER et_changed ON ddl_command_end EXECUTE FUNCTION cfg.et(); COMMENT ON EVENT TRIGGER et_changed IS 'c';
              """,
              "CREATE EVENT TRIGGER et_gone ON sql_drop EXECUTE FUNCTION cfg.et(); ALTER DATABASE this SET work_mem = '5MB';",
              """
              ALTER EVENT TRIGGER et_changed DISABLE; CREATE EVENT TRIGGER et_new ON ddl_command_start EXECUTE FUNCTION cfg.et();
              ALTER DATABASE this SET search_path = app, "$user"; CREATE SCHEMA app_new; GRANT USAGE ON SCHEMA app_new TO reader;
              COMMENT ON SCHEMA app_new IS 'n'; ALTER SCHEMA app_new OWNER TO owner1;
              """,
              "- event trigger et_changed: the definition differs\n",
              "- database setting work_mem: value is none on the source, 5MB on the baseline\n",
              "- schema app_new: only on the source\n"));

  private static String all(Function<Case, String> part) {
    return all(CASES, part);
  }

  private static String all(List<Case> cases, Function<Case, String> part) {
    return cases.stream().map(part).collect(Collectors.joining("\n"));
  }

  /** The pair, with a second schema and settings of each database. */
  private String[] cases(Function<Case, String> before, Function<Case, String> after)
      throws Exception {
    return cases(before, after, Case::both);
  }

  private String[] cases(
      Function<Case, String> before, Function<Case, String> after, Function<Case, String> both)
      throws Exception {
    // Settings and event triggers act at once, so each side is made in one go.
    var pair = pair("CREATE SCHEMA app;", "", "");
    String left = pair[0].substring(pair[0].lastIndexOf('/') + 1);
    execute(left, (all(both) + all(after)).replace("DATABASE this", "DATABASE " + left));
    execute(right, (all(both) + all(before)).replace("DATABASE this", "DATABASE " + right));
    return with(pair, EVERYTHING);
  }

  /** The source. */
  private static String database(String[] options) {
    return options[0].substring(options[0].lastIndexOf('/') + 1);
  }

  private void isInLine(String[] options) throws Exception {
    succeeds(run("verify", ALL, KINDS, options));
    assertThat(run("diff", ALL, KINDS, options).out()).contains("Nothing differs.");
    String left = options[0].substring(options[0].lastIndexOf('/') + 1);
    assertThat(structure(right).replace(right, "this"))
        .isEqualTo(structure(left).replace(left, "this"));
  }

  @Test
  void everyDifferenceIsRemoved() throws Exception {
    var options = cases(Case::baseline, Case::source);
    Run diff = run("diff", ALL, KINDS, options);
    succeeds(diff);
    String report = output("report.md");
    for (Case one : CASES) {
      assertThat(report).contains(one.expected());
    }
    var files = files();
    assertThat(String.join("", files)).doesNotContain("on-target", "on-source");
    succeeds(run("diff", ALL, KINDS, options));
    assertThat(files()).isEqualTo(files);
    succeeds(run("apply", ALL, KINDS, with(options, "--yes")));
    assertThat(
            query(
                right,
                "SELECT array_to_string(umoptions, ' ') FROM pg_user_mappings WHERE usename = 'reader'"))
        .containsExactly("user=other password=on-target");
    execute(right, "ALTER USER MAPPING FOR reader SERVER s1 OPTIONS (SET password 'on-source')");
    isInLine(options);
  }

  @Test
  void theOtherWayRoundWorksToo() throws Exception {
    var options = cases(Case::source, Case::baseline);
    succeeds(run("diff", ALL, KINDS, options));
    succeeds(run("apply", ALL, KINDS, with(options, "--yes")));
    execute(right, "ALTER USER MAPPING FOR reader SERVER s1 OPTIONS (SET password 'on-target')");
    execute(right, "DROP SCHEMA app_new");
    isInLine(options);
  }

  @Test
  void aFolderIsAsGoodAsADatabase() throws Exception {
    var options = cases(Case::baseline, Case::source);
    succeeds(
        run(
            "export",
            ALL,
            KINDS,
            with(options, set("source", address(right)), set("output.folder", "./v1"), "--force")));
    var folderOptions = with(options, set("baseline", "./v1"), set("output.single_file", "true"));
    succeeds(run("diff", ALL, KINDS, folderOptions));
    succeeds(run("apply", ALL, KINDS, with(folderOptions, "--yes")));
    execute(right, "ALTER USER MAPPING FOR reader SERVER s1 OPTIONS (SET password 'on-source')");
    isInLine(options);
  }

  private static final String EVERY_KIND =
      """
      { all: true, owner: true, privileges: true, default_privileges: true, roles: true, user_mappings: true,
        publications: true, subscriptions: true, event_triggers: true, tablespaces: true, database_settings: true }\
      """;

  private static final String MAPPINGS =
      "{ reader_dev: reader, 'Writer \"dev': writer, owner1_dev: owner1, Zed_dev: Zed }";

  /** As on a server where the roles have other names. */
  private static String dev(String sql) {
    return sql.replaceAll("\\breader\\b", "reader_dev")
        .replaceAll("\\bwriter\\b", "\"Writer \"\"dev\"")
        .replaceAll("\\bowner1\\b", "owner1_dev")
        .replace("\"Zed\"", "\"Zed_dev\"");
  }

  /** Comments of pg_dump name the owner as it is on the source, and the report too. */
  private Map<String, String> sql() throws Exception {
    var files = written();
    files.keySet().removeIf(name -> name.equals("manifest.json") || name.equals("report.md"));
    // Names that need no quotes get some.
    files.replaceAll((name, text) ->
        text.replaceAll("(?m)^--.*", "")
            .replaceAll("\"(reader|writer|owner1)\"", "$1")
            .lines()
            .collect(Collectors.joining("\n")));
    return files;
  }

  @Test
  void rolesWithOtherNamesGiveTheSameFiles() throws Exception {
    execute(
        "postgres",
        "DO $$ BEGIN IF to_regrole('reader_dev') IS NULL THEN CREATE ROLE reader_dev;"
            + " CREATE ROLE \"Writer \"\"dev\"; CREATE ROLE owner1_dev; CREATE ROLE \"Zed_dev\"; END IF; END $$");
    var same = cases(Case::baseline, Case::source);
    String target = right;
    String defaults =
        "ALTER DEFAULT PRIVILEGES FOR ROLE %s IN SCHEMA cfg GRANT EXECUTE ON FUNCTIONS TO ";
    execute(database(same), defaults.formatted("owner1") + "reader");
    var other = cases(c -> dev(c.baseline()), c -> dev(c.source()), c -> dev(c.both()));
    execute(database(other), defaults.formatted("owner1_dev") + "reader_dev");
    var mapped =
        with(
            other,
            set("baseline", address(target)),
            set("target", address(target)),
            set("role_mappings", MAPPINGS));

    // Without the mappings, the names differ.
    assertThat(run("diff", ALL, KINDS, with(other, set("baseline", address(target)))).out())
        .contains("reader_dev");

    succeeds(run("diff", ALL, KINDS, same));
    var expected = sql();
    succeeds(run("diff", ALL, KINDS, mapped));
    var files = sql();
    assertThat(files.keySet()).isEqualTo(expected.keySet());
    for (String name : expected.keySet()) {
      assertThat(files.get(name)).as(name).isEqualTo(expected.get(name)).doesNotContain("_dev");
    }
    succeeds(run("apply", ALL, KINDS, with(mapped, "--yes")));
    succeeds(run("verify", ALL, KINDS, mapped));
    succeeds(run("verify", ALL, KINDS, with(same, set("target", address(target)))));

    // An export, and a diff with its folder.
    succeeds(run("export", ALL, KINDS, with(same, "--force")));
    expected = sql();
    succeeds(run("export", ALL, KINDS, with(mapped, "--force")));
    files = sql();
    for (String name : expected.keySet()) {
      assertThat(files.get(name)).as(name).isEqualTo(expected.get(name)).doesNotContain("_dev");
    }
    succeeds(run("export", ALL, KINDS, with(mapped, "--force", set("output.folder", "./v1"))));
    String withRoles = KINDS.replace("}", ", roles: true }");
    succeeds(run("export", ALL, withRoles, with(mapped, "--force")));
    assertThat(output("02_roles.sql")).contains("owner1", "reader").doesNotContain("_dev");
    Run nothing = run("diff", ALL, KINDS, with(mapped, set("baseline", "./v1")));
    succeeds(nothing);
    assertThat(nothing.out()).contains("Nothing differs");
  }

  @Test
  void aMappingThatCannotWorkIsAnError() throws Exception {
    var options =
        pair(
            "CREATE SCHEMA app; CREATE TABLE cfg.t (id int PRIMARY KEY);",
            "",
            "GRANT SELECT ON cfg.t TO reader, writer;");
    Run unknown = run("diff", ALL, KINDS, with(options, set("role_mappings", "{ raeder: x }")));
    assertThat(unknown.code()).isEqualTo(2);
    assertThat(unknown.err()).contains("role_mappings: not a role on the source: raeder");
    Run merged = run("diff", ALL, KINDS, with(options, set("role_mappings", "{ reader: writer }")));
    assertThat(merged.code()).isEqualTo(2);
    assertThat(merged.err()).contains("reader and writer are both used, and would both be writer");
  }

  @Test
  void everyKindIsCreatedAndDropped() throws Exception {
    var options = with(pair("CREATE SCHEMA app; CREATE SCHEMA other;", "", ""), EVERYTHING);
    options = with(options, set("select.schemas", "[app, other]"), set("data.tables", "[]"));
    String left = options[0].substring(options[0].lastIndexOf('/') + 1);
    execute(left, "DROP SCHEMA app; DROP SCHEMA other");
    execute(left, resource("/every-kind.sql"));
    succeeds(run("diff", "{}", EVERY_KIND, options));
    assertThat(String.join("", files())).doesNotContain("s3cr", "hid den");
    succeeds(run("apply", "{}", EVERY_KIND, with(options, "--yes")));
    succeeds(run("verify", "{}", EVERY_KIND, options));
    assertThat(run("diff", "{}", EVERY_KIND, options).out()).contains("Nothing differs.");
    assertThat(withoutSecrets(structure(right).replace(right, "this")))
        .isEqualTo(withoutSecrets(structure(left).replace(left, "this")));

    // The other way round, to a database that has almost nothing.
    String full = right;
    String empty = emptyDatabase();
    execute(empty, "CREATE SCHEMA app; CREATE SCHEMA other");
    options = with(options, set("source", address(empty)));
    Run diff = run("diff", "{}", EVERY_KIND, options);
    assertThat(diff.code()).isEqualTo(4);
    assertThat(diff.out()).contains("subscription sub: only on the baseline. Drop it by hand.");
    execute(full, "DROP SUBSCRIPTION sub");
    succeeds(run("diff", "{}", EVERY_KIND, options));
    assertThat(output("report.md"))
        .contains("extension postgres_fdw is only on the baseline. It is never dropped.");
    succeeds(run("apply", "{}", EVERY_KIND, with(options, "--yes")));
    assertThat(run("diff", "{}", EVERY_KIND, options).out()).contains("Nothing differs.");
    assertThat(structure(full))
        .doesNotContain(
            "CREATE TABLE", "CREATE AGGREGATE", "CREATE DOMAIN", "CREATE VIEW", "SERVER")
        // No language is dropped, and this one needs its handler.
        .contains("CREATE FUNCTION app.plh()");
  }

  private static String withoutSecrets(String sql) {
    return sql.replaceAll("(?m)^.*(password|CONNECTION).*$", "");
  }

  private static final String KEPT =
      """
      CREATE SCHEMA app;
      CREATE TABLE cfg.t (id int PRIMARY KEY, a int, b int); CREATE VIEW cfg.v AS SELECT id, a FROM cfg.t;
      CREATE FUNCTION cfg.f() RETURNS int LANGUAGE sql AS 'SELECT 1';
      """;

  @Test
  void whatIsNotComparedIsKeptWhenAnObjectIsMadeAnew() throws Exception {
    String theirs =
        """
        ALTER VIEW cfg.v OWNER TO owner1; GRANT SELECT ON cfg.v TO reader; GRANT INSERT (id) ON cfg.v TO writer;
        COMMENT ON VIEW cfg.v IS 'theirs'; COMMENT ON COLUMN cfg.v.id IS 'id'; COMMENT ON TABLE cfg.t IS 'table';
        REVOKE ALL ON FUNCTION cfg.f() FROM PUBLIC; GRANT EXECUTE ON FUNCTION cfg.f() TO writer; COMMENT ON FUNCTION cfg.f() IS 'f';
        ALTER DEFAULT PRIVILEGES IN SCHEMA cfg GRANT ALL ON TABLES TO writer;
        """;
    String ours =
        """
        DROP VIEW cfg.v; ALTER TABLE cfg.t ALTER a TYPE bigint; CREATE VIEW cfg.v AS SELECT id, a FROM cfg.t;
        DROP FUNCTION cfg.f(); CREATE FUNCTION cfg.f() RETURNS text LANGUAGE sql AS 'SELECT 1::text';
        COMMENT ON VIEW cfg.v IS 'ours'; GRANT ALL ON cfg.v TO PUBLIC; CREATE TABLE cfg.fresh (id int PRIMARY KEY);
        """;
    var options = with(pair(KEPT, theirs, ours), EVERYTHING);
    String include = "{ views: true, functions: true }";
    succeeds(run("diff", ALL, include, options));
    assertThat(output("report.md")).doesNotContain("comment is", "privileges:", "owner is");
    succeeds(run("apply", ALL, include, with(options, "--yes")));
    assertThat(run("diff", ALL, include, options).out()).contains("Nothing differs.");
    String wanted = emptyDatabase();
    execute(
        wanted,
        "CREATE SCHEMA cfg;" + KEPT + ours.replaceAll("(?m)^COMMENT.*PUBLIC;", "") + theirs);
    assertThat(statements(right)).isEqualTo(statements(wanted));
    // Grants are not compared, so the target's own rules count for the new table.
    assertThat(
            query(right, "SELECT relacl::text FROM pg_class WHERE oid = 'cfg.fresh'::regclass")
                .getFirst())
        .contains("writer=");
  }

  private List<String> statements(String database) {
    return structure(database)
        .lines()
        .filter(line -> !line.isBlank() && !line.startsWith("--") && !line.contains("fresh"))
        .toList();
  }

  @Test
  void whatTheSourceNeedsIsFoundOnTheBaselineAsWell() throws Exception {
    // No kind is on, and only the source uses these.
    var options =
        with(
            pair(
                """
                CREATE SCHEMA app; CREATE FUNCTION cfg.f() RETURNS int LANGUAGE sql AS 'SELECT 1'; CREATE TYPE cfg.e AS ENUM ('a');
                CREATE FUNCTION cfg.unused() RETURNS int LANGUAGE sql AS 'SELECT 1'; CREATE TABLE cfg.t (id int PRIMARY KEY);
                """,
                "",
                """
                CREATE OR REPLACE FUNCTION cfg.f() RETURNS int LANGUAGE sql AS 'SELECT 2'; ALTER TYPE cfg.e ADD VALUE 'b'; COMMIT;
                ALTER TABLE cfg.t ADD n int DEFAULT cfg.f(), ADD e cfg.e; INSERT INTO cfg.t (id, e) VALUES (1, 'b');
                CREATE OR REPLACE FUNCTION cfg.unused() RETURNS int LANGUAGE sql AS 'SELECT 5';
                """),
            EVERYTHING);
    succeeds(run("diff", ALL, "{}", options));
    assertThat(output("report.md"))
        .contains(
            "- function cfg.f(): the definition differs",
            "- type cfg.e: the list of values is [a, b] on the source, [a] on the baseline")
        .doesNotContain("unused");
    succeeds(run("apply", ALL, "{}", with(options, "--yes")));
    succeeds(run("verify", ALL, "{}", options));
    assertThat(query(right, "SELECT concat_ws(' ', id, n, e, cfg.unused()) FROM cfg.t"))
        .containsExactly("1 2 b 1");
  }

  @Test
  void aChangedTargetStopsTheScript() throws Exception {
    String ours =
        """
        CREATE OR REPLACE FUNCTION cfg.f() RETURNS int LANGUAGE sql AS 'SELECT 2'; DROP VIEW cfg.v;
        CREATE VIEW cfg.v AS SELECT a, id FROM cfg.t; CREATE FUNCTION cfg.g(a int) RETURNS int LANGUAGE sql AS 'SELECT 2';
        """;
    var options = with(pair(KEPT, "", ours), EVERYTHING);
    succeeds(run("diff", ALL, KINDS, options));
    execute(right, "CREATE OR REPLACE FUNCTION cfg.f() RETURNS int LANGUAGE sql AS 'SELECT 3'");
    assertThat(run("apply", ALL, KINDS, with(options, "--yes")).err())
        .contains("not defined as expected", "cfg.f()", "The target is as it was");
    execute(right, "CREATE OR REPLACE FUNCTION cfg.f() RETURNS int LANGUAGE sql AS 'SELECT 1'");
    execute(right, "CREATE OR REPLACE VIEW cfg.v AS SELECT id, a FROM cfg.t WHERE id > 1");
    assertThat(run("apply", ALL, KINDS, with(options, "--yes")).err())
        .contains("not defined as expected", "cfg.v");
    execute(right, "CREATE OR REPLACE VIEW cfg.v AS SELECT id, a FROM cfg.t");
    execute(right, "CREATE FUNCTION cfg.g(b int) RETURNS int LANGUAGE sql AS 'SELECT 9'");
    assertThat(run("apply", ALL, KINDS, with(options, "--yes")).err())
        .contains("The target already has", "cfg.g(integer)");
    execute(right, "DROP FUNCTION cfg.g(int)");
    succeeds(run("apply", ALL, KINDS, with(options, "--yes")));
    isInLine(options);
  }

  @Test
  void withoutLocksOthersReadAndWriteAllTheTime() throws Exception {
    var options =
        with(
            pair(
                KEPT + "CREATE PUBLICATION p FOR TABLE cfg.t;",
                "CREATE STATISTICS cfg.st ON id, a FROM cfg.t;",
                """
                CREATE OR REPLACE FUNCTION cfg.f() RETURNS int LANGUAGE sql AS 'SELECT 2'; CREATE STATISTICS cfg.st ON id, b FROM cfg.t;
                COMMENT ON TABLE cfg.t IS 'c'; COMMENT ON COLUMN cfg.v.id IS 'c'; GRANT SELECT ON cfg.t TO reader;
                CREATE VIEW cfg.w AS SELECT * FROM cfg.v; ALTER PUBLICATION p SET (publish = 'insert');
                CREATE DOMAIN cfg.d AS int; CREATE TABLE cfg.n (id cfg.d PRIMARY KEY); ALTER PUBLICATION p ADD TABLE cfg.n;
                """),
            set("output.single_file", "true"));
    succeeds(run("diff", ALL, KINDS, options));
    var script = output("run.sql").split("\nBEGIN;\n|\nCOMMIT;\n");
    assertThat(script.length).isGreaterThanOrEqualTo(2);
    try (var writer =
            DriverManager.getConnection(
                url(right) + "?preferQueryMode=simple", "postgres", PASSWORD);
        var other = DriverManager.getConnection(url(right), "postgres", PASSWORD)) {
      writer.createStatement().execute("BEGIN;" + script[1]);
      try (var statement = other.createStatement()) {
        statement.execute("SET lock_timeout = '200ms'");
        statement.execute("SELECT cfg.f(), * FROM cfg.v");
        statement.execute("INSERT INTO cfg.t VALUES (3)");
      }
      writer.createStatement().execute("COMMIT");
    }
    execute(right, "DELETE FROM cfg.t");
    isInLine(options);
    execute(options[0].substring(options[0].lastIndexOf('/') + 1), "CREATE POLICY p ON cfg.t");
    Run refused = run("diff", ALL, KINDS, options);
    assertThat(refused.code()).isEqualTo(3);
    assertThat(refused.out() + refused.err()).contains("policy cfg.p of cfg.t");
  }

  @Test
  void aRenamedTableKeepsWhatGoesWithIt() throws Exception {
    var options =
        with(
            pair(
                """
                CREATE SCHEMA app; CREATE TABLE cfg.old (id int PRIMARY KEY, "Key" int, z int); INSERT INTO cfg.old VALUES (1, 2, 3);
                CREATE VIEW cfg.v AS SELECT id, "Key" AS k FROM cfg.old; COMMENT ON VIEW cfg.v IS 'v';
                CREATE POLICY p ON cfg.old USING ("Key" > 1); COMMENT ON POLICY p ON cfg.old IS 'p';
                COMMENT ON COLUMN cfg.old."Key" IS 'key'; COMMENT ON TABLE cfg.old IS 'table';
                COMMENT ON CONSTRAINT old_pkey ON cfg.old IS 'pk'; GRANT SELECT ("Key"), UPDATE ON cfg.old TO reader;
                CREATE STATISTICS cfg.s ON "Key", id FROM cfg.old; CREATE PUBLICATION p FOR TABLE cfg.old WHERE ("Key" > 1);
                ALTER TABLE cfg.old REPLICA IDENTITY FULL; CREATE PUBLICATION p2 FOR TABLE cfg.old ("Key", z);
                CREATE FUNCTION cfg.t() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RETURN new; END';
                CREATE TRIGGER t BEFORE UPDATE OF "Key" ON cfg.old FOR EACH ROW WHEN (new."Key" > 1) EXECUTE FUNCTION cfg.t();
                """,
                "",
                "ALTER TABLE cfg.old RENAME \"Key\" TO name; ALTER TABLE cfg.old RENAME TO named;"),
            EVERYTHING);
    var renamed =
        with(
            options,
            set(
                "renames",
                "[{ table: cfg.old, to: named }, { table: cfg.named, column: Key, to: name }]"));
    succeeds(run("diff", ALL, KINDS, renamed));
    assertThat(output("report.md").lines().filter(line -> line.startsWith("- ")).toList())
        .containsExactly(
            "- table cfg.old: column Key gets the name name (brief lock)",
            "- table cfg.old gets the name named (brief lock)",
            // It reads the column, so its text differs. Writing it again does no harm.
            "- view cfg.v: the definition differs (brief lock)");
    succeeds(run("apply", ALL, KINDS, with(renamed, "--yes")));
    isInLine(options);
  }

  @Test
  void tablespacesFollow() throws Exception {
    execute("postgres", "CREATE TABLESPACE fast LOCATION ''");
    var options =
        with(
            pair(
                "CREATE SCHEMA app; CREATE TABLE cfg.a (id int CONSTRAINT a_pkey PRIMARY KEY, v int); CREATE INDEX a_v ON cfg.a (v); CREATE TABLE cfg.b (id int PRIMARY KEY);",
                "ALTER TABLE cfg.b SET TABLESPACE fast;",
                "ALTER TABLE cfg.a SET TABLESPACE fast; ALTER INDEX cfg.a_v SET TABLESPACE fast; ALTER INDEX cfg.a_pkey SET TABLESPACE fast;"),
            EVERYTHING);
    String include = "{ indexes: true, tablespaces: true }";
    succeeds(run("diff", ALL, include, options));
    assertThat(output("report.md"))
        .contains(
            "- table cfg.a: tablespace is fast on the source, none on the baseline (long lock)");
    succeeds(run("apply", ALL, include, with(options, "--yes")));
    isInLine(options);
  }

  @Test
  void twoVersionsMeetOnTheScratchServer() throws Exception {
    String other = version.equals("19") ? "15" : "19";
    // Servers of two versions have two versions of an extension, which stops a diff.
    var portable = CASES.stream().filter(one -> !one.both().contains("EXTENSION")).toList();
    var pair = with(pair("CREATE SCHEMA app;", "", ""), EVERYTHING);
    String left = pair[0].substring(pair[0].lastIndexOf('/') + 1);
    execute(
        left,
        (all(portable, Case::both) + all(portable, Case::source))
            .replace("DATABASE this", "DATABASE " + left));
    try (var server =
        new PostgreSQLContainer("postgres:" + other + "-alpine")
            .withUsername("postgres")
            .withPassword(PASSWORD)
            .withDatabaseName("old")) {
      server.start();
      String place = "postgresql://" + server.getHost() + ":" + server.getMappedPort(5432) + "/";
      try (var connection =
              DriverManager.getConnection(
                  "jdbc:" + place + "old?preferQueryMode=simple", "postgres", PASSWORD);
          var statement = connection.createStatement()) {
        statement.execute("CREATE ROLE reader; CREATE ROLE writer; CREATE ROLE \"Zed\"");
        statement.execute(
            ("CREATE SCHEMA cfg; CREATE SCHEMA app;"
                    + all(portable, Case::both)
                    + all(portable, Case::baseline))
                .replace("DATABASE this", "DATABASE old"));
        var options =
            with(
                pair,
                set("baseline", place + "old"),
                set("target", place + "old"),
                set("scratch", place + "postgres"));
        succeeds(run("diff", ALL, KINDS, options));
        assertThat(run("apply", ALL, KINDS, with(options, "--yes")).err())
            .contains("roles that do not exist", "owner1");
        String include = KINDS.replace(" }", ", roles: true }");
        succeeds(run("diff", ALL, include, options));
        assertThat(output("report.md")).contains("- role owner1: only on the source");
        succeeds(run("apply", ALL, include, with(options, "--yes")));
        succeeds(run("verify", ALL, include, options));
        assertThat(run("diff", ALL, include, options).out()).contains("Nothing differs.");
      }
    }
  }
}
