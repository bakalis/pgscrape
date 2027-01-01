package com.bakalis.pgscrape.structure;

import com.bakalis.pgscrape.PgscrapeException;
import com.bakalis.pgscrape.catalog.DbObject;
import com.bakalis.pgscrape.catalog.Kind;
import com.bakalis.pgscrape.config.JobConfig;
import com.bakalis.pgscrape.selection.Selection;
import com.bakalis.pgscrape.snapshot.Snapshot;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Gets the SQL of a selection from pg_dump. */
public final class StructureExporter {
  /** When the SQL runs. */
  public enum Part {
    PRE_DATA,
    POST_DATA,
    EVENT_TRIGGERS
  }

  /**
   * @param sql per part; a part with nothing to do is missing
   * @param redacted names of the objects whose passwords were replaced
   * @param parts the entries behind the SQL
   * @param archive of pg_dump, with passwords; kept in memory only
   */
  public record Structure(
      Map<Part, String> sql,
      ArchiveFilter.Result entries,
      List<String> redacted,
      List<WholeDefinition> definitions,
      Map<Part, List<ArchiveEntry>> parts,
      byte[] archive) {

    /** For a run that copies rows only. */
    public static Structure none() {
      return new Structure(
          Map.of(),
          new ArchiveFilter.Result(List.of(), List.of(), Map.of()),
          List.of(),
          List.of(),
          Map.of(),
          new byte[0]);
    }
  }

  /** The SQL of an object that a diff replaces whole, with passwords redacted. */
  public record WholeDefinition(
      String kind, String schema, String name, String drop, String create) {}

  /** The kinds without a finer comparison; see Object coverage in the design. */
  private static final Set<Kind> REPLACED_WHOLE =
      Set.of(
          Kind.ACCESS_METHOD,
          Kind.CAST,
          Kind.COLLATION,
          Kind.CONVERSION,
          Kind.EVENT_TRIGGER,
          Kind.FOREIGN_DATA_WRAPPER,
          Kind.FOREIGN_SERVER,
          Kind.FOREIGN_TABLE,
          Kind.LANGUAGE,
          Kind.OPERATOR,
          Kind.OPERATOR_CLASS,
          Kind.OPERATOR_FAMILY,
          Kind.SUBSCRIPTION,
          Kind.TEXT_SEARCH,
          Kind.TRANSFORM);

  /** The first of these starts the part that belongs after the rows. */
  private static final Set<String> POST_DATA_TYPES =
      Set.of(
          "CHECK CONSTRAINT",
          "CONSTRAINT",
          "FK CONSTRAINT",
          "INDEX",
          "POLICY",
          "PUBLICATION",
          "ROW SECURITY",
          "RULE",
          "STATISTICS",
          "SUBSCRIPTION",
          "TRIGGER");

  /** pg_dump adds this option for older sources, but those do not know it themselves. */
  public static final int RUN_AS_OWNER_SINCE = 16;

  private static final Pattern RUN_AS_OWNER =
      Pattern.compile("(?m), run_as_owner = true(?=[^')\"]*\\);$)");

  private static final String BODY_START = "\nSET row_security = off;\n";
  private static final String BODY_END = "\n--\n-- PostgreSQL database dump complete\n--\n";

  private final PgTools tools;
  private final JobConfig.Include include;
  private final Map<String, String> roles;

  /**
   * @param roles names of roles, and what to write instead
   */
  public StructureExporter(PgTools tools, JobConfig.Include include, Map<String, String> roles) {
    this.tools = tools;
    this.include = include;
    this.roles = roles;
  }

  /**
   * @param lenient true for the side that is changed: pg_dump leaves out an index whose build
   *     failed, and there a diff has to see it
   */
  public Structure export(Snapshot snapshot, Selection selection, boolean lenient) {
    Path folder = null;
    try {
      // Only this user can read it: the archive can contain passwords.
      folder = Files.createTempDirectory("pgscrape-");
      return export(snapshot, selection, lenient, folder);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } finally {
      delete(folder);
    }
  }

  private Structure export(Snapshot snapshot, Selection selection, boolean lenient, Path folder)
      throws IOException {
    Path archive = folder.resolve("structure.dump");
    Set<String> schemas = new TreeSet<>();
    for (DbObject object : selection.objects()) {
      if (object.kind() == Kind.SCHEMA) {
        schemas.add(object.name());
      } else if (object.schema() != null && object.kind() != Kind.CAST) {
        schemas.add(object.schema());
      }
    }
    boolean whole = selection.needsWholeDatabase() || schemas.isEmpty();
    var extensions = selection.objects(Kind.EXTENSION).stream().map(DbObject::name).toList();
    tools.dump(snapshot, whole ? List.of() : schemas, whole ? List.of() : extensions, archive);
    var all =
        ArchiveEntry.parse(tools.list(archive)).stream()
            .map(entry -> entry.withRoles(roles))
            .toList();
    var filtered = ArchiveFilter.filter(all, selection, include);
    checkComplete(selection, filtered, lenient);
    var eventTriggers = new HashSet<Integer>();
    Map<Part, List<ArchiveEntry>> parts = new EnumMap<>(Part.class);
    boolean postData = false;
    for (ArchiveEntry entry : filtered.entries()) {
      // The list does not say which section an entry is in, but it is in order.
      postData |= POST_DATA_TYPES.contains(entry.type());
      boolean eventTrigger =
          entry.type().equals("EVENT TRIGGER")
              || entry.dependsOn().stream().anyMatch(eventTriggers::contains);
      if (eventTrigger) {
        eventTriggers.add(entry.dumpId());
      }
      Part part = eventTrigger ? Part.EVENT_TRIGGERS : postData ? Part.POST_DATA : Part.PRE_DATA;
      parts.computeIfAbsent(part, key -> new ArrayList<>()).add(entry);
    }
    Map<Part, String> sql = new EnumMap<>(Part.class);
    for (var part : parts.entrySet()) {
      sql.put(
          part.getKey(),
          sql(archive, part.getValue(), folder.resolve("list"), snapshot.majorVersion()));
    }
    var redacted =
        include.keepSecrets() ? List.<String>of() : SecretRedactor.names(filtered.entries());
    return new Structure(
        sql,
        filtered,
        redacted,
        definitions(archive, selection, filtered, folder.resolve("list")),
        parts,
        Files.readAllBytes(archive));
  }

  /** The SQL of some entries of an earlier export, in the order given. */
  public String sql(Structure structure, List<ArchiveEntry> entries, int sourceVersion) {
    return sql(structure, entries, Set.of(), sourceVersion);
  }

  private static final Pattern CREATE =
      Pattern.compile("(?m)^CREATE (?=(FUNCTION|PROCEDURE|VIEW) )");

  /**
   * @param replaced entries that become CREATE OR REPLACE
   */
  public String sql(
      Structure structure, List<ArchiveEntry> entries, Set<Integer> replaced, int sourceVersion) {
    if (entries.isEmpty()) {
      return "";
    }
    Path folder = null;
    try {
      folder = Files.createTempDirectory("pgscrape-");
      Path archive = Files.write(folder.resolve("structure.dump"), structure.archive());
      var sql = new StringBuilder();
      Path list = folder.resolve("list");
      int from = 0;
      for (int i = 0; i < entries.size(); i++) {
        if (replaced.contains(entries.get(i).dumpId())) {
          sql.append(sql(archive, entries.subList(from, i), list, sourceVersion));
          Files.writeString(list, entries.get(i).line() + "\n");
          // The owner stays, or changes on its own.
          String text = body(tools.restore(archive, list, false, false, false));
          sql.append(CREATE.matcher(text).replaceFirst("CREATE OR REPLACE "));
          from = i + 1;
        }
      }
      return sql.append(sql(archive, entries.subList(from, entries.size()), list, sourceVersion))
          .toString();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } finally {
      delete(folder);
    }
  }

  private List<WholeDefinition> definitions(
      Path archive, Selection selection, ArchiveFilter.Result filtered, Path list)
      throws IOException {
    var definitions = new ArrayList<WholeDefinition>();
    for (ArchiveEntry entry : filtered.entries()) {
      DbObject object = selection.catalog().get(entry.object());
      boolean aggregate =
          object != null && object.kind() == Kind.FUNCTION && entry.type().equals("AGGREGATE");
      boolean composedType =
          object != null
              && object.kind() == Kind.TYPE
              && entry.type().equals("TYPE")
              && !object.detail().equals("enum");
      if (object == null
          || !(REPLACED_WHOLE.contains(object.kind()) || aggregate || composedType)) {
        continue;
      }
      Files.writeString(list, entry.line() + "\n");
      String text = body(tools.restore(archive, list, false, false, true));
      if (SecretRedactor.TYPES.contains(entry.type())) {
        // Also with secrets: keep. The state is only compared, never run as it is.
        text = SecretRedactor.redact(text).sql();
      }
      int create = text.indexOf("\n--\n-- Name: ");
      if (create < 0) {
        throw new PgscrapeException("The output of pg_restore does not look as expected");
      }
      definitions.add(
          new WholeDefinition(
              object.label(),
              object.schema(),
              object.name(),
              text.substring(0, create).strip(),
              // Without the comment, which names the owner.
              text.substring(text.indexOf("\n--\n", create + 4) + 4).strip()));
    }
    return definitions;
  }

  /** Entries that can hold a password are fetched apart, so only their SQL is rewritten. */
  private String sql(Path archive, List<ArchiveEntry> entries, Path list, int sourceVersion)
      throws IOException {
    var sql = new StringBuilder();
    int from = 0;
    while (from < entries.size()) {
      boolean secret = isSecret(entries.get(from));
      int to = from;
      while (to < entries.size() && isSecret(entries.get(to)) == secret) {
        to++;
      }
      Files.writeString(
          list,
          entries.subList(from, to).stream()
              .map(entry -> entry.line() + "\n")
              .collect(Collectors.joining()));
      String text =
          body(
              tools.restore(
                  archive, list, include.isOn("owner"), include.isOn("tablespaces"), false));
      if (secret && sourceVersion < RUN_AS_OWNER_SINCE) {
        text = RUN_AS_OWNER.matcher(text).replaceAll("");
      }
      text = RoleRenamer.rename(text, roles);
      sql.append(secret && !include.keepSecrets() ? SecretRedactor.redact(text).sql() : text);
      from = to;
    }
    return sql.toString();
  }

  private static boolean isSecret(ArchiveEntry entry) {
    return SecretRedactor.TYPES.contains(entry.type());
  }

  /** Without the lines that every pg_restore output starts and ends with. */
  static String body(String output) {
    int start = output.indexOf(BODY_START);
    int end = output.lastIndexOf(BODY_END);
    if (start < 0 || end < start) {
      throw new PgscrapeException("The output of pg_restore does not look as expected");
    }
    return output.substring(start + BODY_START.length(), end + 1);
  }

  /** Every copied object must be in the archive, or it would be missing without a word. */
  private static void checkComplete(
      Selection selection, ArchiveFilter.Result filtered, boolean lenient) {
    var written = filtered.entries().stream().map(ArchiveEntry::object).collect(Collectors.toSet());
    var missing =
        selection.objects().stream()
            .filter(object -> !written.contains(object.id()))
            .filter(object -> !lenient || object.kind() != Kind.INDEX)
            .filter(object -> object.kind() != Kind.SCHEMA && object.kind() != Kind.USER_MAPPING)
            .map(object -> object.kind().label() + " " + object.fullName())
            .toList();
    if (!missing.isEmpty()) {
      throw new PgscrapeException("pg_dump did not write: " + String.join(", ", missing));
    }
  }

  private static void delete(Path folder) {
    if (folder == null) {
      return;
    }
    try (var files = Files.list(folder)) {
      for (Path file : files.toList()) {
        Files.delete(file);
      }
      Files.delete(folder);
    } catch (IOException e) {
      throw new PgscrapeException(
          "Cannot delete " + folder + ", which can contain passwords. Delete it by hand.", 1, e);
    }
  }
}
