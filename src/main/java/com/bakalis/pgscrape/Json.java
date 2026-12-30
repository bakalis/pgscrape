package com.bakalis.pgscrape;

import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.core.util.DefaultIndenter;
import tools.jackson.core.util.DefaultPrettyPrinter;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

public final class Json {
  /** Jackson would end lines as the system does, but files are the same everywhere. */
  private static final DefaultPrettyPrinter PRINTER =
      new DefaultPrettyPrinter().withObjectIndenter(new DefaultIndenter("  ", "\n"));

  /** For files. */
  public static final JsonMapper PRETTY =
      JsonMapper.builder()
          .enable(SerializationFeature.INDENT_OUTPUT)
          .defaultPrettyPrinter(PRINTER)
          .build();

  /** For a terminal or pipe, which may not use UTF-8. */
  public static final JsonMapper PRETTY_ASCII =
      PRETTY.rebuild().enable(JsonWriteFeature.ESCAPE_NON_ASCII).build();

  private Json() {}
}
