package com.bakalis.pgscrape.cli;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.data.LargeRows;
import com.bakalis.pgscrape.data.Relations;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.data.RowReader;
import com.bakalis.pgscrape.diff.BaselineRows;
import com.bakalis.pgscrape.diff.Buckets;
import com.bakalis.pgscrape.diff.ColumnDiff;
import com.bakalis.pgscrape.diff.DiffPlan;
import com.bakalis.pgscrape.diff.DiffScripts.LargeObjectChange;
import com.bakalis.pgscrape.diff.DiffScripts.SequenceChange;
import com.bakalis.pgscrape.diff.TableData;
import com.bakalis.pgscrape.diff.TableDiff;
import com.bakalis.pgscrape.schemadiff.CreatedSql;
import com.bakalis.pgscrape.schemadiff.Renames;
import com.bakalis.pgscrape.schemadiff.SchemaChanges;
import com.bakalis.pgscrape.schemadiff.SchemaDiff;
import com.bakalis.pgscrape.schemadiff.SchemaScripts;
import com.bakalis.pgscrape.snapshot.Login;
import com.bakalis.pgscrape.state.CatalogModel;
import com.bakalis.pgscrape.state.StateReader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The source next to a database or a state folder.
 *
 * @param schema how the structures differ; if that cannot be changed, the rest is empty
 * @param sourceRows the rows of the source as they were read, or null
 * @param baseline the rows as they are once the structure has changed
 * @param relations what holds while the rows change
 * @param problems why rows cannot be compared
 */
record Comparison(
    SchemaScripts schema,
    RowReader.Data sourceRows,
    List<TableData.Part> parts,
    Map<TableName, TableData> source,
    Map<TableName, TableData> baseline,
    Relations relations,
    List<SequenceChange> sequences,
    List<LargeObjectChange> largeObjects,
    List<String> problems,
    List<String> warnings) {

  /** One side of a comparison that is not the source. {@code database} is null for a folder. */
  private record Baseline(
      LiveState database,
      CatalogModel model,
      SchemaDiff.Side side,
      Renames renames,
      Relations relations,
      List<TableData.Part> parts,
      List<SequenceChange> sequences,
      Map<Long, String> largeObjects) {}

  /**
   * @param check true if differences are only shown, so no SQL is needed
   */
  static Comparison withDatabase(
      LiveState source,
      LiveState baseline,
      JobConfig config,
      Supplier<Login> scratch,
      Environment environment,
      boolean check,
      Supplier<Path> files) {
    var sourceSide = source.side();
    var baselineSide = baseline.side();
    int left = source.snapshot.majorVersion();
    int right = baseline.snapshot.majorVersion();
    if (config.select().structure() && left != right) {
      Login login = scratch.get();
      if (login == null) {
        throw new PgscrapeException(
            "The source runs PostgreSQL %d and the baseline %d, which can write the same definition differently. Set scratch to a server for temporary databases, or select.structure: false to compare rows only."
                .formatted(left, right),
            2,
            null);
      }
      var server = new Scratch(login, config, environment);
      sourceSide = server.reread(source);
      baselineSide = server.reread(baseline);
    }
    var rows = baseline.rows.readUnchecked(baseline.aboveLimit(), files);
    return compare(
        source,
        sourceSide,
        new Baseline(
            baseline,
            baseline.model,
            baselineSide,
            baseline.renames,
            baseline.relations,
            TableData.parts(baseline.selection, rows),
            sequences(rows),
            rows.largeObjects()),
        config,
        check,
        files);
  }

  static Comparison withFolder(
      LiveState source, StateReader.State baseline, JobConfig config, Supplier<Path> files) {
    int left = source.snapshot.majorVersion();
    int right = baseline.model().serverVersion();
    if (config.select().structure() && left != right) {
      throw new PgscrapeException(
          "The source runs PostgreSQL %d, and the baseline was made from %d. Across versions, structures can only be compared with a database as the baseline, or not at all with select.structure: false."
              .formatted(left, right));
    }
    if (config.select().structure() && source.pgDump != baseline.definitions().pgDumpVersion()) {
      throw new PgscrapeException(
          "The baseline was made with pg_dump "
              + baseline.definitions().pgDumpVersion()
              + ", this is "
              + source.pgDump
              + ", and they can write the same object differently. Make a new export.");
    }
    return compare(
        source,
        source.side(),
        new Baseline(
            null,
            baseline.model(),
            new SchemaDiff.Side(baseline.model(), baseline.definitions().objects()),
            baseline.renames(),
            baseline.relations(),
            baseline.rows(),
            baseline.sequences().stream()
                .map(s ->
                    new SequenceChange(s.schema(), s.name(), s.value(), s.called(), s.increment()))
                .toList(),
            baseline.largeObjects()),
        config,
        false,
        files);
  }

  private static Comparison compare(
      LiveState source,
      SchemaDiff.Side sourceSide,
      Baseline baseline,
      JobConfig config,
      boolean check,
      Supplier<Path> files) {
    var rows = source.rows.read(source.aboveLimit(), files);
    var parts = TableData.parts(source.selection, rows);
    checkPartitionSettings(parts, config);
    var tables = TableData.of(parts);
    var renames = baseline.renames();
    var relations = renames.after(baseline.relations());
    SchemaChanges changes;
    if (config.select().structure()) {
      changes =
          SchemaDiff.compare(
              sourceSide,
              new SchemaDiff.Side(
                  renames.after(baseline.side().model()), baseline.side().definitions()),
              context(source, baseline, relations, parts, tables, config),
              config);
    } else {
      changes =
          SchemaChanges.stoppedBy(
              ColumnDiff.compare(source.model, baseline.model(), source.dataTables()));
    }
    boolean stopped = !changes.impossible().isEmpty() || (check && !changes.isEmpty());
    var schema =
        new SchemaScripts(
            changes,
            check || stopped ? CreatedSql.NONE : source.created(changes),
            baseline.model(),
            renames,
            source.roles(config, changes.roles()));
    if (stopped) {
      var none = new Relations(List.of(), List.of());
      return new Comparison(
          schema, null, List.of(), Map.of(), Map.of(), none, List.of(), List.of(), List.of(),
          List.of());
    }
    var before =
        TableData.of(
            baseline.parts().stream()
                .map(renames::after)
                // They go with their partition, and come back from the source if it has them.
                .filter(part -> !changes.droppedPartitions().contains(part.name()))
                .toList());
    if (baseline.database() != null) {
      addRowsOutsideFilter(tables, before, baseline.database(), config, files);
    }
    var servers =
        Stream.of(baseline.database(), source)
            .filter(state -> state != null)
            .map(state -> state.snapshot)
            .toList();
    var shaped = new BaselineRows(changes, servers, files);
    before.replaceAll(
        (name, table) -> tables.containsKey(name) ? shaped.shape(table, tables.get(name)) : table);

    var warnings = new ArrayList<>(rows.warnings());
    // Said for an export, which goes on without a key.
    warnings.removeIf(warning -> warning.contains(" has no key. "));
    warnings.addAll(changes.notes());
    if (!schema.created().redacted().isEmpty()) {
      warnings.add(
          "Passwords were replaced by CHANGE_ME in: "
              + String.join(", ", schema.created().redacted()));
    }
    return new Comparison(
        schema,
        rows,
        parts,
        tables,
        before,
        changes.during(relations),
        raised(rows, baseline.sequences(), changes, warnings),
        objects(rows, baseline.largeObjects(), warnings),
        shaped.problems(),
        warnings);
  }

  private static SchemaDiff.Context context(
      LiveState source,
      Baseline baseline,
      Relations relations,
      List<TableData.Part> parts,
      Map<TableName, TableData> tables,
      JobConfig config) {
    var copied = new HashMap<TableName, Boolean>();
    for (TableData.Part part : parts) {
      if (tables.get(part.whole()).key().isEmpty()
          && config.data().noKey() == JobConfig.NoKey.SKIP) {
        continue;
      }
      boolean filtered = config.table(part.whole().full()).where() != null;
      copied.put(part.whole(), filtered);
      copied.put(part.name(), filtered);
    }
    var forKeys =
        source.copiedRelations(config).foreignKeys().stream()
            .filter(key -> key.parentIndex() != null)
            .map(key -> new TableName(key.parent().schema(), key.parentIndex()))
            .collect(Collectors.toSet());
    var settings = new HashMap<String, String>();
    for (Kind kind : Kind.values()) {
      if (kind.setting() != null) {
        settings.put(kind.label(), kind.setting());
      }
    }
    for (String part : List.of("configuration", "dictionary", "parser", "template")) {
      settings.put("text search " + part, Kind.TEXT_SEARCH.setting());
    }
    int version =
        baseline.database() == null
            ? baseline.model().serverVersion()
            : baseline.database().snapshot.majorVersion();
    return new SchemaDiff.Context(
        relations,
        version,
        copied,
        forKeys,
        settings,
        baseline.database() == null ? null : baseline.database().roles(),
        baseline.renames());
  }

  private static void checkPartitionSettings(List<TableData.Part> parts, JobConfig config) {
    for (String name : config.tableSettings().keySet()) {
      boolean partition =
          parts.stream()
              .anyMatch(p -> p.name().full().equals(name) && !p.whole().full().equals(name));
      if (partition) {
        throw new PgscrapeException(
            "tables." + name + ": in a diff, give these settings for the partitioned table",
            2,
            null);
      }
    }
  }

  /** A row can be new to the selection and still exist: then it is changed, not inserted. */
  private static void addRowsOutsideFilter(
      Map<TableName, TableData> source,
      Map<TableName, TableData> baseline,
      LiveState database,
      JobConfig config,
      Supplier<Path> files) {
    for (TableData table : source.values()) {
      TableData before = baseline.get(table.name());
      if (config.table(table.name().full()).where() == null
          || table.key().isEmpty()
          || before == null
          || !before.columnNames().containsAll(table.key())) {
        continue;
      }
      var missing = missingKeys(table, before, files);
      var renames = database.renames;
      var found =
          database.rows.byKey(
              renames.before(table.name()),
              before.columns().stream()
                  .map(column -> column.named(renames.before(table.name(), column.name())))
                  .toList(),
              table.key().stream().map(column -> renames.before(table.name(), column)).toList(),
              missing);
      baseline.put(table.name(), before.withRows(LargeRows.concat(List.of(before.rows(), found))));
    }
  }

  /** Of the rows that only the source has. */
  private static List<List<String>> missingKeys(
      TableData table, TableData before, Supplier<Path> files) {
    int[] left = table.positions(table.key());
    int[] right = before.positions(table.key());
    var missing = new ArrayList<List<String>>();
    if (LargeRows.isLarge(table.rows()) || LargeRows.isLarge(before.rows())) {
      Buckets.forEach(
          table.rows(),
          left,
          before.rows(),
          right,
          files,
          (rows, known) ->
              addMissing(
                  rows.stream().map(Buckets.Row::values).toList(),
                  left,
                  known.stream().map(Buckets.Row::values).toList(),
                  right,
                  missing));
    } else {
      addMissing(table.rows(), left, before.rows(), right, missing);
    }
    return missing;
  }

  private static void addMissing(
      Collection<List<String>> rows,
      int[] left,
      Collection<List<String>> before,
      int[] right,
      List<List<String>> missing) {
    var known = new HashSet<List<String>>();
    before.forEach(row -> known.add(TableData.pick(row, right)));
    rows.stream()
        .map(row -> TableData.pick(row, left))
        .filter(key -> !known.contains(key))
        .forEach(missing::add);
  }

  private static List<SequenceChange> sequences(RowReader.Data data) {
    return data.sequences().stream()
        .map(s ->
            new SequenceChange(
                s.sequence().schema(), s.sequence().name(), s.value(), s.called(), s.increment()))
        .toList();
  }

  private static List<SequenceChange> raised(
      RowReader.Data rows,
      List<SequenceChange> sequencesBefore,
      SchemaChanges changes,
      List<String> warnings) {
    var before =
        sequencesBefore.stream()
            .collect(
                Collectors.toMap(s -> new TableName(s.schema(), s.name()), s -> s, (a, b) -> a));
    var raised = new ArrayList<SequenceChange>();
    for (SequenceChange sequence : sequences(rows)) {
      var name = new TableName(sequence.schema(), sequence.name());
      SequenceChange now = before.get(changes.oldSequence(name));
      if (changes.newSequences().contains(name)) {
        raised.add(sequence);
      } else if (now == null) {
        warnings.add("Sequence " + name.full() + " is not on the baseline, so it is not compared.");
      } else if (now.isBehind(sequence)) {
        raised.add(sequence);
      }
    }
    return raised;
  }

  private static List<LargeObjectChange> objects(
      RowReader.Data rows, Map<Long, String> objectsBefore, List<String> warnings) {
    var objects = new ArrayList<LargeObjectChange>();
    new TreeMap<>(rows.largeObjects())
        .forEach((oid, content) -> {
          if (content != null && !content.equals(objectsBefore.get(oid))) {
            objects.add(new LargeObjectChange(oid, objectsBefore.get(oid), content));
          }
        });
    long left =
        objectsBefore.keySet().stream().filter(o -> !rows.largeObjects().containsKey(o)).count();
    if (left > 0) {
      warnings.add(left + " large objects are no longer referred to. They are not deleted.");
    }
    return objects;
  }

  DiffPlan plan(JobConfig config, Supplier<Path> files) {
    return DiffPlan.of(source.values(), baseline, relations, schema.changes(), config, files);
  }

  /** For a check only, which needs no key. */
  List<TableDiff> rowDifferences(JobConfig config, Supplier<Path> files) {
    return DiffPlan.compare(source.values(), baseline, config, files);
  }

  /** What this version does not look at, so that nobody takes silence for a match. */
  static List<String> notCompared(JobConfig config, SchemaChanges changes) {
    var lines = new ArrayList<String>();
    if (!config.select().structure()) {
      lines.add("The structure, apart from the columns of the tables: select.structure is false.");
      return lines;
    }
    changes
        .byNameOnly()
        .forEach(name ->
            lines.add(name + ": exists on both sides, but its" + " definition is not compared"));
    return lines;
  }

  static List<String> lines(List<SequenceChange> sequences) {
    return sequences.stream().map(s -> s.schema() + "." + s.name() + " to " + s.value()).toList();
  }

  static List<String> objectLines(List<LargeObjectChange> objects) {
    return objects.stream()
        .map(o -> o.oid() + (o.before() == null ? ": new" : ": changed content"))
        .toList();
  }
}
