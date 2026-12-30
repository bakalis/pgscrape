package com.bakalis.pgscrape.config;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;
import org.snakeyaml.engine.v2.api.LoadSettings;
import org.snakeyaml.engine.v2.api.lowlevel.Compose;
import org.snakeyaml.engine.v2.exceptions.MarkedYamlEngineException;
import org.snakeyaml.engine.v2.exceptions.YamlEngineException;
import org.snakeyaml.engine.v2.nodes.MappingNode;
import org.snakeyaml.engine.v2.nodes.Node;
import org.snakeyaml.engine.v2.nodes.ScalarNode;
import org.snakeyaml.engine.v2.nodes.SequenceNode;
import org.snakeyaml.engine.v2.nodes.Tag;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/** YAML as a JSON tree that remembers the line of every value, by JSON pointer. */
final class YamlSource {
  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
  private static final int MAX_DEPTH = 20;

  static final class Invalid extends RuntimeException {
    final int line;

    Invalid(String message, int line) {
      super(message);
      this.line = line;
    }
  }

  private final Map<String, Integer> lines = new HashMap<>();
  private final JsonNode root;

  YamlSource(String yaml) {
    try {
      var node = new Compose(LoadSettings.builder().build()).composeString(yaml);
      root = node.isEmpty() ? NODES.nullNode() : convert(node.get(), "", 0);
    } catch (MarkedYamlEngineException e) {
      int line = e.getProblemMark().map(mark -> mark.getLine() + 1).orElse(1);
      throw new Invalid("not valid YAML: " + e.getProblem(), line);
    } catch (YamlEngineException e) {
      throw new Invalid("not valid YAML", 1);
    }
  }

  JsonNode root() {
    return root;
  }

  /** The line of a value, or of the nearest parent that is in the file; 0 if there is none. */
  int line(String pointer) {
    for (String at = pointer; ; at = at.substring(0, at.lastIndexOf('/'))) {
      if (lines.containsKey(at)) {
        return lines.get(at);
      }
      if (at.isEmpty()) {
        return 0;
      }
    }
  }

  static String escape(String key) {
    return key.replace("~", "~0").replace("/", "~1");
  }

  private static int lineOf(Node node) {
    return node.getStartMark().map(mark -> mark.getLine() + 1).orElse(0);
  }

  private JsonNode convert(Node node, String pointer, int depth) {
    lines.putIfAbsent(pointer, lineOf(node));
    if (depth > MAX_DEPTH) {
      throw new Invalid("nested too deeply", lineOf(node));
    }
    switch (node) {
      case MappingNode mapping -> {
        var object = NODES.objectNode();
        for (var entry : mapping.getValue()) {
          if (!(entry.getKeyNode() instanceof ScalarNode key)) {
            throw new Invalid("a setting name must be plain text", lineOf(entry.getKeyNode()));
          }
          String child = pointer + "/" + escape(key.getValue());
          if (object.has(key.getValue())) {
            throw new Invalid("'" + key.getValue() + "' is given twice", lineOf(key));
          }
          // The key's line: a nested value starts on the next one.
          lines.put(child, lineOf(key));
          object.set(key.getValue(), convert(entry.getValueNode(), child, depth + 1));
        }
        return object;
      }
      case SequenceNode sequence -> {
        var array = NODES.arrayNode();
        for (Node item : sequence.getValue()) {
          array.add(convert(item, pointer + "/" + array.size(), depth + 1));
        }
        return array;
      }
      case ScalarNode scalar -> {
        String value = scalar.getValue();
        Tag tag = scalar.getTag();
        if (tag.equals(Tag.NULL)) {
          return NODES.nullNode();
        } else if (tag.equals(Tag.BOOL)) {
          return NODES.booleanNode(value.equalsIgnoreCase("true"));
        } else if (tag.equals(Tag.INT) && value.matches("-?\\d+")) {
          return NODES.numberNode(new BigInteger(value));
        } else if (tag.equals(Tag.FLOAT) && value.matches("-?\\d+\\.\\d+")) {
          return NODES.numberNode(new BigDecimal(value));
        }
        return NODES.stringNode(value);
      }
      default -> throw new Invalid("aliases like this are not supported", lineOf(node));
    }
  }
}
