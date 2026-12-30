package com.bakalis.pgscrape.structure;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PgToolsTest {
  @Test
  void changedLineEndsAreUndoneButThoseOfAFunctionStay() {
    String sql = "--\n-- PostgreSQL database dump\nAS 'one\r\ntwo'\n";
    assertThat(PgTools.unixLines(sql)).isEqualTo(sql);
    assertThat(PgTools.unixLines(sql.replace("\n", "\r\n"))).isEqualTo(sql);
    assertThat(PgTools.unixLines("")).isEmpty();
  }

  @Test
  void onWindowsNoArgumentHasQuotesOrSpaces() {
    assertThat(PgTools.pattern("My \"app\"", false)).isEqualTo("\"My \"\"app\"\"\"");
    assertThat(PgTools.pattern("My \"app\"", true)).isEqualTo("?y??app?");
    assertThat(PgTools.pattern("app_1", true)).isEqualTo("app_1");
  }
}
