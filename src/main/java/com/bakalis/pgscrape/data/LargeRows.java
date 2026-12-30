package com.bakalis.pgscrape.data;

import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.function.UnaryOperator;

/** Rows that are read again each time somebody goes through them, and never all in memory. */
public abstract class LargeRows extends AbstractCollection<List<String>> {
  /** About how much text there is. */
  abstract long bytes();

  public static boolean isLarge(Collection<List<String>> rows) {
    return rows instanceof LargeRows;
  }

  public static long bytes(Collection<List<String>> rows) {
    return rows instanceof LargeRows large ? large.bytes() : 200L * rows.size();
  }

  /** Large if the rows are. */
  public static Collection<List<String>> map(
      Collection<List<String>> rows, UnaryOperator<List<String>> change) {
    if (!isLarge(rows)) {
      return rows.stream().map(change).toList();
    }
    return new LargeRows() {
      @Override
      long bytes() {
        return bytes(rows);
      }

      @Override
      public int size() {
        return rows.size();
      }

      @Override
      public Iterator<List<String>> iterator() {
        var all = rows.iterator();
        return new Iterator<>() {
          @Override
          public boolean hasNext() {
            return all.hasNext();
          }

          @Override
          public List<String> next() {
            return change.apply(all.next());
          }
        };
      }
    };
  }

  /** Large if one of the parts is. */
  public static Collection<List<String>> concat(List<Collection<List<String>>> parts) {
    if (parts.stream().noneMatch(LargeRows::isLarge)) {
      var all = new ArrayList<List<String>>();
      parts.forEach(all::addAll);
      return all;
    }
    return new LargeRows() {
      @Override
      long bytes() {
        return parts.stream().mapToLong(LargeRows::bytes).sum();
      }

      @Override
      public int size() {
        return Math.toIntExact(parts.stream().mapToLong(Collection::size).sum());
      }

      @Override
      public Iterator<List<String>> iterator() {
        var left = parts.iterator();
        return new Iterator<>() {
          private Iterator<List<String>> current = left.next().iterator();

          @Override
          public boolean hasNext() {
            while (!current.hasNext() && left.hasNext()) {
              current = left.next().iterator();
            }
            return current.hasNext();
          }

          @Override
          public List<String> next() {
            hasNext();
            return current.next();
          }
        };
      }
    };
  }
}
