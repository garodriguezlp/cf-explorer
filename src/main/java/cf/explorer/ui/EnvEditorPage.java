package cf.explorer.ui;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.list;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.richText;
import static dev.tamboui.toolkit.Toolkit.text;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.env.EnvDraft;
import cf.explorer.env.EnvDraft.ChangeKind;
import cf.explorer.env.EnvDraft.Entry;
import cf.explorer.env.JsonFormatter;
import cf.explorer.model.Activity;
import cf.explorer.model.ShellPage;
import cf.explorer.model.ShellState;
import dev.tamboui.layout.Rect;
import dev.tamboui.style.Color;
import dev.tamboui.style.Style;
import dev.tamboui.terminal.Frame;
import dev.tamboui.text.Line;
import dev.tamboui.text.Span;
import dev.tamboui.text.Text;
import dev.tamboui.toolkit.element.Element;
import dev.tamboui.toolkit.element.RenderContext;
import dev.tamboui.toolkit.element.Size;
import dev.tamboui.toolkit.element.StyledElement;
import dev.tamboui.toolkit.event.EventResult;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Interactive Cloud Foundry application environment variable editor.
 *
 * <p>Supports live fuzzy/token filtering over variable keys and values, staging new variables
 * ({@code KEY=VALUE} in the full-panel editor), in-place pre-filled value updates, staged
 * deletions, per-step inline confirmations, undo, and atomic batch apply.
 */
public final class EnvEditorPage implements ShellPage {
  private enum PromptMode { NONE, NEW, SET_VALUE }

  /** What the {@code /copy} flow places on the clipboard for the selected variable. */
  enum CopyChoice {
    KEY("Key only"),
    VALUE("Value only"),
    EQUALS("KEY=VALUE"),
    COLON("KEY: VALUE");

    private final String label;

    CopyChoice(String label) {
      this.label = label;
    }

    String label() {
      return label;
    }

    String render(String key, String value) {
      return switch (this) {
        case KEY -> key;
        case VALUE -> value;
        case EQUALS -> key + "=" + value;
        case COLON -> key + ": " + value;
      };
    }
  }

  /** Copies text to the clipboard off the render thread and reports success on it. */
  @FunctionalInterface
  public interface Copier {
    void copy(String text, Consumer<Boolean> onDone);
  }

  private final ApplicationCatalog.App app;
  private final EnvDraft draft;
  private final ShellState defaultShell;
  private final Copier copier;
  private boolean copying;
  private int copyIndex;
  private boolean viewing;
  private int viewScroll;
  private int viewPageSize = 10;
  private int editWidth = 80;
  private int editPageSize = 10;
  private int editScroll;
  private PromptMode promptMode = PromptMode.NONE;
  private ShellState promptShell;
  private String pendingKey = "";
  private String promptInput = "";
  private int promptCursor;
  private String filter = "";
  private int filterCursor;
  private String selectedKey;
  private Activity applyingActivity;

  public EnvEditorPage(ApplicationCatalog.App app, EnvDraft draft) {
    this(app, draft, null);
  }

  public EnvEditorPage(ApplicationCatalog.App app, EnvDraft draft, ShellState defaultShell) {
    this(app, draft, defaultShell, null);
  }

  public EnvEditorPage(
      ApplicationCatalog.App app, EnvDraft draft, ShellState defaultShell, Copier copier) {
    this.copier = copier;
    this.app = Objects.requireNonNull(app);
    this.draft = Objects.requireNonNull(draft);
    this.defaultShell = defaultShell;
    reconcile();
  }

  public ApplicationCatalog.App app() {
    return app;
  }

  public EnvDraft draft() {
    return draft;
  }

  public boolean isApplying() {
    return applyingActivity != null;
  }

  public Activity startApplying(String label) {
    copying = false;
    viewing = false;
    promptMode = PromptMode.NONE;
    promptShell = null;
    applyingActivity = Activity.start(label);
    return applyingActivity;
  }

  public void finishApplying() {
    applyingActivity = null;
  }

  @Override
  public Activity activity() {
    return applyingActivity;
  }

  @Override
  public Entry selected() {
    if (selectedKey == null) {
      return null;
    }
    return draft.entry(selectedKey);
  }

  @Override
  public String inputValue() {
    if (isEditingValue()) {
      return "Editing above \u00b7 Enter stage \u00b7 Esc cancel \u00b7 F2 clear \u00b7 F4 copy";
    }
    return promptMode == PromptMode.NONE ? filter : promptInput;
  }

  @Override
  public int inputCursor() {
    if (isEditingValue()) {
      return -1;
    }
    return promptMode == PromptMode.NONE ? filterCursor : promptCursor;
  }

  @Override
  public String inputTitle() {
    return switch (promptMode) {
      case NONE -> copying ? "Copy" : viewing ? "View" : "Filter";
      case NEW -> "New Variable (KEY=VALUE)";
      case SET_VALUE -> "Edit Value for " + pendingKey;
    };
  }

  @Override
  public boolean capturesSlash() {
    return promptMode != PromptMode.NONE;
  }

  @Override
  public boolean onEscape(ShellState state) {
    if (copying || viewing) {
      copying = false;
      viewing = false;
      return true;
    }
    if (promptMode != PromptMode.NONE) {
      cancelPrompt();
      state.showStatus("Cancelled.");
      return true;
    }
    if (!filter.isEmpty()) {
      filter = "";
      filterCursor = 0;
      reconcile();
      return true;
    }
    return false;
  }

  @Override
  public String confirmDiscardPrompt() {
    if (!draft.hasChanges()) {
      return null;
    }
    int count = draft.changeCount();
    return "Discard " + count + " unapplied env "
        + (count == 1 ? "change" : "changes") + " for " + app.name() + "?";
  }

  /** Starts the {@code /new} full-panel editor, where the text must be {@code KEY=VALUE}. */
  public void beginNew(ShellState state) {
    Objects.requireNonNull(state);
    if (isApplying()) {
      return;
    }
    promptMode = PromptMode.NEW;
    promptShell = state;
    pendingKey = "";
    promptInput = "";
    promptCursor = 0;
    state.showStatus("Type KEY=VALUE, then press Enter (Esc to cancel).");
  }

  /** Starts the {@code /set} prompt flow with the selected variable's value pre-filled. */
  public void beginSet(ShellState state) {
    Objects.requireNonNull(state);
    Entry current = selected();
    if (current == null || isApplying()) {
      return;
    }
    promptMode = PromptMode.SET_VALUE;
    promptShell = state;
    pendingKey = current.key();
    String initial = current.effectiveValue() != null
        ? current.effectiveValue()
        : (current.baselineValue() != null ? current.baselineValue() : "");
    promptInput = initial;
    promptCursor = initial.length();
    state.showStatus("Edit value for " + current.key() + ", then press Enter (Esc to cancel).");
  }

  /** Opens the key / value / KEY=VALUE / KEY: VALUE choice for the selected variable. */
  public void beginCopy(ShellState state) {
    Objects.requireNonNull(state);
    if (selected() == null || isApplying() || copier == null) {
      return;
    }
    cancelPrompt();
    viewing = false;
    copying = true;
    copyIndex = 0;
    state.showStatus("Choose what to copy (Up/Down, Enter or 1-4, Esc to cancel).");
  }

  /** Shows the full, wrapped value of the selected variable. */
  public void beginView(ShellState state) {
    Objects.requireNonNull(state);
    if (selected() == null || isApplying()) {
      return;
    }
    cancelPrompt();
    copying = false;
    viewing = true;
    viewScroll = 0;
    state.showStatus("Viewing full value (Up/Down/PgUp/PgDn to scroll, Esc to close).");
  }

  public boolean isCopying() {
    return copying;
  }

  public boolean isViewing() {
    return viewing;
  }

  private static String fullValue(Entry entry) {
    String value = entry.effectiveValue() != null ? entry.effectiveValue() : entry.baselineValue();
    return value == null ? "" : value;
  }

  private void commitCopy(CopyChoice choice) {
    Entry current = selected();
    ShellState state = defaultShell;
    copying = false;
    if (current == null || state == null || copier == null) {
      return;
    }
    String key = current.key();
    String payload = choice.render(key, fullValue(current));
    state.showProgress("Copying " + choice.label() + " of " + key + "...");
    copier.copy(payload, ok -> {
      if (ok) {
        state.showSuccess("Copied " + choice.label() + " of " + key + " to the clipboard.");
      } else {
        state.showError("Clipboard is unavailable; nothing was copied.");
      }
    });
  }

  private EventResult handleCopyKey(KeyEvent event) {
    CopyChoice[] choices = CopyChoice.values();
    if (event.isKey(KeyCode.UP)) {
      copyIndex = Math.max(0, copyIndex - 1);
    } else if (event.isKey(KeyCode.DOWN)) {
      copyIndex = Math.min(choices.length - 1, copyIndex + 1);
    } else if (event.isKey(KeyCode.ENTER)) {
      commitCopy(choices[copyIndex]);
    } else if (event.isTyping() && !event.hasNonShiftModifier()
        && event.codePoint() >= '1' && event.codePoint() < '1' + choices.length) {
      commitCopy(choices[event.codePoint() - '1']);
    } else {
      return EventResult.UNHANDLED;
    }
    return EventResult.HANDLED;
  }

  private EventResult handleViewKey(KeyEvent event) {
    if (event.isKey(KeyCode.UP)) {
      viewScroll = Math.max(0, viewScroll - 1);
    } else if (event.isKey(KeyCode.DOWN)) {
      viewScroll++;
    } else if (event.isKey(KeyCode.PAGE_UP)) {
      viewScroll = Math.max(0, viewScroll - viewPageSize);
    } else if (event.isKey(KeyCode.PAGE_DOWN)) {
      viewScroll += viewPageSize;
    } else if (event.isKey(KeyCode.HOME)) {
      viewScroll = 0;
    } else if (event.isKey(KeyCode.END)) {
      viewScroll = Integer.MAX_VALUE / 2;
    } else {
      return EventResult.UNHANDLED;
    }
    return EventResult.HANDLED;
  }

  /** Prompts inline confirmation to stage deletion of the selected variable. */
  public void beginDelete(ShellState state) {
    Objects.requireNonNull(state);
    Entry current = selected();
    if (current == null || current.isDeleted() || isApplying()) {
      return;
    }
    cancelPrompt();
    String key = current.key();
    state.requestConfirmation(
        "Stage deletion of " + key + " from " + app.name() + "?",
        () -> {
          draft.stageDelete(key);
          reconcile();
          state.showSuccess("Staged deletion of " + key + ".");
        });
  }

  /** Reverts any staged change on the currently selected variable. */
  public void undoSelected(ShellState state) {
    Objects.requireNonNull(state);
    Entry current = selected();
    if (current == null || !current.isChanged() || isApplying()) {
      return;
    }
    cancelPrompt();
    String key = current.key();
    if (draft.undo(key)) {
      reconcile();
      state.showStatus("Reverted staged change on " + key + ".");
    }
  }

  private boolean isEditingValue() {
    return promptMode == PromptMode.SET_VALUE || promptMode == PromptMode.NEW;
  }

  private void cancelPrompt() {
    editScroll = 0;
    promptMode = PromptMode.NONE;
    promptShell = null;
    pendingKey = "";
    promptInput = "";
    promptCursor = 0;
  }

  @Override
  public EventResult handleKey(KeyEvent event) {
    if (isApplying()) {
      return EventResult.HANDLED;
    }
    if (promptMode != PromptMode.NONE) {
      return handlePromptKey(event);
    }
    if (copying) {
      return handleCopyKey(event);
    }
    if (viewing) {
      return handleViewKey(event);
    }
    return handleFilterAndListKey(event);
  }

  private EventResult handlePromptKey(KeyEvent event) {
    if (isEditingValue()) {
      EventResult moved = handleValueNavigationKey(event);
      if (moved != null) {
        return moved;
      }
    }
    if (event.isKey(KeyCode.ENTER)) {
      submitPrompt();
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.LEFT) && promptCursor > 0) {
      promptCursor = promptInput.offsetByCodePoints(promptCursor, -1);
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.RIGHT) && promptCursor < promptInput.length()) {
      promptCursor = promptInput.offsetByCodePoints(promptCursor, 1);
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.HOME)) {
      promptCursor = 0;
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.END)) {
      promptCursor = promptInput.length();
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.BACKSPACE) && promptCursor > 0) {
      int start = promptInput.offsetByCodePoints(promptCursor, -1);
      promptInput = promptInput.substring(0, start) + promptInput.substring(promptCursor);
      promptCursor = start;
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.DELETE) && promptCursor < promptInput.length()) {
      int end = promptInput.offsetByCodePoints(promptCursor, 1);
      promptInput = promptInput.substring(0, promptCursor) + promptInput.substring(end);
      return EventResult.HANDLED;
    }
    if (event.isTyping() && !event.hasNonShiftModifier()) {
      String ch = new String(Character.toChars(event.codePoint()));
      promptInput = promptInput.substring(0, promptCursor) + ch
          + promptInput.substring(promptCursor);
      promptCursor += ch.length();
      return EventResult.HANDLED;
    }
    return EventResult.HANDLED;
  }

  /** Keys specific to the full-value editor; {@code null} when the key is a plain edit. */
  private EventResult handleValueNavigationKey(KeyEvent event) {
    if (event.isKey(KeyCode.F2)) {
      promptInput = "";
      promptCursor = 0;
    } else if (event.isKey(KeyCode.F3)) {
      promptInput = promptInput.substring(0, promptCursor);
    } else if (event.isKey(KeyCode.F4)) {
      copyEditBuffer();
    } else if (event.isKey(KeyCode.UP) || event.isKey(KeyCode.DOWN)
        || event.isKey(KeyCode.PAGE_UP) || event.isKey(KeyCode.PAGE_DOWN)) {
      int delta = event.isKey(KeyCode.UP) ? -1 : event.isKey(KeyCode.DOWN) ? 1
          : event.isKey(KeyCode.PAGE_UP) ? -editPageSize : editPageSize;
      moveCursorRows(delta);
    } else {
      return null;
    }
    return EventResult.HANDLED;
  }

  /** Copies the text being edited, so it can be edited elsewhere and pasted back after F2. */
  private void copyEditBuffer() {
    ShellState state = promptShell;
    if (state == null || copier == null) {
      return;
    }
    String label = promptMode == PromptMode.NEW ? "the new variable" : pendingKey;
    state.showProgress("Copying value of " + label + "...");
    copier.copy(promptInput, ok -> {
      if (ok) {
        state.showSuccess("Copied the current text of " + label
            + ". Edit it elsewhere, then F2 to clear and paste it back.");
      } else {
        state.showError("Clipboard is unavailable; nothing was copied.");
      }
    });
  }

  private void moveCursorRows(int delta) {
    List<int[]> rows = layoutRows(promptInput, editWidth);
    int current = rowOf(rows, promptCursor);
    int target = Math.max(0, Math.min(rows.size() - 1, current + delta));
    if (target == current) {
      promptCursor = delta < 0 ? 0 : promptInput.length();
      return;
    }
    int column = promptCursor - rows.get(current)[0];
    int[] row = rows.get(target);
    promptCursor = Math.min(row[0] + column, row[1]);
  }

  /** Splits text into visual rows as {@code {start, end}} offsets, honoring newlines. */
  static List<int[]> layoutRows(String value, int width) {
    List<int[]> rows = new ArrayList<>();
    int lineStart = 0;
    while (true) {
      int newline = value.indexOf('\n', lineStart);
      int lineEnd = newline < 0 ? value.length() : newline;
      int start = lineStart;
      do {
        int end = Math.min(lineEnd, start + width);
        rows.add(new int[] {start, end});
        start = end;
      } while (start < lineEnd);
      if (newline < 0) {
        return rows;
      }
      lineStart = newline + 1;
    }
  }

  static int rowOf(List<int[]> rows, int cursor) {
    int found = 0;
    for (int i = 0; i < rows.size(); i++) {
      if (rows.get(i)[0] <= cursor) {
        found = i;
      }
    }
    return found;
  }

  private void submitPrompt() {
    ShellState state = promptShell;
    if (state == null) {
      cancelPrompt();
      return;
    }
    if (promptMode == PromptMode.NEW) {
      EnvDraft.ParsedInput parsed = EnvDraft.parseNewInput(promptInput);
      if (!parsed.hasInlineValue()) {
        state.showError("Use KEY=VALUE: the variable name must be followed by '='.");
        return;
      }
      String validationError = EnvDraft.validateKey(parsed.key());
      if (validationError != null) {
        state.showError(validationError);
        return;
      }
      Entry existing = draft.entry(parsed.key());
      if (existing != null && !existing.isDeleted()) {
        state.showError("Variable '" + parsed.key()
            + "' already exists. Select it and press Enter or /set to update.");
        return;
      }
      String key = parsed.key();
      String value = parsed.value();
      cancelPrompt();
      confirmStageNew(state, key, value);
    } else if (promptMode == PromptMode.SET_VALUE) {
      String key = pendingKey;
      String value = promptInput;
      String validationError = EnvDraft.validateKey(key);
      if (validationError != null) {
        state.showError(validationError);
        return;
      }
      cancelPrompt();
      state.requestConfirmation(
          "Stage update to " + key + " = " + previewInline(value, 36) + " for " + app.name() + "?",
          () -> {
            draft.stageSet(key, value);
            selectedKey = key;
            reconcile();
            Entry updated = draft.entry(key);
            if (updated != null && updated.isChanged()) {
              state.showSuccess("Staged update to " + key + ".");
            } else {
              state.showStatus("Value of " + key + " matches baseline (unchanged).");
            }
          });
    }
  }

  private void confirmStageNew(ShellState state, String key, String value) {
    state.requestConfirmation(
        "Stage new variable " + key + " = " + previewInline(value, 36) + " for " + app.name() + "?",
        () -> {
          draft.stageSet(key, value);
          selectedKey = key;
          reconcile();
          state.showSuccess("Staged new variable " + key + ".");
        });
  }

  private EventResult handleFilterAndListKey(KeyEvent event) {
    if (event.isKey(KeyCode.ENTER) && defaultShell != null && selected() != null) {
      beginSet(defaultShell);
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.UP) || event.isKey(KeyCode.DOWN)) {
      List<Entry> visible = draft.filter(filter);
      if (!visible.isEmpty()) {
        int index = 0;
        for (int i = 0; i < visible.size(); i++) {
          if (visible.get(i).key().equals(selectedKey)) {
            index = i;
            break;
          }
        }
        index = Math.max(0, Math.min(visible.size() - 1,
            index + (event.isKey(KeyCode.UP) ? -1 : 1)));
        selectedKey = visible.get(index).key();
      }
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.LEFT) && filterCursor > 0) {
      filterCursor = filter.offsetByCodePoints(filterCursor, -1);
    } else if (event.isKey(KeyCode.RIGHT) && filterCursor < filter.length()) {
      filterCursor = filter.offsetByCodePoints(filterCursor, 1);
    } else if (event.isKey(KeyCode.HOME)) {
      filterCursor = 0;
    } else if (event.isKey(KeyCode.END)) {
      filterCursor = filter.length();
    } else if (event.isKey(KeyCode.BACKSPACE) && filterCursor > 0) {
      int start = filter.offsetByCodePoints(filterCursor, -1);
      filter = filter.substring(0, start) + filter.substring(filterCursor);
      filterCursor = start;
    } else if (event.isKey(KeyCode.DELETE) && filterCursor < filter.length()) {
      int end = filter.offsetByCodePoints(filterCursor, 1);
      filter = filter.substring(0, filterCursor) + filter.substring(end);
    } else if (event.isTyping() && !event.hasNonShiftModifier()) {
      String ch = new String(Character.toChars(event.codePoint()));
      filter = filter.substring(0, filterCursor) + ch + filter.substring(filterCursor);
      filterCursor += ch.length();
    } else {
      return EventResult.UNHANDLED;
    }
    reconcile();
    return EventResult.HANDLED;
  }

  private void reconcile() {
    List<Entry> visible = draft.filter(filter);
    if (visible.stream().noneMatch(e -> e.key().equals(selectedKey))) {
      selectedKey = visible.isEmpty() ? null : visible.get(0).key();
    }
  }

  @Override
  public Element render() {
    return new EditorLayout().fill();
  }

  private Element renderEditor(int width, int height) {
    List<Entry> all = draft.entries();
    List<Entry> visible = draft.filter(filter);
    String title = buildTitle(visible.size(), all.size());

    if (isEditingValue()) {
      return renderValueEditor(width, height);
    }
    if ((copying || viewing) && selected() == null) {
      copying = false;
      viewing = false;
    }
    if (viewing) {
      return renderValueView(selected(), width, height);
    }

    if (visible.isEmpty()) {
      Element empty = all.isEmpty()
          ? column(
              text(" No environment variables set on " + app.name() + "."),
              text(" Run /new (Ctrl+N) to stage a new variable, or press Esc to go back.").dim())
          : column(
              text(" No matching environment variables."),
              text(" Press Esc to clear the filter, or run /new (Ctrl+N) to add one.").dim());
      return panel(empty).title(title).rounded().borderColor(Color.CYAN).fill();
    }

    int selectedIdx = 0;
    for (int i = 0; i < visible.size(); i++) {
      if (visible.get(i).key().equals(selectedKey)) {
        selectedIdx = i;
        break;
      }
    }

    int keyWidth = Math.max(12, Math.min(36,
        visible.stream().mapToInt(e -> e.key().length()).max().orElse(12)));
    int valueMaxWidth = Math.max(12, width - keyWidth - 12);

    Element listPanel = list()
        .data(visible, entry -> richText(renderRow(entry, keyWidth, valueMaxWidth)))
        .title(title)
        .rounded()
        .borderColor(Color.CYAN)
        .highlightSymbol("> ")
        .highlightStyle(Style.create().bg(Color.indexed(236)).bold())
        .selected(selectedIdx)
        .autoScroll()
        .focusable(false)
        .fill();

    if (height < 14) {
      return copying ? renderCopyChoices(visible.get(selectedIdx)) : listPanel;
    }

    Entry current = visible.get(selectedIdx);
    if (copying) {
      return column(listPanel, renderCopyChoices(current)).fill();
    }
    Element detailPanel = renderDetail(current, Math.max(20, width - 16));
    return column(listPanel, detailPanel).fill();
  }

  private Element renderValueEditor(int width, int height) {
    editWidth = Math.max(10, width - 6);
    boolean showHint = height >= 6;
    editPageSize = Math.max(1, height - (showHint ? 3 : 2));
    List<int[]> rows = layoutRows(promptInput, editWidth);
    int cursorRow = rowOf(rows, promptCursor);
    if (cursorRow < editScroll) {
      editScroll = cursorRow;
    } else if (cursorRow >= editScroll + editPageSize) {
      editScroll = cursorRow - editPageSize + 1;
    }
    int end = Math.min(rows.size(), editScroll + editPageSize);
    Style cursorStyle = Style.create().reversed();
    List<Element> lines = new ArrayList<>();
    for (int i = editScroll; i < end; i++) {
      int[] row = rows.get(i);
      String segment = displayChars(promptInput.substring(row[0], row[1]));
      if (i != cursorRow) {
        lines.add(text(" " + segment));
        continue;
      }
      int column = promptCursor - row[0];
      String before = segment.substring(0, column);
      String at = column < segment.length() ? segment.substring(column, column + 1) : " ";
      String after = column < segment.length() ? segment.substring(column + 1) : "";
      lines.add(richText(Text.from(Line.from(
          Span.raw(" " + before), Span.styled(at, cursorStyle), Span.raw(after)))));
    }
    if (showHint) {
      lines.add(text(" F2 clear all  |  F3 delete to end  |  F4 copy  |  Home/End  |  "
          + "Up/Down/PgUp/PgDn  |  Enter stage  |  Esc cancel").dim());
    }
    String subject = promptMode == PromptMode.NEW ? " New variable (KEY=VALUE) "
        : " Edit value of " + pendingKey + " ";
    String title = subject + promptInput.length() + " chars, row " + (cursorRow + 1)
        + "/" + rows.size() + " ";
    return panel(column(lines.toArray(Element[]::new)))
        .title(title)
        .rounded()
        .borderColor(Color.LIGHT_YELLOW)
        .fill();
  }

  private static String displayChars(String segment) {
    return segment.replace('\t', '\u2192');
  }

  private Element renderCopyChoices(Entry entry) {
    CopyChoice[] choices = CopyChoice.values();
    List<Element> lines = new ArrayList<>();
    for (int i = 0; i < choices.length; i++) {
      String label = " " + (i + 1) + ". " + choices[i].label();
      lines.add(i == copyIndex
          ? text("> " + label.substring(1)).bold().fg(Color.LIGHT_YELLOW)
          : text(label));
    }
    lines.add(text(" Up/Down + Enter, or 1-" + choices.length + "  |  Esc cancel").dim());
    return panel(column(lines.toArray(Element[]::new)))
        .title(" Copy " + entry.key() + " ")
        .rounded()
        .borderColor(Color.CYAN)
        .length(lines.size() + 2);
  }

  private Element renderValueView(Entry entry, int width, int height) {
    int textWidth = Math.max(10, width - 4);
    viewPageSize = Math.max(1, height - 2);
    String value = fullValue(entry);
    List<List<Span>> wrapped = new ArrayList<>();
    JsonFormatter.pretty(value).ifPresentOrElse(
        json -> wrapped.addAll(JsonHighlighter.wrap(json, textWidth)),
        () -> wrapValue(value, textWidth).forEach(l -> wrapped.add(List.of(Span.raw(l)))));
    int maxScroll = Math.max(0, wrapped.size() - viewPageSize);
    viewScroll = Math.max(0, Math.min(viewScroll, maxScroll));
    int end = Math.min(wrapped.size(), viewScroll + viewPageSize);
    List<Element> lines = new ArrayList<>();
    for (List<Span> row : wrapped.subList(viewScroll, end)) {
      List<Span> spans = new ArrayList<>(row.size() + 1);
      spans.add(Span.raw(" "));
      spans.addAll(row);
      lines.add(richText(Text.from(Line.from(spans))));
    }
    String title = " Value of " + entry.key() + "  lines " + (viewScroll + 1) + "-" + end
        + "/" + wrapped.size() + "  (Esc to close) ";
    return panel(column(lines.toArray(Element[]::new)))
        .title(title)
        .rounded()
        .borderColor(Color.CYAN)
        .fill();
  }

  static List<String> wrapValue(String value, int width) {
    List<String> out = new ArrayList<>();
    if (value.isEmpty()) {
      out.add("<empty>");
      return out;
    }
    for (String line : value.replace("\r\n", "\n").replace('\r', '\n')
        .replace("\t", "  ").split("\n", -1)) {
      if (line.isEmpty()) {
        out.add("");
      }
      for (int i = 0; i < line.length(); i += width) {
        out.add(line.substring(i, Math.min(line.length(), i + width)));
      }
    }
    return out;
  }

  private String buildTitle(int visibleCount, int totalCount) {
    StringBuilder sb = new StringBuilder(" Env: ")
        .append(app.name())
        .append("  ")
        .append(visibleCount)
        .append('/')
        .append(totalCount);
    if (draft.hasChanges()) {
      sb.append("  [").append(draft.summaryBreakdown()).append(']');
    }
    if (applyingActivity != null) {
      sb.append("  [").append(LoadingView.glyph(applyingActivity)).append(" applying]");
    }
    sb.append(' ');
    return sb.toString();
  }

  private Text renderRow(Entry entry, int keyWidth, int valueMaxWidth) {
    List<Span> spans = new ArrayList<>();
    switch (entry.kind()) {
      case ADDED -> spans.add(Span.styled("+ ", Style.create().fg(Color.LIGHT_GREEN).bold()));
      case UPDATED -> spans.add(Span.styled("~ ", Style.create().fg(Color.LIGHT_YELLOW).bold()));
      case DELETED -> spans.add(Span.styled("- ", Style.create().fg(Color.LIGHT_RED).bold()));
      case UNCHANGED -> spans.add(Span.raw("  "));
    }

    String displayKey = truncate(entry.key(), keyWidth);
    spans.addAll(highlightKeySpans(displayKey, entry.key(), filter));
    int pad = Math.max(0, keyWidth - displayKey.length());
    spans.add(Span.raw(" ".repeat(pad) + " = "));

    if (entry.isDeleted()) {
      spans.add(Span.styled("<deleted>", Style.create().fg(Color.LIGHT_RED)));
    } else {
      String preview = previewInline(entry.effectiveValue(), valueMaxWidth);
      Color valColor = switch (entry.kind()) {
        case ADDED -> Color.LIGHT_GREEN;
        case UPDATED -> Color.LIGHT_YELLOW;
        default -> Color.WHITE;
      };
      spans.addAll(highlightValueSpans(preview, entry.effectiveValue(), filter,
          valueMaxWidth, Style.create().fg(valColor)));
    }
    return Text.from(Line.from(spans));
  }

  private static List<Span> highlightKeySpans(String displayKey, String fullKey, String query) {
    boolean[] matched = EnvDraft.matchedKeyChars(fullKey, query);
    return highlightSpans(displayKey, matched, null);
  }

  private static List<Span> highlightValueSpans(
      String preview, String value, String query, int maxWidth, Style valueStyle) {
    boolean[] matchedPreview = new boolean[preview.length()];
    if (value != null && !value.isEmpty()) {
      boolean[] matchedValue = EnvDraft.matchedKeyChars(value, query);
      String escaped = escapeInline(value);
      int visibleLength = escaped.length() > Math.max(4, maxWidth)
          ? preview.length() - 1 : preview.length();
      int displayIndex = 0;
      for (int i = 0; i < value.length() && displayIndex < visibleLength; i++) {
        char ch = value.charAt(i);
        boolean matched = matchedValue[i];
        if (ch == '\r' && i + 1 < value.length() && value.charAt(i + 1) == '\n') {
          matched |= matchedValue[++i];
        }
        int displayLength = ch == '\r' || ch == '\n' || ch == '\t' ? 2 : 1;
        for (int j = 0; j < displayLength && displayIndex < visibleLength; j++) {
          matchedPreview[displayIndex++] = matched;
        }
      }
    }
    return highlightSpans(preview, matchedPreview, valueStyle);
  }

  private static List<Span> highlightSpans(String display, boolean[] matched, Style baseStyle) {
    List<Span> spans = new ArrayList<>();
    int limit = Math.min(display.length(), matched.length);
    int i = 0;
    while (i < limit) {
      boolean flag = matched[i];
      int start = i;
      while (i < limit && matched[i] == flag) {
        i++;
      }
      String segment = display.substring(start, i);
      spans.add(flag
          ? Span.styled(segment, Style.create().fg(Color.LIGHT_YELLOW).bold())
          : baseStyle == null ? Span.raw(segment) : Span.styled(segment, baseStyle));
    }
    if (limit < display.length()) {
      String remainder = display.substring(limit);
      spans.add(baseStyle == null ? Span.raw(remainder) : Span.styled(remainder, baseStyle));
    }
    return spans;
  }

  private Element renderDetail(Entry entry, int maxValueWidth) {
    String stateLabel = switch (entry.kind()) {
      case UNCHANGED -> "UNCHANGED";
      case ADDED -> "STAGED NEW";
      case UPDATED -> "STAGED UPDATE";
      case DELETED -> "STAGED DELETE";
    };
    Color stateColor = switch (entry.kind()) {
      case UNCHANGED -> Color.GRAY;
      case ADDED -> Color.LIGHT_GREEN;
      case UPDATED -> Color.LIGHT_YELLOW;
      case DELETED -> Color.LIGHT_RED;
    };

    List<Element> lines = new ArrayList<>();
    lines.add(richText(Text.from(Line.from(
        Span.styled(" Key:      " + entry.key(), Style.create().fg(Color.BRIGHT_WHITE).bold()),
        Span.raw("  "),
        Span.styled("[" + stateLabel + "]", Style.create().fg(stateColor).bold())))));

    if (entry.kind() == ChangeKind.UPDATED) {
      lines.add(text(" Current:  " + previewInline(entry.baselineValue(), maxValueWidth))
          .fg(Color.GRAY));
      lines.add(text(" Staged:   " + previewInline(entry.effectiveValue(), maxValueWidth))
          .fg(Color.LIGHT_YELLOW));
    } else if (entry.kind() == ChangeKind.DELETED) {
      lines.add(text(" Current:  " + previewInline(entry.baselineValue(), maxValueWidth))
          .fg(Color.GRAY));
      lines.add(text(" Staged:   <will be removed on /apply>").fg(Color.LIGHT_RED));
    } else {
      Color color = entry.kind() == ChangeKind.ADDED ? Color.LIGHT_GREEN : Color.WHITE;
      lines.add(text(" Value:    " + previewInline(entry.effectiveValue(), maxValueWidth))
          .fg(color));
      String hints = " Enter or /set edit  |  /copy  |  /view  |  /new Ctrl+N  |  /delete"
          + (entry.isChanged() ? "  |  /undo" : "")
          + (draft.hasChanges() ? "  |  /apply Ctrl+Y" : "");
      lines.add(text(hints).dim());
    }

    return panel(column(lines.toArray(Element[]::new)))
        .title(" Selected Variable ")
        .rounded()
        .borderColor(Color.CYAN)
        .length(lines.size() + 2);
  }

  private static String previewInline(String value, int maxWidth) {
    if (value == null || value.isEmpty()) {
      return "<empty>";
    }
    return truncate(escapeInline(value), Math.max(4, maxWidth));
  }

  private static String escapeInline(String value) {
    return value
        .replace("\r\n", "\\n")
        .replace("\n", "\\n")
        .replace("\r", "\\r")
        .replace("\t", "\\t");
  }

  private static String truncate(String text, int maxWidth) {
    if (text.length() <= maxWidth) {
      return text;
    }
    return text.substring(0, Math.max(1, maxWidth - 1)) + "\u2026";
  }

  private final class EditorLayout extends StyledElement<EditorLayout> {
    @Override
    public Size preferredSize(int width, int height, RenderContext context) {
      return Size.UNKNOWN;
    }

    @Override
    protected void renderContent(Frame frame, Rect area, RenderContext context) {
      context.renderChild(renderEditor(area.width(), area.height()), frame, area);
    }
  }
}
