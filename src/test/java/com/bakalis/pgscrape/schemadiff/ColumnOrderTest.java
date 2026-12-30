package com.bakalis.pgscrape.schemadiff;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ColumnOrderTest {
  @Test
  void theOrderOfColumnsInStatisticsDoesNotCount() {
    assertThat(
            ColumnOrder.statistics(
                "CREATE STATISTICS c.\" ON \" (mcv) ON b, \"a, x\", f(b, a), ((b || ' FROM '::text)) FROM c.t target 5"))
        .isEqualTo(
            "CREATE STATISTICS c.\" ON \" (mcv) ON \"a, x\", ((b || ' FROM '::text)), b, f(b, a) FROM c.t target 5");
  }

  @Test
  void norInPublications() {
    assertThat(ColumnOrder.member("TABLE c.\"t (\" (b, a) WHERE (b > a)"))
        .isEqualTo("TABLE c.\"t (\" (a, b) WHERE (b > a)");
    assertThat(ColumnOrder.member("TABLE c.t WHERE (f(b, a))"))
        .isEqualTo("TABLE c.t WHERE (f(b, a))");
    assertThat(ColumnOrder.member("TABLE c.t")).isEqualTo("TABLE c.t");
  }
}
