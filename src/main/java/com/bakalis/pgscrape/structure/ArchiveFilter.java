package com.bakalis.pgscrape.structure;

import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.selection.Selection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** Picks the archive entries that belong to a selection. */
public final class ArchiveFilter {
  /**
   * @param entries to write, in the archive's order; schemas are not among them
   * @param unknown entries of a type pgscrape has no rule for
   * @param off how many comments, grants and so on were left out, by their setting
   */
  public record Result(
      List<ArchiveEntry> entries, List<ArchiveEntry> unknown, Map<String, Integer> off) {}

  private static final Map<String, String> SETTINGS =
      Map.of(
          "ACL", "privileges",
          "COMMENT", "comments",
          "ROW SECURITY", "policies",
          "SECURITY LABEL", "security_labels");

  private ArchiveFilter() {}

  public static Result filter(
      List<ArchiveEntry> all, Selection selection, JobConfig.Include include) {
    Set<String> mappings =
        selection.objects(Kind.USER_MAPPING).stream()
            .map(mapping -> "- USER MAPPING " + mapping.name())
            .collect(Collectors.toSet());
    var kept = new HashSet<Integer>();
    for (ArchiveEntry entry : all) {
      boolean keep =
          entry.type().equals(ArchiveEntry.USER_MAPPING)
              // They have no ID in the list. The owner follows the name.
              ? mappings.stream().anyMatch(name -> (entry.rest() + " ").startsWith(name + " "))
              : ArchiveEntry.OBJECTS.contains(entry.type())
                  && selection.kept().contains(entry.object());
      if (keep) {
        kept.add(entry.dumpId());
      }
    }
    var off = new TreeMap<String, Integer>();
    int before;
    do {
      before = kept.size();
      off.clear();
      for (ArchiveEntry entry : all) {
        if (!ArchiveEntry.ATTACHED.contains(entry.type())
            || entry.dependsOn().isEmpty()
            || !kept.containsAll(entry.dependsOn())
            || isRedundant(entry, all, selection)) {
          continue;
        }
        String setting = SETTINGS.get(entry.type());
        if (setting == null || include.isOn(setting)) {
          kept.add(entry.dumpId());
        } else {
          off.merge(setting, 1, Integer::sum);
        }
      }
    } while (kept.size() > before);
    var needed = new HashSet<Integer>();
    all.stream()
        .filter(entry -> kept.contains(entry.dumpId()))
        .forEach(entry -> needed.addAll(entry.dependsOn()));
    var entries = new ArrayList<ArchiveEntry>();
    var unknown = new ArrayList<ArchiveEntry>();
    for (ArchiveEntry entry : all) {
      boolean shell =
          entry.type().equals(ArchiveEntry.SHELL_TYPE) && needed.contains(entry.dumpId());
      if (!entry.known()) {
        unknown.add(entry);
      } else if (shell || (kept.contains(entry.dumpId()) && !entry.type().equals("SCHEMA"))) {
        entries.add(entry);
      }
    }
    return new Result(entries, unknown, off);
  }

  private static boolean isRedundant(
      ArchiveEntry entry, List<ArchiveEntry> all, Selection selection) {
    if (entry.type().equals("COMMENT")) {
      // CREATE EXTENSION brings the comment.
      return entry.rest().startsWith("- EXTENSION ");
    }
    if (entry.type().equals("SEQUENCE OWNED BY")) {
      // The list does not name the table, which may not be copied.
      return all.stream()
          .filter(other -> entry.dependsOn().contains(other.dumpId()))
          .map(other -> selection.catalog().get(other.object()))
          .anyMatch(sequence ->
              sequence != null
                  && sequence.parent() != null
                  && !selection.kept().contains(sequence.parent()));
    }
    return false;
  }
}
