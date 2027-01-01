package com.bakalis.pgscrape.cli;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.config.Address;
import com.bakalis.pgscrape.config.ConfigLoader;
import com.bakalis.pgscrape.config.DotEnv;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.snapshot.Login;
import com.bakalis.pgscrape.snapshot.LoginFinder;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;

/** What every command that connects takes: the input file, and who connects. */
class JobOptions {
  @Mixin InputFile input;

  @Option(
      names = {"-U", "--username"},
      paramLabel = "<name>",
      description = "Who connects to every database")
  String username;

  @Option(
      names = "--source-username",
      paramLabel = "<name>",
      description = "Who connects to the source, if different")
  String sourceUsername;

  @Option(names = "--ask-password", description = "Always ask, even if a password is stored")
  boolean askPassword;

  @Option(
      names = "--set",
      paramLabel = "<name=value>",
      description = "Override one setting for this run, such as --set include.views=true")
  Map<String, String> overrides = new LinkedHashMap<>();

  @Option(
      names = "--scratch-username",
      paramLabel = "<name>",
      description = "Who connects to the scratch server, if different")
  String scratchUsername;

  /** From here on, the variables of .env count as well. */
  JobConfig config(PgscrapeCommand command) {
    var given = command.environment;
    var environment =
        new Environment(
            DotEnv.with(given.variables(), input.path), given.terminal(), given.processes());
    command.environment = environment;
    return new ConfigLoader(environment.variables()).load(input.path, overrides);
  }

  /** One for the whole command, so that nobody types a password twice. */
  LoginFinder logins(Environment environment) {
    return new LoginFinder(environment.variables(), environment.terminal(), askPassword);
  }

  Login sourceLogin(JobConfig config, LoginFinder logins) {
    return login("source", config, sourceUsername, logins);
  }

  /** Null if there is none. It is only needed where two versions of PostgreSQL meet. */
  Supplier<Login> scratchLogin(JobConfig config, LoginFinder logins) {
    return () -> {
      if (config.scratch() == null) {
        return null;
      }
      if (config.scratch().isSameServer(config.source())) {
        throw new PgscrapeException(
            "scratch: is the server of the source, on which nothing is created", 2, null);
      }
      return login("scratch", config, scratchUsername, logins);
    };
  }

  /**
   * @param database source, baseline, target or scratch
   * @param special the username for this database only, or null
   */
  Login login(String database, JobConfig config, String special, LoginFinder logins) {
    Address address =
        switch (database) {
          case "source" -> config.source();
          case "baseline" -> config.baseline();
          case "target" -> config.target();
          default -> config.scratch();
        };
    return logins.find(
        database, address, config.account(database), special != null ? special : username);
  }

  /** The source is only ever read, also if the input file has a mistake. */
  void checkTarget(JobConfig config, String command) {
    if (config.target() == null) {
      throw new PgscrapeException(command + " needs a target: a database address", 2, null);
    }
    if (config.target().isSameDatabase(config.source())) {
      throw new PgscrapeException("target: is the source, which is never changed", 2, null);
    }
  }
}
