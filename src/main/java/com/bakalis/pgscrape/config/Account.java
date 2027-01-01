package com.bakalis.pgscrape.config;

import java.util.List;

/**
 * Who connects to a database, as far as the input file says. Its text form hides the password.
 *
 * @param username null if it is not given
 * @param password null if it is not given
 * @param unset environment variables that they name and that do not exist
 */
public record Account(String username, String password, List<String> unset) {
  public static final Account NONE = new Account(null, null, List.of());

  @Override
  public String toString() {
    return "Account[" + username + "]";
  }
}
