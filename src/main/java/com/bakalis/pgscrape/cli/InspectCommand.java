package com.bakalis.pgscrape.cli;

import com.bakalis.pgscrape.Json;
import com.bakalis.pgscrape.catalog.CatalogReader;
import com.bakalis.pgscrape.selection.Inspection;
import com.bakalis.pgscrape.snapshot.Snapshot;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

@Command(name = "inspect", description = "Shows what is related to the selected tables")
final class InspectCommand implements Callable<Integer> {
  @ParentCommand PgscrapeCommand parent;
  @Mixin JobOptions job;
  @Spec CommandSpec spec;

  @Option(names = "--json", description = "Print the result as JSON")
  boolean json;

  @Override
  public Integer call() {
    var config = job.config(parent.environment);
    var login = job.sourceLogin(config, job.logins(parent.environment));
    Inspection inspection;
    try (var snapshot = Snapshot.open(login)) {
      inspection = Inspection.of(CatalogReader.read(snapshot), config);
    }
    var out = spec.commandLine().getOut();
    out.println(json ? Json.PRETTY_ASCII.writeValueAsString(inspection) : inspection.text());
    out.flush();
    return inspection.unknown().isEmpty() ? 0 : 4;
  }
}
