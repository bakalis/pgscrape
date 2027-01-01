package com.bakalis.pgscrape.snapshot;

import com.bakalis.pgscrape.Json;
import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.config.Address;
import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** One read-only transaction on a database. pg_dump can join it through its id. */
public final class Snapshot implements AutoCloseable {
  // TODO(MISSING-04): the versions the user runs; the design assumes 15 to 19.
  private static final int OLDEST = 15;
  private static final int NEWEST = 19;

  /** In queries, {@code pgscrape_role(oid)} is the name of a role, or its other name. */
  private static final Pattern ROLE = Pattern.compile("pgscrape_role\\(([\\w.]+)\\)");

  private final Login login;
  private final Connection connection;
  private final int majorVersion;
  private final Map<String, String> roles;
  private final String id;

  private Snapshot(Login login, Connection connection, Map<String, String> roles)
      throws SQLException {
    this.login = login;
    this.roles = roles;
    this.connection = connection;
    this.majorVersion = connection.getMetaData().getDatabaseMajorVersion();
    if (majorVersion < OLDEST || majorVersion > NEWEST) {
      throw new PgscrapeException(
          login.address()
              + " runs PostgreSQL "
              + majorVersion
              + "; supported are "
              + OLDEST
              + " to "
              + NEWEST);
    }
    // Names come back with their schema, and values look the same whatever the client's settings.
    try (var statement = connection.createStatement()) {
      statement.execute(
          """
          SET search_path = '';
          SET TimeZone = 'UTC';
          SET DateStyle = 'ISO, YMD';
          SET IntervalStyle = 'postgres';
          SET extra_float_digits = 1;
          SET bytea_output = 'hex';
          SET lc_monetary = 'C';
          SET default_transaction_read_only = on;
          SET row_security = off;
          SET statement_timeout = 0;
          SET idle_in_transaction_session_timeout = 0\
          """);
    }
    connection.setAutoCommit(false);
    try (var statement = connection.createStatement()) {
      statement.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
    }
    this.id = queryOne("SELECT pg_export_snapshot()");
  }

  public static Snapshot open(Login login) {
    return open(login, Map.of());
  }

  /**
   * @param roles other names for some roles; see {@link #ROLE}
   */
  public static Snapshot open(Login login, Map<String, String> roles) {
    Address address = login.address();
    var properties = new Properties();
    properties.setProperty("user", login.username());
    properties.setProperty("password", login.password());
    properties.setProperty("ApplicationName", "pgscrape");
    properties.setProperty("connectTimeout", "15");
    address.parameters().forEach(properties::setProperty);
    String host = address.host().contains(":") ? "[" + address.host() + "]" : address.host();
    String database =
        java.net.URLEncoder.encode(address.database(), java.nio.charset.StandardCharsets.UTF_8);
    Connection connection;
    try {
      connection =
          DriverManager.getConnection(
              "jdbc:postgresql://" + host + ":" + address.port() + "/" + database, properties);
    } catch (SQLException e) {
      throw new PgscrapeException("Cannot connect as " + login + ": " + e.getMessage(), 1, e);
    }
    try {
      return new Snapshot(login, connection, roles);
    } catch (SQLException e) {
      close(connection);
      throw new PgscrapeException("Cannot read " + address + ": " + e.getMessage(), 1, e);
    } catch (RuntimeException e) {
      close(connection);
      throw e;
    }
  }

  public Login login() {
    return login;
  }

  public int majorVersion() {
    return majorVersion;
  }

  public String id() {
    return id;
  }

  public interface RowMapper<T> {
    T map(ResultSet row) throws SQLException;
  }

  /** What to do with a row that is not kept. */
  public interface RowAction {
    void accept(ResultSet row) throws SQLException, IOException;
  }

  /** Holds only {@code portion} rows at a time. */
  public void forEach(String sql, int portion, RowAction action) throws IOException {
    try (var statement = connection.createStatement();
        var rows = execute(statement, sql, portion)) {
      while (rows.next()) {
        action.accept(rows);
      }
    } catch (SQLException e) {
      throw new PgscrapeException(
          "Reading " + login.address() + " failed: " + e.getMessage(), 1, e);
    }
  }

  public <T> List<T> query(String sql, RowMapper<T> mapper) {
    try (var statement = connection.createStatement();
        var rows = execute(statement, sql, 1000)) {
      var result = new ArrayList<T>();
      while (rows.next()) {
        result.add(mapper.map(rows));
      }
      return result;
    } catch (SQLException e) {
      throw new PgscrapeException(
          "Reading " + login.address() + " failed: " + e.getMessage(), 1, e);
    }
  }

  /** Empty if PostgreSQL rejects the query. The snapshot can still be used. */
  public <T> Optional<List<T>> tryQuery(String sql, RowMapper<T> mapper) {
    try {
      var before = connection.setSavepoint();
      try {
        return Optional.of(query(sql, mapper));
      } catch (PgscrapeException e) {
        connection.rollback(before);
        return Optional.empty();
      }
    } catch (SQLException e) {
      throw new PgscrapeException(
          "Reading " + login.address() + " failed: " + e.getMessage(), 1, e);
    }
  }

  /** The query for SQL that runs without pgscrape. */
  public static String plain(String sql) {
    return ROLE.matcher(sql).replaceAll("pg_get_userbyid($1)");
  }

  /** In portions, so that the driver does not hold a whole table twice. */
  private ResultSet execute(java.sql.Statement statement, String sql, int portion)
      throws SQLException {
    statement.setFetchSize(portion);
    return statement.executeQuery(
        ROLE.matcher(sql).replaceAll(match -> Matcher.quoteReplacement(role(match.group(1)))));
  }

  /** A name and not text, which would be sorted in another way. */
  private String role(String oid) {
    String name = "pg_get_userbyid(" + oid + ")";
    return roles.isEmpty()
        ? name
        : "coalesce(%s::jsonb ->> %s::text, %s)::name"
            .formatted(SqlText.literal(Json.PRETTY.writeValueAsString(roles)), name, name);
  }

  public String queryOne(String sql) {
    return query(sql, row -> row.getString(1)).getFirst();
  }

  @Override
  public void close() {
    close(connection);
  }

  private static void close(Connection connection) {
    try {
      connection.close();
    } catch (SQLException e) {
      // The transaction was read-only, and the server ends it by itself.
    }
  }
}
