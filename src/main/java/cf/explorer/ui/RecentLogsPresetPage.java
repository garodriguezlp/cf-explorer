package cf.explorer.ui;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.text;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.logs.LogCache;
import cf.explorer.logs.LogWindow;
import cf.explorer.logs.RecentLogsFilter.FilteredLogs;
import cf.explorer.logs.RecentLogsService;
import cf.explorer.model.ShellPage;
import cf.explorer.model.ShellState;
import dev.tamboui.style.Color;
import dev.tamboui.style.Overflow;
import dev.tamboui.toolkit.element.Element;
import dev.tamboui.toolkit.elements.TextElement;
import dev.tamboui.toolkit.event.EventResult;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/** Time-window preset selector for viewing bounded recent application logs. */
public final class RecentLogsPresetPage implements ShellPage {
  private static final Logger LOG = LoggerFactory.getLogger(RecentLogsPresetPage.class);
  private static final List<LogWindow> PRESETS = List.of(
      LogWindow.LAST_5_MINUTES,
      LogWindow.LAST_15_MINUTES,
      LogWindow.LAST_30_MINUTES,
      LogWindow.FULL_BUFFER);
  private static final Pattern NON_INLINE = Pattern.compile("\\p{Cc}|\\p{Zl}|\\p{Zp}");

  private final ApplicationCatalog.App app;
  private final String profile;
  private final LogCache cache;
  private final RecentLogsService recentLogsService;
  private final ShellState shell;
  private int selectedIndex;

  public RecentLogsPresetPage(
      ApplicationCatalog.App app,
      String profile,
      LogCache cache,
      RecentLogsService recentLogsService,
      ShellState shell) {
    this.app = Objects.requireNonNull(app, "app");
    this.profile = profile == null || profile.isBlank() ? "default" : profile;
    this.cache = Objects.requireNonNull(cache, "cache");
    this.recentLogsService = Objects.requireNonNull(recentLogsService, "recentLogsService");
    this.shell = Objects.requireNonNull(shell, "shell");
  }

  public LogWindow selectedPreset() {
    return PRESETS.get(selectedIndex);
  }

  @Override
  public EventResult handleKey(KeyEvent event) {
    if (event.isKey(KeyCode.UP)) {
      selectedIndex = Math.max(0, selectedIndex - 1);
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.DOWN)) {
      selectedIndex = Math.min(PRESETS.size() - 1, selectedIndex + 1);
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.ENTER)) {
      openSelectedPreset();
      return EventResult.HANDLED;
    }
    return EventResult.UNHANDLED;
  }

  private void openSelectedPreset() {
    LogWindow window = selectedPreset();
    String loadingLabel = "Loading recent logs (" + window.label() + ") for " + app.name();
    shell.openAsyncPage(loadingLabel, () -> {
      try (var opMdc = MDC.putCloseable("op", "logs-recent");
           var appMdc = MDC.putCloseable("app", app.name())) {
        FilteredLogs filtered = recentLogsService.fetch(cache, window);
        return new RecentLogsViewPage(app, profile, filtered);
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        throw new CompletionException(ex);
      } catch (IOException ex) {
        LOG.warn("Recent logs fetch failed for {} ({})", app.name(), app.guid(), ex);
        return RecentLogsViewPage.error(
            app, profile, window, ErrorMessages.describe(ex), shell);
      }
    }, true);
  }

  @Override
  public Element render() {
    LogWindow current = selectedPreset();
    List<Element> lines = new ArrayList<>();
    lines.add(line("App: " + app.name() + "   |   Org: " + app.orgName()
        + "   |   Space: " + app.spaceName()).bold());
    lines.add(line("Profile: " + profile));
    lines.add(text(""));
    lines.add(line("Choose a time window for recent logs:"));
    for (int i = 0; i < PRESETS.size(); i++) {
      LogWindow preset = PRESETS.get(i);
      boolean active = i == selectedIndex;
      lines.add(active
          ? line("> " + preset.selectorLabel()).fg(Color.LIGHT_CYAN).bold()
          : line("  " + preset.selectorLabel()));
    }
    lines.add(text(""));
    if (current.isFullBuffer()) {
      lines.add(line("Warning: Full buffer fetches the entire recent log buffer, which may be "
          + "large and slow on busy apps.").fg(Color.LIGHT_YELLOW).bold());
    } else {
      lines.add(line("Quick-reference view (capped at the last "
          + String.format(java.util.Locale.ROOT, "%,d", recentLogsService.maxLines())
          + " lines).").dim());
    }
    lines.add(line("For older logs beyond the buffer, use Splunk or the CF web app (/open).")
        .dim());
    lines.add(line("Up/Down + Enter to view logs   |   Esc back").dim());
    return panel(column(lines.toArray(Element[]::new)))
        .title(" Recent Logs Window ")
        .rounded()
        .borderColor(Color.CYAN)
        .fill();
  }

  private static TextElement line(String value) {
    return text(" " + NON_INLINE.matcher(value).replaceAll(" "))
        .overflow(Overflow.WRAP_CHARACTER);
  }
}
