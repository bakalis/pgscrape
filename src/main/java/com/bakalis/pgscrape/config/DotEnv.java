package com.bakalis.pgscrape.config;

import com.bakalis.pgscrape.PgscrapeException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads variables from the file .env next to an input file. Its messages never repeat a value. */
public final class DotEnv {
  private static final Pattern LINE =
      Pattern.compile("\\s*(?:export\\s+)?([A-Za-z_][A-Za-z0-9_]*)=(.*)");

  /** In quotes, or without spaces; then only a comment can follow. */
  private static final Pattern VALUE =
      Pattern.compile(
          "(?:'([^']*)'|\"((?:[^\"\\\\]|\\\\.)*)\"|([^\\s'\"]\\S*)?)\\s*(?:(?<=\\s)#.*)?");

  private DotEnv() {}

  /** The variables with those of the file. One that is set already stays as it is. */
  public static Map<String, String> with(Map<String, String> variables, Path inputFile) {
    Path file = inputFile.toAbsolutePath().resolveSibling(".env");
    if (!Files.isRegularFile(file)) {
      return variables;
    }
    List<String> lines;
    try {
      lines = Files.readAllLines(file);
    } catch (IOException e) {
      throw new PgscrapeException("Cannot read " + file + ": " + e, 2, e);
    }
    var all = new HashMap<String, String>();
    for (int i = 0; i < lines.size(); i++) {
      String line = i == 0 ? lines.get(i).replaceFirst("^\uFEFF", "") : lines.get(i);
      if (line.isBlank() || line.stripLeading().startsWith("#")) {
        continue;
      }
      Matcher assignment = LINE.matcher(line);
      if (!assignment.matches()) {
        throw new PgscrapeException(file + ":" + (i + 1) + ": must look like NAME=value", 2, null);
      }
      Matcher value = VALUE.matcher(assignment.group(2));
      if (!value.matches()) {
        throw new PgscrapeException(
            "%s:%d: the value of %s needs quotes around all of it, such as '...'"
                .formatted(file, i + 1, assignment.group(1)),
            2,
            null);
      }
      all.put(assignment.group(1), text(value));
    }
    all.putAll(variables);
    return Map.copyOf(all);
  }

  private static String text(Matcher value) {
    if (value.group(1) != null) {
      return value.group(1);
    }
    if (value.group(2) != null) {
      // As in a shell, where any other backslash stays.
      return value.group(2).replaceAll("\\\\([\"\\\\$`])", "$1");
    }
    return value.group(3) == null ? "" : value.group(3);
  }
}
