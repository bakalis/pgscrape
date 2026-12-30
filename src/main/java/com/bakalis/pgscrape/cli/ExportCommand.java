package com.bakalis.pgscrape.cli;

import com.bakalis.pgscrape.catalog.CatalogReader;
import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.data.RowReader;
import com.bakalis.pgscrape.diff.TableData;
import com.bakalis.pgscrape.script.ExportScripts;
import com.bakalis.pgscrape.script.Extras;
import com.bakalis.pgscrape.script.OutputFolder;
import com.bakalis.pgscrape.script.Report;
import com.bakalis.pgscrape.script.RunFiles;
import com.bakalis.pgscrape.script.TemporaryFolder;
import com.bakalis.pgscrape.selection.Selection;
import com.bakalis.pgscrape.selection.Selector;
import com.bakalis.pgscrape.snapshot.Login;
import com.bakalis.pgscrape.snapshot.Snapshot;
import com.bakalis.pgscrape.state.StateFiles;
import com.bakalis.pgscrape.structure.StructureExporter;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

@Command(
    name = "export",
    description = "Writes SQL files that recreate the selection on a new database")
final class ExportCommand implements Callable<Integer> {
  @ParentCommand PgscrapeCommand parent;
  @Mixin JobOptions job;
  @Mixin LargeTables large;
  @Spec CommandSpec spec;

  @Option(names = "--dry-run", description = "Print the plan and write nothing")
  boolean dryRun;

  @Option(names = "--force", description = "Replace the output of an earlier run")
  boolean force;

  private record Exported(Report report, RunFiles files) {}

  @Override
  public Integer call() {
    var config = job.config(parent.environment);
    var folder = new OutputFolder(config.output().folder(), force);
    if (!dryRun) {
      folder.check();
    }
    var login = job.sourceLogin(config, job.logins(parent.environment));
    var out = spec.commandLine().getOut();
    if (dryRun) {
      try (var snapshot = Snapshot.open(login)) {
        var selection = Selector.select(CatalogReader.read(snapshot), config);
        print(selection);
        var above = new RowReader(snapshot, selection, config).aboveLimit();
        if (!above.isEmpty()) {
          out.println(LargeTables.warning(login.address().toString(), above, config));
        }
      }
      out.println("Nothing was written.");
      out.flush();
      return 0;
    }
    Exported exported;
    try (var temporary = folder.temporary()) {
      exported =
          LiveState.untilStable(
              () -> {
                temporary.clear();
                return export(config, login, temporary);
              },
              found ->
                  large.confirm(found, config, parent.environment, spec.commandLine().getErr()));
      folder.write(exported.files());
    }
    print(exported.report().selection());
    var tables = exported.report().data().tables();
    if (!tables.isEmpty()) {
      long rows = tables.stream().mapToLong(table -> table.rows().size()).sum();
      out.println("Rows: " + rows + " in " + tables.size() + " tables");
    }
    exported.report().warnings().forEach(warning -> out.println("warning: " + warning));
    out.println("Wrote " + config.output().folder() + ". Read report.md before you run run.sql.");
    out.flush();
    var unknown = exported.report().unknown();
    if (!unknown.isEmpty()) {
      var err = spec.commandLine().getErr();
      err.println("error: cannot copy these kinds of object: " + String.join(", ", unknown));
      err.flush();
      return 4;
    }
    return 0;
  }

  /** Null if the structure changed meanwhile. */
  private Exported export(JobConfig config, Login login, TemporaryFolder temporary) {
    try (var source = LiveState.open(login, config, parent.environment, large, false)) {
      var selection = source.selection;
      var data = source.rows.read(source.aboveLimit(), temporary::newFile);
      var extras = Extras.read(source.snapshot, selection, config.include());
      if (source.hasChanged()) {
        return null;
      }
      int version = source.snapshot.majorVersion();
      List<String> notes = new ArrayList<>();
      if (version < StructureExporter.RUN_AS_OWNER_SINCE
          && !selection.objects(Kind.SUBSCRIPTION).isEmpty()) {
        notes.add(
            "Subscriptions apply changes as the subscription's owner on this version. On a target"
                + " from PostgreSQL 16, set run_as_owner = true on them to keep that.");
      }
      var report = new Report(selection, source.structure, data, extras, config, notes);
      var scripts =
          new ExportScripts(selection, source.structure, data, extras, config, version).files();
      var state =
          StateFiles.of(
              source.model,
              source.copiedRelations(config),
              TableData.parts(selection, data),
              data,
              new StateFiles.Definitions(source.pgDump, source.structure.definitions()));
      var changes =
          data.tables().stream()
              .filter(table -> !table.rows().isEmpty())
              .map(table ->
                  new RunFiles.Changes(
                      table.table().schema(), table.table().name(), table.rows().size(), 0, 0))
              .toList();
      var versions = new RunFiles.Versions(PgscrapeCommand.version(), version, source.pgDump);
      return new Exported(
          report,
          RunFiles.of(
              "export", scripts, changes, List.of(), report.markdown(), state, config, versions));
    }
  }

  private void print(Selection selection) {
    var out = spec.commandLine().getOut();
    out.println("Copied: " + counts(selection.objects()));
    var omitted = selection.omitted().stream().map(Selection.Omitted::object).toList();
    out.println("Not copied: " + (omitted.isEmpty() ? "nothing" : counts(omitted)));
    if (!selection.data().isEmpty()) {
      out.println(
          "Tables with rows: "
              + String.join(
                  ", ",
                  selection.data().stream()
                      .map(id -> selection.catalog().get(id).fullName())
                      .sorted()
                      .toList()));
    }
  }

  private static String counts(List<DbObject> objects) {
    var counts = new TreeMap<Kind, Integer>();
    objects.forEach(object -> counts.merge(object.kind(), 1, Integer::sum));
    counts.remove(Kind.SCHEMA);
    return String.join(
        ", ",
        counts.entrySet().stream().map(e -> e.getValue() + " " + e.getKey().label()).toList());
  }
}
