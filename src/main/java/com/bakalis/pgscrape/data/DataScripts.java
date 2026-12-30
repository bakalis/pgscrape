package com.bakalis.pgscrape.data;

import com.bakalis.pgscrape.data.TableRows.Column;
import com.bakalis.pgscrape.snapshot.SqlText;
import java.io.IOException;
import java.io.Writer;
import java.util.List;
import java.util.stream.Collectors;

/** SQL that loads rows into empty tables. */
public final class DataScripts {
  /** Small enough to read, large enough to load quickly. */
  private static final int ROWS_PER_STATEMENT = 500;

  private DataScripts() {}

  public static void insert(TableRows table, Writer out) throws IOException {
    if (table.columns().isEmpty()) {
      for (int i = 0; i < table.rows().size(); i++) {
        out.write("INSERT INTO " + name(table) + " DEFAULT VALUES;\n");
      }
      return;
    }
    String identity =
        table.columns().stream().anyMatch(Column::identity) ? " OVERRIDING SYSTEM VALUE" : "";
    String start =
        "INSERT INTO " + name(table) + " (" + columns(table) + ")" + identity + " VALUES\n";
    int size = table.rows().size();
    int i = 0;
    for (List<String> row : table.rows()) {
      out.write(i % ROWS_PER_STATEMENT == 0 ? start + "  (" : "  (");
      for (int c = 0; c < row.size(); c++) {
        out.write(c == 0 ? "" : ", ");
        out.write(value(table.columns().get(c), row.get(c)));
      }
      i++;
      out.write(i < size && i % ROWS_PER_STATEMENT != 0 ? "),\n" : ");\n");
    }
  }

  /** For psql only: the rows follow the command. */
  public static void copy(TableRows table, Writer out) throws IOException {
    out.write("COPY " + name(table));
    if (!table.columns().isEmpty()) {
      out.write(" (" + columns(table) + ")");
    }
    out.write(" FROM stdin;\n");
    for (List<String> row : table.rows()) {
      out.write(row.stream().map(DataScripts::copyValue).collect(Collectors.joining("\t")));
      out.write('\n');
    }
    out.write("\\.\n");
  }

  private static String copyValue(String value) {
    return value == null
        ? "\\N"
        : value
            .replace("\\", "\\\\")
            .replace("\t", "\\t")
            .replace("\n", "\\n")
            .replace("\r", "\\r");
  }

  public static String value(Column column, String value) {
    if (value == null) {
      return "NULL";
    }
    boolean bare = column.plain() && value.matches("-?\\d+(\\.\\d+)?|true|false");
    return bare ? value : SqlText.literal(value);
  }

  public static String name(TableRows table) {
    return SqlText.name(table.table().schema(), table.table().name());
  }

  private static String columns(TableRows table) {
    return table.columns().stream()
        .map(column -> SqlText.name(column.name()))
        .collect(Collectors.joining(", "));
  }
}
