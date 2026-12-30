package com.bakalis.pgscrape.data;

import com.bakalis.pgscrape.catalog.DbObject;
import java.util.Collection;
import java.util.List;

/**
 * The rows of one table, in PostgreSQL's text form.
 *
 * @param key the names of the columns that identify a row; empty if there are none
 * @param rows in key order, or sorted by their text if there is no key; null means SQL NULL
 */
public record TableRows(
    DbObject table, List<Column> columns, List<String> key, Collection<List<String>> rows) {

  /**
   * {@code plain} is true if the text of a value can stand in SQL without quotes. {@code baseType}
   * lacks the length, because a cast to a length cuts values off without a word.
   */
  public record Column(
      String name,
      String type,
      String baseType,
      boolean plain,
      boolean builtIn,
      boolean identity,
      boolean alwaysIdentity) {

    public Column named(String other) {
      return new Column(other, type, baseType, plain, builtIn, identity, alwaysIdentity);
    }

    /** SQL for the value as text, exactly as rows are read. {@code reference} is the column. */
    public String asText(String reference) {
      // A type of the user's can have its own cast to text, which is for people.
      return builtIn
          ? reference + "::text"
          : "CASE WHEN "
              + reference
              + " IS NOT DISTINCT FROM NULL THEN NULL"
              + " ELSE format('%s', "
              + reference
              + ") END";
    }
  }
}
