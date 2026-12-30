package com.bakalis.pgscrape.script;

import java.nio.charset.StandardCharsets;

/** File names for tables. Different tables never share one, also where case does not count. */
public final class FileNames {
  private FileNames() {}

  public static String of(String table) {
    var name = new StringBuilder();
    for (byte b : table.getBytes(StandardCharsets.UTF_8)) {
      char c = (char) (b & 0xff);
      if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.') {
        name.append(c);
      } else {
        name.append("%%%02x".formatted((int) c));
      }
    }
    return name.toString();
  }
}
