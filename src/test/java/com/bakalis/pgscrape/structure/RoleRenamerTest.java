package com.bakalis.pgscrape.structure;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.junit.jupiter.api.Test;

class RoleRenamerTest {
  private static final Map<String, String> ROLES =
      Map.of("a", "b", "b", "a", "my \"role", "it's $1", "\u00e4pp", "new");

  private static void becomes(String sql, String expected) {
    assertThat(RoleRenamer.rename(sql, ROLES)).isEqualTo(expected);
  }

  @Test
  void rolesAreRenamedWhereSqlNamesThem() {
    becomes("GRANT SELECT ON TABLE a.a TO a;", "GRANT SELECT ON TABLE a.a TO \"b\";");
    becomes(
        "GRANT SELECT(a),UPDATE(b) ON TABLE a.t TO a WITH GRANT OPTION;",
        "GRANT SELECT(a),UPDATE(b) ON TABLE a.t TO \"b\" WITH GRANT OPTION;");
    becomes(
        "REVOKE ALL ON FUNCTION a.a(a, b) FROM PUBLIC;",
        "REVOKE ALL ON FUNCTION a.a(a, b) FROM PUBLIC;");
    becomes("REVOKE ALL ON SCHEMA a FROM b;", "REVOKE ALL ON SCHEMA a FROM \"a\";");
    becomes("ALTER TABLE a.b OWNER TO \u00e4pp;", "ALTER TABLE a.b OWNER TO \"new\";");
    becomes(
        "ALTER FUNCTION a.f(a, b) OWNER TO \"my \"\"role\";",
        "ALTER FUNCTION a.f(a, b) OWNER TO \"it's $1\";");
    becomes(
        "CREATE POLICY a ON a.b FOR SELECT TO a, c, b USING ((a = b));",
        "CREATE POLICY a ON a.b FOR SELECT TO \"b\", c, \"a\" USING ((a = b));");
    becomes(
        "ALTER DEFAULT PRIVILEGES FOR ROLE a IN SCHEMA a GRANT SELECT ON TABLES TO b;",
        "ALTER DEFAULT PRIVILEGES FOR ROLE \"b\" IN SCHEMA a GRANT SELECT ON TABLES TO \"a\";");
    becomes(
        "CREATE USER MAPPING FOR a SERVER a OPTIONS (\"user\" 'a');",
        "CREATE USER MAPPING FOR \"b\" SERVER a OPTIONS (\"user\" 'a');");
    becomes(
        "SET SESSION AUTHORIZATION a;\nGRANT ALL ON TABLE t TO c;",
        "SET SESSION AUTHORIZATION \"b\";\nGRANT ALL ON TABLE t TO c;");
  }

  @Test
  void theSameWordsElsewhereStay() {
    for (String sql :
        new String[] {
          "CREATE FUNCTION f() RETURNS void LANGUAGE sql AS $_$GRANT x TO a; $1 $$ $_$;",
          "CREATE FUNCTION f() RETURNS void LANGUAGE sql AS 'ALTER TABLE t OWNER TO a;';",
          "COMMENT ON TABLE t IS E'it\\'s; GRANT x TO a;';",
          "-- Name: a; Owner: a; GRANT x TO a;\nCREATE TABLE a (a int);",
          "ALTER TABLE a RENAME TO a;",
          "CREATE RULE r AS ON DELETE TO a DO ALSO NOTHING;",
          "GRANT SELECT ON TABLE \"TO\" TO c;",
          "ALTER TABLE ONLY a ALTER COLUMN b SET DEFAULT a;"
        }) {
      becomes(sql, sql);
    }
  }

  @Test
  void longValuesAreNoProblem() {
    String sql = "COMMENT ON TABLE t IS '" + "x''".repeat(1_000_000) + "';\nGRANT x ON t TO a;";
    assertThat(RoleRenamer.rename(sql, ROLES)).endsWith("TO \"b\";");
  }
}
