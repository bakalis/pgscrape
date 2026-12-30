package com.bakalis.pgscrape.state;

import com.bakalis.pgscrape.Json;
import com.bakalis.pgscrape.data.Relations;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.data.RowReader;
import com.bakalis.pgscrape.data.TableRows.Column;
import com.bakalis.pgscrape.diff.TableData;
import com.bakalis.pgscrape.script.Content;
import com.bakalis.pgscrape.script.FileNames;
import com.bakalis.pgscrape.structure.StructureExporter.WholeDefinition;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import tools.jackson.databind.json.JsonMapper;

/** The state folder: what a later diff needs to know without the database. */
public final class StateFiles {
  private static final JsonMapper LINES = JsonMapper.builder().build();

  /** The first line of a rows file. Each other line is one row, as an array of texts. */
  public record RowsHeader(
      String schema,
      String table,
      TableName whole,
      List<String> columns,
      List<String> types,
      List<String> key) {}

  public record Sequence(String schema, String name, long value, boolean called, Long increment) {}

  public record Definitions(int pgDumpVersion, List<WholeDefinition> objects) {}

  private StateFiles() {}

  public static Map<String, Content> of(
      CatalogModel model,
      Relations relations,
      List<TableData.Part> parts,
      RowReader.Data data,
      Definitions definitions) {
    var files = new LinkedHashMap<String, Content>();
    files.put("state/catalog.json", Content.of(Json.PRETTY.writeValueAsString(model) + "\n"));
    files.put(
        "state/definitions.json", Content.of(Json.PRETTY.writeValueAsString(definitions) + "\n"));
    files.put("state/relations.json", Content.of(Json.PRETTY.writeValueAsString(relations) + "\n"));
    var sequences =
        data.sequences().stream()
            .map(s ->
                new Sequence(
                    s.sequence().schema(),
                    s.sequence().name(),
                    s.value(),
                    s.called(),
                    s.increment()))
            .toList();
    files.put("state/sequences.json", Content.of(Json.PRETTY.writeValueAsString(sequences) + "\n"));
    // Also for an empty table: that its rows were copied is part of the state.
    var names = new ArrayList<String>();
    for (TableData.Part table : parts) {
      var header =
          new RowsHeader(
              table.name().schema(),
              table.name().name(),
              table.whole(),
              table.columns().stream().map(Column::name).toList(),
              table.columns().stream().map(Column::type).toList(),
              table.key());
      String name = FileNames.of(table.name().full()) + ".jsonl";
      names.add(name);
      files.put(
          "state/rows/" + name,
          out -> {
            out.write(LINES.writeValueAsString(header) + "\n");
            for (var row : table.rows()) {
              out.write(LINES.writeValueAsString(row) + "\n");
            }
          });
    }
    // Parents first, which is an order that names do not show.
    files.put("state/tables.json", Content.of(Json.PRETTY.writeValueAsString(names) + "\n"));
    if (!data.largeObjects().isEmpty()) {
      files.put(
          "state/large_objects.json",
          Content.of(Json.PRETTY.writeValueAsString(new TreeMap<>(data.largeObjects())) + "\n"));
    }
    return files;
  }
}
