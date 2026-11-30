package cf.explorer.ui;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.richText;
import static dev.tamboui.toolkit.Toolkit.text;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.export.EnvKeyNormalizer;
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
 * Interactive mode chooser opened by {@code /export}, letting the user export raw Cloud Foundry
 * variable names or shell-safe Spring-style normalized names.
 */
public final class ExportModePage implements ShellPage {
  private static final List<EnvKeyNormalizer.Mode> MODES = List.of(
      EnvKeyNormalizer.Mode.RAW,
      EnvKeyNormalizer.Mode.NORMALIZED);

  private final ApplicationCatalog.App app;
  private final Consumer<EnvKeyNormalizer.Mode> onSelect;
  private final Runnable onCancel;
  private int selectedIndex;

  public ExportModePage(ApplicationCatalog.App app, Consumer<EnvKeyNormalizer.Mode> onSelect) {
    this(app, onSelect, () -> {});
  }

  public ExportModePage(ApplicationCatalog.App app, Consumer<EnvKeyNormalizer.Mode> onSelect,
      Runnable onCancel) {
    this.app = Objects.requireNonNull(app);
    this.onSelect = Objects.requireNonNull(onSelect);
    this.onCancel = Objects.requireNonNull(onCancel);
  }

  public ApplicationCatalog.App app() {
    return app;
  }

  public EnvKeyNormalizer.Mode selectedMode() {
    return MODES.get(selectedIndex);
  }

  @Override
  public boolean onEscape(ShellState state) {
    state.backNow();
    state.showStatus("Export cancelled.");
    onCancel.run();
    return true;
  }

  @Override
  public EventResult handleKey(KeyEvent event) {
    if (event.isKey(KeyCode.UP)) {
      selectedIndex = Math.max(0, selectedIndex - 1);
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.DOWN)) {
      selectedIndex = Math.min(MODES.size() - 1, selectedIndex + 1);
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.ENTER)) {
      onSelect.accept(selectedMode());
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.ESCAPE)) {
      onCancel.run();
      return EventResult.HANDLED;
    }
    if (event.isTyping() && !event.hasNonShiftModifier()) {
      int codePoint = event.codePoint();
      if (codePoint == 'r' || codePoint == 'R') {
        selectedIndex = 0;
        onSelect.accept(EnvKeyNormalizer.Mode.RAW);
        return EventResult.HANDLED;
      }
      if (codePoint == 'n' || codePoint == 'N') {
        selectedIndex = 1;
        onSelect.accept(EnvKeyNormalizer.Mode.NORMALIZED);
        return EventResult.HANDLED;
      }
    }
    return EventResult.UNHANDLED;
  }

  @Override
  public Element render() {
    boolean rawSelected = selectedMode() == EnvKeyNormalizer.Mode.RAW;
    boolean normalizedSelected = selectedMode() == EnvKeyNormalizer.Mode.NORMALIZED;

    List<Element> lines = new ArrayList<>();
    lines.add(text(" Application:  " + app.name()).fg(Color.BRIGHT_WHITE).bold());
    lines.add(text(""));
    lines.add(text(" Choose how variable names are written to the .env file:").fg(Color.WHITE));
    lines.add(text(""));
    lines.add(optionHeader(rawSelected, "[r]", "Raw (keep original names)"));
    lines.add(text("       Preserve Cloud Foundry variable names exactly as stored.")
        .fg(rawSelected ? Color.WHITE : Color.GRAY));
    lines.add(text(""));
    lines.add(optionHeader(normalizedSelected, "[n]", "Normalized (shell-safe, Spring-style)"));
    lines.add(text("       Keep valid shell names; convert others (e.g. my.app-url -> MY_APPURL).")
        .fg(normalizedSelected ? Color.WHITE : Color.GRAY));
    lines.add(text("       Collisions stay unchanged and are reported.")
        .fg(normalizedSelected ? Color.WHITE : Color.GRAY));
    lines.add(text(""));
    lines.add(text(" Up/Down + Enter to export  |  r Raw  |  n Normalized  |  Esc cancel").dim());
    return panel(column(lines.toArray(Element[]::new)))
        .title(" Export Environment ")
        .rounded()
        .borderColor(Color.CYAN)
        .fill();
  }

  private static Element optionHeader(boolean selected, String shortcut, String label) {
    Style markerStyle = selected
        ? Style.create().fg(Color.LIGHT_CYAN).bold()
        : Style.create().fg(Color.GRAY);
    Style shortcutStyle = selected
        ? Style.create().fg(Color.LIGHT_MAGENTA).bold()
        : Style.create().fg(Color.LIGHT_MAGENTA);
    Style labelStyle = selected
        ? Style.create().fg(Color.LIGHT_CYAN).bold()
        : Style.create().fg(Color.BRIGHT_WHITE);
    return richText(Text.from(Line.from(
        Span.styled(selected ? " > " : "   ", markerStyle),
        Span.styled(shortcut + " ", shortcutStyle),
        Span.styled(label, labelStyle))));
  }
}
