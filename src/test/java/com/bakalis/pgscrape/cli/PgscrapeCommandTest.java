package com.bakalis.pgscrape.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.bakalis.pgscrape.data.RowReader;
import com.bakalis.pgscrape.snapshot.Terminal;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PgscrapeCommandTest {
  private static final String JOB =
      """
      version: 1
      source: postgresql://a/app
      output: { folder: ./out }
      select: { schemas: [app] }
      """;

  @TempDir Path folder;
  private final StringWriter out = new StringWriter();
  private final StringWriter err = new StringWriter();

  private int run(String... args) {
    var nobody =
        new Terminal() {
          @Override
          public boolean isInteractive() {
            return false;
          }

          @Override
          public String readLine(String prompt) {
            throw new AssertionError("asked: " + prompt);
          }

          @Override
          public char[] readPassword(String prompt) {
            throw new AssertionError("asked: " + prompt);
          }
        };
    var environment =
        new Environment(
            Map.of(),
            nobody,
            (command, variables) -> {
              throw new AssertionError("ran: " + command);
            });
    return PgscrapeCommand.commandLine(environment)
        .setOut(new PrintWriter(out))
        .setErr(new PrintWriter(err))
        .execute(args);
  }

  @Test
  void helpListsEveryCommand() {
    assertThat(run("--help")).isZero();
    assertThat(out.toString()).contains("init", "inspect", "export", "diff", "apply", "verify");
  }

  @ParameterizedTest
  @ValueSource(strings = {"diff", "apply", "verify"})
  void commandsNeedTheirOtherDatabase(String command) throws IOException {
    Path file = folder.resolve("job.yaml");
    Files.writeString(file, JOB);
    assertThat(run(command, file.toString())).isEqualTo(2);
    assertThat(err.toString()).contains(command + " needs a");
  }

  @ParameterizedTest
  @ValueSource(strings = {"apply", "verify"})
  void theSourceIsNeverTheTarget(String command) throws IOException {
    Path file = folder.resolve("job.yaml");
    Files.writeString(file, JOB + "target: postgresql://A:5432/app\n");
    assertThat(run(command, file.toString())).isEqualTo(2);
    assertThat(err.toString()).contains("is the source");
  }

  @Test
  void applyWithoutAPersonNeedsYes() throws IOException {
    Path file = folder.resolve("job.yaml");
    Files.writeString(file, JOB + "target: postgresql://b/app\n");
    assertThat(run("apply", file.toString())).isEqualTo(2);
    assertThat(err.toString()).contains("--yes");
  }

  @Test
  void unknownOptionReturnsTwo() {
    assertThat(run("export", "--no-such-option")).isEqualTo(2);
    assertThat(err.toString()).contains("--no-such-option");
  }

  @Test
  void initNeverOverwrites() throws IOException {
    String file = folder.resolve("job.yaml").toString();
    assertThat(run("init", file)).isZero();
    Files.writeString(Path.of(file), "mine");
    assertThat(run("init", file)).isEqualTo(2);
    assertThat(Path.of(file)).hasContent("mine");
  }

  @Test
  void withoutATerminalOrPasswordItReturnsTwo() {
    String file = folder.resolve("job.yaml").toString();
    run("init", file);
    assertThat(run("export", file, "--username", "alice")).isEqualTo(2);
    assertThat(err.toString()).contains("PGSCRAPE_SOURCE_PASSWORD");
  }

  @Test
  void aMissingInputFileReturnsTwo() {
    assertThat(run("inspect", folder.resolve("no.yaml").toString())).isEqualTo(2);
  }

  @Test
  void theLineOfAnErrorIsFoundInEveryLanguage() {
    assertThat(
            ApplyCommand.lastLine(
                "psql:C:\\out\\run.sql:12: HINWEIS:  a\npsql:C:\\out\\run.sql:40: FEHLER:  b"))
        .isEqualTo(40);
    assertThat(ApplyCommand.lastLine("psql: Fehler")).isZero();
  }

  @Test
  void theWarningForLargeTablesSaysWhatTheyNeed() {
    long giga = 1L << 30;
    var small = new RowReader.Large("app.a", 250_000, giga / 100, true);
    var huge = new RowReader.Large("app.b", -1, 2 * giga, false);
    assertThat(LargeTables.warning("db", List.of(small), 100_000))
        .contains(
            "app.a: about 250,000 rows, 10 MB, before the where filter", "need 51 MB of disk");
    assertThat(LargeTables.warning("db", List.of(huge), 100_000))
        .contains("app.b: number of rows not known, 2.0 GB\n", "need 10.0 GB of disk");
  }
}
