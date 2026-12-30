package com.bakalis.pgscrape.diff;

import com.bakalis.pgscrape.config.JobConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/** The human side of a diff: every change with old and new values, and what stands in the way. */
public final class DiffReport {
  /** Enough to recognise a value; the SQL files have all of it. */
  private static final int LONGEST_VALUE = 500;

  private final StringBuilder out;

  public DiffReport(String title) {
    out = new StringBuilder("# " + title + "\n");
  }

  public DiffReport text(String paragraph) {
    out.append('\n').append(paragraph).append('\n');
    return this;
  }

  /** Nothing if the list is empty. */
  public DiffReport list(String title, String introduction, List<String> lines) {
    if (!lines.isEmpty()) {
      out.append("\n## ").append(title).append("\n\n");
      if (!introduction.isEmpty()) {
        out.append(introduction).append("\n\n");
      }
      lines.forEach(line ->
          out.append("- ").append(line.replace('\n', ' ').replace("*", "\\*")).append('\n'));
    }
    return this;
  }

  public DiffReport changes(List<TableDiff> tables, JobConfig config) {
    var changed = tables.stream().filter(diff -> !diff.changes().isEmpty()).toList();
    if (changed.isEmpty()) {
      return this;
    }
    out.append("\n## Rows\n\n```text\n");
    out.append(lines(changed, config));
    out.append("```\n");
    return this;
  }

  public String markdown() {
    return out.toString();
  }

  /** Every change, as in: ~ id=4 enabled: true -> false. */
  public static String lines(List<TableDiff> tables, JobConfig config) {
    var out = new StringBuilder();
    for (TableDiff diff : tables) {
      if (diff.changes().isEmpty()) {
        continue;
      }
      out.append(diff.name().full()).append("   ").append(summary(diff)).append('\n');
      var hidden = Set.copyOf(config.table(diff.name().full()).redactColumns());
      for (RowChange change : diff.changes()) {
        out.append("  ").append(line(diff, change, hidden)).append('\n');
      }
    }
    return out.toString();
  }

  public static String summary(TableDiff diff) {
    return counted(diff.count(RowChange.Kind.INSERT), "insert")
        + ", "
        + counted(diff.count(RowChange.Kind.UPDATE), "update")
        + ", "
        + counted(diff.count(RowChange.Kind.DELETE), "delete");
  }

  private static String counted(long count, String what) {
    return count + " " + what + (count == 1 ? "" : "s");
  }

  private static String line(TableDiff diff, RowChange change, Set<String> hidden) {
    var names = diff.table().columnNames();
    if (change.kind() != RowChange.Kind.UPDATE) {
      var row = change.after() != null ? change.after() : change.before();
      return (change.after() != null ? "+ " : "- ")
          + IntStream.range(0, names.size())
              .mapToObj(i -> names.get(i) + "=" + value(row.get(i), hidden.contains(names.get(i))))
              .collect(Collectors.joining("   "));
    }
    var parts = new ArrayList<String>();
    for (int i : diff.table().positions(diff.table().key())) {
      parts.add(names.get(i) + "=" + value(change.after().get(i), hidden.contains(names.get(i))));
    }
    for (int i : change.columns()) {
      boolean hide = hidden.contains(names.get(i));
      parts.add(
          names.get(i)
              + ": "
              + (hide
                  ? "(changed, hidden)"
                  : value(change.before().get(i), false)
                      + " -> "
                      + value(change.after().get(i), false)));
    }
    return "~ " + String.join("   ", parts);
  }

  /** On one line. Quoted if it could be mistaken for something else. */
  private static String value(String value, boolean hide) {
    if (hide) {
      return "(hidden)";
    }
    if (value == null) {
      return "NULL";
    }
    String text = value;
    if (text.length() > LONGEST_VALUE) {
      text = text.substring(0, text.offsetByCodePoints(0, text.codePointCount(0, LONGEST_VALUE)));
      text += "… (" + value.length() + " characters)";
    }
    boolean plain = text.matches("[^\\s\"\\p{Cntrl}]+") && !text.equals("NULL");
    if (plain) {
      return text;
    }
    return "\""
        + text.replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t")
        + "\"";
  }
}
