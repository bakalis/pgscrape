package com.bakalis.pgscrape.config;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * One input file, checked and with every default filled in.
 *
 * @param accounts who connects, by source, baseline, target and scratch
 * @param roleMappings names of roles on the source, and what they are called on the target
 */
public record JobConfig(
    Path file,
    Address source,
    Address baseline,
    Path baselineFolder,
    Address target,
    Address scratch,
    Map<String, Account> accounts,
    Output output,
    Select select,
    Data data,
    Include include,
    Diff diff,
    Map<String, TableSettings> tableSettings,
    List<Rename> renames,
    Map<String, String> roleMappings,
    Map<String, Object> resolved) {

  public record Output(Path folder, boolean singleFile, boolean copyFormat) {}

  public record Select(
      List<String> schemas,
      List<String> excludeSchemas,
      List<String> tables,
      List<String> excludeTables,
      boolean structure) {}

  public enum NoKey {
    ERROR,
    SKIP,
    REPLACE
  }

  public record Data(
      List<String> tables,
      List<String> excludeTables,
      long maxRows,
      NoKey noKey,
      boolean largeObjects) {}

  /** How much a diff may block others, from least to most. */
  public enum Locks {
    NONE,
    BRIEF,
    ANY
  }

  public record Diff(
      Locks locks, String lockTimeout, boolean disableTriggers, Set<String> allowDestructive) {
    public boolean allows(String destructive) {
      return allowDestructive.contains(destructive) || allowDestructive.contains("all");
    }
  }

  public Account account(String database) {
    return accounts.getOrDefault(database, Account.NONE);
  }

  /** What decides which objects and rows a state folder holds. Two states with others differ. */
  public Map<String, Object> scope() {
    var scope = new java.util.TreeMap<String, Object>();
    scope.put("select", select);
    scope.put("data.tables", data.tables());
    if (!data.excludeTables().isEmpty()) {
      scope.put("data.exclude_tables", data.excludeTables());
    }
    scope.put("data.large_objects", data.largeObjects());
    scope.put("include", include);
    var filters = new java.util.TreeMap<String, String>();
    tableSettings.forEach((table, settings) -> {
      if (settings.where() != null) {
        filters.put(table, settings.where());
      }
    });
    scope.put("where", filters);
    return scope;
  }

  /** An old name on the baseline and the new one. {@code column} is null for a table. */
  public record Rename(String table, String column, String to) {}

  public JobConfig withTableSettings(Map<String, TableSettings> settings) {
    return new JobConfig(
        file,
        source,
        baseline,
        baselineFolder,
        target,
        scratch,
        accounts,
        output,
        select,
        data,
        include,
        diff,
        settings,
        renames,
        roleMappings,
        resolved);
  }

  /** With the same change to every list of table patterns. */
  public JobConfig withTables(
      UnaryOperator<List<String>> included, UnaryOperator<List<String>> excluded) {
    return new JobConfig(
        file,
        source,
        baseline,
        baselineFolder,
        target,
        scratch,
        accounts,
        output,
        new Select(
            select.schemas(),
            select.excludeSchemas(),
            included.apply(select.tables()),
            excluded.apply(select.excludeTables()),
            select.structure()),
        new Data(
            included.apply(data.tables()),
            excluded.apply(data.excludeTables()),
            data.maxRows(),
            data.noKey(),
            data.largeObjects()),
        include,
        diff,
        tableSettings,
        renames,
        roleMappings,
        resolved);
  }

  /** For a database that holds nothing but what was selected before. */
  public JobConfig selectingEverything(Set<String> settings) {
    return new JobConfig(
        file,
        source,
        baseline,
        baselineFolder,
        target,
        scratch,
        accounts,
        output,
        new Select(List.of("*"), List.of(), List.of(), List.of(), true),
        new Data(List.of(), List.of(), data.maxRows(), data.noKey(), false),
        new Include(settings, false, OutsideForeignKeys.OMIT, false),
        diff,
        Map.of(),
        List.of(),
        Map.of(),
        resolved);
  }

  /** Settings for one table. {@code where} is null without a filter. */
  public record TableSettings(
      String where,
      List<String> key,
      List<String> ignoreColumns,
      List<String> redactColumns,
      List<String> largeObjectColumns) {
    static final TableSettings NONE =
        new TableSettings(null, List.of(), List.of(), List.of(), List.of());
  }

  public TableSettings table(String name) {
    return tableSettings.getOrDefault(name, TableSettings.NONE);
  }

  public enum OutsideForeignKeys {
    OMIT,
    INCLUDE,
    ERROR
  }

  /** {@code settings} holds the names of the kinds that are on. */
  public record Include(
      Set<String> settings,
      boolean keepSecrets,
      OutsideForeignKeys outsideForeignKeys,
      boolean expandViews) {
    public boolean isOn(String setting) {
      return settings.contains(setting);
    }
  }
}
