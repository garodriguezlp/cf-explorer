package cf.explorer.ui;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.text;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.logs.LogCache;
import cf.explorer.logs.LogCaptureService;
import cf.explorer.logs.LogCaptureService.Mode;
import cf.explorer.logs.LogCaptureService.Outcome;
import cf.explorer.logs.LogCaptureService.Progress;
import cf.explorer.logs.LogCaptureService.Result;
import cf.explorer.logs.LogWindow;
import cf.explorer.model.Activity;
import cf.explorer.model.ShellPage;
import cf.explorer.model.ShellState;
import cf.explorer.model.ShellState.BackgroundNotice;
import cf.explorer.model.ShellState.StatusKind;
import dev.tamboui.style.Color;
import dev.tamboui.style.Overflow;
import dev.tamboui.toolkit.element.Element;
import dev.tamboui.toolkit.elements.TextElement;
import dev.tamboui.toolkit.event.EventResult;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Offers cached time-window downloads and live tail captures for one pinned app. */
public final class AppLogsPage implements ShellPage {
  private static final List<LogWindow> WINDOWS = List.of(
      LogWindow.LAST_5_MINUTES,
      LogWindow.LAST_15_MINUTES,
      LogWindow.LAST_30_MINUTES,
      LogWindow.FULL_BUFFER);
  private static final long NANOS_PER_SECOND = 1_000_000_000L;
  private static final DateTimeFormatter LOCAL_TIMESTAMP =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT);
  private static final Pattern NON_INLINE = Pattern.compile("\\p{Cc}|\\p{Zl}|\\p{Zp}");

  private final ApplicationCatalog.App app;
  private final String profile;
  private final LogCache cache;
  private final LogCaptureService service;
  private final Clock clock;
  private final Optional<LogCache.Metadata> metadata;
  private final String metadataError;
  private final ShellState shell;
  private final Consumer<Runnable> dispatch;

  private Mode selected = Mode.CACHED;
  private boolean choosingWindow;
  private int windowIndex;
  private LogWindow activeWindow = LogWindow.LAST_5_MINUTES;
  private Capture capture;
  private Result result;

  /** Loads advisory metadata on the worker, without making either action depend on it. */
  public static AppLogsPage load(ApplicationCatalog.App app, String profile, LogCache cache,
      LogCaptureService service, ShellState shell, Consumer<Runnable> dispatch)
      throws InterruptedException {
    return load(app, profile, cache, service, Clock.systemDefaultZone(), shell, dispatch);
  }

  /** Loads advisory metadata on the worker using the supplied {@link Clock}. */
  public static AppLogsPage load(ApplicationCatalog.App app, String profile, LogCache cache,
      LogCaptureService service, Clock clock, ShellState shell, Consumer<Runnable> dispatch)
      throws InterruptedException {
    Objects.requireNonNull(clock, "clock");
    Optional<LogCache.Metadata> metadata = Optional.empty();
    String error = null;
    try {
      metadata = cache.metadata();
    } catch (IOException ex) {
      error = ErrorMessages.describe(ex);
    }
    return new AppLogsPage(app, profile, cache, service, clock, metadata, error, shell, dispatch);
  }

  private AppLogsPage(ApplicationCatalog.App app, String profile, LogCache cache,
      LogCaptureService service, Clock clock, Optional<LogCache.Metadata> metadata,
      String metadataError, ShellState shell, Consumer<Runnable> dispatch) {
    this.app = app;
    this.profile = profile == null || profile.isBlank() ? "default" : profile;
    this.cache = cache;
    this.service = service;
    this.clock = clock;
    this.metadata = metadata;
    this.metadataError = metadataError;
    this.shell = shell;
    this.dispatch = dispatch;
  }

  @Override
  public EventResult handleKey(KeyEvent event) {
    if (event.isKey(KeyCode.ENTER)) {
      if (capture != null) {
        stop(capture);
      } else if (result == null) {
        if (choosingWindow) {
          choosingWindow = false;
          begin(WINDOWS.get(windowIndex));
        } else if (selected == Mode.CACHED) {
          choosingWindow = true;
          windowIndex = 0;
        } else {
          begin(LogWindow.FULL_BUFFER);
        }
      }
      return EventResult.HANDLED;
    }
    if (capture == null && result == null) {
      if (choosingWindow) {
        if (event.isKey(KeyCode.UP)) {
          windowIndex = Math.max(0, windowIndex - 1);
          return EventResult.HANDLED;
        }
        if (event.isKey(KeyCode.DOWN)) {
          windowIndex = Math.min(WINDOWS.size() - 1, windowIndex + 1);
          return EventResult.HANDLED;
        }
      } else {
        if (event.isKey(KeyCode.UP)) {
          selected = Mode.CACHED;
          return EventResult.HANDLED;
        }
        if (event.isKey(KeyCode.DOWN)) {
          selected = Mode.TAIL;
          return EventResult.HANDLED;
        }
      }
    }
    return EventResult.UNHANDLED;
  }

  @Override
  public boolean onEscape(ShellState state) {
    if (capture != null) {
      stop(capture);
      return true;
    }
    if (choosingWindow) {
      choosingWindow = false;
      return true;
    }
    return false;
  }

  @Override
  public void onLeave(ShellState state) {
    if (capture != null) {
      if (!state.quitRequested()) {
        capture.navigationNotice = state.showProgress("Closing app log capture...");
      }
      stop(capture);
    }
  }

  @Override
  public Activity activity() {
    return capture == null ? null : capture.activity;
  }

  private void begin(LogWindow window) {
    activeWindow = window;
    Instant startedAt = clock.instant();
    String label = selected == Mode.CACHED
        ? "Downloading cached logs (" + window.label() + ")"
        : "Tailing new logs";
    Capture next = new Capture(Activity.start(label), shell.deferQuit());
    capture = next;
    try {
      next.handle = service.start(cache, app.name(), app.guid(), selected, window, startedAt,
          metadata,
          progress -> dispatch.accept(() -> update(next, progress)),
          completed -> dispatch.accept(() -> finish(next, completed)));
    } catch (RuntimeException ex) {
      finish(next, new Result(Outcome.FAILED, null, 0, 0, null, null, null, ex, false, false));
    }
  }

  private void stop(Capture next) {
    if (!next.stopping) {
      next.stopping = true;
      next.handle.stop();
    }
  }

  private void update(Capture current, Progress progress) {
    if (!shell.quitRequested() && shell.activePage() == this
        && capture == current && !current.stopping) {
      current.progress = progress;
    }
  }

  private void finish(Capture current, Result completed) {
    if (capture != current) {
      return;
    }
    capture = null;
    try {
      String notice = summary(completed) + " (" + completed.records() + " records)";
      String path = completed.path() == null ? null : oneLine(completed.path().toString());
      String warning = completed.coverageWarning() == null ? null
          : oneLine(completed.coverageWarning());
      if (shell.quitRequested()) {
        shell.addQuitNotice(notice + (path == null ? "" : ": " + path));
        if (warning != null) {
          shell.addQuitNotice(warning);
        }
      } else {
        result = completed;
        shell.clearProgress(current.navigationNotice);
        if (shell.activePage() != this) {
          StatusKind kind = switch (completed.outcome()) {
            case COMPLETE -> StatusKind.SUCCESS;
            case FAILED -> StatusKind.ERROR;
            case NO_DATA, CANCELLED -> StatusKind.INFO;
          };
          shell.showBackgroundNotice(new BackgroundNotice(kind, oneLine(notice), path, warning));
        }
      }
    } finally {
      current.releaseQuit.run();
    }
  }

  @Override
  public Element render() {
    List<Element> lines = new ArrayList<>();
    lines.add(line("App: " + app.name() + "   |   Org: " + app.orgName()
        + "   |   Space: " + app.spaceName()).bold());
    lines.add(line("Profile: " + profile));
    if (capture != null) {
      renderProgress(lines, capture);
    } else if (result != null) {
      renderResult(lines, result);
    } else if (choosingWindow) {
      renderWindowChoices(lines);
    } else {
      renderChoices(lines);
    }
    return panel(column(lines.toArray(Element[]::new)))
        .title(" Application Logs ").rounded().borderColor(Color.CYAN).fill();
  }

  private void renderChoices(List<Element> lines) {
    if (metadata.isPresent()) {
      LogCache.Metadata meta = metadata.get();
      Instant oldest = instant(meta.oldestTimestamp());
      Instant newest = instant(meta.newestTimestamp());
      lines.add(line("Advertised oldest: " + formatLocal(oldest)));
      lines.add(line("Advertised newest: " + formatLocal(newest)));
      lines.add(line("Span: " + Duration.between(oldest, newest) + "   |   "
          + meta.count() + " logs + metrics"));
    } else {
      lines.add(line(metadataError == null ? "Cache metadata unavailable."
          : "Cache metadata unavailable: " + metadataError).fg(Color.LIGHT_YELLOW));
    }
    lines.add(line("Cache contents can change; older logs may already be gone.").dim());
    lines.add(option(Mode.CACHED, "Download cached logs"));
    lines.add(option(Mode.TAIL, "Tail new logs (no prior history)"));
    lines.add(footerHint());
    lines.add(line("Up/Down + Enter to capture   |   Esc back").dim());
  }

  private void renderWindowChoices(List<Element> lines) {
    LogWindow current = WINDOWS.get(windowIndex);
    lines.add(line("Choose a time window to download:"));
    for (int i = 0; i < WINDOWS.size(); i++) {
      LogWindow preset = WINDOWS.get(i);
      lines.add(i == windowIndex
          ? line("> " + preset.selectorLabel()).fg(Color.LIGHT_CYAN).bold()
          : line("  " + preset.selectorLabel()));
    }
    if (current.isFullBuffer()) {
      lines.add(line("Warning: Full buffer fetches the entire Log Cache buffer, which may be "
          + "large and slow on busy apps.").fg(Color.LIGHT_YELLOW).bold());
    }
    lines.add(line(String.format(Locale.ROOT,
        "Download capped at the last %,d lines.", service.maxCachedLines())).dim());
    lines.add(footerHint());
    lines.add(line("Up/Down + Enter to download   |   Esc back").dim());
  }

  private Element option(Mode mode, String label) {
    return selected == mode ? line("> " + label).fg(Color.LIGHT_CYAN).bold()
        : line("  " + label);
  }

  private void renderProgress(List<Element> lines, Capture current) {
    Progress progress = current.progress;
    String action = current.stopping ? "Closing capture" : progress == null
        ? current.activity.label() : progress.state();
    lines.add(line(LoadingView.glyph(current.activity) + " " + action + "   |   Elapsed: "
        + LoadingView.shortDuration(current.activity.elapsed())).fg(Color.LIGHT_CYAN));
    lines.add(stats(progress == null ? 0 : progress.records(),
        progress == null ? 0 : progress.bytes()));
    lines.add(line("Destination: " + (progress == null || progress.path() == null
        ? "Preparing\u2026" : progress.path())));
    if (selected == Mode.TAIL) {
      Instant lastPoll = progress == null ? null : progress.lastSuccessfulPoll();
      lines.add(line("Last successful poll: "
          + (lastPoll == null ? "Not yet" : formatLocal(lastPoll))));
      lines.add(line("Enter, Esc, /back, or quit to stop").dim());
    } else {
      lines.add(line("Window: " + activeWindow.label()));
      lines.add(line("Enter or Esc to cancel").dim());
    }
  }

  private void renderResult(List<Element> lines, Result completed) {
    Color color = switch (completed.outcome()) {
      case COMPLETE -> Color.LIGHT_GREEN;
      case FAILED -> Color.LIGHT_RED;
      case CANCELLED, NO_DATA -> Color.LIGHT_YELLOW;
    };
    lines.add(line(summary(completed)).fg(color).bold());
    lines.add(stats(completed.records(), completed.bytes()));
    if (completed.oldestTimestamp() != null && completed.newestTimestamp() != null) {
      lines.add(line("Captured oldest: " + formatLocal(instant(completed.oldestTimestamp()))));
      lines.add(line("Captured newest: " + formatLocal(instant(completed.newestTimestamp()))));
    }
    if (completed.path() != null) {
      lines.add(line("File: " + completed.path()));
    }
    if (completed.coverageWarning() != null) {
      lines.add(line(completed.coverageWarning()).fg(Color.LIGHT_YELLOW));
    }
    if (completed.clipboardFailed()) {
      lines.add(line("Saved the file, but copying its path to the clipboard failed.")
          .fg(Color.LIGHT_YELLOW));
    } else if (completed.clipboardCopied()) {
      lines.add(line("File path copied to clipboard.").fg(Color.LIGHT_GREEN));
    }
    lines.add(footerHint());
    lines.add(line("Esc or /back to return").dim());
  }

  private String summary(Result completed) {
    return switch (completed.outcome()) {
      case COMPLETE -> selected == Mode.CACHED
          ? "Downloaded available cached logs (" + activeWindow.label() + ")"
          : "Stopped tailing; saved captured logs";
      case NO_DATA -> selected == Mode.CACHED
          ? activeWindow.emptyMessage() + " No completed export."
          : "No log records captured. No completed export.";
      case CANCELLED -> "App log capture cancelled";
      case FAILED -> "App log capture failed" + (completed.error() == null ? "."
          : ": " + ErrorMessages.describe(completed.error()));
    };
  }

  private static Element footerHint() {
    return line("For older logs beyond the buffer, use Splunk or the CF web app (/open).").dim();
  }

  private static Element stats(long records, long bytes) {
    return line("Records written: " + records + "   |   Bytes: " + bytes);
  }

  private String formatLocal(Instant instant) {
    return LOCAL_TIMESTAMP.withZone(clock.getZone()).format(instant);
  }

  private static Instant instant(long nanos) {
    return Instant.ofEpochSecond(
        Math.floorDiv(nanos, NANOS_PER_SECOND),
        Math.floorMod(nanos, NANOS_PER_SECOND));
  }

  private static TextElement line(String value) {
    return text(" " + oneLine(value)).overflow(Overflow.WRAP_CHARACTER);
  }

  private static String oneLine(String value) {
    return NON_INLINE.matcher(value).replaceAll(" ");
  }

  private static final class Capture {
    private final Activity activity;
    private final Runnable releaseQuit;
    private LogCaptureService.Handle handle;
    private Progress progress;
    private boolean stopping;
    private Activity navigationNotice;

    private Capture(Activity activity, Runnable releaseQuit) {
      this.activity = activity;
      this.releaseQuit = releaseQuit;
    }
  }
}
