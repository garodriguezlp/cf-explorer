package cf.explorer.ui;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.richText;
import static dev.tamboui.toolkit.Toolkit.text;

import cf.explorer.model.ShellPage;
import cf.explorer.model.ShellState;
import cf.explorer.truststore.TruststoreConverter;
import cf.explorer.truststore.TruststoreService;
import dev.tamboui.style.Color;
import dev.tamboui.style.Style;
import dev.tamboui.text.Line;
import dev.tamboui.text.Span;
import dev.tamboui.text.Text;
import dev.tamboui.toolkit.element.Element;
import dev.tamboui.toolkit.event.EventResult;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Prompts the user after downloading a PEM CA truststore to optionally convert it into a
 * password-protected JKS truststore.
 */
public final class TruststoreConvertPage implements ShellPage {
  private final TruststoreService.PullResult result;
  private final ShellState shell;
  private final Consumer<String> onConvert;
  private final Runnable onSkip;
  private String password = TruststoreConverter.DEFAULT_PASSWORD;
  private int cursor = password.length();

  public TruststoreConvertPage(
      TruststoreService.PullResult result,
      ShellState shell,
      Consumer<String> onConvert,
      Runnable onSkip) {
    this.result = Objects.requireNonNull(result, "result");
    this.shell = Objects.requireNonNull(shell, "shell");
    this.onConvert = Objects.requireNonNull(onConvert, "onConvert");
    this.onSkip = Objects.requireNonNull(onSkip, "onSkip");
  }

  public TruststoreService.PullResult result() {
    return result;
  }

  @Override
  public Object selected() {
    return null;
  }

  @Override
  public String inputValue() {
    return password;
  }

  @Override
  public int inputCursor() {
    return cursor;
  }

  @Override
  public String inputTitle() {
    return "JKS Password";
  }

  @Override
  public boolean onEscape(ShellState state) {
    onSkip.run();
    return true;
  }

  @Override
  public EventResult handleKey(KeyEvent event) {
    if (event.isKey(KeyCode.ENTER)) {
      if (password.isEmpty()) {
        shell.showError("The JKS password must not be empty.");
      } else {
        onConvert.accept(password);
      }
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.LEFT)) {
      if (cursor > 0) {
        cursor = password.offsetByCodePoints(cursor, -1);
      }
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.RIGHT)) {
      if (cursor < password.length()) {
        cursor = password.offsetByCodePoints(cursor, 1);
      }
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.HOME)) {
      cursor = 0;
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.END)) {
      cursor = password.length();
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.BACKSPACE)) {
      if (cursor > 0) {
        int start = password.offsetByCodePoints(cursor, -1);
        password = password.substring(0, start) + password.substring(cursor);
        cursor = start;
      }
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.DELETE)) {
      if (cursor < password.length()) {
        int end = password.offsetByCodePoints(cursor, 1);
        password = password.substring(0, cursor) + password.substring(end);
      }
      return EventResult.HANDLED;
    }
    if (event.isTyping() && !event.hasNonShiftModifier()) {
      String ch = new String(Character.toChars(event.codePoint()));
      password = password.substring(0, cursor) + ch + password.substring(cursor);
      cursor += ch.length();
      return EventResult.HANDLED;
    }
    return EventResult.UNHANDLED;
  }

  @Override
  public Element render() {
    List<Element> lines = new ArrayList<>();
    lines.add(text(""));
    lines.add(field("App", result.appName(), Style.create().fg(Color.BRIGHT_WHITE).bold()));
    lines.add(field("Saved PEM", result.savedPath().toAbsolutePath().toString(),
        Style.create().fg(Color.LIGHT_GREEN)));
    lines.add(text(""));
    lines.add(text("  Convert this PEM truststore to a JKS file alongside it?")
        .fg(Color.BRIGHT_WHITE).bold());
    lines.add(text("  Edit the JKS password below (default: " + TruststoreConverter.DEFAULT_PASSWORD
        + "). The password will also be saved in a .password sidecar.").fg(Color.WHITE));
    lines.add(text(""));
    lines.add(text("  Enter convert to JKS | Esc skip").dim());
    return panel(column(lines.toArray(Element[]::new)))
        .title(" Convert Truststore to JKS ")
        .rounded()
        .borderColor(Color.CYAN)
        .fill();
  }

  private static Element field(String label, String value, Style valueStyle) {
    return richText(Text.from(Line.from(
        Span.styled(String.format("  %-14s", label + ":"), Style.create().fg(Color.GRAY)),
        Span.styled(value != null ? value : "-", valueStyle))));
  }
}
