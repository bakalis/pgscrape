package com.bakalis.pgscrape.cli;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.catalog.Catalog;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.diff.DiffPlan;
import com.bakalis.pgscrape.diff.DiffReport;
import com.bakalis.pgscrape.diff.DiffScripts;
import com.bakalis.pgscrape.diff.RowChange;
import com.bakalis.pgscrape.diff.TableDiff;
import com.bakalis.pgscrape.schemadiff.Change;
import com.bakalis.pgscrape.schemadiff.SchemaChanges;
import com.bakalis.pgscrape.script.Content;
import com.bakalis.pgscrape.script.OutputFolder;
import com.bakalis.pgscrape.script.RunFiles;
import com.bakalis.pgscrape.script.TemporaryFolder;
import com.bakalis.pgscrape.snapshot.FiringTriggers;
import com.bakalis.pgscrape.snapshot.Login;
import com.bakalis.pgscrape.state.StateFiles;
import com.bakalis.pgscrape.state.StateReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Function;
import java.util.function.Supplier;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

@Command(
    name = "diff",
    description = "Writes SQL files that bring the baseline into line with the source")
final class DiffCommand implements Callable<Integer> {
  private static final int NOT_ALLOWED = 3;
  private static final int NOT_POSSIBLE = 4;

  @ParentCommand PgscrapeCommand parent;
  @Mixin JobOptions job;
  @Mixin LargeTables large;
  @Spec CommandSpec spec;

  @Option(
      names = "--baseline-username",
      paramLabel = "<name>",
      description = "Who connects to the baseline, if different")
  String baselineUsername;

  @Option(names = "--dry-run", description = "Print the report and write nothing")
  boolean dryRun;

  @Option(names = "--force", description = "Replace the output of an earlier run")
  boolean force;

  /** {@code summary} is what the terminal shows. */
  private record Compared(int code, String report, List<String> summary, RunFiles files) {}

  @Override
  public Integer call() {
    var config = job.config(parent.environment);
    if (config.baseline() == null && config.baselineFolder() == null) {
      throw new PgscrapeException(
          "diff needs a baseline: a database address or the folder of an earlier run", 2, null);
    }
    var folder = new OutputFolder(config.output().folder(), force);
    if (!dryRun) {
      folder.check();
    }
    var state =
        config.baselineFolder() == null ? null : StateReader.read(config.baselineFolder(), config);
    var logins = job.logins(parent.environment);
    Login source = job.sourceLogin(config, logins);
    Login baseline =
        state != null ? null : job.login("baseline", config.baseline(), baselineUsername, logins);
    var scratch = job.scratchLogin(config, logins);
    // Until the files are written, which can come from temporary ones.
    try (var temporary = folder.temporary()) {
      Compared result =
          LiveState.untilStable(
              () -> {
                temporary.clear();
                return state != null
                    ? withFolder(source, state, config, temporary)
                    : compare(source, baseline, scratch, config, temporary);
              },
              found ->
                  large.confirm(found, config, parent.environment, spec.commandLine().getErr()));
      print(result, config, folder);
      return result.code();
    }
  }

  private void print(Compared result, JobConfig config, OutputFolder folder) {
    var out = spec.commandLine().getOut();
    if (dryRun) {
      out.print(result.report());
      out.println("\nNothing was written.");
    } else {
      folder.write(result.files());
      result.summary().forEach(out::println);
      out.println(
          "Wrote "
              + config.output().folder()
              + (result.files().files().containsKey("run.sql")
                  ? ". Read report.md before you run apply."
                  : ", with the report only."));
    }
    out.flush();
  }

  private Compared withFolder(
      Login login, StateReader.State state, JobConfig config, TemporaryFolder temporary) {
    try (var source = LiveState.open(login, config, parent.environment, large, false)) {
      var result =
          result(
              source,
              null,
              Comparison.withFolder(source, state, config, temporary::newFile),
              config,
              temporary);
      return source.hasChanged() ? null : result;
    }
  }

  private Compared compare(
      Login login,
      Login baselineLogin,
      Supplier<Login> scratch,
      JobConfig config,
      TemporaryFolder temporary) {
    try (var source = LiveState.open(login, config, parent.environment, large, false);
        var baseline =
            LiveState.baseline(baselineLogin, config, parent.environment, large, source)) {
      var comparison =
          Comparison.withDatabase(
              source, baseline, config, scratch, parent.environment, false, temporary::newFile);
      var result = result(source, baseline, comparison, config, temporary);
      return source.hasChanged() || baseline.hasChanged() ? null : result;
    }
  }

  private Compared result(
      LiveState source,
      LiveState baseline,
      Comparison comparison,
      JobConfig config,
      TemporaryFolder temporary) {
    var versions =
        new RunFiles.Versions(
            PgscrapeCommand.version(), source.snapshot.majorVersion(), source.pgDump);
    var report = new DiffReport("Diff report");
    Function<String, RunFiles> reportOnly =
        text -> RunFiles.of("diff", null, List.of(), List.of(), text, Map.of(), config, versions);
    var changes = comparison.schema().changes();
    var structure = changes.changes().stream().map(Change::line).toList();
    if (!changes.impossible().isEmpty()) {
      report
          .text(
              "There are no SQL files, because the changes below are not possible. Rows were not"
                  + " compared.")
          .list(
              "Not possible",
              "Make these equal by hand, or leave them out of the selection.",
              changes.impossible())
          .list("Structure", "Every difference.", structure);
      return new Compared(
          NOT_POSSIBLE,
          report.markdown(),
          summary("Not possible:", changes.impossible()),
          reportOnly.apply(report.markdown()));
    }
    var plan = comparison.plan(config, temporary::newFile);
    var unknown =
        config.select().structure()
            ? unknown(
                source.selection.catalog(), baseline == null ? null : baseline.selection.catalog())
            : List.<String>of();
    var impossible = both(comparison.problems(), plan.impossible());
    var notAllowed = both(changes.notAllowed(config.diff()), plan.notAllowed());
    boolean stopped = !impossible.isEmpty() || !notAllowed.isEmpty();
    boolean same =
        changes.isEmpty()
            && !plan.hasChanges()
            && comparison.sequences().isEmpty()
            && comparison.largeObjects().isEmpty();
    if (stopped) {
      report.text("There are no SQL files, because the changes below are not possible as asked.");
    } else if (same) {
      report.text("Nothing differs.");
    } else {
      report.text(
          "This report and the other files contain rows as they are. Check them for secrets before"
              + " you commit them.");
    }
    report
        .list("Not possible", "", impossible)
        .list("Not allowed", "", notAllowed)
        .list("Not supported", "This version of pgscrape cannot compare these.", unknown)
        .list("Warnings", "", warnings(comparison, plan))
        .list("Not compared", "", notCompared(config, changes, plan))
        .list(
            "Triggers and rules",
            "On the baseline, these act on the changes.",
            triggers(baseline, comparison, plan, config))
        .list("Structure", "", structure)
        .changes(plan.tables(), config)
        .list("Sequences raised", "", Comparison.lines(comparison.sequences()))
        .list("Large objects", "", Comparison.objectLines(comparison.largeObjects()));
    var summary = new ArrayList<String>();
    if (!structure.isEmpty()) {
      summary.add(
          "Structure: " + structure.size() + (structure.size() == 1 ? " change" : " changes"));
    }
    for (TableDiff diff : plan.tables()) {
      if (!diff.changes().isEmpty()) {
        summary.add(diff.name().full() + ": " + DiffReport.summary(diff));
      }
    }
    if (!comparison.sequences().isEmpty()) {
      summary.add("Sequences raised: " + comparison.sequences().size());
    }
    if (!comparison.largeObjects().isEmpty()) {
      summary.add("Large objects: " + comparison.largeObjects().size());
    }
    if (same) {
      summary.add("Nothing differs.");
    }
    warnings(comparison, plan).forEach(warning -> summary.add("warning: " + warning));
    if (stopped) {
      summary.addAll(summary("Not possible:", impossible));
      summary.addAll(summary("Not allowed:", notAllowed));
      return new Compared(
          impossible.isEmpty() ? NOT_ALLOWED : NOT_POSSIBLE,
          report.markdown(),
          summary,
          reportOnly.apply(report.markdown()));
    }
    summary.addAll(summary("Not supported:", unknown));
    var scripts =
        new DiffScripts(
                plan,
                comparison.schema(),
                comparison.sequences(),
                comparison.largeObjects(),
                config)
            .files();
    var state =
        StateFiles.of(
            source.model,
            source.copiedRelations(config),
            comparison.parts(),
            comparison.sourceRows(),
            new StateFiles.Definitions(source.pgDump, source.structure.definitions()));
    var files =
        RunFiles.of(
            "diff",
            Content.of(scripts),
            changes(plan),
            structure,
            report.markdown(),
            state,
            config,
            versions);
    return new Compared(unknown.isEmpty() ? 0 : NOT_POSSIBLE, report.markdown(), summary, files);
  }

  /** For a folder, only apply can tell. */
  private static List<String> triggers(
      LiveState baseline, Comparison comparison, DiffPlan plan, JobConfig config) {
    if (baseline == null || config.diff().disableTriggers()) {
      return List.of();
    }
    var lines = new ArrayList<String>();
    for (var change : changes(plan)) {
      // A new table has none, and those that come with the diff act on later changes only.
      var name = comparison.schema().oldName(new TableName(change.schema(), change.table()));
      if (name != null) {
        lines.addAll(
            FiringTriggers.of(
                baseline.snapshot,
                name.schema(),
                name.name(),
                change.inserts() > 0,
                change.updates() > 0,
                change.deletes() > 0));
      }
    }
    return lines;
  }

  private static List<String> both(List<String> first, List<String> second) {
    var all = new ArrayList<>(first);
    all.addAll(second);
    return all;
  }

  private static List<String> unknown(Catalog source, Catalog baseline) {
    var unknown = new java.util.TreeSet<>(source.unknown());
    if (baseline != null) {
      unknown.addAll(baseline.unknown());
    }
    return List.copyOf(unknown);
  }

  private static List<String> warnings(Comparison comparison, DiffPlan plan) {
    var warnings = new ArrayList<>(comparison.warnings());
    warnings.addAll(plan.warnings());
    return warnings;
  }

  private static List<String> notCompared(JobConfig config, SchemaChanges changes, DiffPlan plan) {
    var lines = Comparison.notCompared(config, changes);
    plan.skipped()
        .forEach(name ->
            lines.add("The rows of " + name.full() + ": it has no key, and data.no_key is skip."));
    return lines;
  }

  private static List<RunFiles.Changes> changes(DiffPlan plan) {
    return plan.tables().stream()
        .filter(diff -> !diff.changes().isEmpty())
        .map(diff ->
            new RunFiles.Changes(
                diff.name().schema(),
                diff.name().name(),
                diff.count(RowChange.Kind.INSERT),
                diff.count(RowChange.Kind.UPDATE),
                diff.count(RowChange.Kind.DELETE)))
        .toList();
  }

  private static List<String> summary(String title, List<String> lines) {
    if (lines.isEmpty()) {
      return List.of();
    }
    var all = new ArrayList<>(List.of(title));
    lines.forEach(line -> all.add("  " + line));
    return all;
  }
}
