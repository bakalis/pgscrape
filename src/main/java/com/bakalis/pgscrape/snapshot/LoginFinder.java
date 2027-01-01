package com.bakalis.pgscrape.snapshot;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.Platform;
import com.bakalis.pgscrape.config.Account;
import com.bakalis.pgscrape.config.Address;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Finds who connects to a database: environment, input file, password file, then a prompt. */
public final class LoginFinder {
  private final Map<String, String> environment;
  private final Terminal terminal;
  private final boolean alwaysAsk;
  private final Map<String, String> typedBefore = new HashMap<>();

  public LoginFinder(Map<String, String> environment, Terminal terminal, boolean alwaysAsk) {
    this.environment = environment;
    this.terminal = terminal;
    this.alwaysAsk = alwaysAsk;
  }

  /**
   * @param role source, baseline, target or scratch
   * @param account what the input file says
   */
  public Login find(String role, Address address, Account account, String usernameFromCommand) {
    String configured = account.username() != null ? account.username() : address.username();
    String username = usernameFromCommand != null ? usernameFromCommand : configured;
    String unset =
        account.unset().isEmpty()
            ? ""
            : ". The input file names environment variables that are not set: "
                + String.join(", ", account.unset());
    if (username == null) {
      requireTerminal(
          "No username for the "
              + role
              + ": give --username, or username in the input file"
              + unset);
      username = terminal.readLine("Username at " + address + " (" + role + "): ");
      if (username == null || username.isBlank()) {
        throw new PgscrapeException("No username given", 2, null);
      }
    }
    // The password in the file belongs to the username there.
    String password = configured == null || configured.equals(username) ? account.password() : null;
    return new Login(address, username, password(role, address, username, password, unset));
  }

  private String password(
      String role, Address address, String username, String configured, String unset) {
    String variable = "PGSCRAPE_" + role.toUpperCase(Locale.ROOT) + "_PASSWORD";
    if (!alwaysAsk) {
      String stored = environment.get(variable);
      if (stored == null) {
        stored = configured;
      }
      if (stored == null) {
        stored = fromPasswordFile(address, username);
      }
      if (stored != null) {
        return stored;
      }
    }
    requireTerminal(
        alwaysAsk
            ? "--ask-password needs a terminal"
            : "No password for the "
                + role
                + ": set "
                + variable
                + ", password in the input file, or use .pgpass"
                + unset);
    // Once for each server and username, also when a command uses two databases there.
    String login = username + "@" + address.host() + ":" + address.port();
    if (typedBefore.containsKey(login)) {
      return typedBefore.get(login);
    }
    char[] typed =
        terminal.readPassword("Password for " + username + " at " + address + " (" + role + "): ");
    if (typed == null) {
      throw new PgscrapeException("No password given", 2, null);
    }
    String password = new String(typed);
    java.util.Arrays.fill(typed, '\0');
    typedBefore.put(login, password);
    return password;
  }

  private void requireTerminal(String message) {
    if (!terminal.isInteractive()) {
      throw new PgscrapeException(message, 2, null);
    }
  }

  /** Where PostgreSQL's own programs look, or null. */
  static Path passwordFile(Map<String, String> environment, boolean windows) {
    String configured = environment.get("PGPASSFILE");
    if (configured != null) {
      return Path.of(configured);
    }
    String folder = environment.get(windows ? "APPDATA" : "HOME");
    if (folder == null) {
      return null;
    }
    return windows ? Path.of(folder, "postgresql", "pgpass.conf") : Path.of(folder, ".pgpass");
  }

  private String fromPasswordFile(Address address, String username) {
    Path file = passwordFile(environment, Platform.isWindows());
    if (file == null || !Files.isRegularFile(file)) {
      return null;
    }
    try {
      // The same rule as PostgreSQL's own programs: a file others can read is not used.
      var permissions = Files.getPosixFilePermissions(file);
      if (permissions.contains(PosixFilePermission.GROUP_READ)
          || permissions.contains(PosixFilePermission.OTHERS_READ)) {
        return null;
      }
    } catch (UnsupportedOperationException e) {
      // Windows has no such permissions.
    } catch (IOException e) {
      return null;
    }
    List<String> wanted =
        List.of(address.host(), String.valueOf(address.port()), address.database(), username);
    try {
      for (String line : Files.readAllLines(file)) {
        List<String> fields = split(line);
        if (line.startsWith("#") || fields.size() != 5) {
          continue;
        }
        boolean matches = true;
        for (int i = 0; i < 4; i++) {
          matches &= fields.get(i).equals("*") || fields.get(i).equals(wanted.get(i));
        }
        if (matches) {
          return fields.get(4);
        }
      }
    } catch (IOException e) {
      return null;
    }
    return null;
  }

  /** host:port:database:username:password, where a backslash escapes a colon or a backslash. */
  private static List<String> split(String line) {
    var fields = new ArrayList<String>();
    var field = new StringBuilder();
    for (int i = 0; i < line.length(); i++) {
      char c = line.charAt(i);
      if (c == '\\' && i + 1 < line.length()) {
        field.append(line.charAt(++i));
      } else if (c == ':' && fields.size() < 4) {
        fields.add(field.toString());
        field.setLength(0);
      } else {
        field.append(c);
      }
    }
    fields.add(field.toString());
    return fields;
  }
}
