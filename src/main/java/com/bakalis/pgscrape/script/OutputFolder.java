package com.bakalis.pgscrape.script;

import com.bakalis.pgscrape.PgscrapeException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.function.Predicate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Writes the result of a run whole or not at all. */
public final class OutputFolder {
  static final String MANIFEST = "manifest.json";

  private final Path folder;
  private final boolean force;

  public OutputFolder(Path folder, boolean force) {
    this.folder = folder;
    this.force = force;
  }

  /** Fails before any work is done if the result could not be written. */
  public void check() {
    if (!Files.exists(folder)) {
      return;
    }
    if (!Files.isDirectory(folder)) {
      throw new PgscrapeException(folder + " is not a folder", 2, null);
    }
    if (isEmpty()) {
      return;
    }
    if (!force) {
      throw new PgscrapeException(
          folder + " is not empty. Choose another output.folder, or give --force to replace it.",
          2,
          null);
    }
    if (!Files.isRegularFile(folder.resolve(MANIFEST))) {
      throw new PgscrapeException(
          folder + " was not written by pgscrape, so --force does not replace it.", 2, null);
    }
  }

  private boolean isEmpty() {
    try (var files = Files.list(folder)) {
      return files.findAny().isEmpty();
    } catch (IOException e) {
      throw new PgscrapeException("Cannot read " + folder + ": " + e, 1, e);
    }
  }

  /** For what a run cannot hold in memory. */
  public TemporaryFolder temporary() {
    return new TemporaryFolder(folder);
  }

  public void write(RunFiles run) {
    check();
    try (var partial = new TemporaryFolder(folder)) {
      var checksums = new TreeMap<String, String>();
      for (var file : run.files().entrySet()) {
        Path target = partial.path().resolve(file.getKey());
        Files.createDirectories(target.getParent());
        try (var out = new Checksum(Files.newBufferedWriter(target))) {
          file.getValue().writeTo(out);
          checksums.put(file.getKey(), out.value());
        }
      }
      Files.writeString(partial.path().resolve(MANIFEST), run.manifest().apply(checksums));
      if (Files.exists(folder)) {
        TemporaryFolder.delete(folder);
      }
      Files.move(partial.path(), folder, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException | UncheckedIOException e) {
      throw new PgscrapeException("Cannot write " + folder + ": " + e, 1, e);
    }
  }

  /** The files can contain secrets from configuration tables. */
  static void keepPrivate(Path folder) throws IOException {
    if (Files.getFileStore(folder).supportsFileAttributeView("posix")) {
      Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
      return;
    }
    var view = Files.getFileAttributeView(folder, AclFileAttributeView.class);
    if (view != null && Files.getFileStore(folder).supportsFileAttributeView("acl")) {
      // Windows. What is created in the folder inherits this.
      view.setAcl(
          List.of(
              AclEntry.newBuilder()
                  .setType(AclEntryType.ALLOW)
                  .setPrincipal(view.getOwner())
                  .setPermissions(AclEntryPermission.values())
                  .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
                  .build()));
    }
  }

  public static JsonNode manifest(Path folder) {
    try {
      return JsonMapper.shared().readTree(Files.readString(folder.resolve(MANIFEST)));
    } catch (NoSuchFileException e) {
      throw new PgscrapeException(folder + " is not the output of a run.", 2, e);
    } catch (IOException | JacksonException e) {
      throw new PgscrapeException("Cannot read " + folder.resolve(MANIFEST) + ": " + e, 1, e);
    }
  }

  /** Stops if files differ from what the run wrote, or some are missing. */
  public static void checkFiles(Path folder, JsonNode manifest, Predicate<String> wanted) {
    var problems = new ArrayList<String>();
    for (var file : manifest.path("sha256").properties()) {
      if (!wanted.test(file.getKey())) {
        continue;
      }
      try {
        if (!checksum(folder.resolve(file.getKey())).equals(file.getValue().stringValue())) {
          problems.add(file.getKey() + " was changed");
        }
      } catch (IOException e) {
        problems.add(file.getKey() + " cannot be read");
      }
    }
    if (!problems.isEmpty()) {
      throw new PgscrapeException(
          folder + " is not as pgscrape wrote it: " + String.join(", ", problems) + ".");
    }
  }

  private static String checksum(Path file) throws IOException {
    try (var in = Files.newBufferedReader(file);
        var checksum = new Checksum(Writer.nullWriter())) {
      in.transferTo(checksum);
      return checksum.value();
    }
  }
}
