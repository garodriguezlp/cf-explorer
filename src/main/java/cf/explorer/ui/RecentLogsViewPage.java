package cf.explorer.ui;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.richText;
import static dev.tamboui.toolkit.Toolkit.text;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.logs.LogWindow;
import cf.explorer.logs.RecentLogsFilter.FilteredLogs;
import cf.explorer.model.ShellPage;
import cf.explorer.model.ShellState;
import dev.tamboui.layout.Rect;
import dev.tamboui.style.Color;
import dev.tamboui.style.Overflow;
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
import java.util.regex.Pattern;

/** Scrollable in-TUI viewport for bounded recent application logs, notices, and navigation hints. */
public final class RecentLogsViewPage implements ShellPage {
  private static final int DEFAULT_VIEWPORT_HEIGHT = 16;
  private static final int HORIZONTAL_STEP = 8;
  private static final Pattern NON_INLINE = Pattern.compile("\\p{Cc}|\\p{Zl}|\\p{Zp}");

  private final ApplicationCatalog.App app;
  private final String profile;
  private final LogWindow window;
  private final FilteredLogs filtered;
  private final String errorMessage;
  private final ShellState shell;
  private final int maxLineLength;

  private boolean pinnedToBottom = true;
  private int scrollOffset;
  private int horizontalOffset;
  private int lastViewportHeight = DEFAULT_VIEWPORT_HEIGHT;

  public RecentLogsViewPage(
      ApplicationCatalog.App app,
      String profile,
      FilteredLogs filtered) {
    this(app, profile, Objects.requireNonNull(filtered, "filtered").window(), filtered, null, null);
  }

  private RecentLogsViewPage(
      ApplicationCatalog.App app,
      String profile,
      LogWindow window,
      FilteredLogs filtered,
      String errorMessage,
      ShellState shell) {
    this.app = Objects.requireNonNull(app, "app");
    this.profile = profile == null || profile.isBlank() ? "default" : profile;
    this.window = Objects.requireNonNull(window, "window");
    this.filtered = filtered;
    this.errorMessage = errorMessage;
    this.shell = shell;
    this.maxLineLength = filtered == null ? 0
        : filtered.lines().stream().mapToInt(String::length).max().orElse(0);
  }

  /** Creates a safe error page when loading recent logs fails. */
  public static RecentLogsViewPage error(
      ApplicationCatalog.App app,
      String profile,
      LogWindow window,
      String safeDescription,
      ShellState shell) {
    return new RecentLogsViewPage(
        app,
        profile,
        window,
        null,
        Objects.requireNonNull(safeDescription, "safeDescription"),
        shell);
  }

  public FilteredLogs filtered() {
    return filtered;
  }

  public int scrollOffset() {
    return currentScrollOffset(lastViewportHeight);
  }

  public int horizontalOffset() {
    return horizontalOffset;
  }

  @Override
  public EventResult handleKey(KeyEvent event) {
    if (errorMessage != null) {
      if (event.isKey(KeyCode.ENTER) && shell != null) {
        shell.backNow();
        return EventResult.HANDLED;
      }
      return EventResult.UNHANDLED;
    }
    if (filtered == null || filtered.isEmpty()) {
      return EventResult.UNHANDLED;
    }

    int pageStep = Math.max(1, lastViewportHeight - 1);
    if (event.isKey(KeyCode.UP) || isPlainChar(event, 'k')) {
      scrollBy(-1);
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.DOWN) || isPlainChar(event, 'j')) {
      scrollBy(1);
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.PAGE_UP) || isPlainChar(event, 'b')) {
      scrollBy(-pageStep);
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.PAGE_DOWN) || isPlainChar(event, ' ')) {
      scrollBy(pageStep);
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.HOME) || isPlainChar(event, 'g')) {
      pinnedToBottom = false;
      scrollOffset = 0;
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.END) || isPlainChar(event, 'G')) {
      pinnedToBottom = true;
      scrollOffset = maxScrollOffset(lastViewportHeight);
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.LEFT)) {
      horizontalOffset = Math.max(0, horizontalOffset - HORIZONTAL_STEP);
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.RIGHT)) {
      int maxPan = Math.max(0, maxLineLength - 20);
      horizontalOffset = Math.min(maxPan, horizontalOffset + HORIZONTAL_STEP);
      return EventResult.HANDLED;
    }
    if (isPlainChar(event, '0')) {
      horizontalOffset = 0;
      return EventResult.HANDLED;
    }
    return EventResult.UNHANDLED;
  }

  private void scrollBy(int delta) {
    int current = currentScrollOffset(lastViewportHeight);
    int max = maxScrollOffset(lastViewportHeight);
    int next = Math.max(0, Math.min(max, current + delta));
    scrollOffset = next;
    pinnedToBottom = next >= max;
  }

  private int maxScrollOffset(int viewportHeight) {
    if (filtered == null) {
      return 0;
    }
    return Math.max(0, filtered.lines().size() - Math.max(1, viewportHeight));
  }

  private int currentScrollOffset(int viewportHeight) {
    int max = maxScrollOffset(viewportHeight);
    if (pinnedToBottom) {
      return max;
    }
    return Math.max(0, Math.min(max, scrollOffset));
  }

  private static boolean isPlainChar(KeyEvent event, char expected) {
    return event.isTyping() && !event.hasNonShiftModifier() && event.codePoint() == expected;
  }

  @Override
  public Element render() {
    return new ViewportLayout().fill();
  }

  private Element renderViewport(int width, int height) {
    String headerText = " App: " + sanitize(app.name())
        + "   |   Org: " + sanitize(app.orgName())
        + "   |   Space: " + sanitize(app.spaceName())
        + "   |   Profile: " + sanitize(profile)
        + "   |   Window: " + window.label();

    if (errorMessage != null) {
      return panel(column(
          text(headerText).bold(),
          text(""),
          text(" Failed to load recent logs: " + sanitize(errorMessage))
              .fg(Color.LIGHT_RED).bold(),
          text(""),
          text(" For older logs or foundation-wide history, use Splunk or the CF web app (/open).")
              .dim(),
          text(" Press Enter, Esc, or /back to return.").dim()))
          .title(" Recent Logs Error ")
          .rounded()
          .borderColor(Color.RED)
          .fill();
    }

    List<Element> sections = new ArrayList<>();
    sections.add(text(headerText).bold().length(1));

    int chromeRows = 2; // header + footer hint
    if (filtered.bufferTruncationNotice() != null) {
      sections.add(text(" ! " + sanitize(filtered.bufferTruncationNotice()))
          .fg(Color.LIGHT_YELLOW).overflow(Overflow.WRAP_CHARACTER).length(1));
      chromeRows++;
    }
    if (filtered.lineCapNotice() != null) {
      sections.add(text(" ! " + sanitize(filtered.lineCapNotice()))
          .fg(Color.LIGHT_YELLOW).overflow(Overflow.WRAP_CHARACTER).length(1));
      chromeRows++;
    }

    if (filtered.isEmpty()) {
      Element emptyPanel = panel(column(
          text(" " + filtered.emptyMessage()).fg(Color.LIGHT_YELLOW).bold(),
          text(""),
          text(" Press Esc or /back to select a wider window.").dim()))
          .title(" Recent Logs — " + window.label() + " (0 lines) ")
          .rounded()
          .borderColor(Color.CYAN)
          .fill();
      sections.add(emptyPanel);
      sections.add(footerHint(width));
      return column(sections.toArray(Element[]::new)).fill();
    }

    int panelHeight = Math.max(3, height - chromeRows);
    int viewportRows = Math.max(1, panelHeight - 2);
    lastViewportHeight = viewportRows;
    int top = currentScrollOffset(viewportRows);
    scrollOffset = top;

    List<String> allLines = filtered.lines();
    int endExclusive = Math.min(allLines.size(), top + viewportRows);
    int innerWidth = Math.max(8, width - 3);

    List<Element> visibleElements = new ArrayList<>(endExclusive - top);
    for (int i = top; i < endExclusive; i++) {
      visibleElements.add(richText(styleLogLine(allLines.get(i), horizontalOffset, innerWidth)));
    }

    String panLabel = horizontalOffset > 0 ? ", col +" + horizontalOffset : "";
    String title = " Recent Logs — " + window.label()
        + " (lines " + (top + 1) + "-" + endExclusive + " of " + allLines.size() + panLabel + ") ";

    sections.add(panel(column(visibleElements.toArray(Element[]::new)))
        .title(title)
        .rounded()
        .borderColor(Color.CYAN)
        .fill());
    sections.add(footerHint(width));
    return column(sections.toArray(Element[]::new)).fill();
  }

  private static Element footerHint(int width) {
    String hint = width < 105
        ? " Up/Down/PgUp/PgDn scroll  |  Beyond buffer: use Splunk or the CF web app"
        : " Up/Down/PgUp/PgDn/Home/End scroll  |  Left/Right pan  |  "
            + "For logs beyond the buffer, use Splunk or the CF web app";
    return text(hint).fg(Color.GRAY).length(1);
  }

  private static Text styleLogLine(String rawLine, int panOffset, int maxWidth) {
    String visible = sliceLine(rawLine, panOffset, maxWidth);
    if (visible.isEmpty()) {
      return Text.from(Line.from(Span.raw(" ")));
    }
    if (panOffset > 0) {
      return Text.from(Line.from(Span.raw(" "), Span.styled(visible, Style.create().fg(Color.WHITE))));
    }

    int firstSpace = visible.indexOf(' ');
    int openBracket = firstSpace >= 0 ? visible.indexOf('[', firstSpace) : -1;
    int closeBracket = openBracket >= 0 ? visible.indexOf(']', openBracket) : -1;
    if (firstSpace > 18 && openBracket == firstSpace + 1 && closeBracket > openBracket) {
      String ts = visible.substring(0, firstSpace);
      String rest = visible.substring(firstSpace);
      List<Span> spans = new ArrayList<>();
      spans.add(Span.raw(" "));
      spans.add(Span.styled(ts, Style.create().fg(Color.GRAY)));
      int afterBracket = closeBracket - firstSpace + 1;
      String bracketPart = rest.substring(0, afterBracket);
      spans.add(Span.styled(bracketPart, Style.create().fg(Color.LIGHT_CYAN)));
      String afterSource = rest.substring(afterBracket);
      if (afterSource.startsWith(" ERR")) {
        spans.add(Span.styled(" ERR", Style.create().fg(Color.LIGHT_RED).bold()));
        spans.add(Span.styled(afterSource.substring(4), Style.create().fg(Color.WHITE)));
      } else if (afterSource.startsWith(" OUT")) {
        spans.add(Span.styled(" OUT", Style.create().fg(Color.LIGHT_GREEN)));
        spans.add(Span.styled(afterSource.substring(4), Style.create().fg(Color.WHITE)));
      } else {
        spans.add(Span.styled(afterSource, Style.create().fg(Color.WHITE)));
      }
      return Text.from(Line.from(spans));
    }
    return Text.from(Line.from(Span.raw(" "), Span.styled(visible, Style.create().fg(Color.WHITE))));
  }

  private static String sliceLine(String line, int panOffset, int maxWidth) {
    if (panOffset >= line.length()) {
      return "";
    }
    String shifted = panOffset == 0 ? line : line.substring(panOffset);
    if (shifted.length() <= maxWidth) {
      return shifted;
    }
    if (maxWidth <= 1) {
      return "\u2026";
    }
    return shifted.substring(0, maxWidth - 1) + "\u2026";
  }

  private static String sanitize(String value) {
    return NON_INLINE.matcher(value).replaceAll(" ");
  }

  private final class ViewportLayout extends StyledElement<ViewportLayout> {
    @Override
    public Size preferredSize(int width, int height, RenderContext context) {
      return Size.UNKNOWN;
    }

    @Override
    protected void renderContent(Frame frame, Rect area, RenderContext context) {
      context.renderChild(renderViewport(area.width(), area.height()), frame, area);
    }
  }
}
