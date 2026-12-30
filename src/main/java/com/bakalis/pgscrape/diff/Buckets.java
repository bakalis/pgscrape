package com.bakalis.pgscrape.diff;

import com.bakalis.pgscrape.data.LargeRows;
import com.bakalis.pgscrape.data.StoredRows;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.Supplier;

/**
 * Compares two tables that are too large for the memory. Each row goes to a file chosen by its key,
 * so rows with the same key meet in the same pair of files, in whatever order the tables are.
 */
public final class Buckets {
  private static final int MOST_FILES = 512;

  /** {@code number} is the place of the row in its table. */
  public record Row(int number, List<String> values) {}

  /** Gets all rows of both tables that share some keys. */
  public interface Pair {
    void accept(List<Row> left, List<Row> right);
  }

  private Buckets() {}

  public static void forEach(
      Collection<List<String>> left,
      int[] leftKey,
      Collection<List<String>> right,
      int[] rightKey,
      Supplier<Path> files,
      Pair action) {
    // In memory, text takes several times the room it has in a file.
    long portion = Math.max(4L << 20, Runtime.getRuntime().maxMemory() / 32);
    int count =
        (int)
            Math.clamp(
                (LargeRows.bytes(left) + LargeRows.bytes(right)) / portion + 1, 1L, MOST_FILES);
    try {
      var leftFiles = split(left, leftKey, count, files);
      var rightFiles = split(right, rightKey, count, files);
      for (int i = 0; i < count; i++) {
        action.accept(rows(leftFiles.get(i)), rows(rightFiles.get(i)));
        Files.delete(leftFiles.get(i));
        Files.delete(rightFiles.get(i));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static List<Path> split(
      Collection<List<String>> rows, int[] key, int count, Supplier<Path> files)
      throws IOException {
    var paths = new ArrayList<Path>();
    var writers = new ArrayList<Writer>();
    try {
      for (int i = 0; i < count; i++) {
        paths.add(files.get());
        writers.add(Files.newBufferedWriter(paths.getLast()));
      }
      int number = 0;
      for (var row : rows) {
        int hash = TableData.pick(row, key).hashCode() * 0x9E3779B9;
        var numbered = new ArrayList<>(row);
        numbered.add(String.valueOf(number++));
        StoredRows.write(
            numbered, writers.get(Integer.remainderUnsigned(hash ^ hash >>> 16, count)));
      }
    } finally {
      for (Writer writer : writers) {
        writer.close();
      }
    }
    return paths;
  }

  private static List<Row> rows(Path file) {
    var rows = new ArrayList<Row>();
    for (var row : new StoredRows(file, 0, 0)) {
      rows.add(new Row(Integer.parseInt(row.getLast()), row.subList(0, row.size() - 1)));
    }
    return rows;
  }
}
