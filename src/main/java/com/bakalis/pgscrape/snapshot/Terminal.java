package com.bakalis.pgscrape.snapshot;

/** The person at the keyboard, if there is one. */
public interface Terminal {
  boolean isInteractive();

  String readLine(String prompt);

  /** Reads without showing what is typed. */
  char[] readPassword(String prompt);

  static Terminal system() {
    var console = System.console();
    return new Terminal() {
      @Override
      public boolean isInteractive() {
        return console != null && console.isTerminal();
      }

      @Override
      public String readLine(String prompt) {
        return console.readLine("%s", prompt);
      }

      @Override
      public char[] readPassword(String prompt) {
        return console.readPassword("%s", prompt);
      }
    };
  }
}
