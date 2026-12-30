package com.bakalis.pgscrape.cli;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.script.ExportScripts;
import com.bakalis.pgscrape.script.OutputFolder;
import com.bakalis.pgscrape.snapshot.FiringTriggers;
import com.bakalis.pgscrape.snapshot.Snapshot;
import com.bakalis.pgscrape.structure.PgTools;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.regex.Pattern;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Spec;
import tools.jackson.databind.JsonNode;

/** The only command that writes to a database. */
@Command(name = "apply", description = "Runs the output folder against the target")
final class ApplyCommand implements Callable<Integer> {
  /** What psql returns if a statement failed, after which the server undoes the transaction. */
  private static final int STATEMENT_FAILED = 3;

  @ParentCommand PgscrapeCommand parent;
  @Mixin JobOptions job;
  @Spec CommandSpec spec;

  @Option(
      names = "--target-username",
      paramLabel = "<name>",
      description = "Who connects to the target, if different")
  String targetUsername;

  @Option(names = "--dry-run", description = "Print what would be done and change nothing")
  boolean dryRun;

  @Option(names = "--yes", description = "Do not ask for confirmation")
  boolean yes;

  @Override
  public Integer call() {
    var config = job.config(parent.environment);
    job.checkTarget(config, "apply");
    if (!dryRun && !yes && !parent.environment.terminal().isInteractive()) {
      throw new PgscrapeException("Nobody is there to confirm: give --yes", 2, null);
    }
    Path folder = config.output().folder();
    JsonNode manifest = OutputFolder.manifest(folder);
    if (!manifest.path("sha256").has("run.sql")) {
      throw new PgscrapeException(folder + " has no SQL files. Its report.md says why.", 1, null);
    }
    OutputFolder.checkFiles(folder, manifest, name -> true);
    checkNothingAdded(folder, manifest);
    var login =
        job.login("target", config.target(), targetUsername, job.logins(parent.environment));
    var out = spec.commandLine().getOut();
    String command = manifest.path("command").stringValue();
    out.println("Target: " + login);
    out.println(
        "Files: " + folder + ", from " + command + " on " + manifest.path("created").stringValue());
    boolean disabled =
        command.equals("diff")
            && manifest.at("/settings/diff/target_triggers").asString("fire").equals("disable");
    for (JsonNode change : manifest.path("structure")) {
      out.println("  " + change.stringValue());
    }
    var firing = new ArrayList<String>();
    try (var snapshot = Snapshot.open(login)) {
      for (JsonNode change : manifest.path("changes")) {
        String schema = change.path("schema").stringValue();
        String table = change.path("table").stringValue();
        long inserts = change.path("inserts").asLong();
        long updates = change.path("updates").asLong();
        long deletes = change.path("deletes").asLong();
        out.println(
            "  %s.%s: %d inserts, %d updates, %d deletes"
                .formatted(schema, table, inserts, updates, deletes));
        firing.addAll(
            FiringTriggers.of(snapshot, schema, table, inserts > 0, updates > 0, deletes > 0));
      }
    }
    if (!disabled) {
      firing.forEach(line -> out.println("  sets off " + line));
    }
    if (manifest.path("nothingToDo").asBoolean(false)) {
      out.println("Nothing to do.");
      out.flush();
      return 0;
    }
    if (dryRun) {
      out.println("Nothing was changed.");
      out.flush();
      return 0;
    }
    out.flush();
    if (!yes) {
      String answer =
          parent
              .environment
              .terminal()
              .readLine("Run these files on " + login.address() + "? [y/N] ");
      if (answer == null || !answer.strip().toLowerCase().matches("y|yes")) {
        out.println("Nothing was changed.");
        out.flush();
        return 1;
      }
    }
    var tools = new PgTools(parent.environment.processes(), parent.environment.variables());
    var result = tools.runScript(login, folder.resolve("run.sql"));
    if (result.exitCode() != 0) {
      throw new PgscrapeException(
          result.stderr().strip()
              + "\n"
              + (result.exitCode() == STATEMENT_FAILED
                  ? afterFailure(folder, result.stderr())
                  : "The connection failed. Run verify to see what the target has."));
    }
    if (!result.stderr().isBlank()) {
      out.println(result.stderr().strip());
    }
    out.println("Done. Run verify to compare the target with the source.");
    out.flush();
    return 0;
  }

  private static String afterFailure(Path folder, String messages) {
    if (failedAfterCommit(folder, messages)) {
      return "Everything but the indexes was changed. For the rest, run diff again with the target"
          + " as the baseline.";
    }
    var kept = new ArrayList<String>();
    if (lastLineWith(folder, ExportScripts.ROLES) > 0) {
      kept.add("new roles");
    }
    if (lastLineWith(folder, ExportScripts.ENUM_VALUES) > 0) {
      kept.add("new enum values");
    }
    return "The target is as it was: the transaction was undone"
        + (kept.isEmpty() ? "." : ", apart from " + String.join(" and ", kept) + ".");
  }

  /** psql names the file and line of an error. */
  private static boolean failedAfterCommit(Path folder, String messages) {
    if (Files.exists(folder.resolve(ExportScripts.INDEXES))) {
      return messages.contains(ExportScripts.INDEXES + ":");
    }
    int commit = lastLineWith(folder, "-- " + ExportScripts.INDEXES);
    return commit > 0 && lastLine(messages) >= commit;
  }

  /** Where the script stopped. The word for "error" depends on the language of the server. */
  static int lastLine(String messages) {
    var places = Pattern.compile("run\\.sql:(\\d+): ").matcher(messages);
    int line = 0;
    while (places.find()) {
      line = Integer.parseInt(places.group(1));
    }
    return line;
  }

  /** Of run.sql, counted from 1; 0 if there is none. The file can be too large for the memory. */
  private static int lastLineWith(Path folder, String text) {
    Path file = folder.resolve("run.sql");
    try (var in = Files.newBufferedReader(file)) {
      int found = 0;
      int number = 0;
      for (String line = in.readLine(); line != null; line = in.readLine()) {
        number++;
        if (line.equals("-- " + text) || line.equals("\\ir " + text) || line.equals(text)) {
          found = number;
        }
      }
      return found;
    } catch (IOException e) {
      throw new PgscrapeException("Cannot read " + file + ": " + e, 1, e);
    }
  }

  private static void checkNothingAdded(Path folder, JsonNode manifest) {
    try (var files = Files.walk(folder)) {
      List<String> added =
          files
              .filter(Files::isRegularFile)
              .map(file -> folder.relativize(file).toString().replace('\\', '/'))
              .filter(name -> name.endsWith(".sql") && !manifest.path("sha256").has(name))
              .toList();
      if (!added.isEmpty()) {
        throw new PgscrapeException(
            folder + " has SQL files that pgscrape did not write: " + String.join(", ", added));
      }
    } catch (IOException e) {
      throw new PgscrapeException("Cannot read " + folder + ": " + e, 1, e);
    }
  }
}
