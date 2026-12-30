package com.bakalis.pgscrape.script;

import com.bakalis.pgscrape.PgscrapeException;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;

/** A folder for this user only. It is deleted at the end, also if somebody presses Ctrl-C. */
public final class TemporaryFolder implements AutoCloseable {
  private final Path output;
  private final Thread atExit = new Thread(this::deleteAtExit);
  private volatile Path path;
  private int files;

  /** Next to the output, where there has to be room anyway. Only there once it is needed. */
  TemporaryFolder(Path output) {
    this.output = output;
  }

  Path path() {
    if (path == null) {
      try {
        Files.createDirectories(output.getParent());
        path = Files.createTempDirectory(output.getParent(), "." + output.getFileName() + "-");
        Runtime.getRuntime().addShutdownHook(atExit);
        OutputFolder.keepPrivate(path);
      } catch (IOException e) {
        throw new PgscrapeException("Cannot write next to " + output + ": " + e, 1, e);
      }
    }
    return path;
  }

  public Path newFile() {
    return path().resolve(String.valueOf(files++));
  }

  /** Deletes the files of an attempt that is made again. */
  public void clear() {
    try {
      for (; files > 0; files--) {
        Files.deleteIfExists(path.resolve(String.valueOf(files - 1)));
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void deleteAtExit() {
    // The run goes on meanwhile, and can add a file while the others are deleted.
    for (int i = 0; i < 20 && Files.exists(path); i++) {
      try {
        delete(path);
      } catch (IOException e) {
        try {
          Thread.sleep(50);
        } catch (InterruptedException interrupted) {
          return;
        }
      }
    }
  }

  /** Does nothing if the folder was moved to its place. */
  @Override
  public void close() {
    if (path == null) {
      return;
    }
    try {
      if (Files.exists(path)) {
        delete(path);
      }
      Runtime.getRuntime().removeShutdownHook(atExit);
    } catch (IOException | IllegalStateException e) {
      // The hook tries again. If the program is ending, it already does.
    }
  }

  static void delete(Path root) throws IOException {
    Files.walkFileTree(
        root,
        new SimpleFileVisitor<>() {
          @Override
          public FileVisitResult visitFile(Path file, BasicFileAttributes attributes)
              throws IOException {
            Files.delete(file);
            return FileVisitResult.CONTINUE;
          }

          @Override
          public FileVisitResult postVisitDirectory(Path folder, IOException e) throws IOException {
            Files.delete(folder);
            return FileVisitResult.CONTINUE;
          }
        });
  }
}
