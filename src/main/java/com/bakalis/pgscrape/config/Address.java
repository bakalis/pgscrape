package com.bakalis.pgscrape.config;

import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Where a database is. Never holds a password. */
public record Address(
    String host, int port, String database, String username, Map<String, String> parameters) {
  /** Those that mean the same to the JDBC driver and to pg_dump. */
  private static final Set<String> PARAMETERS =
      Set.of("sslmode", "sslrootcert", "sslcert", "sslkey");

  /** Messages never repeat the address, because it might contain a password. */
  static Address parse(String text) {
    URI uri;
    try {
      uri = new URI(text);
    } catch (URISyntaxException e) {
      throw new IllegalArgumentException("not a valid database address");
    }
    if (!"postgresql".equals(uri.getScheme()) && !"postgres".equals(uri.getScheme())) {
      throw new IllegalArgumentException("must look like postgresql://host:5432/database");
    }
    String user = uri.getUserInfo();
    if (user != null && user.contains(":")) {
      throw new IllegalArgumentException(
          "contains a password; leave it out, pgscrape asks for it when it runs");
    }
    if (uri.getHost() == null || uri.getPath() == null || uri.getPath().length() < 2) {
      throw new IllegalArgumentException("must name a host and a database");
    }
    var parameters = new TreeMap<String, String>();
    if (uri.getRawQuery() != null) {
      for (String pair : uri.getRawQuery().split("&")) {
        String[] parts = pair.split("=", 2);
        if (parts[0].toLowerCase().contains("password")) {
          throw new IllegalArgumentException(
              "contains a password; leave it out, pgscrape asks for it when it runs");
        }
        if (!PARAMETERS.contains(parts[0]) || parts.length < 2) {
          throw new IllegalArgumentException(
              "has the unknown parameter '" + parts[0] + "'; known are " + sorted());
        }
        parameters.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
      }
    }
    String host = uri.getHost().replaceAll("^\\[|]$", "");
    int port = uri.getPort() < 0 ? 5432 : uri.getPort();
    return new Address(host, port, uri.getPath().substring(1), user, Map.copyOf(parameters));
  }

  public boolean isSameDatabase(Address other) {
    return host.equalsIgnoreCase(other.host)
        && port == other.port
        && database.equals(other.database);
  }

  public boolean isSameServer(Address other) {
    return host.equalsIgnoreCase(other.host) && port == other.port;
  }

  /** Another database on the same server. */
  public Address withDatabase(String name) {
    return new Address(host, port, name, username, parameters);
  }

  private static String sorted() {
    return String.join(", ", PARAMETERS.stream().sorted().toList());
  }

  @Override
  public String toString() {
    return host + ":" + port + "/" + database;
  }
}
