package cf.explorer.ui;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.richText;
import static dev.tamboui.toolkit.Toolkit.text;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.model.ShellPage;
import cf.explorer.model.ShellState;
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
 * Asks whether {@code /export} should also download the app's CA truststore over Cloud Foundry SSH
 * and write its local path into the exported {@code .env} file. Never displays environment values.
 */
public final class ExportTruststorePage implements ShellPage {
  private final ApplicationCatalog.App app;
  private final String remotePath;
  private final Consumer<Boolean> onChoice;

  public ExportTruststorePage(
      ApplicationCatalog.App app, String remotePath, Consumer<Boolean> onChoice) {
    this.app = Objects.requireNonNull(app);
    this.remotePath = Objects.requireNonNull(remotePath);
    this.onChoice = Objects.requireNonNull(onChoice);
  }

  public ApplicationCatalog.App app() {
    return app;
  }

  public String remotePath() {
    return remotePath;
  }

  @Override
  public boolean onEscape(ShellState state) {
    state.backNow();
    state.showStatus("Export cancelled.");
    return true;
  }

  @Override
  public EventResult handleKey(KeyEvent event) {
    if (event.isKey(KeyCode.ENTER)) {
      onChoice.accept(true);
      return EventResult.HANDLED;
    }
    if (event.isTyping() && !event.hasNonShiftModifier()) {
      int codePoint = event.codePoint();
      if (codePoint == 'y' || codePoint == 'Y') {
        onChoice.accept(true);
        return EventResult.HANDLED;
      }
      if (codePoint == 'n' || codePoint == 'N') {
        onChoice.accept(false);
        return EventResult.HANDLED;
      }
    }
    return EventResult.UNHANDLED;
  }

  @Override
  public Element render() {
    List<Element> lines = new ArrayList<>();
    lines.add(text(" Application:  " + app.name()).fg(Color.BRIGHT_WHITE).bold());
    lines.add(text(""));
    lines.add(text(" This app defines a TRUSTSTORE environment variable.").fg(Color.WHITE));
    lines.add(text(" Download the CA truststore over SSH and write its local path into the .env file?")
        .fg(Color.WHITE));
    lines.add(text(""));
    lines.add(richText(Text.from(Line.from(
        Span.styled(" Remote path:  ", Style.create().fg(Color.GRAY)),
        Span.styled(remotePath, Style.create().fg(Color.LIGHT_GREEN).bold())))));
    lines.add(text(""));
    lines.add(text(" y/Enter download and export  |  n export without it  |  Esc cancel").dim());
    return panel(column(lines.toArray(Element[]::new)))
        .title(" Export Truststore ")
        .rounded()
        .borderColor(Color.CYAN)
        .fill();
  }
}
