package com.bakalis.pgscrape.state;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.data.Relations;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.data.StoredRows;
import com.bakalis.pgscrape.data.TableRows.Column;
import com.bakalis.pgscrape.diff.TableData;
import com.bakalis.pgscrape.schemadiff.Renames;
import com.bakalis.pgscrape.script.OutputFolder;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Reads the state folder of an earlier run, to compare with as if it were a database. */
public final class StateReader {
  private static final JsonMapper JSON = JsonMapper.shared();

  public record State(
      CatalogModel model,
      StateFiles.Definitions definitions,
      Relations relations,
      List<TableData.Part> rows,
      List<StateFiles.Sequence> sequences,
      Map<Long, String> largeObjects,
      Renames renames) {}

  private final Path folder;

  private StateReader(Path folder) {
    this.folder = folder;
  }

  public static State read(Path folder, JobConfig config) {
    try {
      return new StateReader(folder).read(config);
    } catch (IOException | JacksonException e) {
      throw new PgscrapeException("Cannot read the baseline " + folder + ": " + e, 1, e);
    }
  }

  private State read(JobConfig config) throws IOException {
    JsonNode manifest = OutputFolder.manifest(folder);
    if (!Files.isRegularFile(folder.resolve("state/catalog.json"))) {
      throw new PgscrapeException(
          "The baseline " + folder + " has no state: that run did not finish its work.", 2, null);
    }
    int format = JSON.readTree(text("state/catalog.json")).path("format").asInt(0);
    if (format != CatalogModel.FORMAT) {
      throw new PgscrapeException(
          "Another version of pgscrape wrote the baseline "
              + folder
              + ". Make a new export, or use a database as the baseline.");
    }
    OutputFolder.checkFiles(folder, manifest, name -> name.startsWith("state/"));
    var model = JSON.readValue(text("state/catalog.json"), CatalogModel.class);
    var names = model.tables().stream().map(CatalogModel.Table::id).collect(Collectors.toSet());
    var renames = new Renames(config, names::contains);
    renames.readColumns(model);
    checkScope(manifest.path("scope"), renames.before(config));
    var rows = new ArrayList<TableData.Part>();
    for (JsonNode table : JSON.readTree(text("state/tables.json"))) {
      rows.add(part(table.stringValue(), config.data().maxRows()));
    }
    Map<Long, String> largeObjects =
        Files.exists(folder.resolve("state/large_objects.json"))
            ? JSON.readValue(text("state/large_objects.json"), new TypeReference<>() {})
            : Map.of();
    return new State(
        model,
        JSON.readValue(text("state/definitions.json"), StateFiles.Definitions.class),
        JSON.readValue(text("state/relations.json"), Relations.class),
        rows,
        JSON.readValue(text("state/sequences.json"), new TypeReference<>() {}),
        largeObjects,
        renames);
  }

  private String text(String name) throws IOException {
    return Files.readString(folder.resolve(name));
  }

  /** Above the limit, the rows stay in the file. */
  private TableData.Part part(String file, long maxRows) throws IOException {
    Path path = folder.resolve("state/rows/" + file);
    Collection<List<String>> rows = new ArrayList<>();
    StateFiles.RowsHeader header;
    try (var in = Files.newBufferedReader(path)) {
      header = JSON.readValue(in.readLine(), StateFiles.RowsHeader.class);
      long count = 0;
      for (String line = in.readLine(); line != null; line = in.readLine()) {
        count++;
        if (count <= maxRows) {
          rows.add(JSON.readValue(line, new TypeReference<ArrayList<String>>() {}));
        }
      }
      if (count > maxRows) {
        rows = new StoredRows(path, 1, count);
      }
    }
    var columns = new ArrayList<Column>();
    for (int i = 0; i < header.columns().size(); i++) {
      // Only the names count: the SQL is written with the columns of the source.
      String type = header.types().get(i);
      columns.add(new Column(header.columns().get(i), type, type, false, true, false, false));
    }
    return new TableData.Part(
        new TableName(header.schema(), header.table()),
        header.whole(),
        columns,
        header.key(),
        rows);
  }

  /** What was not selected then would look as if it did not exist. */
  private void checkScope(JsonNode recorded, JobConfig config) {
    var before = new TreeMap<String, String>();
    var now = new TreeMap<String, String>();
    flatten("", recorded, before);
    flatten("", JSON.valueToTree(config.scope()), now);
    var names = new TreeSet<>(before.keySet());
    names.addAll(now.keySet());
    var different =
        names.stream()
            .filter(name -> !before.getOrDefault(name, "").equals(now.getOrDefault(name, "")))
            .map(name ->
                "  %s: %s then, %s now"
                    .formatted(
                        name,
                        before.getOrDefault(name, "not set"),
                        now.getOrDefault(name, "not set")))
            .toList();
    if (!different.isEmpty()) {
      throw new PgscrapeException(
          "The baseline "
              + folder
              + " was made with other settings:\n"
              + String.join("\n", different),
          2,
          null);
    }
  }

  private static void flatten(String name, JsonNode node, Map<String, String> into) {
    if (node.isObject()) {
      node.properties()
          .forEach(entry ->
              flatten(
                  name.isEmpty() ? entry.getKey() : name + "." + entry.getKey(),
                  entry.getValue(),
                  into));
    } else {
      into.put(name, node.toString());
    }
  }
}
