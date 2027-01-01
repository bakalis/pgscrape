package com.bakalis.pgscrape.cli;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.snapshot.Terminal;
import com.bakalis.pgscrape.structure.SystemProcessRunner;
import java.io.UncheckedIOException;
import java.util.Locale;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.ScopeType;
import picocli.CommandLine.Spec;

@Command(
    name = "pgscrape",
    description = "Copies configuration tables between PostgreSQL databases, as SQL files.",
    mixinStandardHelpOptions = true,
    scope = ScopeType.INHERIT,
    versionProvider = PgscrapeCommand.Version.class,
    synopsisSubcommandLabel = "<command>",
    subcommands = {
      InitCommand.class,
      InspectCommand.class,
      ExportCommand.class,
      DiffCommand.class,
      ApplyCommand.class,
      VerifyCommand.class
    })
public final class PgscrapeCommand implements Runnable {
  @Spec CommandSpec spec;

  /** With the variables of a .env file, once the input file is known. */
  Environment environment;

  private PgscrapeCommand(Environment environment) {
    this.environment = environment;
  }

  public static void main(String[] args) {
    var environment =
        new Environment(System.getenv(), Terminal.system(), new SystemProcessRunner());
    int code;
    try {
      code = commandLine(environment).execute(args);
    } catch (OutOfMemoryError e) {
      // Files are written to a folder of their own first, so none of them are left.
      System.err.println(
          "error: not enough memory. Rows are held in it for tables up to data.max_rows, and in a"
              + " diff or verify also every row that differs. Give Java more, such as java -Xmx16g"
              + " -jar ..., lower data.max_rows, or copy fewer rows with data.exclude_tables or"
              + " where.");
      code = 1;
    }
    System.exit(code);
  }

  /** Bad usage returns 2, picocli's default, as the design asks. */
  static CommandLine commandLine(Environment environment) {
    // Numbers and capitals in SQL must not follow the language of the computer.
    Locale.setDefault(Locale.ROOT);
    var commandLine = new CommandLine(new PgscrapeCommand(environment));
    commandLine.setExecutionExceptionHandler((e, failed, parsed) -> {
      var err = failed.getErr();
      if (e instanceof PgscrapeException known) {
        err.println("error: " + known.getMessage());
        err.flush();
        return known.exitCode();
      }
      if (e instanceof UncheckedIOException io) {
        err.println("error: cannot read or write a file: " + io.getCause());
        err.flush();
        return 1;
      }
      err.println("error: unexpected failure: " + e);
      err.flush();
      return 1;
    });
    return commandLine;
  }

  @Override
  public void run() {
    spec.commandLine().usage(spec.commandLine().getOut());
  }

  static String version() {
    String version = PgscrapeCommand.class.getPackage().getImplementationVersion();
    return version == null ? "(development build)" : version;
  }

  static final class Version implements CommandLine.IVersionProvider {
    @Override
    public String[] getVersion() {
      return new String[] {"pgscrape " + version()};
    }
  }
}
