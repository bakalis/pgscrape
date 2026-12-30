package com.bakalis.pgscrape.schemadiff;

import static org.assertj.core.api.Assertions.assertThat;

import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.config.JobConfig.Locks;
import com.bakalis.pgscrape.data.Relations.TableName;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SchemaDiffTest {
  @Test
  void onlyTypesThatHoldEveryOldValueAreLossless() {
    for (var pair :
        List.of(
            "integer>bigint",
            "smallint>numeric",
            "character varying(5)>text",
            "character varying(5)>character varying(9)",
            "character varying>text",
            "text>character varying")) {
      var types = pair.split(">");
      assertThat(SchemaDiff.isLossless(types[0], types[1])).as(pair).isTrue();
      assertThat(SchemaDiff.isLossless(types[1], types[0]))
          .as("not " + pair)
          .isEqualTo(!pair.contains("(") && !pair.contains("int"));
    }
    assertThat(SchemaDiff.isLossless("numeric", "numeric(5,2)")).isFalse();
    assertThat(SchemaDiff.isLossless("text", "integer")).isFalse();
    assertThat(SchemaDiff.isLossless("numeric(5,2)", "text")).isFalse();
  }

  @Test
  void aRenamedColumnIsFoundInExpressionsButNotInTexts() {
    var names = Map.of("old", "new", "Key", "order");
    assertThat(
            Renames.replaceColumns(
                "((old > 5) AND (older <> 'old') AND (\"Key\" = E'it\\'s old') AND (f(old) = 'it''s old'))",
                names))
        .isEqualTo(
            "((new > 5) AND (older <> 'old') AND (\"order\" = E'it\\'s old') AND (f(new) = 'it''s old'))");
  }

  @Test
  void namesAreQuotedAsPostgresDoes() {
    assertThat(Renames.quoted(new TableName("cfg", "user"))).isEqualTo("cfg.\"user\"");
    assertThat(Renames.quoted("between")).isEqualTo("\"between\"");
    assertThat(Renames.quoted("name")).isEqualTo("name");
    assertThat(Renames.quoted("a\"B")).isEqualTo("\"a\"\"B\"");
  }

  @Test
  void aChangeNamesEverySettingItNeeds() {
    var change = new Change("table a.b: gone", Locks.BRIEF, "drop", null);
    assertThat(change.line()).isEqualTo("table a.b: gone (brief lock, drop)");
    assertThat(change.notAllowed(settings(Locks.NONE, Set.of())))
        .isEqualTo(
            "table a.b: gone. It needs diff.locks: brief and diff.allow_destructive: [drop].");
    assertThat(change.notAllowed(settings(Locks.ANY, Set.of("rewrite"))))
        .isEqualTo("table a.b: gone. It needs diff.allow_destructive: [drop].");
    assertThat(change.notAllowed(settings(Locks.BRIEF, Set.of("all")))).isNull();
  }

  private static JobConfig.Diff settings(Locks locks, Set<String> destructive) {
    return new JobConfig.Diff(locks, "2s", false, destructive);
  }
}
