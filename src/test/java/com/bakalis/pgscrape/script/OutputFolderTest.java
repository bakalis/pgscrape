package com.bakalis.pgscrape.script;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.common.jimfs.Configuration;
import com.google.common.jimfs.Jimfs;
import java.io.IOException;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class OutputFolderTest {
  private static final RunFiles FILES = files("run.sql", "x");

  private static RunFiles files(String name, String text) {
    return new RunFiles(Content.of(Map.of(name, text)), checksums -> "{}");
  }

  @TempDir Path parent;

  @Test
  void writesForThisUserOnlyAndLeavesNothingElse() throws IOException {
    Path folder = parent.resolve("out/v1");
    new OutputFolder(folder, false).write(FILES);
    if (Files.getFileStore(folder).supportsFileAttributeView("posix")) {
      assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(folder)))
          .isEqualTo("rwx------");
    }
    try (var siblings = Files.list(folder.getParent())) {
      assertThat(siblings).containsExactly(folder);
    }
  }

  @Test
  void onWindowsOnlyTheOwnerHasAccess() throws IOException {
    var windows = Configuration.windows().toBuilder().setAttributeViews("basic", "acl").build();
    try (var files = Jimfs.newFileSystem(windows)) {
      Path folder = files.getPath("C:\\work\\out");
      new OutputFolder(folder, false).write(files("20_data/a.sql", "x"));
      new OutputFolder(folder, true).write(files("20_data/a.sql", "y"));
      assertThat(Files.readString(folder.resolve("20_data\\a.sql"))).isEqualTo("y");
      var acl = Files.getFileAttributeView(folder, AclFileAttributeView.class).getAcl();
      assertThat(acl).hasSize(1);
      assertThat(acl.getFirst().principal()).isEqualTo(Files.getOwner(folder));
      assertThat(acl.getFirst().type()).isEqualTo(AclEntryType.ALLOW);
      assertThat(acl.getFirst().flags())
          .containsExactlyInAnyOrder(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT);
    }
  }

  @Test
  void replacesOnlyItsOwnOutputAndOnlyWhenForced() throws IOException {
    Path folder = parent.resolve("v1");
    new OutputFolder(folder, false).write(FILES);
    assertThatThrownBy(() -> new OutputFolder(folder, false).check())
        .hasMessageContaining("--force");
    new OutputFolder(folder, true).write(files("report.md", ""));
    assertThat(folder.resolve("run.sql")).doesNotExist();

    Path foreign = Files.createDirectory(parent.resolve("photos"));
    Files.writeString(foreign.resolve("a.jpg"), "a");
    assertThatThrownBy(() -> new OutputFolder(foreign, true).check())
        .hasMessageContaining("not written by pgscrape");
  }

  @Test
  void checksumsIgnoreTheRandomKey() throws IOException {
    assertThat(checksum("\\restrict a1\nx\n\\unrestrict a1\n", 100))
        .isEqualTo(checksum("\\restrict b2\nx\n\\unrestrict b2\n", 100))
        .isNotEqualTo(checksum("\\restrict a1\ny\n\\unrestrict a1\n", 100));
  }

  /** The checksum of a text is that of its lines, in whatever portions it comes. */
  @Test
  void checksumsDoNotDependOnThePortions() throws Exception {
    for (String text :
        List.of("", "a", "a\n", "\n\na\r\n\r\rb\n\r\nü😀", "\\restrict a\r\nx\r\n\\.\n", "a\r")) {
      String lines =
          text.lines()
              .filter(line -> !line.startsWith("\\restrict"))
              .collect(Collectors.joining("\n"));
      String expected =
          HexFormat.of()
              .formatHex(
                  MessageDigest.getInstance("SHA-256")
                      .digest(lines.getBytes(StandardCharsets.UTF_8)));
      for (int portion : List.of(1, 2, 3, 100)) {
        assertThat(checksum(text, portion)).as(text + " by " + portion).isEqualTo(expected);
      }
    }
  }

  private static String checksum(String text, int portion) throws IOException {
    var copy = new StringWriter();
    try (var checksum = new Checksum(copy)) {
      for (int i = 0; i < text.length(); i += portion) {
        checksum.write(text.substring(i, Math.min(i + portion, text.length())));
      }
      assertThat(copy.toString()).isEqualTo(text);
      return checksum.value();
    }
  }
}
