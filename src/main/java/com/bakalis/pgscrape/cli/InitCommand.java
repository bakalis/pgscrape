package com.bakalis.pgscrape.cli;

import com.bakalis.pgscrape.PgscrapeException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Spec;

@Command(name = "init", description = "Writes a starter input file with every option explained")
final class InitCommand implements Callable<Integer> {
  @Mixin InputFile input;
  @Spec CommandSpec spec;

  @Override
  public Integer call() {
    try (InputStream starter = InitCommand.class.getResourceAsStream("/pgscrape-starter.yaml")) {
      Files.copy(starter, input.path);
    } catch (FileAlreadyExistsException e) {
      throw new PgscrapeException(input.path + " already exists; it was not changed", 2, e);
    } catch (IOException e) {
      throw new PgscrapeException("Cannot write " + input.path + ": " + e, 1, e);
    }
    var out = spec.commandLine().getOut();
    out.println("Wrote " + input.path + ". Set source and select, then run: pgscrape inspect");
    out.flush();
    return 0;
  }
}
