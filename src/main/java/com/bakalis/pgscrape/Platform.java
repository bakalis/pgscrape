package com.bakalis.pgscrape;

public final class Platform {
  private Platform() {}

  public static boolean isWindows() {
    return System.getProperty("os.name").startsWith("Windows");
  }
}
