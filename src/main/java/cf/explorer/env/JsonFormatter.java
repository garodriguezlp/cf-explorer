package cf.explorer.env;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.util.DefaultIndenter;
import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import java.util.Optional;

/** Pretty-prints environment values that hold a JSON object or array. */
public final class JsonFormatter {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final ObjectWriter WRITER = MAPPER.writer(prettyPrinter());

  private JsonFormatter() {}

  /** Returns the indented JSON, or empty when the value is not a JSON object or array. */
  public static Optional<String> pretty(String value) {
    if (value == null) {
      return Optional.empty();
    }
    String trimmed = value.strip();
    if (trimmed.length() < 2
        || !(trimmed.charAt(0) == '{' && trimmed.endsWith("}")
            || trimmed.charAt(0) == '[' && trimmed.endsWith("]"))) {
      return Optional.empty();
    }
    try {
      JsonNode node = MAPPER.readTree(trimmed);
      return node != null && node.isContainerNode()
          ? Optional.of(WRITER.writeValueAsString(node))
          : Optional.empty();
    } catch (JsonProcessingException e) {
      return Optional.empty();
    }
  }

  private static DefaultPrettyPrinter prettyPrinter() {
    DefaultIndenter indenter = new DefaultIndenter("  ", "\n");
    DefaultPrettyPrinter printer = new DefaultPrettyPrinter();
    printer.indentObjectsWith(indenter);
    printer.indentArraysWith(indenter);
    return printer;
  }
}
