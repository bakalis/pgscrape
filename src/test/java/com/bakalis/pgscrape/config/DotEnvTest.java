package com.bakalis.pgscrape.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.bakalis.pgscrape.PgscrapeException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DotEnvTest {
  @TempDir Path folder;

  private Map<String, String> read(String text, Map<String, String> variables) throws IOException {
    Files.writeString(folder.resolve(".env"), text);
    return DotEnv.with(variables, folder.resolve("job.yaml"));
  }

  @Test
  void valuesAreReadAsInAShell() throws IOException {
    assertThat(
            read(
                """
                \uFEFFFIRST=1
                # comment=no

                export PLAIN=p#ss=w$rd\\n
                  COMMENT=x # not this
                SINGLE='a "b" # \\ $c'  # comment
                DOUBLE="it's \\"q\\" \\\\ \\$x \\n"
                EMPTY=
                NOTHING= # comment
                QUOTED=''
                LAST=1
                LAST=ünï
                """
                    .replace("\n", "\r\n"),
                Map.of()))
        .isEqualTo(
            Map.ofEntries(
                Map.entry("FIRST", "1"),
                Map.entry("PLAIN", "p#ss=w$rd\\n"),
                Map.entry("COMMENT", "x"),
                Map.entry("SINGLE", "a \"b\" # \\ $c"),
                Map.entry("DOUBLE", "it's \"q\" \\ $x \\n"),
                Map.entry("EMPTY", ""),
                Map.entry("NOTHING", ""),
                Map.entry("QUOTED", ""),
                Map.entry("LAST", "ünï")));
  }

  @Test
  void realVariablesWin() throws IOException {
    assertThat(read("A=file\nB=file\n", Map.of("A", "real", "C", "real")))
        .isEqualTo(Map.of("A", "real", "B", "file", "C", "real"));
    Files.delete(folder.resolve(".env"));
    assertThat(DotEnv.with(Map.of("A", "real"), folder.resolve("job.yaml")))
        .isEqualTo(Map.of("A", "real"));
  }

  @Test
  void aMistakeNamesItsLineButNotTheValue() {
    for (String line :
        new String[] {
          "P=hunter2 more",
          "P='hunter2",
          "P=\"hunter2\"x",
          "P 'hunter2'",
          "export A=hunter2 B=x",
          "P= hunter2"
        }) {
      assertThatThrownBy(() -> read("A=1\n" + line + "\n", Map.of()))
          .isInstanceOfSatisfying(
              PgscrapeException.class, e -> assertThat(e.exitCode()).isEqualTo(2))
          .hasMessageContaining(".env:2: ")
          .hasMessageNotContaining("hunter2");
    }
  }
}
