package com.bakalis.pgscrape.cli;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.data.RowReader.Large;
import com.bakalis.pgscrape.snapshot.Login;
import java.io.PrintWriter;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import picocli.CommandLine.Option;

/** Tables above data.max_rows are only read if somebody says so. */
final class LargeTables {
  private static final int ABOVE_MAX_ROWS = 5;

  /** For each byte that a table has on disk, while the files are written. */
  private static final int DISK_PER_BYTE = 5;

  @Option(
      names = "--allow-large-tables",
      description = "Read tables above data.max_rows without asking")
  boolean allowed;

  private final Set<String> confirmed = new HashSet<>();

  /** Ends an attempt, so that no transaction stays open while somebody thinks. */
  static final class Found extends RuntimeException {
    private final transient Login login;
    private final transient List<Large> tables;

    private Found(Login login, List<Large> tables) {
      super(null, null, false, false);
      this.login = login;
      this.tables = tables;
    }
  }

  void check(Login login, List<Large> tables) {
    var open = tables.stream().filter(t -> !confirmed.contains(key(login, t))).toList();
    if (!open.isEmpty()) {
      throw new Found(login, open);
    }
  }

  /** Returns if the tables may be read. */
  void confirm(Found found, JobConfig config, Environment environment, PrintWriter err) {
    String names = found.tables.stream().map(Large::table).collect(Collectors.joining(", "));
    var stopped =
        new PgscrapeException(
            "More than data.max_rows ("
                + config.data().maxRows()
                + ") rows: "
                + names
                + ". Add the table to data.exclude_tables, filter it with where, raise the limit,"
                + " or give --allow-large-tables.",
            ABOVE_MAX_ROWS,
            null);
    if (!allowed && !environment.terminal().isInteractive()) {
      throw stopped;
    }
    err.println(warning(found.login.address().toString(), found.tables, config));
    err.flush();
    if (!allowed) {
      String answer = environment.terminal().readLine("Read these tables anyway? [y/N] ");
      if (answer == null || !answer.strip().toLowerCase().matches("y|yes")) {
        throw stopped;
      }
    }
    found.tables.forEach(table -> confirmed.add(key(found.login, table)));
  }

  static String warning(String database, List<Large> tables, JobConfig config) {
    return warning(database, tables, config.data().maxRows());
  }

  static String warning(String database, List<Large> tables, long limit) {
    var text = new StringBuilder("warning: tables above data.max_rows (" + limit + ") on ");
    text.append(database).append(":\n");
    long bytes = 0;
    for (Large table : tables) {
      bytes += table.bytes();
      text.append("  ").append(table.table()).append(": ");
      text.append(
          table.estimatedRows() > limit
              ? "about %,d rows, ".formatted(table.estimatedRows())
              : "number of rows not known, ");
      text.append(size(table.bytes()));
      text.append(table.filtered() ? ", before the where filter\n" : "\n");
    }
    text.append("Reading them can take long, and keeps a transaction open on that database.\n");
    text.append(
        "With temporary files, this can need %s of disk space."
            .formatted(size(bytes * DISK_PER_BYTE)));
    return text.toString();
  }

  private static String size(long bytes) {
    long mega = 1 << 20;
    return bytes < 1024 * mega
        ? Math.max(1, bytes / mega) + " MB"
        : "%.1f GB".formatted(bytes / (1024.0 * mega));
  }

  private static String key(Login login, Large table) {
    return login.address() + " " + table.table();
  }
}
