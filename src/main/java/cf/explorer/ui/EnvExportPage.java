package cf.explorer.ui;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.list;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.richText;
import static dev.tamboui.toolkit.Toolkit.text;

import cf.explorer.export.EnvExportService;
import cf.explorer.export.EnvKeyNormalizer;
import cf.explorer.model.ShellPage;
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

/** Displays the result of an environment export without exposing any variable values. */
public final class EnvExportPage implements ShellPage {
  private final EnvExportService.ExportResult result;
  private final List<Text> detailRows;
  private int selectedIndex;

  public EnvExportPage(EnvExportService.ExportResult result) {
    this.result = Objects.requireNonNull(result);
    this.detailRows = buildDetailRows(result);
  }

  @Override
  public EventResult handleKey(KeyEvent event) {
    if (detailRows.isEmpty()) {
      return EventResult.UNHANDLED;
    }
    if (event.isKey(KeyCode.UP)) {
      selectedIndex = Math.max(0, selectedIndex - 1);
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.DOWN)) {
      selectedIndex = Math.min(detailRows.size() - 1, selectedIndex + 1);
      return EventResult.HANDLED;
    }
    return EventResult.UNHANDLED;
  }

  @Override
  public Element render() {
    List<Element> summary = new ArrayList<>();
    summary.add(text(" Application:  " + result.appName()).fg(Color.BRIGHT_WHITE).bold());
    summary.add(text(" Mode:         " + modeLabel(result.mode())).fg(Color.WHITE));
    summary.add(text(" Saved to:     " + result.path().toAbsolutePath()).fg(Color.LIGHT_GREEN));
    summary.add(text(" Exported:     " + exportedSummary(result)).fg(Color.WHITE));
    if (!result.excludedKeys().isEmpty()) {
      summary.add(text(" Excluded:     " + String.join(", ", result.excludedKeys()))
          .fg(Color.LIGHT_YELLOW));
    }
    if (!result.postProcessedKeys().isEmpty()) {
      summary.add(text(" Processed:    " + String.join(", ", result.postProcessedKeys()))
          .fg(Color.LIGHT_CYAN));
    }
    if (result.truststorePath() != null && !result.truststorePath().isBlank()) {
      summary.add(text(" Truststore:   " + result.truststorePath()).fg(Color.LIGHT_GREEN));
    } else if (result.truststoreNote() != null && !result.truststoreNote().isBlank()) {
      summary.add(text(" Truststore:   " + result.truststoreNote()).fg(Color.LIGHT_YELLOW));
    }
    summary.add(clipboardLine(result));

    if (detailRows.isEmpty()) {
      if (result.mode() == EnvKeyNormalizer.Mode.NORMALIZED) {
        summary.add(text(""));
        summary.add(text(" All exported keys were already valid shell identifiers.").dim());
      }
      summary.add(text(""));
      summary.add(text(" Press Esc or /back to return to the app catalog.").dim());
      return panel(column(summary.toArray(Element[]::new)))
          .title(" Environment Exported ").rounded().borderColor(Color.CYAN).fill();
    }

    Element summaryPanel = panel(column(summary.toArray(Element[]::new)))
        .title(" Environment Exported ")
        .rounded()
        .borderColor(Color.CYAN)
        .length(summary.size() + 2);

    Element detailsPanel = list()
        .data(detailRows, row -> richText(row))
        .title(detailPanelTitle(result))
        .rounded()
        .borderColor(result.collisions().isEmpty() ? Color.CYAN : Color.YELLOW)
        .highlightSymbol(" ")
        .highlightStyle(Style.create().bg(Color.indexed(236)))
        .selected(selectedIndex)
        .autoScroll()
        .focusable(false)
        .fill();

    Element hint = text(" Up/Down scroll  |  Esc or /back to return to the app catalog.").dim();
    return column(summaryPanel, detailsPanel, hint).fill();
  }

  private static String modeLabel(EnvKeyNormalizer.Mode mode) {
    return switch (mode) {
      case RAW -> "Raw (original names)";
      case NORMALIZED -> "Normalized (shell-safe, Spring-style)";
    };
  }

  private static String exportedSummary(EnvExportService.ExportResult result) {
    String base = result.writtenCount() + " variable(s)";
    if (result.mode() != EnvKeyNormalizer.Mode.NORMALIZED) {
      return base;
    }
    int renamed = result.renamedKeys().size();
    int collisions = result.collisions().size();
    String collisionLabel = collisions == 1 ? "1 collision" : collisions + " collisions";
    return base + " (" + renamed + " renamed, " + collisionLabel + ")";
  }

  private static Element clipboardLine(EnvExportService.ExportResult result) {
    if (result.clipboardRequested()) {
      if (result.clipboardCopied()) {
        return text(" Clipboard:    File path copied to clipboard.").fg(Color.LIGHT_GREEN);
      }
      return text(" Clipboard:    File saved, but copying path to clipboard failed.")
          .fg(Color.LIGHT_YELLOW);
    }
    return text(" Clipboard:    Copy disabled (--no-copy-to-clipboard).").dim();
  }

  private static String detailPanelTitle(EnvExportService.ExportResult result) {
    int renamed = result.renamedKeys().size();
    int collisions = result.collisions().size();
    if (renamed > 0 && collisions > 0) {
      return " Renamed (" + renamed + ") & Collisions (" + collisions + ") ";
    }
    if (renamed > 0) {
      return " Renamed Keys (" + renamed + ") ";
    }
    return " Collisions (" + collisions + ") ";
  }

  private static List<Text> buildDetailRows(EnvExportService.ExportResult result) {
    List<Text> rows = new ArrayList<>();
    if (!result.renamedKeys().isEmpty()) {
      rows.add(Text.from(Line.from(Span.styled(
          "Renamed (" + result.renamedKeys().size() + "):",
          Style.create().fg(Color.LIGHT_CYAN).bold()))));
      for (EnvKeyNormalizer.Rename rename : result.renamedKeys()) {
        rows.add(Text.from(Line.from(
            Span.styled("  " + rename.originalKey(), Style.create().fg(Color.WHITE)),
            Span.styled(" -> ", Style.create().fg(Color.GRAY)),
            Span.styled(rename.normalizedKey(), Style.create().fg(Color.LIGHT_GREEN)))));
      }
    }
    if (!result.collisions().isEmpty()) {
      rows.add(Text.from(Line.from(Span.styled(
          "Left unchanged due to collisions (" + result.collisions().size() + "):",
          Style.create().fg(Color.LIGHT_YELLOW).bold()))));
      for (EnvKeyNormalizer.Collision collision : result.collisions()) {
        rows.add(Text.from(Line.from(
            Span.styled("  " + collision.originalKey(),
                Style.create().fg(Color.LIGHT_YELLOW)),
            Span.styled("  (unchanged; collides on " + collision.candidateKey() + ")",
                Style.create().fg(Color.GRAY)))));
      }
    }
    return List.copyOf(rows);
  }
}
