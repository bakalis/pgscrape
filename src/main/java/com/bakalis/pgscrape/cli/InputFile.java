package com.bakalis.pgscrape.cli;

import java.nio.file.Path;
import picocli.CommandLine.Parameters;

/** The one input file that describes a job. */
class InputFile {
  @Parameters(
      arity = "0..1",
      paramLabel = "<file>",
      defaultValue = "pgscrape.yaml",
      description = "Input file (default: ./pgscrape.yaml)")
  Path path;
}
