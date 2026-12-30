package com.bakalis.pgscrape.schemadiff;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.config.JobConfig.TableSettings;
import com.bakalis.pgscrape.data.Relations;
import com.bakalis.pgscrape.data.Relations.TableName;
import com.bakalis.pgscrape.diff.TableData;
import com.bakalis.pgscrape.schemadiff.SchemaChanges.Renamed;
import com.bakalis.pgscrape.selection.NamePattern;
import com.bakalis.pgscrape.state.CatalogModel;
import com.bakalis.pgscrape.state.ObjectKey;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The renames of the input file that the baseline still needs. Everything read from the baseline is
 * translated to the new names, so that the rest of a diff sees no difference but the name.
 */
public final class Renames {
  /** Old table name to new. */
  private final Map<TableName, TableName> tables = new HashMap<>();

  /** Old column name to new, by the old name of the table. */
  private final Map<TableName, Map<String, String>> columns = new HashMap<>();

  private final List<JobConfig.Rename> configured;

  public Renames(JobConfig config, Predicate<TableName> exists) {
    // A run that copies rows only changes no names.
    configured = config.select().structure() ? config.renames() : List.of();
    for (var rename : configured) {
      if (rename.column() != null) {
        continue;
      }
      TableName from = name(rename.table());
      var to = new TableName(from.schema(), rename.to());
      if (exists.test(from) && exists.test(to)) {
        throw new PgscrapeException(
            "renames: the baseline has both " + from.full() + " and " + to.full(), 2, null);
      }
      if (exists.test(from)) {
        tables.put(from, to);
      }
    }
  }

  private static TableName name(String table) {
    int dot = table.indexOf('.');
    return new TableName(table.substring(0, dot), table.substring(dot + 1));
  }

  /** Columns need the model, which is read after the tables are selected. */
  public void readColumns(CatalogModel model) {
    for (var rename : configured) {
      if (rename.column() == null) {
        continue;
      }
      TableName table = before(name(rename.table()));
      for (var found : model.tables()) {
        if (!found.id().equals(table)) {
          continue;
        }
        var names = found.columns().stream().map(CatalogModel.Column::name).toList();
        if (names.contains(rename.column()) && names.contains(rename.to())) {
          throw new PgscrapeException(
              "renames: %s on the baseline has both %s and %s"
                  .formatted(table.full(), rename.column(), rename.to()),
              2,
              null);
        }
        if (names.contains(rename.column())) {
          columns.computeIfAbsent(table, key -> new HashMap<>()).put(rename.column(), rename.to());
        }
      }
    }
  }

  public boolean isEmpty() {
    return tables.isEmpty() && columns.isEmpty();
  }

  /** In the order they run: columns while the tables still have their old names. */
  List<Renamed> list() {
    var list = new ArrayList<Renamed>();
    columns.keySet().stream()
        .sorted()
        .forEach(table ->
            columns.get(table).entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(c -> list.add(new Renamed(table, c.getKey(), c.getValue()))));
    tables.keySet().stream()
        .sorted()
        .forEach(table -> list.add(new Renamed(table, null, tables.get(table).name())));
    return list;
  }

  public TableName after(TableName old) {
    return tables.getOrDefault(old, old);
  }

  /** The name on the baseline. */
  public TableName before(TableName name) {
    return tables.entrySet().stream()
        .filter(entry -> entry.getValue().equals(name))
        .map(Map.Entry::getKey)
        .findFirst()
        .orElse(name);
  }

  /** {@code table} is the old name. */
  private String after(TableName table, String column) {
    return columns.getOrDefault(table, Map.of()).getOrDefault(column, column);
  }

  /** {@code table} is the new name. */
  public String before(TableName table, String column) {
    return columns.getOrDefault(before(table), Map.of()).entrySet().stream()
        .filter(entry -> entry.getValue().equals(column))
        .map(Map.Entry::getKey)
        .findFirst()
        .orElse(column);
  }

  /** Patterns that match a new name also have to match the old one. */
  private List<String> tableNames(List<String> patterns) {
    var names = new ArrayList<String>();
    for (String pattern : patterns) {
      var replaced =
          tables.entrySet().stream()
              .filter(table -> table.getValue().full().equals(pattern))
              .map(table -> table.getKey().full())
              .findFirst();
      names.add(replaced.orElse(pattern));
    }
    tables.forEach((from, to) -> {
      boolean wanted = patterns.stream().anyMatch(p -> NamePattern.of(p).matches(to.full()));
      if (wanted && names.stream().noneMatch(p -> NamePattern.of(p).matches(from.full()))) {
        names.add(from.full());
      }
    });
    return List.copyOf(names);
  }

  /** The same for exclusions, which must not match more on the baseline than on the source. */
  private List<String> excludedNames(List<String> patterns) {
    for (String pattern : patterns) {
      tables.forEach((from, to) -> {
        var matcher = NamePattern.of(pattern);
        if (matcher.matches(from.full())
            && patterns.stream().noneMatch(p -> NamePattern.of(p).matches(to.full()))) {
          throw new PgscrapeException(
              "renames: the exclusion '%s' matches the old name %s, but not the new one, %s"
                  .formatted(pattern, from.full(), to.full()),
              2,
              null);
        }
      });
    }
    return tableNames(patterns);
  }

  /** The filter of a table as the baseline understands it. */
  public String filterBefore(TableName table, String filter) {
    var names = columns.getOrDefault(before(table), Map.of());
    if (filter == null || names.isEmpty()) {
      return filter;
    }
    var back = new HashMap<String, String>();
    names.forEach((from, to) -> back.put(to, from));
    return replaceColumns(filter, back);
  }

  /** The settings, with the names the baseline has. */
  public JobConfig before(JobConfig config) {
    if (isEmpty()) {
      return config;
    }
    config = config.withTables(this::tableNames, this::excludedNames);
    var settings = new HashMap<String, TableSettings>();
    config
        .tableSettings()
        .forEach((name, s) -> {
          TableName table = name(name);
          settings.put(
              before(table).full(),
              new TableSettings(
                  filterBefore(table, s.where()),
                  s.key().stream().map(c -> before(table, c)).toList(),
                  s.ignoreColumns(),
                  s.redactColumns(),
                  s.largeObjectColumns().stream().map(c -> before(table, c)).toList()));
        });
    return config.withTableSettings(Map.copyOf(settings));
  }

  public TableData.Part after(TableData.Part part) {
    var renamed = part.columns().stream().map(c -> c.named(after(part.whole(), c.name()))).toList();
    return new TableData.Part(
        after(part.name()),
        after(part.whole()),
        renamed,
        part.key().stream().map(c -> after(part.whole(), c)).toList(),
        part.rows());
  }

  public Relations after(Relations relations) {
    return new Relations(
        relations.foreignKeys().stream()
            .map(k ->
                new Relations.ForeignKey(
                    k.name(),
                    after(k.child()),
                    k.childColumns().stream().map(c -> after(k.child(), c)).toList(),
                    after(k.parent()),
                    k.parentColumns().stream().map(c -> after(k.parent(), c)).toList(),
                    k.onDelete(),
                    k.onUpdate(),
                    k.parentIndex()))
            .toList(),
        relations.uniqueKeys().stream()
            .map(k ->
                new Relations.UniqueKey(
                    k.name(),
                    after(k.table()),
                    k.columns().stream().map(c -> after(k.table(), c)).toList(),
                    k.nullsEqual(),
                    k.readable(),
                    k.constraint() == null ? null : definition(k.table(), k.constraint()),
                    k.index() == null ? null : definition(k.table(), k.index()),
                    k.referenced()))
            .toList());
  }

  public CatalogModel after(CatalogModel model) {
    if (isEmpty()) {
      return model;
    }
    return new CatalogModel(
        model.format(),
        model.serverVersion(),
        model.tables().stream().map(this::after).toList(),
        model.indexes().stream()
            .map(i ->
                new CatalogModel.Index(
                    i.schema(),
                    i.name(),
                    after(i.table()),
                    definition(i.table(), i.definition()),
                    i.unique(),
                    i.valid(),
                    i.partitioned(),
                    i.parent()))
            .toList(),
        model.sequences().stream()
            .map(s ->
                new CatalogModel.Sequence(
                    s.schema(),
                    s.name(),
                    s.type(),
                    s.start(),
                    s.increment(),
                    s.min(),
                    s.max(),
                    s.cache(),
                    s.cycle(),
                    s.owner() == null ? null : after(s.owner()),
                    s.owner() == null ? null : after(s.owner(), s.ownerColumn()),
                    s.identity()))
            .toList(),
        model.enums(),
        model.domains(),
        model.objects().stream()
            .map(o ->
                new CatalogModel.Definition(
                    o.kind(),
                    o.schema(),
                    o.name(),
                    o.table() == null ? null : after(o.table()),
                    o.definition() == null
                        ? null
                        : o.table() == null
                            ? replaceTables(o.definition())
                            : definition(o.table(), o.definition()),
                    o.type(),
                    o.identity() == null ? null : replaceTables(o.identity()),
                    o.shape()))
            .toList(),
        model.dependents().stream()
            .map(d ->
                new CatalogModel.Dependent(
                    after(d.table()),
                    d.column() == null ? null : after(d.table(), d.column()),
                    d.object(),
                    d.generated(),
                    after(d.key())))
            .toList(),
        after(model.rest()));
  }

  private ObjectKey after(ObjectKey key) {
    if (key == null) {
      return null;
    }
    if (key.equals(ObjectKey.table(new TableName(key.schema(), key.name())))) {
      return ObjectKey.table(after(new TableName(key.schema(), key.name())));
    }
    return key.table() == null
        ? key
        : new ObjectKey(key.kind(), key.schema(), key.name(), after(key.table()));
  }

  private CatalogModel.Target after(CatalogModel.Target target) {
    ObjectKey old = target.object();
    String sub = target.sub();
    if (target.type().equals("COLUMN") && old.kind().equals("table")) {
      sub = after(new TableName(old.schema(), old.name()), sub);
    }
    return new CatalogModel.Target(
        after(old), target.type(), replaceTables(target.identity()), sub);
  }

  private CatalogModel.Rest after(CatalogModel.Rest rest) {
    return new CatalogModel.Rest(
        rest.schemas(),
        rest.uses().stream()
            .map(u ->
                new CatalogModel.Use(after(u.needs()), after(u.user()), u.text(), u.attached()))
            .toList(),
        rest.properties().stream()
            .map(p -> new CatalogModel.Property(after(p.target()), p.name(), p.value()))
            .toList(),
        rest.grants().stream()
            .map(g -> new CatalogModel.Grants(after(g.target()), g.owner(), g.list()))
            .toList(),
        rest.publications().stream()
            .map(p ->
                new CatalogModel.Publication(
                    p.name(),
                    p.scope(),
                    p.options(),
                    p.members().stream()
                        .map(m ->
                            m.table() == null
                                ? m
                                : new CatalogModel.Member(
                                    after(m.table()), null, member(m.table(), m.definition())))
                        .toList(),
                    p.outside()))
            .toList(),
        rest.foreign(),
        rest.settings(),
        rest.roles(),
        rest.defaultPrivileges());
  }

  /** The table can have the name of a column, so the two are not looked for in the same text. */
  private String member(TableName table, String definition) {
    String start = "TABLE " + quoted(table);
    return "TABLE "
        + quoted(after(table))
        + replaceColumns(
            definition.substring(start.length()), columns.getOrDefault(table, Map.of()));
  }

  private CatalogModel.Table after(CatalogModel.Table table) {
    TableName id = table.id();
    return new CatalogModel.Table(
        table.schema(),
        after(id).name(),
        table.persistence(),
        table.partitionKey() == null ? null : definition(id, table.partitionKey()),
        table.partitionBound(),
        table.parents().stream().map(this::after).toList(),
        table.options(),
        table.replicaIdentity(),
        table.clustered(),
        table.rowSecurity(),
        table.forceRowSecurity(),
        table.accessMethod(),
        table.columns().stream()
            .map(c ->
                new CatalogModel.Column(
                    after(id, c.name()),
                    c.type(),
                    c.notNull(),
                    c.defaultValue() == null ? null : definition(id, c.defaultValue()),
                    c.identity(),
                    c.generated(),
                    c.collation(),
                    c.storage(),
                    c.compression(),
                    c.statistics(),
                    c.local()))
            .toList(),
        table.constraints().stream()
            .map(c ->
                new CatalogModel.Constraint(
                    c.name(), c.type(), definition(id, c.definition()), c.local()))
            .toList());
  }

  private static final Pattern REFERENCES =
      Pattern.compile(
          "(.* REFERENCES )((?:\"(?:[^\"]|\"\")+\"|[^\\s(.]+)\\.(?:\"(?:[^\"]|\"\")+\"|[^\\s(]+))(\\(.*?\\))(.*)");

  /**
   * A definition as PostgreSQL would write it after the rename. If that goes wrong in an odd case,
   * the definition seems to differ, and is replaced by the same one.
   */
  private String definition(TableName table, String text) {
    var matcher = REFERENCES.matcher(text);
    if (text.startsWith("FOREIGN KEY ") && matcher.matches()) {
      TableName parent =
          columns.keySet().stream()
              .filter(t -> quoted(t).equals(matcher.group(2)))
              .findFirst()
              .orElse(null);
      return replaceColumns(matcher.group(1), columns.getOrDefault(table, Map.of()))
          + replaceTables(matcher.group(2))
          + replaceColumns(
              matcher.group(3), parent == null ? Map.of() : columns.getOrDefault(parent, Map.of()))
          + matcher.group(4);
    }
    return replaceTables(replaceColumns(text, columns.getOrDefault(table, Map.of())));
  }

  private String replaceTables(String text) {
    String result = text;
    for (var table : tables.entrySet()) {
      result =
          result.replaceAll(
              "(?<![\\w\".])" + Pattern.quote(quoted(table.getKey())) + "(?![\\w\"])",
              java.util.regex.Matcher.quoteReplacement(quoted(table.getValue())));
    }
    return result;
  }

  private static final Pattern TOKEN =
      Pattern.compile(
          "[eE]'(?:[^'\\\\]|''|\\\\.)*'|'(?:[^']|'')*'|\"(?:[^\"]|\"\")+\"|[\\p{L}_][\\p{L}\\p{N}_$]*");

  static String replaceColumns(String text, Map<String, String> names) {
    if (names.isEmpty()) {
      return text;
    }
    return TOKEN
        .matcher(text)
        .replaceAll(match -> {
          String token = match.group();
          String name =
              token.startsWith("\"")
                  ? token.substring(1, token.length() - 1).replace("\"\"", "\"")
                  : token;
          boolean string = token.endsWith("'");
          return java.util.regex.Matcher.quoteReplacement(
              !string && names.containsKey(name) ? quoted(names.get(name)) : token);
        });
  }

  /** Every word that quote_identifier() quotes in one of the versions 15 to 19. */
  private static final Set<String> KEYWORDS =
      Set.of(
          """
          all analyse analyze and any array as asc asymmetric authorization between bigint
          binary bit boolean both case cast char character check coalesce collate collation
          column concurrently constraint create cross current_catalog current_date
          current_role current_schema current_time current_timestamp current_user dec decimal
          default deferrable desc distinct do else end except exists extract false fetch float
          for foreign freeze from full grant greatest group grouping having ilike in initially
          inner inout int integer intersect interval into is isnull join json json_array
          json_arrayagg json_exists json_object json_objectagg json_query json_scalar
          json_serialize json_table json_value lateral leading least left like limit localtime
          localtimestamp merge_action national natural nchar none normalize not notnull null
          nullif numeric offset on only or order out outer overlaps overlay placing position
          precision primary real references returning right row select session_user setof
          similar smallint some substring symmetric system_user table tablesample then time
          timestamp to trailing treat trim true union unique user using values varchar
          variadic verbose when where window with xmlattributes xmlconcat xmlelement xmlexists
          xmlforest xmlnamespaces xmlparse xmlpi xmlroot xmlserialize xmltable\
          """
              .split("\\s+"));

  static String quoted(TableName table) {
    return quoted(table.schema()) + "." + quoted(table.name());
  }

  /** The way PostgreSQL writes a name: with quotes only if it needs them. */
  static String quoted(String name) {
    return name.matches("[a-z_][a-z0-9_$]*") && !KEYWORDS.contains(name)
        ? name
        : "\"" + name.replace("\"", "\"\"") + "\"";
  }
}
