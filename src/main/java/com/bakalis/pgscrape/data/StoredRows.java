package com.bakalis.pgscrape.data;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Rows in a file, one on each line, for a table that is too large for the memory. */
public final class StoredRows extends LargeRows {
  private static final JsonMapper JSON = JsonMapper.shared();

  private final Path file;
  private final int skipped;
  private final int size;

  /**
   * @param skipped lines before the first row
   */
  public StoredRows(Path file, int skipped, long size) {
    this.file = file;
    this.skipped = skipped;
    this.size = Math.toIntExact(size);
  }

  public static void write(List<String> row, Writer out) throws IOException {
    out.write(JSON.writeValueAsString(row));
    out.write('\n');
  }

  @Override
  long bytes() {
    try {
      return Files.size(file);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public int size() {
    return size;
  }

  /** Read it to the end, which closes the file. */
  @Override
  public Iterator<List<String>> iterator() {
    try {
      var in = Files.newBufferedReader(file);
      for (int i = 0; i < skipped; i++) {
        in.readLine();
      }
      return new Lines(in);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static final class Lines implements Iterator<List<String>> {
    private final BufferedReader in;
    private String next;

    Lines(BufferedReader in) {
      this.in = in;
      advance();
    }

    private void advance() {
      try {
        next = in.readLine();
        if (next == null) {
          in.close();
        }
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    @Override
    public boolean hasNext() {
      return next != null;
    }

    @Override
    public List<String> next() {
      if (next == null) {
        throw new NoSuchElementException();
      }
      List<String> row = JSON.readValue(next, new TypeReference<ArrayList<String>>() {});
      advance();
      return row;
    }
  }
}
