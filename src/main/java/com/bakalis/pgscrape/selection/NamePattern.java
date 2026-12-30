package com.bakalis.pgscrape.selection;

import java.util.regex.Pattern;

/** A name in which `*` stands for any text. */
public record NamePattern(String text, Pattern pattern) {
  public static NamePattern of(String text) {
    var regex = new StringBuilder();
    for (String part : text.split("\\*", -1)) {
      regex.append(regex.isEmpty() ? "" : ".*").append(Pattern.quote(part));
    }
    return new NamePattern(text, Pattern.compile(regex.toString(), Pattern.DOTALL));
  }

  public boolean matches(String name) {
    return pattern.matcher(name).matches();
  }
}
