package com.bakalis.pgscrape.snapshot;

import com.bakalis.pgscrape.config.Address;

/** Everything needed to connect. Its text form leaves the password out. */
public record Login(Address address, String username, String password) {
  @Override
  public String toString() {
    return username + " at " + address;
  }
}
