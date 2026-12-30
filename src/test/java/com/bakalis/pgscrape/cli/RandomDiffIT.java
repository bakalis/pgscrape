package com.bakalis.pgscrape.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Turns random schemas into others. A failure names its seed: run it alone with -Dpg.seeds=17-17,
 * or more of them with -Dpg.seeds=1-200.
 */
@ParameterizedClass
@MethodSource("versions")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RandomDiffIT extends ServerTests {
  private static final String ALL = "{ schemas: [cfg] }";

  static LongStream seeds() {
    var range = System.getProperty("pg.seeds", "1-15").split("-");
    return LongStream.rangeClosed(Long.parseLong(range[0]), Long.parseLong(range[1]));
  }

  @Override
  void prepare() throws Exception {
    execute("postgres", "CREATE ROLE reader; CREATE ROLE writer; CREATE ROLE owner1");
  }

  @ParameterizedTest
  @MethodSource("seeds")
  void oneBecomesTheOther(long seed) throws Exception {
    var options =
        with(
            pair(
                "GRANT USAGE ON SCHEMA cfg TO owner1;",
                RandomSchema.sql(-seed, false),
                RandomSchema.sql(seed, true)),
            ObjectDiffIT.EVERYTHING);
    options = with(options, set("diff.target_triggers", "disable"));
    succeeds(run("diff", ALL, ObjectDiffIT.KINDS, options));
    succeeds(run("apply", ALL, ObjectDiffIT.KINDS, with(options, "--yes")));
    succeeds(run("verify", ALL, ObjectDiffIT.KINDS, options));
    assertThat(run("diff", ALL, ObjectDiffIT.KINDS, options).out()).contains("Nothing differs.");
    String left = options[0].substring(options[0].lastIndexOf('/') + 1);
    var expected = lines(left);
    var actual = lines(right);
    var missing = new ArrayList<>(expected);
    actual.forEach(missing::remove);
    var extra = new ArrayList<>(actual);
    expected.forEach(extra::remove);
    assertThat(List.of("missing: " + missing, "extra: " + extra))
        .containsExactly("missing: []", "extra: []");
  }

  /** The order of columns can differ, and with it the order of the lines. */
  private List<String> lines(String database) {
    return Arrays.stream(structure(database).split("\n"))
        .map(line -> line.replaceAll(",$", ""))
        // The order of these means nothing.
        .map(line -> line.replaceAll("^(CREATE STATISTICS .* ON )(\\w+), id FROM", "$1id, $2 FROM"))
        .filter(line -> !line.startsWith("--"))
        .sorted()
        .toList();
  }
}
