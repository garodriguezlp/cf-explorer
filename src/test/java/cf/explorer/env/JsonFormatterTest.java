package cf.explorer.env;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class JsonFormatterTest {
  @Test
  void prettyPrintsObjectsAndArrays() {
    assertEquals("{\n  \"a\" : [\n    1,\n    2\n  ]\n}",
        JsonFormatter.pretty("{\"a\":[1,2]}").orElseThrow());
  }

  @Test
  void ignoresNonJsonValues() {
    assertTrue(JsonFormatter.pretty("{not json}").isEmpty());
    assertTrue(JsonFormatter.pretty("plain").isEmpty());
    assertTrue(JsonFormatter.pretty("[1,").isEmpty());
  }
}
