package com.bakalis.pgscrape.script;

import java.io.IOException;
import java.io.Writer;
import java.util.LinkedHashMap;
import java.util.Map;

/** What goes into a file. The rows of a huge table are only read while they are written. */
@FunctionalInterface
public interface Content {
  void writeTo(Writer out) throws IOException;

  static Content of(String text) {
    return out -> out.write(text);
  }

  static Map<String, Content> of(Map<String, String> files) {
    var contents = new LinkedHashMap<String, Content>();
    files.forEach((name, text) -> contents.put(name, of(text)));
    return contents;
  }
}
