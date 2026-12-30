package com.bakalis.pgscrape.structure;

import java.util.List;
import java.util.Map;

/** Runs external programs. The only way pgscrape starts one, so tests can fake it. */
public interface ProcessRunner {
  record Result(int exitCode, String stdout, String stderr) {}

  /** Runs to completion with these variables added. A non-zero exit is not an exception. */
  Result run(List<String> command, Map<String, String> environment);
}
