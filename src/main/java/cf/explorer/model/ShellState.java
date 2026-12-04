package cf.explorer.model;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.text;

import dev.tamboui.style.Color;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Interaction state for the command-driven shell: the root page, the stack of opened pages, the
 * slash-command input, and the status line.
 *
 * <p>The root page owns its own list, filter, and selection. The shell only owns command entry
 * and navigation. All methods must be called on the render thread.
 */
public final class ShellState {
  private static final Logger LOG = LoggerFactory.getLogger(ShellState.class);
  /** Visual severity of the current status message. */
  public enum StatusKind { INFO, SUCCESS, ERROR }

  /** The latest detached operation result, kept independently of command/status changes. */
  public record BackgroundNotice(StatusKind kind, String message, String path, String warning) {}

  /**
   * An inline confirmation prompt awaiting {@code Enter}/{@code y} or {@code Esc}/{@code n}. A
   * {@code dangerous} confirmation defaults to No: only {@code y} accepts, and {@code Enter}
   * cancels like {@code Esc}/{@code n}.
   */
  public record Confirmation(String prompt, Runnable onConfirm, Runnable onCancel,
      boolean dangerous) {
    public Confirmation {
      Objects.requireNonNull(prompt);
      Objects.requireNonNull(onConfirm);
      Objects.requireNonNull(onCancel);
    }

    public Confirmation(String prompt, Runnable onConfirm, Runnable onCancel) {
      this(prompt, onConfirm, onCancel, false);
    }

    public Confirmation(String prompt, Runnable onConfirm) {
      this(prompt, onConfirm, () -> {});
    }
  }

  private final ShellPage rootPage;
  private final List<ShellCommand> commands;
  private final Executor worker;
  private final Consumer<Runnable> dispatch;
  private final Duration minimumWait;
  private final String debugLogPath;
  private final Deque<ShellPage> previousPages = new ArrayDeque<>();
  private final List<String> quitNotices = new ArrayList<>();
  private ShellPage page;
  private ShellPage loadingPage;
  private Activity loadingActivity;
  private FutureTask<ShellPage> cancellableLoad;
  private Activity statusActivity;
  private Confirmation confirmation;
  private String command;
  private int cursor;
  private int suggestionIndex;
  private String status = "";
  private StatusKind statusKind = StatusKind.INFO;
  private BackgroundNotice backgroundNotice;
  private String updateNotice;
  private boolean quit;
  private boolean quitReady;
  private int pendingCleanup;
  private Runnable quitAction;

  public ShellState(ShellPage rootPage, List<ShellCommand> commands, Executor worker,
      Consumer<Runnable> dispatch) {
    this(rootPage, commands, worker, dispatch, Duration.ZERO, null);
  }

  /**
   * Creates the shell. Async pages show their wait state for at least {@code minimumWait}, so a
   * fast response does not flash a spinner for a single frame.
   */
  public ShellState(ShellPage rootPage, List<ShellCommand> commands, Executor worker,
      Consumer<Runnable> dispatch, Duration minimumWait) {
    this(rootPage, commands, worker, dispatch, minimumWait, null);
  }

  /**
   * Creates the shell with an optional {@code debugLogPath} when {@code --debug} is active, used
   * to display a persistent warning that sensitive data may be written to logs.
   */
  public ShellState(ShellPage rootPage, List<ShellCommand> commands, Executor worker,
      Consumer<Runnable> dispatch, Duration minimumWait, String debugLogPath) {
    this.minimumWait = Objects.requireNonNull(minimumWait);
    this.debugLogPath = debugLogPath != null && !debugLogPath.isBlank() ? debugLogPath : null;
    this.rootPage = Objects.requireNonNull(rootPage);
    this.commands = List.copyOf(commands);
    this.worker = Objects.requireNonNull(worker);
    this.dispatch = Objects.requireNonNull(dispatch);
    if (commands.stream().map(ShellCommand::name).distinct().count() != commands.size()) {
      throw new IllegalArgumentException("Duplicate command name");
    }
    List<Character> shortcuts = commands.stream().filter(ShellCommand::hasShortcut)
        .map(ShellCommand::shortcut).toList();
    if (shortcuts.stream().distinct().count() != shortcuts.size()) {
      throw new IllegalArgumentException("Duplicate command shortcut");
    }
  }

  /** The opened page, or {@code null} when the root page is active. */
  public ShellPage page() { return page; }
  public ShellPage rootPage() { return rootPage; }
  public ShellPage activePage() { return page != null ? page : rootPage; }
  public Object currentSelection() { return activePage().selected(); }
  public <T> T selected(Class<T> type) {
    Object selection = currentSelection();
    return type.isInstance(selection) ? type.cast(selection) : null;
  }
  /** The command being typed (without the leading slash), or {@code null} outside command mode. */
  public String command() { return command; }
  public int cursor() { return cursor; }
  public int suggestionIndex() {
    return Math.max(0, Math.min(suggestionIndex, suggestions().size() - 1));
  }
  public String status() { return status; }
  public StatusKind statusKind() { return statusKind; }
  public BackgroundNotice backgroundNotice() { return backgroundNotice; }
  public String updateNotice() { return updateNotice; }
  public Confirmation confirmation() { return confirmation; }
  public boolean debugMode() { return debugLogPath != null; }
  public String debugLogPath() { return debugLogPath; }

  /** The async page being loaded, or {@code null} when no opened page is waiting. */
  public Activity loading() {
    return loadingPage != null && page == loadingPage ? loadingActivity : null;
  }

  /**
   * The background work described by the status line, or {@code null}. The status line animates
   * while its message still describes running work: a {@link #showProgress} message, or the
   * activity of the active or root page.
   */
  public Activity statusActivity() {
    for (Activity candidate : new Activity[] {statusActivity, activePage().activity(),
        rootPage.activity()}) {
      if (candidate != null && candidate.label().equals(status)) {
        return candidate;
      }
    }
    return null;
  }
  public boolean quitRequested() { return quit; }

  public List<ShellCommand> suggestions() {
    if (command == null) {
      return List.of();
    }
    String prefix = command.toLowerCase(Locale.ROOT);
    return commands.stream().filter(candidate -> candidate.available().test(this))
        .filter(candidate -> candidate.name().startsWith(prefix)).toList();
  }

  /** Starts command mode on {@code /}, or edits the command being typed. Other input is ignored. */
  public void type(int codePoint) {
    if (command == null && codePoint == '/') {
      command = "";
      cursor = 0;
    } else if (command != null) {
      String inserted = new String(Character.toChars(codePoint));
      command = command.substring(0, cursor) + inserted + command.substring(cursor);
      cursor += inserted.length();
    } else {
      return;
    }
    suggestionIndex = 0;
    status = "";
  }

  public void backspace() {
    if (command == null || cursor == 0) {
      return;
    }
    int start = command.offsetByCodePoints(cursor, -1);
    replaceCommand(command.substring(0, start) + command.substring(cursor), start);
  }

  public void delete() {
    if (command == null || cursor == command.length()) {
      return;
    }
    int end = command.offsetByCodePoints(cursor, 1);
    replaceCommand(command.substring(0, cursor) + command.substring(end), cursor);
  }

  public void moveCursor(int direction) {
    if (command != null && ((direction < 0 && cursor > 0)
        || (direction > 0 && cursor < command.length()))) {
      cursor = command.offsetByCodePoints(cursor, direction < 0 ? -1 : 1);
    }
  }

  public void cursorToStart() { cursor = 0; }

  public void cursorToEnd() {
    if (command != null) {
      cursor = command.length();
    }
  }

  private void replaceCommand(String value, int newCursor) {
    command = value;
    suggestionIndex = 0;
    cursor = newCursor;
    status = "";
  }

  /** Moves the highlighted suggestion while in command mode. */
  public void moveSelection(int direction) {
    int size = suggestions().size();
    if (command != null && size > 0) {
      suggestionIndex = Math.max(0, Math.min(size - 1, suggestionIndex() + direction));
    }
  }

  public void complete() {
    List<ShellCommand> suggestions = suggestions();
    if (!suggestions.isEmpty()) {
      command = suggestions.get(Math.min(suggestionIndex, suggestions.size() - 1)).name();
      cursor = command.length();
      suggestionIndex = 0;
      status = "";
    } else if (command != null) {
      status = "No suggestions.";
    }
  }

  public void confirm() {
    if (command == null) {
      return;
    }
    String name = command.toLowerCase(Locale.ROOT);
    ShellCommand exact = commands.stream().filter(candidate -> candidate.name().equals(name))
        .findFirst().orElse(null);
    List<ShellCommand> suggestions = suggestions();
    ShellCommand chosen = exact != null ? exact
        : suggestions.isEmpty() ? null
        : suggestions.get(Math.min(suggestionIndex, suggestions.size() - 1));
    if (chosen == null) {
      status = "Unknown command: /" + command;
    } else {
      run(chosen);
    }
  }

  /** Commands with a global {@code Ctrl+<letter>} shortcut, in registration order. */
  public List<ShellCommand> shortcutCommands() {
    return commands.stream().filter(ShellCommand::hasShortcut).toList();
  }

  /**
   * Runs the command bound to {@code Ctrl+<key>} from any page, closing the command view first.
   * Returns {@code false} when no command uses that shortcut.
   */
  public boolean runShortcut(char key) {
    char normalized = Character.toLowerCase(key);
    ShellCommand chosen = commands.stream().filter(ShellCommand::hasShortcut)
        .filter(candidate -> candidate.shortcut() == normalized).findFirst().orElse(null);
    if (chosen == null) {
      return false;
    }
    confirmation = null;
    command = null;
    cursor = 0;
    suggestionIndex = 0;
    run(chosen);
    return true;
  }

  private void run(ShellCommand chosen) {
    if (!chosen.available().test(this)) {
      showStatus("Command unavailable: /" + chosen.name());
      return;
    }
    status = "";
    statusKind = StatusKind.INFO;
    command = null;
    cursor = 0;
    try {
      chosen.execute().accept(this);
    } catch (RuntimeException ex) {
      logFailure("Command /" + chosen.name(), ex);
      showStatus("Command failed: /" + chosen.name());
    }
  }

  /** Prompts the user inline to confirm a mutating action before running {@code onConfirm}. */
  public void requestConfirmation(String prompt, Runnable onConfirm) {
    requestConfirmation(prompt, onConfirm, () -> showStatus("Cancelled."));
  }

  /** Prompts inline confirmation with custom handlers for both confirm and cancel. */
  public void requestConfirmation(String prompt, Runnable onConfirm, Runnable onCancel) {
    setConfirmation(new Confirmation(prompt, onConfirm, onCancel));
  }

  /**
   * Prompts inline confirmation for a destructive action. The answer defaults to No: only
   * {@code y} runs {@code onConfirm}; {@code Enter}, {@code Esc}, and {@code n} cancel.
   */
  public void requestDangerousConfirmation(String prompt, Runnable onConfirm) {
    setConfirmation(new Confirmation(prompt, onConfirm, () -> showStatus("Cancelled."), true));
  }

  private void setConfirmation(Confirmation next) {
    confirmation = next;
    command = null;
    cursor = 0;
    status = "";
    statusKind = StatusKind.INFO;
    statusActivity = null;
  }

  /** Runs and clears the pending inline confirmation, if any. */
  public void acceptConfirmation() {
    if (confirmation == null) {
      return;
    }
    Confirmation pending = confirmation;
    confirmation = null;
    try {
      pending.onConfirm().run();
    } catch (RuntimeException ex) {
      logFailure("Confirmed action", ex);
      showError("Action failed.");
    }
  }

  /** Cancels the pending inline confirmation, if any. */
  public void cancelConfirmation() {
    if (confirmation != null) {
      Confirmation pending = confirmation;
      confirmation = null;
      pending.onCancel().run();
    }
  }

  public void showStatus(String message) {
    status = Objects.requireNonNull(message);
    statusKind = StatusKind.INFO;
    statusActivity = null;
  }

  public void showSuccess(String message) {
    status = "\u2713 " + Objects.requireNonNull(message);
    statusKind = StatusKind.SUCCESS;
    statusActivity = null;
  }

  public void showError(String message) {
    status = "\u2717 " + Objects.requireNonNull(message);
    statusKind = StatusKind.ERROR;
    statusActivity = null;
  }

  /** Shows a status-line spinner and returns the token identifying this particular message. */
  public Activity showProgress(String message) {
    status = Objects.requireNonNull(message);
    statusKind = StatusKind.INFO;
    statusActivity = Activity.start(message);
    return statusActivity;
  }

  /** Clears the progress message only if it still belongs to the same operation. */
  public void clearProgress(Activity token) {
    if (token != null && statusActivity == token && token.label().equals(status)) {
      showStatus("");
    }
  }

  /** Shows a persistent header notice and repeats it after the UI closes. */
  public void showUpdateAvailable(String message) {
    updateNotice = Objects.requireNonNull(message);
    quitNotices.add(message);
  }

  public void showBackgroundNotice(BackgroundNotice notice) {
    backgroundNotice = Objects.requireNonNull(notice);
  }

  public void openPage(ShellPage next) {
    Objects.requireNonNull(next);
    confirmation = null;
    if (page != null && page != loadingPage) {
      page.onLeave(this);
      previousPages.push(page);
    }
    clearLoading();
    page = next;
  }

  /**
   * Returns to the previous page, asking for inline confirmation first if the active page reports
   * unapplied work via {@link ShellPage#confirmDiscardPrompt()}. Leaving a loading page cancels it;
   * its result is dropped.
   */
  public void back() {
    if (page != null && page != loadingPage) {
      String discardPrompt = page.confirmDiscardPrompt();
      if (discardPrompt != null && !discardPrompt.isBlank()) {
        requestConfirmation(discardPrompt, this::backNow);
        return;
      }
    }
    backNow();
  }

  /** Immediately returns to the previous page without prompting to discard changes. */
  public void backNow() {
    Activity cancelled = loading();
    if (cancelled != null) {
      showStatus("Cancelled: " + cancelled.label() + ".");
    } else if (page != null) {
      page.onLeave(this);
    }
    confirmation = null;
    clearLoading();
    page = previousPages.poll();
  }

  public void requestQuit() {
    if (!quit) {
      quit = true;
      command = null;
      cursor = 0;
      confirmation = null;
      activePage().onLeave(this);
      clearLoading();
    }
  }

  /** Registers a cleanup already owned by a page; call the returned release on the render thread. */
  public Runnable deferQuit() {
    pendingCleanup++;
    return new Runnable() {
      private boolean released;

      @Override
      public void run() {
        if (!released) {
          released = true;
          pendingCleanup--;
          finishQuitIfReady();
        }
      }
    };
  }

  /** Runs the terminal quit action once the user has requested exit and cleanups have finished. */
  public void whenQuitReady(Runnable action) {
    if (quit && !quitReady) {
      quitAction = Objects.requireNonNull(action);
      if (pendingCleanup > 0 && activePage().activity() == null) {
        showProgress("Finishing background cleanup before exit...");
      }
      finishQuitIfReady();
    }
  }

  private void finishQuitIfReady() {
    if (quitAction != null && pendingCleanup == 0) {
      Runnable ready = quitAction;
      quitAction = null;
      quitReady = true;
      ready.run();
    }
  }

  /** A safe result to print once the terminal UI is no longer drawing. */
  public void addQuitNotice(String notice) {
    quitNotices.add(Objects.requireNonNull(notice));
  }

  public List<String> quitNotices() {
    return List.copyOf(quitNotices);
  }

  /**
   * Opens a loading page, runs {@code work} on the worker, and replaces the loading page with the
   * result on the render thread. The result is discarded if the user navigated away or quit.
   * The view animates the wait using {@link #loading()}.
   */
  public void openAsyncPage(String label, Supplier<? extends ShellPage> work) {
    openAsyncPage(label, work, false);
  }

  /**
   * Opts read-only setup into interrupting its worker when abandoned, rather than just dropping
   * the stale page. Leave this off for existing operations that may already be writing.
   */
  public void openAsyncPage(String label, Supplier<? extends ShellPage> work,
      boolean interruptOnLeave) {
    Objects.requireNonNull(label);
    Objects.requireNonNull(work);
    ShellPage loading = () -> panel(text(" " + label + "..."))
        .title(" Loading ").rounded().borderColor(Color.CYAN).fill();
    openPage(loading);
    loadingPage = loading;
    Activity activity = Activity.start(label);
    loadingActivity = activity;
    FutureTask<ShellPage> task = new FutureTask<>(() -> Objects.requireNonNull(work.get())) {
      @Override
      protected void done() {
        if (isCancelled()) {
          return;
        }
        try {
          applyAsyncPage(loading, activity, get(), null);
        } catch (ExecutionException ex) {
          applyAsyncPage(loading, activity, null, ex.getCause());
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
          applyAsyncPage(loading, activity, null, ex);
        }
      }
    };
    if (interruptOnLeave) {
      cancellableLoad = task;
    }
    try {
      worker.execute(task);
    } catch (RejectedExecutionException ex) {
      logFailure(label, ex);
      clearLoading();
      page = failurePage(label);
    }
  }

  private void applyAsyncPage(ShellPage loading, Activity activity, ShellPage result,
      Throwable error) {
    if (error != null) {
      logFailure(activity.label(), error);
    }
    activity.afterAtLeast(minimumWait, () -> {
      try {
        dispatch.accept(() -> {
          if (page == loading && !quit) {
            clearLoading();
            page = error == null ? result : failurePage(activity.label());
          }
        });
      } catch (RuntimeException ex) {
        logFailure("Render dispatch", ex);
      }
    });
  }

  private void clearLoading() {
    loadingPage = null;
    loadingActivity = null;
    if (cancellableLoad != null) {
      cancellableLoad.cancel(true);
      cancellableLoad = null;
    }
  }

  private static ShellPage failurePage(String label) {
    return () -> panel(column(
        text(" " + label + " failed.").fg(Color.LIGHT_RED).bold(),
        text(" See cf-explorer.log for details (or run with --debug)."),
        text(""),
        text(" Press Esc or /back to return.").dim()))
        .title(" Error ").rounded().borderColor(Color.RED).fill();
  }

  private static void logFailure(String operation, Throwable error) {
    Throwable cause = error instanceof CompletionException && error.getCause() != null
        ? error.getCause() : error;
    LOG.warn("{} failed", operation, cause);
  }

  /** Cancels confirmation, command entry, or returns from the opened page. */
  public void cancel() {
    if (confirmation != null) {
      cancelConfirmation();
      return;
    }
    status = "";
    statusKind = StatusKind.INFO;
    if (command != null) {
      command = null;
      cursor = 0;
    } else if (page != null) {
      if (!page.onEscape(this)) {
        back();
      }
    }
  }
}
