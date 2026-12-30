package com.bakalis.pgscrape.structure;

import com.bakalis.pgscrape.PgscrapeException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

public final class SystemProcessRunner implements ProcessRunner {
  @Override
  public Result run(List<String> command, Map<String, String> environment) {
    var builder = new ProcessBuilder(command);
    builder.environment().putAll(environment);
    Process process;
    try {
      process = builder.start();
    } catch (IOException e) {
      throw new PgscrapeException(
          "Cannot run '"
              + command.getFirst()
              + "'. Install the PostgreSQL client tools, and put them on the PATH or set"
              + " PGSCRAPE_PG_BIN to their folder.",
          1,
          e);
    }
    try {
      process.getOutputStream().close();
      // Read both streams at once: a full pipe on one would block the process.
      var stderr = CompletableFuture.supplyAsync(() -> read(process.getErrorStream()));
      String stdout = read(process.getInputStream());
      return new Result(process.waitFor(), stdout, stderr.join());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new PgscrapeException("Interrupted while running " + command.getFirst(), 1, e);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } finally {
      process.destroy();
    }
  }

  private static String read(InputStream in) {
    try (in) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
