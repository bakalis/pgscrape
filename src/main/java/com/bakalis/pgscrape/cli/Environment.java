package com.bakalis.pgscrape.cli;

import com.bakalis.pgscrape.snapshot.Terminal;
import com.bakalis.pgscrape.structure.ProcessRunner;
import java.util.Map;

/** Everything outside the program that the commands use. */
record Environment(Map<String, String> variables, Terminal terminal, ProcessRunner processes) {}
