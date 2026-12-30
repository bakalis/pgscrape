package com.bakalis.pgscrape.structure;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.Platform;
import com.bakalis.pgscrape.snapshot.Login;
import com.bakalis.pgscrape.snapshot.Snapshot;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** pg_dump and pg_restore. */
public final class PgTools {
  private static final Pattern VERSION = Pattern.compile("\\(PostgreSQL\\) (\\d+)\\S*");

  private final ProcessRunner processes;
  private final String folder;

  public PgTools(ProcessRunner processes, Map<String, String> environment) {
    this.processes = processes;
    this.folder = environment.get("PGSCRAPE_PG_BIN");
  }

  private String program(String name) {
    return folder == null || folder.isBlank() ? name : Path.of(folder, name).toString();
  }

  /** The major version of pg_dump, which must be at least that of the server. */
  public int checkVersion(int serverVersion) {
    String text = run(List.of(program("pg_dump"), "--version"), Map.of());
    Matcher matcher = VERSION.matcher(text);
    if (!matcher.find()) {
      throw new PgscrapeException("Cannot tell the version of pg_dump: " + text.strip());
    }
    int version = Integer.parseInt(matcher.group(1));
    if (version < serverVersion) {
      throw new PgscrapeException(
          "pg_dump is version "
              + version
              + ", older than the server, which is "
              + serverVersion
              + ". Set PGSCRAPE_PG_BIN to the folder of a newer one.");
    }
    return version;
  }

  /** Writes the structure to an archive. Without schemas, that of the whole database. */
  public void dump(
      Snapshot snapshot, Collection<String> schemas, Collection<String> extensions, Path archive) {
    var login = snapshot.login();
    var command =
        new ArrayList<>(
            List.of(
                program("pg_dump"),
                "--dbname=" + connection(login),
                "--no-password",
                "--format=custom",
                "--schema-only",
                "--encoding=UTF8",
                "--snapshot=" + snapshot.id(),
                "--lock-wait-timeout=5s",
                "--file=" + archive));
    schemas.forEach(name -> command.add("--schema=" + pattern(name, Platform.isWindows())));
    extensions.forEach(name -> command.add("--extension=" + pattern(name, Platform.isWindows())));
    run(command, Map.of("PGPASSWORD", login.password()));
  }

  /**
   * Quoted, so that nothing in a name is taken for a pattern. Windows programs do not get the
   * quotes of their arguments, so there a question mark stands for each special character. That can
   * match more names, but what is not selected is left out of the archive later.
   */
  static String pattern(String name, boolean windows) {
    return windows ? name.replaceAll("[^a-z0-9_]", "?") : "\"" + name.replace("\"", "\"\"") + "\"";
  }

  /** Runs a file with psql. Its exit code is 3 if a statement failed. */
  public ProcessRunner.Result runScript(Login login, Path file) {
    return processes.run(
        List.of(
            program("psql"),
            "--no-psqlrc",
            "--quiet",
            "--no-password",
            "--set=ON_ERROR_STOP=1",
            "--dbname=" + connection(login),
            "--file=" + file),
        Map.of("PGPASSWORD", login.password()));
  }

  /** Without the password, because other users can see a command line. */
  private static String connection(Login login) {
    var connection = new StringBuilder();
    option(connection, "host", login.address().host());
    option(connection, "port", String.valueOf(login.address().port()));
    option(connection, "dbname", login.address().database());
    option(connection, "user", login.username());
    login.address().parameters().forEach((name, value) -> option(connection, name, value));
    return connection.toString().strip();
  }

  private static void option(StringBuilder connection, String name, String value) {
    String quoted = value.replace("\\", "\\\\").replace("'", "\\'");
    connection.append(name).append("='").append(quoted).append("' ");
  }

  /** The archive's table of contents, with what each entry depends on. */
  public String list(Path archive) {
    return output(
        archive, List.of(program("pg_restore"), "--list", "--verbose", archive.toString()));
  }

  /** The SQL of the entries in a list file, in the order of that file. */
  public String restore(
      Path archive, Path list, boolean owner, boolean tablespaces, boolean drops) {
    var command = new ArrayList<>(List.of(program("pg_restore"), "--use-list=" + list));
    if (!owner) {
      command.add("--no-owner");
    }
    if (!tablespaces) {
      command.add("--no-tablespaces");
    }
    if (drops) {
      command.add("--clean");
    }
    command.add(archive.toString());
    return output(archive, command);
  }

  /** Through a file, because Windows can change the ends of lines in a program's output. */
  private String output(Path archive, List<String> command) {
    Path file = archive.resolveSibling("output");
    var toFile = new ArrayList<>(command);
    toFile.add(1, "--file=" + file);
    run(toFile, Map.of());
    try {
      return unixLines(Files.readString(file));
    } catch (IOException e) {
      throw new PgscrapeException("Cannot read the output of pg_restore: " + e, 1, e);
    }
  }

  /**
   * Undoes a change of line ends. The first line is always written by pg_restore itself, so a
   * carriage return there was added on the way. Others can belong to the body of a function.
   */
  static String unixLines(String output) {
    int end = output.indexOf('\n');
    boolean changed = end > 0 && output.charAt(end - 1) == '\r';
    return changed ? output.replace("\r\n", "\n") : output;
  }

  private String run(List<String> command, Map<String, String> environment) {
    var result = processes.run(command, environment);
    if (result.exitCode() != 0) {
      throw new PgscrapeException(
          Path.of(command.getFirst()).getFileName() + " failed: " + result.stderr().strip());
    }
    return result.stdout();
  }
}
