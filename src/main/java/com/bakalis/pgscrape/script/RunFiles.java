package com.bakalis.pgscrape.script;

import com.bakalis.pgscrape.Json;
import com.bakalis.pgscrape.config.JobConfig;
import java.math.BigInteger;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * All files of an export or diff.
 *
 * @param manifest writes the manifest, given the checksums of the files
 */
public record RunFiles(Map<String, Content> files, Function<Map<String, String>, String> manifest) {

  /** Facts for the manifest. {@code pgDump} is 0 if it was not needed. */
  public record Versions(String pgscrape, int source, int pgDump) {}

  /** How many rows of a table the SQL files change. */
  public record Changes(String schema, String table, long inserts, long updates, long deletes) {}

  /**
   * @param command export or diff
   * @param sql the files by name, in the order they run; null if the run could not write them
   * @param structure one line for each change that is not about rows
   */
  public static RunFiles of(
      String command,
      Map<String, Content> sql,
      List<Changes> changes,
      List<String> structure,
      String report,
      Map<String, Content> state,
      JobConfig config,
      Versions versions) {
    var files = new LinkedHashMap<String, Content>();
    String session = Blocks.session(config.diff().lockTimeout());
    if (sql != null && config.output().singleFile()) {
      files.put("run.sql", ExportScripts.singleFile(sql, session));
    } else if (sql != null) {
      files.put("run.sql", Content.of(ExportScripts.runner(sql.keySet())));
      sql.forEach((name, text) -> files.put(name, restricted(session, text)));
    }
    files.put("report.md", Content.of(report));
    files.putAll(state);
    var manifest = new LinkedHashMap<String, Object>();
    manifest.put("pgscrape", versions.pgscrape());
    manifest.put("created", Instant.now().toString());
    manifest.put("command", command);
    manifest.put("sourceVersion", versions.source());
    if (versions.pgDump() > 0) {
      manifest.put("pgDumpVersion", versions.pgDump());
    }
    manifest.put("settings", config.resolved());
    manifest.put("scope", config.scope());
    manifest.put("nothingToDo", sql != null && sql.isEmpty());
    manifest.put("changes", changes);
    manifest.put("structure", structure);
    return new RunFiles(
        files,
        checksums -> {
          manifest.put("sha256", checksums);
          return Json.PRETTY.writeValueAsString(manifest) + "\n";
        });
  }

  /** Stops psql from obeying commands that a name or comment from the source might smuggle in. */
  private static Content restricted(String session, Content sql) {
    String key = new BigInteger(256, new SecureRandom()).toString(36);
    return out -> {
      out.write("\\restrict " + key + "\n\n" + session + "\n");
      sql.writeTo(out);
      out.write("\n\\unrestrict " + key + "\n");
    };
  }
}
