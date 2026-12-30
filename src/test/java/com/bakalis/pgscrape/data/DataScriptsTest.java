package com.bakalis.pgscrape.data;

import static org.assertj.core.api.Assertions.assertThat;

import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.catalog.ObjectId;
import com.bakalis.pgscrape.data.TableRows.Column;
import java.io.IOException;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class DataScriptsTest {
  private static final DbObject TABLE =
      new DbObject(new ObjectId(1259, 20000), Kind.TABLE, "app", "t", null, null, "", false);

  private static TableRows rows(boolean identity, List<List<String>> rows) {
    var columns =
        List.of(
            new Column("id", "integer", "integer", true, true, identity, false),
            new Column("a \"b", "text", "text", false, true, false, false));
    return new TableRows(TABLE, columns, List.of("id"), rows);
  }

  @Test
  void writesReadableInserts() throws IOException {
    assertThat(insert(rows(true, List.of(List.of("1", "it's"), Arrays.asList("-2", null)))))
        .isEqualTo(
            """
            INSERT INTO "app"."t" ("id", "a ""b") OVERRIDING SYSTEM VALUE VALUES
              (1, 'it''s'),
              (-2, NULL);
            """);
  }

  @Test
  void quotesWhatIsNotAPlainNumber() throws IOException {
    var number = new Column("n", "numeric", "numeric", true, true, false, false);
    assertThat(DataScripts.value(number, "NaN")).isEqualTo("'NaN'");
    assertThat(DataScripts.value(number, "1.50")).isEqualTo("1.50");
    assertThat(DataScripts.value(new Column("t", "text", "text", false, true, false, false), "1"))
        .isEqualTo("'1'");
    assertThat(
            DataScripts.value(new Column("t", "text", "text", false, true, false, false), "a\\b"))
        .isEqualTo("E'a\\\\b'");
  }

  @Test
  void splitsLongTables() throws IOException {
    var many = IntStream.range(0, 1001).mapToObj(i -> List.of("" + i, "x")).toList();
    assertThat(insert(rows(false, many)).split("INSERT INTO", -1)).hasSize(4);
  }

  @Test
  void escapesCopyRows() throws IOException {
    assertThat(copy(rows(false, List.of(Arrays.asList(null, "a\tb\\\n")))))
        .isEqualTo(
            "COPY \"app\".\"t\" (\"id\", \"a \"\"b\") FROM stdin;\n\\N\ta\\tb\\\\\\n\n\\.\n");
  }

  private static String insert(TableRows rows) throws IOException {
    var out = new StringWriter();
    DataScripts.insert(rows, out);
    return out.toString();
  }

  private static String copy(TableRows rows) throws IOException {
    var out = new StringWriter();
    DataScripts.copy(rows, out);
    return out.toString();
  }

  /** As COLLATE "C" does with UTF-8: by code point. */
  @Test
  void textIsSortedAsInTheDatabase() throws IOException {
    var texts = new ArrayList<>(List.of("😀", "\uffee", "b", "ab", "", "a", "é", "😁"));
    texts.sort(RowReader::compareText);
    assertThat(texts).containsExactly("", "a", "ab", "b", "é", "\uffee", "😀", "😁");
  }
}
