package com.bakalis.pgscrape.cli;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.schemadiff.SchemaDiff.Side;
import com.bakalis.pgscrape.script.Blocks;
import com.bakalis.pgscrape.snapshot.Login;
import com.bakalis.pgscrape.snapshot.SqlText;
import com.bakalis.pgscrape.state.CatalogModel;
import com.bakalis.pgscrape.structure.PgTools;
import com.bakalis.pgscrape.structure.StructureExporter;
import com.bakalis.pgscrape.structure.StructureExporter.Part;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Loads a structure into a temporary database and reads it back, so that two structures are written
 * by the same version of PostgreSQL.
 */
final class Scratch {
  /** They need roles, or connect somewhere. Their definitions hardly depend on the version. */
  private static final Set<String> NOT_LOADED =
      Set.of("default privileges", "extension", "policy", "subscription", "user mapping");

  private static final Set<String> NOT_LOADED_ENTRIES =
      Set.of(
          "ACL",
          "COMMENT",
          "DEFAULT ACL",
          "POLICY",
          "SECURITY LABEL",
          "SUBSCRIPTION",
          "USER MAPPING");

  private final Login login;
  private final JobConfig config;
  private final Environment environment;
  private final PgTools tools;

  Scratch(Login login, JobConfig config, Environment environment) {
    this.login = login;
    this.config = config;
    this.environment = environment;
    this.tools = new PgTools(environment.processes(), environment.variables());
  }

  Side reread(LiveState original) {
    String name = "pgscrape_" + new BigInteger(80, new SecureRandom()).toString(36);
    run(
        login,
        "CREATE DATABASE " + SqlText.name(name) + " TEMPLATE template0;\n",
        "create a database");
    try {
      var database =
          new Login(login.address().withDatabase(name), login.username(), login.password());
      run(database, sql(original), "load the structure of " + original.snapshot.login().address());
      var everything = config.selectingEverything(config.include().settings());
      try (var copy = LiveState.open(database, everything, environment, new LargeTables(), true)) {
        return side(original, copy);
      }
    } finally {
      run(login, "DROP DATABASE " + SqlText.name(name) + " WITH (FORCE);\n", "drop " + name);
    }
  }

  private String sql(LiveState original) {
    var settings = new TreeSet<>(config.include().settings());
    settings.removeAll(Set.of("owner", "tablespaces"));
    var include =
        new JobConfig.Include(
            settings, false, config.include().outsideForeignKeys(), config.include().expandViews());
    var exporter = new StructureExporter(tools, include, Map.of());
    var sql = new StringBuilder(Blocks.session("0"));
    original
        .model
        .schemas()
        .forEach(
            schema -> sql.append("CREATE SCHEMA IF NOT EXISTS " + SqlText.name(schema) + ";\n"));
    for (Part part : Part.values()) {
      var entries =
          original.structure.parts().getOrDefault(part, List.of()).stream()
              .filter(entry -> !NOT_LOADED_ENTRIES.contains(entry.type()))
              .toList();
      sql.append(exporter.sql(original.structure, entries, original.snapshot.majorVersion()));
    }
    return sql.toString();
  }

  /** The definitions of the copy, with what only the original can tell. */
  private static Side side(LiveState original, LiveState copy) {
    var model = original.model;
    var read = copy.model;
    check(model, read, m -> m.tables().stream().map(CatalogModel.Table::id));
    check(model, read, m -> m.indexes().stream().map(i -> new TableName(i.schema(), i.name())));
    check(model, read, m -> m.sequences().stream().map(s -> new TableName(s.schema(), s.name())));
    var valid = new HashMap<TableName, Boolean>();
    model.indexes().forEach(i -> valid.put(new TableName(i.schema(), i.name()), i.valid()));
    var objects = new ArrayList<CatalogModel.Definition>();
    read.objects().stream().filter(o -> !NOT_LOADED.contains(o.kind())).forEach(objects::add);
    model.objects().stream().filter(o -> NOT_LOADED.contains(o.kind())).forEach(objects::add);
    return new Side(
        new CatalogModel(
            read.format(),
            read.serverVersion(),
            read.tables(),
            read.indexes().stream()
                .map(i ->
                    new CatalogModel.Index(
                        i.schema(),
                        i.name(),
                        i.table(),
                        i.definition(),
                        i.unique(),
                        valid.get(new TableName(i.schema(), i.name())),
                        i.partitioned(),
                        i.parent()))
                .toList(),
            read.sequences(),
            read.enums(),
            read.domains(),
            objects,
            model.dependents(),
            model.rest()),
        Stream.concat(
                copy.structure.definitions().stream().filter(d -> !NOT_LOADED.contains(d.kind())),
                original.structure.definitions().stream()
                    .filter(d -> NOT_LOADED.contains(d.kind())))
            .toList());
  }

  /** What is missing in the copy would look as if it did not exist. */
  private static void check(
      CatalogModel original, CatalogModel copy, Function<CatalogModel, Stream<TableName>> names) {
    var left = names.apply(original).collect(Collectors.toCollection(TreeSet::new));
    var right = names.apply(copy).collect(Collectors.toCollection(TreeSet::new));
    if (!left.equals(right)) {
      throw new PgscrapeException(
          "The copy on the scratch server does not have the same objects: " + left + ", " + right);
    }
  }

  /** The file can hold definitions of the user's, so only this user can read it. */
  private void run(Login where, String sql, String what) {
    try {
      Path file = Files.createTempFile("pgscrape-", ".sql");
      try {
        Files.writeString(file, sql);
        var result = tools.runScript(where, file);
        if (result.exitCode() != 0) {
          throw new PgscrapeException(
              "The scratch server could not " + what + ": " + result.stderr().strip());
        }
      } finally {
        Files.delete(file);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
