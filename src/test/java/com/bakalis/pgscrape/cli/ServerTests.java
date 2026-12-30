package com.bakalis.pgscrape.cli;

import static org.assertj.core.api.Assertions.assertThat;

import com.bakalis.pgscrape.snapshot.Terminal;
import com.bakalis.pgscrape.structure.SystemProcessRunner;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.AfterParameterizedClassInvocation;
import org.junit.jupiter.params.BeforeParameterizedClassInvocation;
import org.junit.jupiter.params.Parameter;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * One PostgreSQL server per version, and what the tests do with it. Needs Docker, and the
 * PostgreSQL client tools on the PATH or in PGSCRAPE_PG_BIN. Choose versions with -Dpg.versions=17.
 */
abstract class ServerTests {
  static final String PASSWORD = "typed-pass-word";

  static Stream<String> versions() {
    return Stream.of(System.getProperty("pg.versions", "15,16,17,18,19").split(","));
  }

  @Parameter String version;
  @TempDir Path folder;
  private PostgreSQLContainer server;
  private int databases;

  record Run(int code, String out, String err) {}

  /** Fills the database `source`. */
  abstract void prepare() throws Exception;

  @BeforeParameterizedClassInvocation
  void start() throws Exception {
    server =
        new PostgreSQLContainer("postgres:" + version + "-alpine")
            .withUsername("postgres")
            .withPassword(PASSWORD)
            .withDatabaseName("source")
            .withCommand(
                "postgres",
                "-c",
                "wal_level=logical",
                "-c",
                "fsync=off",
                "-c",
                "allow_in_place_tablespaces=on");
    server.start();
    prepare();
  }

  @AfterParameterizedClassInvocation
  void stop() {
    server.stop();
  }

  static String resource(String name) throws IOException {
    try (var in = ServerTests.class.getResourceAsStream(name)) {
      return new String(in.readAllBytes());
    }
  }

  String url(String database) {
    return "jdbc:postgresql://"
        + server.getHost()
        + ":"
        + server.getMappedPort(5432)
        + "/"
        + database;
  }

  /** For --set source=, baseline= or target=. */
  String address(String database) {
    return "postgresql://" + server.getHost() + ":" + server.getMappedPort(5432) + "/" + database;
  }

  String copyOf(String template) throws SQLException {
    String name = "copy" + ++databases;
    execute("postgres", "CREATE DATABASE " + name + " TEMPLATE " + template);
    return name;
  }

  void execute(String database, String sql) throws SQLException {
    try (var connection =
            DriverManager.getConnection(
                url(database) + "?preferQueryMode=simple", "postgres", PASSWORD);
        var statement = connection.createStatement()) {
      statement.execute(sql);
    }
  }

  List<String> query(String database, String sql) throws SQLException {
    try (var connection = DriverManager.getConnection(url(database), "postgres", PASSWORD);
        var rows = connection.createStatement().executeQuery(sql)) {
      var result = new ArrayList<String>();
      while (rows.next()) {
        result.add(rows.getString(1));
      }
      return result;
    }
  }

  String emptyDatabase() throws SQLException {
    String name = "target" + ++databases;
    execute("postgres", "CREATE DATABASE " + name);
    return name;
  }

  /** True to treat every table as one that is too large for the memory. */
  static final boolean LARGE = Boolean.getBoolean("pg.large");

  /** What was written, without the random keys and what names the limit or the time. */
  Map<String, String> written() throws IOException {
    var files = new TreeMap<String, String>();
    Path out = folder.resolve("out");
    try (var paths = Files.walk(out)) {
      for (Path path : paths.filter(Files::isRegularFile).toList()) {
        files.put(
            out.relativize(path).toString(),
            Files.readString(path)
                .replaceAll("(?m)^\\\\(un)?restrict \\w+$", "")
                .replaceAll("\"(created|max_rows)\" : .*", ""));
      }
    }
    return files;
  }

  /** Compared one by one, to see which one differs. */
  void sameFiles(Map<String, String> expected) throws IOException {
    var files = written();
    assertThat(files.keySet()).isEqualTo(expected.keySet());
    for (String name : expected.keySet()) {
      assertThat(files.get(name)).as(name).isEqualTo(expected.get(name));
    }
  }

  /** Nobody is there, unless a test puts somebody there. */
  Terminal terminal = Terminal.system();

  @AfterEach
  void nobodyIsAtTheTerminal() {
    terminal = Terminal.system();
  }

  Run pgscrape(String command, String select, String include, String... options)
      throws IOException {
    Path file =
        Files.writeString(
            folder.resolve("job.yaml"),
            """
            version: 1
            source: postgresql://%s:%d/source
            output: { folder: ./out }
            select: %s
            include: %s
            data: { max_rows: %d }
            """
                .formatted(
                    server.getHost(),
                    server.getMappedPort(5432),
                    select,
                    include,
                    LARGE ? 0 : 100_000));
    var variables = new HashMap<String, String>();
    if (System.getenv("PGSCRAPE_PG_BIN") != null) {
      variables.put("PGSCRAPE_PG_BIN", System.getenv("PGSCRAPE_PG_BIN"));
    }
    for (String role : List.of("SOURCE", "BASELINE", "TARGET", "SCRATCH")) {
      variables.put("PGSCRAPE_" + role + "_PASSWORD", PASSWORD);
    }
    var out = new StringWriter();
    var err = new StringWriter();
    var args = new ArrayList<>(List.of(command, file.toString(), "-U", "postgres"));
    args.addAll(List.of(options));
    if (LARGE
        && List.of("export", "diff", "verify").contains(command)
        && !args.contains("--allow-large-tables")) {
      args.add("--allow-large-tables");
    }
    int code =
        PgscrapeCommand.commandLine(new Environment(variables, terminal, new SystemProcessRunner()))
            .setOut(new PrintWriter(out))
            .setErr(new PrintWriter(err))
            .execute(args.toArray(String[]::new));
    return new Run(code, out.toString(), err.toString());
  }

  void export(String select, String include, String... options) throws IOException {
    var args = new ArrayList<>(List.of(options));
    args.add("--force");
    Run run = pgscrape("export", select, include, args.toArray(String[]::new));
    assertThat(run.code()).as(run.out() + run.err()).isZero();
  }

  String output(String name) throws IOException {
    return Files.readString(folder.resolve("out").resolve(name));
  }

  String program(String name) {
    String bin = System.getenv("PGSCRAPE_PG_BIN");
    return bin == null ? name : Path.of(bin, name).toString();
  }

  /** Two databases that start with the same tables, and options that compare them. */
  String[] pair(String tables, String before, String after) throws SQLException {
    String left = emptyDatabase();
    right = "target" + ++databases;
    // Sorts text in another way, as a server on another system can.
    execute(
        "postgres",
        "CREATE DATABASE " + right + " TEMPLATE template0 LOCALE_PROVIDER icu ICU_LOCALE 'en-US'");
    execute(left, "CREATE SCHEMA cfg;" + tables + after);
    execute(right, "CREATE SCHEMA cfg;" + tables + before);
    return new String[] {
      set("source", address(left)),
      set("baseline", address(right)),
      set("target", address(right)),
      set("data.tables", "cfg.*")
    };
  }

  /** The database that the last pair changes. */
  String right;

  Run run(String command, String select, String include, String... options) throws IOException {
    var args = new ArrayList<>(List.of(options));
    if (command.equals("diff")) {
      args.add("--force");
    }
    return pgscrape(command, select, include, args.toArray(String[]::new));
  }

  static String[] with(String[] options, String... more) {
    var all = new ArrayList<>(List.of(options));
    all.addAll(List.of(more));
    return all.toArray(String[]::new);
  }

  static String set(String name, String value) {
    return "--set=" + name + "=" + value;
  }

  static void succeeds(Run run) {
    assertThat(run.code()).as(run.out() + run.err()).isZero();
  }

  String client(String program, String database, String... options) {
    var command =
        new ArrayList<>(
            List.of(
                program(program),
                "-h",
                server.getHost(),
                "-p",
                String.valueOf(server.getMappedPort(5432)),
                "-U",
                "postgres",
                "-d",
                database));
    command.addAll(List.of(options));
    var result = new SystemProcessRunner().run(command, Map.of("PGPASSWORD", PASSWORD));
    return result.exitCode() == 0 ? result.stdout() : "FAILED: " + result.stderr();
  }

  String load(String database) {
    return client(
        "psql",
        database,
        "-X",
        "-q",
        "-v",
        "ON_ERROR_STOP=1",
        "-f",
        folder.resolve("out/run.sql").toString());
  }

  /** Independent of pgscrape's own view of the catalogs. */
  String structure(String database) {
    return client("pg_dump", database, "--schema-only").replaceAll("\\\\(un)?restrict \\w+", "");
  }

  /** The output, without what differs in every run. */
  List<String> files() throws IOException {
    try (var files = Files.walk(folder.resolve("out"))) {
      var texts = new ArrayList<String>();
      for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
        texts.add(
            file
                + Files.readString(file)
                    .replaceAll("\\\\(un)?restrict \\w+", "")
                    .replaceAll("\"created\" : \"[^\"]+\"", ""));
      }
      return texts;
    }
  }
}
