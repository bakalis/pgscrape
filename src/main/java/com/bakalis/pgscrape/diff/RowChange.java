package com.bakalis.pgscrape.diff;

import java.util.List;

/**
 * What happens to one row.
 *
 * @param before null for an insert
 * @param after null for a delete; ignored columns keep the value they have
 * @param columns positions of the columns an update changes, else empty
 */
public record RowChange(
    Kind kind, TableDiff table, List<String> before, List<String> after, List<Integer> columns) {

  /** In the order they run unless something forces another. */
  public enum Kind {
    INSERT,
    UPDATE,
    DELETE
  }
}
