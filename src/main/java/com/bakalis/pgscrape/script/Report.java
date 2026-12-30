package com.bakalis.pgscrape.script;

import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.data.RowReader;
import com.bakalis.pgscrape.selection.Selection;
import com.bakalis.pgscrape.structure.SecretRedactor;
import com.bakalis.pgscrape.structure.StructureExporter.Structure;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

/** The human side of an export: what came along, what did not, and why. */
public record Report(
    Selection selection,
    Structure structure,
    RowReader.Data data,
    Extras extras,
    JobConfig config,
    List<String> notes) {

  /** Kinds this version cannot copy. The run returns code 4 if there are any. */
  public List<String> unknown() {
    var unknown = new ArrayList<>(selection.catalog().unknown());
    structure.entries().unknown().forEach(entry -> unknown.add(entry.type() + " " + entry.rest()));
    return unknown;
  }

  public List<String> warnings() {
    var warnings = new ArrayList<>(notes);
    warnings.addAll(data.warnings());
    warnings.addAll(selection.warnings());
    if (config.include().isOn("roles")) {
      for (var role : extras.roles()) {
        if (!role.special().isEmpty()) {
          warnings.add(
              "Role "
                  + role.name()
                  + " is created without: "
                  + String.join(", ", role.special())
                  + ".");
        }
      }
    }
    return warnings;
  }

  public String markdown() {
    var out = new StringBuilder("# Export report\n");
    if (!unknown().isEmpty()) {
      out.append("\n## Not supported\n\nThis version of pgscrape cannot copy these:\n\n");
      unknown().forEach(name -> out.append("- ").append(text(name)).append('\n'));
    }
    if (!warnings().isEmpty()) {
      out.append("\n## Warnings\n\n");
      warnings().forEach(warning -> out.append("- ").append(text(warning)).append('\n'));
    }
    if (!structure.redacted().isEmpty()) {
      out.append(
          "\n## Passwords to fill in\n\nReplaced by `"
              + SecretRedactor.REPLACEMENT
              + "` in the SQL files:\n\n");
      structure.redacted().forEach(name -> out.append("- ").append(text(name)).append('\n'));
    }
    if (!data.tables().isEmpty()) {
      out.append(
          "\n## Rows\n\nThe SQL files and `state/` contain these rows as they are. Check them for"
              + " secrets before you commit them.\n\n| Table | Rows | Key |\n| --- | --- | --- |\n");
      for (var table : data.tables()) {
        row(
            out,
            table.table().fullName(),
            String.valueOf(table.rows().size()),
            String.join(", ", table.key()));
      }
      if (!config.select().structure()) {
        out.append("\nThe structure was not copied: select.structure is false.\n");
        return out.toString();
      }
    }
    out.append("\n## Copied\n\n| Kind | Name | Added because |\n| --- | --- | --- |\n");
    for (DbObject object : selection.objects()) {
      if (object.kind() != Kind.SCHEMA) {
        row(
            out,
            object.kind().label(),
            fullName(object),
            selection.reasons().getOrDefault(object.id(), ""));
      }
    }
    out.append("\n## Not copied\n\n");
    if (selection.omitted().isEmpty() && structure.entries().off().isEmpty()) {
      out.append("Nothing related was left out.\n");
    }
    var counts = new TreeMap<String, Integer>();
    selection
        .omitted()
        .forEach(omitted ->
            counts.merge(
                omitted.object().kind().label() + " | " + settingOf(omitted.object()),
                1,
                Integer::sum));
    structure
        .entries()
        .off()
        .forEach(
            (setting, count) -> counts.put(setting.replace('_', ' ') + " | " + setting, count));
    if (!counts.isEmpty()) {
      out.append("| Kind | Setting | Count |\n| --- | --- | --- |\n");
      counts.forEach((kind, count) ->
          out.append("| ").append(kind).append(" | ").append(count).append(" |\n"));
    }
    if (!selection.omitted().isEmpty()) {
      out.append("\n| Kind | Name | Reason |\n| --- | --- | --- |\n");
      for (var omitted : selection.omitted()) {
        row(out, omitted.object().kind().label(), fullName(omitted.object()), omitted.reason());
      }
    }
    if (!config.include().isOn("owner")) {
      out.append("\nOwnership was not copied: whoever runs the files owns the objects.\n");
    }
    return out.toString();
  }

  private static String settingOf(DbObject object) {
    return object.kind().setting() == null ? "" : object.kind().setting();
  }

  private String fullName(DbObject object) {
    DbObject parent =
        object.kind().scope() == Kind.Scope.RELATION
            ? selection.catalog().get(object.parent())
            : null;
    return parent == null ? object.fullName() : object.name() + " on " + parent.fullName();
  }

  private static void row(StringBuilder out, String... cells) {
    out.append('|');
    for (String cell : cells) {
      out.append(' ').append(text(cell)).append(" |");
    }
    out.append('\n');
  }

  private static String text(String value) {
    return value.replace("|", "\\|").replace('\n', ' ').replace("*", "\\*");
  }
}
