package com.bakalis.pgscrape.script;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Passes text on and computes its checksum, without the restrict lines, whose key is random. */
final class Checksum extends Writer {
  private final Writer out;
  private final MessageDigest digest;
  private final StringBuilder line = new StringBuilder();
  private boolean first = true;
  private boolean afterReturn;

  Checksum(Writer out) {
    this.out = out;
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @Override
  public void write(char[] text, int offset, int length) throws IOException {
    int start = offset;
    for (int i = offset; i < offset + length; i++) {
      char c = text[i];
      if (c == '\n' && afterReturn) {
        // The second half of one line end.
        afterReturn = false;
        start = i + 1;
      } else if (c == '\n' || c == '\r') {
        line.append(text, start, i - start);
        endLine();
        afterReturn = c == '\r';
        start = i + 1;
      } else {
        afterReturn = false;
      }
    }
    line.append(text, start, offset + length - start);
    out.write(text, offset, length);
  }

  private void endLine() {
    if (line.isEmpty() || line.charAt(0) != '\\' || !isRestrict(line.toString())) {
      digest.update(((first ? "" : "\n") + line).getBytes(StandardCharsets.UTF_8));
      first = false;
    }
    line.setLength(0);
  }

  private static boolean isRestrict(String line) {
    return line.matches("\\\\(un)?restrict \\w+");
  }

  /** Call it once, at the end. */
  String value() {
    if (!line.isEmpty()) {
      endLine();
    }
    return HexFormat.of().formatHex(digest.digest());
  }

  @Override
  public void flush() throws IOException {
    out.flush();
  }

  @Override
  public void close() throws IOException {
    out.close();
  }
}
