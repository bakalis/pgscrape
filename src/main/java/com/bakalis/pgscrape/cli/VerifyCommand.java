package com.bakalis.pgscrape.cli;

import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.diff.DiffReport;
import com.bakalis.pgscrape.schemadiff.Change;
import com.bakalis.pgscrape.script.OutputFolder;
import com.bakalis.pgscrape.script.TemporaryFolder;
import com.bakalis.pgscrape.snapshot.Login;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;

@Command(name = "verify", description = "Checks that the target matches the source")
final class VerifyCommand implements Callable<Integer> {
  private static final int DIFFERENT = 4;

  @ParentCommand PgscrapeCommand parent;
  @Mixin JobOptions job;
  @Mixin LargeTables large;
  @Spec CommandSpec spec;

  @Option(
      names = "--target-username",
      paramLabel = "<name>",
      description = "Who connects to the target, if different")
  String targetUsername;

  private record Verified(boolean same, String report) {}

  @Override
  public Integer call() {
    var config = job.config(parent.environment);
    job.checkTarget(config, "verify");
    var logins = job.logins(parent.environment);
    var source = job.sourceLogin(config, logins);
    var target = job.login("target", config.target(), targetUsername, logins);
    var scratch = job.scratchLogin(config, logins);
    Verified result;
    try (var temporary = new OutputFolder(config.output().folder(), false).temporary()) {
      result =
          LiveState.untilStable(
              () -> {
                temporary.clear();
                return verify(source, target, scratch, config, temporary);
              },
              found ->
                  large.confirm(found, config, parent.environment, spec.commandLine().getErr()));
    }
    var out = spec.commandLine().getOut();
    out.print(result.report());
    out.flush();
    return result.same() ? 0 : DIFFERENT;
  }

  private Verified verify(
      Login sourceLogin,
      Login targetLogin,
      Supplier<Login> scratch,
      JobConfig config,
      TemporaryFolder temporary) {
    try (var source = LiveState.open(sourceLogin, config, parent.environment, large, false);
        var target = LiveState.baseline(targetLogin, config, parent.environment, large, source)) {
      var comparison =
          Comparison.withDatabase(
              source, target, config, scratch, parent.environment, true, temporary::newFile);
      var structure = comparison.schema().changes();
      var rows = comparison.rowDifferences(config, temporary::newFile);
      boolean same =
          structure.isEmpty()
              && rows.stream().allMatch(diff -> diff.changes().isEmpty())
              && comparison.sequences().isEmpty()
              && comparison.largeObjects().isEmpty();
      var report =
          new DiffReport(same ? "The target matches the source" : "The target differs")
              .list(
                  "Structure",
                  "The target is called the baseline here. Rows were not compared.",
                  structure.changes().stream().map(Change::text).toList())
              .changes(rows, config)
              .list("Sequences behind", "", Comparison.lines(comparison.sequences()))
              .list("Large objects", "", Comparison.objectLines(comparison.largeObjects()))
              .list("Not compared", "", Comparison.notCompared(config, structure))
              .list("Warnings", "", List.copyOf(comparison.warnings()));
      return source.hasChanged() || target.hasChanged()
          ? null
          : new Verified(same, report.markdown());
    }
  }
}
