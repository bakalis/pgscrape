package com.bakalis.pgscrape.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bakalis.pgscrape.PgscrapeException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ConfigLoaderTest {
  private static final String MINIMAL =
      """
      version: 1
      source: postgresql://db:5433/app
      output:
        folder: ./out/v1
      select:
        schemas: [app]
      """;

  @TempDir Path folder;

  private JobConfig load(String yaml, Map<String, String> overrides) {
    try {
      Path file = Files.writeString(folder.resolve("job.yaml"), yaml);
      return new ConfigLoader(Map.of("DB_HOST", "from-env")).load(file, overrides);
    } catch (IOException e) {
      throw new AssertionError(e);
    }
  }

  private void assertFails(String yaml, String... messages) {
    assertThatThrownBy(() -> load(yaml, Map.of()))
        .isInstanceOfSatisfying(PgscrapeException.class, e -> assertThat(e.exitCode()).isEqualTo(2))
        .message()
        .contains(messages);
  }

  @Test
  void fillsInDefaults() {
    var config = load(MINIMAL, Map.of());
    assertThat(config.source()).hasToString("db:5433/app");
    assertThat(config.output().folder()).isEqualTo(folder.resolve("out/v1"));
    assertThat(config.include().settings()).isEmpty();
    assertThat(config.include().keepSecrets()).isFalse();
    assertThat(config.data().maxRows()).isEqualTo(100_000);
    assertThat(config.diff().lockTimeout()).isEqualTo("2s");
  }

  @Test
  void renamesStayInTheirSchema() {
    var renames =
        load(
                MINIMAL
                    + "\nrenames: [{ table: a.b, to: a.c }, { table: a.c, column: x, to: y }]\n",
                Map.of())
            .renames();
    assertThat(renames)
        .containsExactly(
            new JobConfig.Rename("a.b", null, "c"), new JobConfig.Rename("a.c", "x", "y"));
    assertFails(MINIMAL + "\nrenames: [{ table: a.b, to: other.c }]\n", "within its schema");
  }

  @Test
  void theStarterFileIsValidAndHasOnlyDefaults() throws IOException {
    try (InputStream in = getClass().getResourceAsStream("/pgscrape-starter.yaml")) {
      var config = load(new String(in.readAllBytes()), Map.of());
      assertThat(config.include()).isEqualTo(load(MINIMAL, Map.of()).include());
      assertThat(config.data()).isEqualTo(load(MINIMAL, Map.of()).data());
    }
  }

  @Test
  void misspelledSettingNamesItsLine() {
    assertFails(MINIMAL + "include:\n  indexs: true\n", "job.yaml:8: include.indexs: unknown");
  }

  @Test
  void reportsEveryMistakeAtOnce() {
    assertFails(
        MINIMAL + "data:\n  max_rows: many\n  no_key: maybe\n",
        "job.yaml:8: data.max_rows",
        "job.yaml:9: data.no_key");
  }

  @Test
  void rejectsBrokenYamlAndRepeatedKeys() {
    assertFails("version: [1\n", "not valid YAML");
    assertFails(MINIMAL + "version: 1\n", "job.yaml:7: 'version' is given twice");
    assertFails("", "no settings");
  }

  @Test
  void passwordInAddressIsAnErrorThatDoesNotRepeatIt() {
    for (String address :
        new String[] {"postgresql://me:hunter2@db/app", "postgresql://db/app?password=hunter2"}) {
      assertThatThrownBy(() -> load(MINIMAL, Map.of("source", address)))
          .hasMessageContaining("contains a password")
          .hasMessageNotContaining("hunter2");
    }
  }

  private static final String WITH_ACCOUNT =
      MINIMAL.replace(
          "source: postgresql://db:5433/app",
          "source:\n  address: postgresql://db:5433/app\n  username: ${DB_HOST}\n  password: ${DB_HOST}");

  @Test
  void aConnectionCanHaveAUsernameAndPassword() {
    var config = load(WITH_ACCOUNT, Map.of());
    assertThat(config.source()).hasToString("db:5433/app");
    assertThat(config.account("source")).isEqualTo(new Account("from-env", "from-env", List.of()));
    assertThat(config.account("target")).isEqualTo(Account.NONE);
    assertThat(config.toString() + config.resolved()).doesNotContain("password");
    assertThat(config.resolved()).doesNotContainKeys("source", "target", "output");

    // The name of a folder, or an address without more, is enough as before.
    var overridden = load(WITH_ACCOUNT, Map.of("source", "postgresql://other/app"));
    assertThat(overridden.account("source")).isEqualTo(Account.NONE);
    assertThat(load(MINIMAL, Map.of("source.username", "bob")).account("source").username())
        .isEqualTo("bob");
  }

  @Test
  void anUnsetLoginOnlyMattersOnceItIsUsed() {
    var config =
        load(
            MINIMAL
                + "target:\n  address: postgresql://t/app\n  username: bob\n  password: ${NOPE}\n",
            Map.of());
    assertThat(config.account("target")).isEqualTo(new Account("bob", null, List.of("NOPE")));
  }

  @Test
  void aPasswordIsNeverTakenFromTheCommandOrRepeated() {
    for (var override :
        List.of(
            Map.of("source.password", "hunter2"),
            Map.of("source", "{ address: 'postgresql://db/app', password: hunter2 }"))) {
      assertThatThrownBy(() -> load(MINIMAL, override))
          .hasMessageContaining("can be seen by others")
          .hasMessageNotContaining("hunter2");
    }
    for (String wrong :
        List.of("password: 471147114711", "password: [hunter2]", "passwort: hunter2")) {
      assertThatThrownBy(() -> load(WITH_ACCOUNT.replace("password: ${DB_HOST}", wrong), Map.of()))
          .hasMessageContaining("source.passwor")
          .hasMessageNotContaining("hunter2")
          .hasMessageNotContaining("4711");
    }
  }

  @Test
  void aLoginIsGivenOnceAndOnlyForDatabases() {
    assertFails(WITH_ACCOUNT.replace("//db", "//me@db"), "source.username: is in the address too");
    assertFails(
        MINIMAL + "baseline:\n  address: ./out/old\n  username: me\n", "baseline: is a folder");
    assertThat(load(MINIMAL + "baseline:\n  address: ./out/old\n", Map.of()).baselineFolder())
        .isEqualTo(folder.resolve("out/old"));
  }

  @Test
  void roleMappingsReadVariablesOnBothSides() {
    assertThat(
            load(
                    MINIMAL + "role_mappings:\n  ${DB_HOST}: app_prod\n  b.c: ${DB_HOST}\n",
                    Map.of("role_mappings.x.y", "z"))
                .roleMappings())
        .isEqualTo(Map.of("from-env", "app_prod", "b.c", "from-env", "x.y", "z"));
    assertFails(MINIMAL + "role_mappings:\n  ${NOPE}: a\n", "'NOPE' is not set");
    assertFails(MINIMAL + "role_mappings:\n  a: 1\n", "role_mappings.a");
  }

  @Test
  void readsVariablesAndMissesUnknownOnes() {
    assertThat(load(MINIMAL.replace("//db", "//${DB_HOST}"), Map.of()).source().host())
        .isEqualTo("from-env");
    assertFails(MINIMAL.replace("//db", "//${NOPE}"), "job.yaml:2: source", "'NOPE' is not set");
  }

  @Test
  void overridesWinAndAreCheckedToo() {
    var config =
        load(
            MINIMAL,
            Map.of("include.views", "true", "select.tables", "app.x", "tables.app.x.where", "a"));
    assertThat(config.include().settings()).containsExactly("views");
    assertThat(config.select().tables()).containsExactly("app.x");
    assertThat(config.tableSettings()).containsOnlyKeys("app.x");
    assertThatThrownBy(() -> load(MINIMAL, Map.of("include.view", "true")))
        .hasMessage("--set: include.view: unknown setting");
  }

  @Test
  void includeAllLeavesOutWhatMustBeNamed() {
    var all = load(MINIMAL + "include: all\n", Map.of()).include();
    assertThat(all.settings()).contains("views", "foreign_data").doesNotContain("owner", "roles");
    var more = load(MINIMAL + "include: { all: true, owner: true, views: false }\n", Map.of());
    assertThat(more.include().settings()).contains("owner", "indexes").doesNotContain("views");
    assertThat(
            load(MINIMAL + "include: all\n", Map.of("include.owner", "true")).include().settings())
        .contains("owner", "views");
  }

  @Test
  void rejectsWhatTheSchemaCannotSee() {
    assertFails(MINIMAL.replace("schemas: [app]", "schemas: []"), "at least one schema or table");
    assertFails(MINIMAL.replace("schemas: [app]", "tables: [users]"), "'users' needs a schema");
    assertFails(MINIMAL.replace("./out/v1", "."), "contains the input file");
  }

  @Test
  void rejectsSettingsThatDoNotFitTogether() {
    assertFails(
        MINIMAL.replace("./out/v1", "./out/v1\n  format: copy\n  single_file: true"),
        "copy needs psql");
    assertFails(MINIMAL + "  structure: false\n", "false needs data.tables");
    assertFails(MINIMAL + "data: { exclude_tables: [app.log] }\n", "needs data.tables");
    assertFails(
        MINIMAL + "data: { tables: [app.a], exclude_tables: [log] }\n", "'log' needs a schema");
  }

  @Test
  void theManifestSettingsHaveNoConnection() {
    assertThat(load(MINIMAL, Map.of()).resolved()).doesNotContainKeys("source", "output");
  }
}
