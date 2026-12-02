package cf.explorer.logs;

import cf.explorer.config.ExplorerConfig;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Client-side parser, multi-line attacher, UTC time-window filter, line capper, and local-timezone
 * plain-text formatter for Cloud Foundry logs.
 */
public final class RecentLogsFilter {
  /** Configurable safety cap on lines written for a recent-log download after window filtering. */
  public static final int DEFAULT_MAX_LINES = ExplorerConfig.DEFAULT_LOG_MAX_LINES;

  private static final long NANOS_PER_SECOND = 1_000_000_000L;
  private static final Pattern ANSI_CSI = Pattern.compile("\u001B\\[[0-9;?]*[ -/]*[@-~]");
  private static final Pattern CONTROL_CHARS = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}]");
  private static final Pattern LEADING_RFC3339 = Pattern.compile(
      "^[ \\t]*(\\d{4}-\\d{2}-\\d{2}[Tt]\\d{2}:\\d{2}:\\d{2}(?:\\.\\d{1,9})?"
          + "(?:[Zz]|[+-]\\d{2}:\\d{2}))(?:[ \\t]+(.*))?$");

  private static final DateTimeFormatter RFC3339_PARSER = new DateTimeFormatterBuilder()
      .parseCaseInsensitive()
      .appendValue(ChronoField.YEAR, 4)
      .appendLiteral('-')
      .appendValue(ChronoField.MONTH_OF_YEAR, 2)
      .appendLiteral('-')
      .appendValue(ChronoField.DAY_OF_MONTH, 2)
      .appendLiteral('T')
      .appendValue(ChronoField.HOUR_OF_DAY, 2)
      .appendLiteral(':')
      .appendValue(ChronoField.MINUTE_OF_HOUR, 2)
      .appendLiteral(':')
      .appendValue(ChronoField.SECOND_OF_MINUTE, 2)
      .optionalStart()
      .appendFraction(ChronoField.NANO_OF_SECOND, 1, 9, true)
      .optionalEnd()
      .appendOffset("+HH:MM", "Z")
      .toFormatter(Locale.ROOT)
      .withResolverStyle(ResolverStyle.STRICT);

  private static final DateTimeFormatter LOCAL_DISPLAY_TIMESTAMP =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.ROOT);
  private static final DateTimeFormatter LOCAL_BUFFER_START_TIME =
      DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);

  private RecentLogsFilter() {}

  /** One timestamped log entry together with any untimestamped continuation lines. */
  public record LogEntry(Instant timestamp, String headerAndFirstLine,
      List<String> continuationLines) {
    public LogEntry {
      Objects.requireNonNull(timestamp, "timestamp");
      Objects.requireNonNull(headerAndFirstLine, "headerAndFirstLine");
      continuationLines = continuationLines == null ? List.of() : List.copyOf(continuationLines);
    }
  }

  /** Parsed leading RFC3339 timestamp (converted to UTC) and the remainder of that line. */
  public record ParsedTimestampLine(Instant timestamp, String remainder) {
    public ParsedTimestampLine {
      Objects.requireNonNull(timestamp, "timestamp");
      Objects.requireNonNull(remainder, "remainder");
    }
  }

  /** Filtered, capped, and plain-text formatted recent log result. */
  public record FilteredLogs(
      LogWindow window,
      List<String> lines,
      int totalMatchingLines,
      boolean lineCapTruncated,
      int omittedLineCount,
      Instant oldestBufferedTimestamp,
      Instant requestedCutoff,
      String bufferTruncationNotice,
      String lineCapNotice) {
    public FilteredLogs {
      Objects.requireNonNull(window, "window");
      lines = List.copyOf(Objects.requireNonNull(lines, "lines"));
    }

    public boolean isEmpty() {
      return lines.isEmpty();
    }

    public String emptyMessage() {
      return window.emptyMessage();
    }
  }

  /**
   * Parses a leading RFC3339 timestamp from a single log line, converting any offset to a UTC
   * {@link Instant}. Returns empty when the line does not start with a valid RFC3339 timestamp.
   */
  public static Optional<ParsedTimestampLine> parseTimestampedLine(String rawLine) {
    if (rawLine == null) {
      return Optional.empty();
    }
    String clean = stripAnsi(rawLine);
    Matcher matcher = LEADING_RFC3339.matcher(clean);
    if (!matcher.matches()) {
      return Optional.empty();
    }
    String token = matcher.group(1);
    String remainder = matcher.group(2) == null ? "" : matcher.group(2);
    try {
      Instant instant = OffsetDateTime.parse(token, RFC3339_PARSER).toInstant();
      return Optional.of(new ParsedTimestampLine(instant, sanitizeInline(remainder)));
    } catch (DateTimeParseException ex) {
      return Optional.empty();
    }
  }

  /**
   * Parses raw {@code cf logs --recent}-style text into timestamped entries, attaching lines with
   * no leading RFC3339 timestamp (such as multi-line stack traces) to the preceding entry.
   */
  public static List<LogEntry> parseText(String rawText) {
    if (rawText == null || rawText.isEmpty()) {
      return List.of();
    }
    return parseLines(rawText.lines().toList());
  }

  /**
   * Parses raw log lines into timestamped entries, attaching untimestamped continuation lines to
   * the preceding timestamped entry without dropping them. Lines preceding the first timestamped
   * entry (such as CLI status headers) are ignored.
   */
  public static List<LogEntry> parseLines(List<String> rawLines) {
    Objects.requireNonNull(rawLines, "rawLines");
    List<EntryBuilder> builders = new ArrayList<>();
    EntryBuilder current = null;
    for (String rawLine : rawLines) {
      Optional<ParsedTimestampLine> parsed = parseTimestampedLine(rawLine);
      if (parsed.isPresent()) {
        current = new EntryBuilder(parsed.get().timestamp(), parsed.get().remainder());
        builders.add(current);
      } else if (current != null) {
        current.continuations.add(sanitizeInline(stripAnsi(rawLine == null ? "" : rawLine)));
      }
    }
    List<LogEntry> entries = new ArrayList<>(builders.size());
    for (EntryBuilder builder : builders) {
      entries.add(builder.build());
    }
    return List.copyOf(entries);
  }

  /** Converts Log Cache envelopes into timestamped entries while preserving multi-line payloads. */
  public static List<LogEntry> fromEnvelopes(List<LogCache.Envelope> envelopes) {
    Objects.requireNonNull(envelopes, "envelopes");
    List<LogEntry> entries = new ArrayList<>(envelopes.size());
    for (LogCache.Envelope envelope : envelopes) {
      entries.add(fromEnvelope(envelope));
    }
    return List.copyOf(entries);
  }

  /** Converts a single Log Cache envelope into a {@link LogEntry} with multi-line continuations. */
  public static LogEntry fromEnvelope(LogCache.Envelope envelope) {
    Objects.requireNonNull(envelope, "envelope");
    Instant timestamp = Instant.ofEpochSecond(
        Math.floorDiv(envelope.timestamp(), NANOS_PER_SECOND),
        Math.floorMod(envelope.timestamp(), NANOS_PER_SECOND));
    String prefix = formatSourcePrefix(envelope);
    String message = envelope.message();
    if (message == null || message.isEmpty()) {
      return new LogEntry(timestamp, prefix, List.of());
    }
    List<String> messageLines = message.lines().toList();
    if (messageLines.isEmpty()) {
      return new LogEntry(timestamp, prefix, List.of());
    }
    String first = sanitizeInline(stripAnsi(messageLines.get(0)));
    String headerAndFirst = first.isEmpty() ? prefix : prefix + " " + first;
    if (messageLines.size() == 1) {
      return new LogEntry(timestamp, headerAndFirst, List.of());
    }
    List<String> continuations = new ArrayList<>(messageLines.size() - 1);
    for (int i = 1; i < messageLines.size(); i++) {
      continuations.add(sanitizeInline(stripAnsi(messageLines.get(i))));
    }
    return new LogEntry(timestamp, headerAndFirst, continuations);
  }

  /** Formats one {@link LogCache.Envelope} as plain-text lines in {@code displayZone}. */
  public static List<String> formatEnvelopeLines(LogCache.Envelope envelope, ZoneId displayZone) {
    return formatEntryLines(fromEnvelope(envelope), displayZone);
  }

  /** Formats one {@link LogEntry} (timestamped first line + continuations) in {@code displayZone}. */
  public static List<String> formatEntryLines(LogEntry entry, ZoneId displayZone) {
    Objects.requireNonNull(entry, "entry");
    Objects.requireNonNull(displayZone, "displayZone");
    String ts = LOCAL_DISPLAY_TIMESTAMP.withZone(displayZone).format(entry.timestamp());
    String first = entry.headerAndFirstLine().isEmpty()
        ? ts
        : ts + " " + entry.headerAndFirstLine();
    if (entry.continuationLines().isEmpty()) {
      return List.of(first);
    }
    List<String> out = new ArrayList<>(1 + entry.continuationLines().size());
    out.add(first);
    out.addAll(entry.continuationLines());
    return List.copyOf(out);
  }

  /**
   * Builds the truncation notice when {@code oldestBufferedUtc} is newer than the window cutoff,
   * formatting the buffer start time in {@code displayZone}. Returns {@code null} otherwise.
   */
  public static String formatBufferTruncationNotice(
      LogWindow window, Instant nowUtc, Instant oldestBufferedUtc, ZoneId displayZone) {
    Objects.requireNonNull(window, "window");
    Objects.requireNonNull(nowUtc, "nowUtc");
    Objects.requireNonNull(displayZone, "displayZone");
    Instant cutoffUtc = window.cutoff(nowUtc).orElse(null);
    if (cutoffUtc == null || oldestBufferedUtc == null || !oldestBufferedUtc.isAfter(cutoffUtc)) {
      return null;
    }
    String localStart = LOCAL_BUFFER_START_TIME.withZone(displayZone).format(oldestBufferedUtc);
    return "Buffer starts at " + localStart
        + ", which is later than the requested window. For older logs use Splunk or the CF web app.";
  }

  /** Builds the safety-cap notice when {@code totalMatchingLines > maxLines}. */
  public static String formatLineCapNotice(int keptLines, int totalMatchingLines, int maxLines) {
    int omitted = Math.max(0, totalMatchingLines - keptLines);
    return String.format(Locale.ROOT,
        "Capped at the last %,d of %,d matching lines (%,d older lines omitted by the %,d-line safety cap).",
        keptLines, totalMatchingLines, omitted, maxLines);
  }

  /** Convenience pipeline that parses raw text and applies window filtering and the default cap. */
  public static FilteredLogs filterText(
      String rawText, LogWindow window, Instant nowUtc, ZoneId displayZone) {
    return filterText(rawText, window, nowUtc, displayZone, DEFAULT_MAX_LINES);
  }

  /** Convenience pipeline that parses raw text and applies window filtering and {@code maxLines}. */
  public static FilteredLogs filterText(
      String rawText, LogWindow window, Instant nowUtc, ZoneId displayZone, int maxLines) {
    return filter(parseText(rawText), window, nowUtc, displayZone, maxLines);
  }

  /** Filters entries by UTC window, formats timestamps in {@code displayZone}, and caps lines. */
  public static FilteredLogs filter(
      List<LogEntry> entries, LogWindow window, Instant nowUtc, ZoneId displayZone, int maxLines) {
    Objects.requireNonNull(entries, "entries");
    Objects.requireNonNull(window, "window");
    Objects.requireNonNull(nowUtc, "nowUtc");
    Objects.requireNonNull(displayZone, "displayZone");
    if (maxLines < 1) {
      throw new IllegalArgumentException("maxLines must be >= 1");
    }

    Instant oldestBuffered = null;
    for (LogEntry entry : entries) {
      if (oldestBuffered == null || entry.timestamp().isBefore(oldestBuffered)) {
        oldestBuffered = entry.timestamp();
      }
    }

    Instant cutoffUtc = window.cutoff(nowUtc).orElse(null);
    List<String> expanded = new ArrayList<>();
    for (LogEntry entry : entries) {
      if (cutoffUtc == null || !entry.timestamp().isBefore(cutoffUtc)) {
        expanded.addAll(formatEntryLines(entry, displayZone));
      }
    }

    int totalMatchingLines = expanded.size();
    boolean capped = totalMatchingLines > maxLines;
    List<String> keptLines = capped
        ? List.copyOf(expanded.subList(totalMatchingLines - maxLines, totalMatchingLines))
        : List.copyOf(expanded);
    int omitted = capped ? totalMatchingLines - maxLines : 0;

    String bufferTruncationNotice =
        formatBufferTruncationNotice(window, nowUtc, oldestBuffered, displayZone);
    String lineCapNotice = capped
        ? formatLineCapNotice(keptLines.size(), totalMatchingLines, maxLines)
        : null;

    return new FilteredLogs(
        window,
        keptLines,
        totalMatchingLines,
        capped,
        omitted,
        oldestBuffered,
        cutoffUtc,
        bufferTruncationNotice,
        lineCapNotice);
  }

  private static String formatSourcePrefix(LogCache.Envelope envelope) {
    String rawSourceType = envelope.tags().get("source_type");
    String base = rawSourceType == null || rawSourceType.isBlank()
        ? "APP"
        : sanitizeInline(stripAnsi(rawSourceType.strip()));
    String instance = envelope.instanceId() == null
        ? ""
        : sanitizeInline(stripAnsi(envelope.instanceId().strip()));
    String sourceTag = !instance.isEmpty() && !base.endsWith("/" + instance)
        ? base + "/" + instance
        : base;
    return "[" + sourceTag + "] " + sanitizeInline(stripAnsi(envelope.type()));
  }

  private static String stripAnsi(String input) {
    return ANSI_CSI.matcher(input).replaceAll("");
  }

  static String sanitizeInline(String input) {
    String expandedTabs = input.replace("\t", "    ");
    return CONTROL_CHARS.matcher(expandedTabs).replaceAll(" ");
  }

  private static final class EntryBuilder {
    private final Instant timestamp;
    private final String headerAndFirstLine;
    private final List<String> continuations = new ArrayList<>();

    private EntryBuilder(Instant timestamp, String headerAndFirstLine) {
      this.timestamp = timestamp;
      this.headerAndFirstLine = headerAndFirstLine;
    }

    private LogEntry build() {
      return new LogEntry(timestamp, headerAndFirstLine, continuations);
    }
  }
}
