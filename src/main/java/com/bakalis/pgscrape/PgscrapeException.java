package com.bakalis.pgscrape;

/** A failure with a message meant for the user and the exit code the command should return. */
public class PgscrapeException extends RuntimeException {
  private final int exitCode;

  public PgscrapeException(String message) {
    this(message, 1, null);
  }

  public PgscrapeException(String message, int exitCode, Throwable cause) {
    super(message, cause);
    this.exitCode = exitCode;
  }

  public int exitCode() {
    return exitCode;
  }
}
