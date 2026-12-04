package cf.explorer.ui;

import dev.tamboui.style.Color;
import dev.tamboui.style.Style;
import dev.tamboui.text.Span;
import java.util.ArrayList;
import java.util.List;

/** Wraps pretty-printed JSON into display rows with syntax colours. */
final class JsonHighlighter {
  private enum Kind { PLAIN, KEY, STRING, NUMBER, LITERAL, PUNCT }

  private JsonHighlighter() {}

  static List<List<Span>> wrap(String json, int width) {
    Kind[] kinds = classify(json);
    List<List<Span>> rows = new ArrayList<>();
    int lineStart = 0;
    while (lineStart <= json.length()) {
      int lineEnd = json.indexOf('\n', lineStart);
      if (lineEnd < 0) {
        lineEnd = json.length();
      }
      if (lineEnd == lineStart) {
        rows.add(List.of());
      }
      for (int i = lineStart; i < lineEnd; i += width) {
        rows.add(spans(json, kinds, i, Math.min(lineEnd, i + width)));
      }
      lineStart = lineEnd + 1;
    }
    return rows;
  }

  private static List<Span> spans(String json, Kind[] kinds, int from, int to) {
    List<Span> spans = new ArrayList<>();
    int start = from;
    for (int i = from + 1; i <= to; i++) {
      if (i == to || kinds[i] != kinds[start]) {
        spans.add(Span.styled(json.substring(start, i), style(kinds[start])));
        start = i;
      }
    }
    return spans;
  }

  private static Style style(Kind kind) {
    return switch (kind) {
      case KEY -> Style.create().fg(Color.LIGHT_CYAN);
      case STRING -> Style.create().fg(Color.LIGHT_GREEN);
      case NUMBER -> Style.create().fg(Color.LIGHT_YELLOW);
      case LITERAL -> Style.create().fg(Color.LIGHT_MAGENTA);
      case PUNCT -> Style.create().fg(Color.GRAY);
      case PLAIN -> Style.create();
    };
  }

  private static Kind[] classify(String json) {
    Kind[] kinds = new Kind[json.length()];
    java.util.Arrays.fill(kinds, Kind.PLAIN);
    int i = 0;
    while (i < json.length()) {
      char c = json.charAt(i);
      if (c == '"') {
        int end = i + 1;
        while (end < json.length() && json.charAt(end) != '"') {
          end += json.charAt(end) == '\\' ? 2 : 1;
        }
        end = Math.min(json.length(), end + 1);
        int next = end;
        while (next < json.length() && Character.isWhitespace(json.charAt(next))) {
          next++;
        }
        boolean key = next < json.length() && json.charAt(next) == ':';
        java.util.Arrays.fill(kinds, i, end, key ? Kind.KEY : Kind.STRING);
        i = end;
      } else if ("{}[],:".indexOf(c) >= 0) {
        kinds[i++] = Kind.PUNCT;
      } else if (c == '-' || Character.isDigit(c)) {
        while (i < json.length() && "-+.eE0123456789".indexOf(json.charAt(i)) >= 0) {
          kinds[i++] = Kind.NUMBER;
        }
      } else if (Character.isLetter(c)) {
        while (i < json.length() && Character.isLetter(json.charAt(i))) {
          kinds[i++] = Kind.LITERAL;
        }
      } else {
        i++;
      }
    }
    return kinds;
  }
}
