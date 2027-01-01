package com.bakalis.pgscrape.snapshot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.Platform;
import com.bakalis.pgscrape.config.Account;
import com.bakalis.pgscrape.config.Address;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class LoginFinderTest {
  private static final Address DB = new Address("db", 5432, "app", null, Map.of());

  @TempDir Path home;
  private final List<String> prompts = new ArrayList<>();

  private Terminal terminal(boolean interactive) {
    return new Terminal() {
      @Override
      public boolean isInteractive() {
        return interactive;
      }

      @Override
      public String readLine(String prompt) {
        prompts.add(prompt);
        return "typed-user";
      }

      @Override
      public char[] readPassword(String prompt) {
        prompts.add(prompt);
        return "typed".toCharArray();
      }
    };
  }

  private Map<String, String> passwordFile(String permissions) throws IOException {
    Path file =
        Files.writeString(
            Files.createDirectories(
                    LoginFinder.passwordFile(home(), Platform.isWindows()).getParent())
                .resolve(LoginFinder.passwordFile(home(), Platform.isWindows()).getFileName()),
            "# comment\nother:5432:*:*:no\ndb:5432:*:alice:with\\:colon\n");
    if (!Platform.isWindows()) {
      Files.setPosixFilePermissions(file, PosixFilePermissions.fromString(permissions));
    }
    return home();
  }

  private Map<String, String> home() {
    return Map.of("HOME", home.toString(), "APPDATA", home.toString());
  }

  @Test
  void thePasswordFileIsWherePostgresHasIt() {
    var both = Map.of("HOME", "h", "APPDATA", "a");
    assertThat(LoginFinder.passwordFile(both, false)).isEqualTo(Path.of("h", ".pgpass"));
    assertThat(LoginFinder.passwordFile(both, true))
        .isEqualTo(Path.of("a", "postgresql", "pgpass.conf"));
    assertThat(LoginFinder.passwordFile(Map.of("HOME", "h"), true)).isNull();
    assertThat(LoginFinder.passwordFile(Map.of("PGPASSFILE", "p"), true)).isEqualTo(Path.of("p"));
  }

  @Test
  void environmentComesBeforePasswordFileBeforePrompt() throws IOException {
    var file = passwordFile("rw-------");
    var both = new java.util.HashMap<>(file);
    both.put("PGSCRAPE_SOURCE_PASSWORD", "env");
    assertThat(
            new LoginFinder(both, terminal(true), false)
                .find("source", DB, Account.NONE, "alice")
                .password())
        .isEqualTo("env");
    assertThat(
            new LoginFinder(file, terminal(true), false)
                .find("source", DB, Account.NONE, "alice")
                .password())
        .isEqualTo("with:colon");
    assertThat(prompts).isEmpty();
    assertThat(
            new LoginFinder(both, terminal(true), true)
                .find("source", DB, Account.NONE, "alice")
                .password())
        .isEqualTo("typed");
    assertThat(prompts).containsExactly("Password for alice at db:5432/app (source): ");
  }

  @Test
  @DisabledOnOs(OS.WINDOWS)
  void aPasswordFileOthersCanReadIsNotUsed() throws IOException {
    var finder = new LoginFinder(passwordFile("rw-r--r--"), terminal(true), false);
    assertThat(finder.find("source", DB, Account.NONE, "alice").password()).isEqualTo("typed");
  }

  @Test
  void withoutATerminalItStopsInsteadOfWaiting() {
    var finder = new LoginFinder(Map.of(), terminal(false), false);
    for (String user : new String[] {"alice", null}) {
      assertThatThrownBy(() -> finder.find("source", DB, Account.NONE, user))
          .isInstanceOfSatisfying(
              PgscrapeException.class, e -> assertThat(e.exitCode()).isEqualTo(2));
    }
    assertThat(prompts).isEmpty();
  }

  @Test
  void theCommandOverridesTheUsernameInTheAddress() {
    var address = new Address("db", 5432, "app", "bob", Map.of());
    var finder = new LoginFinder(Map.of(), terminal(true), false);
    assertThat(finder.find("source", address, Account.NONE, null).username()).isEqualTo("bob");
    assertThat(finder.find("source", address, Account.NONE, "alice").username()).isEqualTo("alice");
    assertThat(finder.find("source", DB, Account.NONE, null).username()).isEqualTo("typed-user");
  }

  @Test
  void theInputFileComesAfterTheEnvironmentAndBeforeThePasswordFile() throws IOException {
    var file = passwordFile("rw-------");
    var account = new Account("alice", "configured", List.of());
    var finder = new LoginFinder(file, terminal(true), false);
    assertThat(finder.find("source", DB, account, null))
        .isEqualTo(new Login(DB, "alice", "configured"));
    var both = new java.util.HashMap<>(file);
    both.put("PGSCRAPE_SOURCE_PASSWORD", "env");
    assertThat(
            new LoginFinder(both, terminal(true), false)
                .find("source", DB, account, null)
                .password())
        .isEqualTo("env");
    assertThat(
            new LoginFinder(file, terminal(true), true)
                .find("source", DB, account, null)
                .password())
        .isEqualTo("typed");
  }

  @Test
  void aPasswordInTheFileIsNotForAnotherUsername() {
    var finder = new LoginFinder(Map.of(), terminal(true), false);
    var account = new Account("alice", "configured", List.of());
    assertThat(finder.find("source", DB, account, "alice").password()).isEqualTo("configured");
    assertThat(finder.find("source", DB, account, "bob").password()).isEqualTo("typed");
    var inAddress = new Address("db", 5432, "app", "alice", Map.of());
    var alone = new Account(null, "configured", List.of());
    assertThat(finder.find("source", inAddress, alone, null).password()).isEqualTo("configured");
    assertThat(finder.find("target", inAddress, alone, "eve").password()).isEqualTo("typed");
  }

  @Test
  void anUnsetVariableIsNamed() {
    var account = new Account("alice", null, List.of("DB_PASSWORD"));
    var finder = new LoginFinder(Map.of(), terminal(false), false);
    assertThatThrownBy(() -> finder.find("target", DB, account, null))
        .hasMessageContaining("No password for the target")
        .hasMessageContaining("not set: DB_PASSWORD");
  }

  @Test
  void theTextOfALoginHidesThePassword() {
    assertThat(new Login(DB, "alice", "hunter2").toString()).doesNotContain("hunter2");
    assertThat(new Account("alice", "hunter2", List.of()).toString()).doesNotContain("hunter2");
  }
}
