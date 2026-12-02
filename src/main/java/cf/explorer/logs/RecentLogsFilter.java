package cf.explorer.logs;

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
 * formatter for recent Cloud Foundry logs.
 */
public final class RecentLogsFilter {
  /** Configurable safety cap on rendered lines after time-window filtering. */
  public static final int DEFAULT_MAX_LINES = 2_000;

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

  /** Filtered, capped, and display-formatted recent log result. */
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
    return filter(entries, window, nowUtc, displayZone, maxLines, null, false);
  }

  /**
   * Filters entries by UTC window, formats timestamps in {@code displayZone}, checks buffer-start
   * truncation against {@code knownOldestBufferedUtc} (or the earliest entry), and caps output to
   * the last {@code maxLines} lines.
   */
  public static FilteredLogs filter(
      List<LogEntry> entries,
      LogWindow window,
      Instant nowUtc,
      ZoneId displayZone,
      int maxLines,
      Instant knownOldestBufferedUtc,
      boolean upstreamCapped) {
    Objects.requireNonNull(entries, "entries");
    Objects.requireNonNull(window, "window");
    Objects.requireNonNull(nowUtc, "nowUtc");
    Objects.requireNonNull(displayZone, "displayZone");
    if (maxLines < 1) {
      throw new IllegalArgumentException("maxLines must be >= 1");
    }

    Instant oldestBuffered = knownOldestBufferedUtc;
    for (LogEntry entry : entries) {
      if (oldestBuffered == null || entry.timestamp().isBefore(oldestBuffered)) {
        oldestBuffered = entry.timestamp();
      }
    }

    Instant cutoffUtc = window.cutoff(nowUtc).orElse(null);
    DateTimeFormatter tsFormatter = LOCAL_DISPLAY_TIMESTAMP.withZone(displayZone);
    List<String> expanded = new ArrayList<>();
    for (LogEntry entry : entries) {
      if (cutoffUtc == null || !entry.timestamp().isBefore(cutoffUtc)) {
        String ts = tsFormatter.format(entry.timestamp());
        String first = entry.headerAndFirstLine().isEmpty()
            ? ts
            : ts + " " + entry.headerAndFirstLine();
        expanded.add(first);
        expanded.addAll(entry.continuationLines());
      }
    }

    int totalMatchingLines = expanded.size();
    boolean cappedByCount = totalMatchingLines > maxLines;
    List<String> keptLines = cappedByCount
        ? List.copyOf(expanded.subList(totalMatchingLines - maxLines, totalMatchingLines))
        : List.copyOf(expanded);
    boolean lineCapTruncated = cappedByCount || (upstreamCapped && !keptLines.isEmpty());
    int omitted = cappedByCount ? totalMatchingLines - maxLines : 0;

    String bufferTruncationNotice = null;
    if (cutoffUtc != null && oldestBuffered != null && oldestBuffered.isAfter(cutoffUtc)) {
      String localStart = LOCAL_BUFFER_START_TIME.withZone(displayZone).format(oldestBuffered);
      bufferTruncationNotice = "Buffer starts at " + localStart
          + ", which is later than the requested window. For older logs use Splunk or the CF web app.";
    }

    String lineCapNotice = null;
    if (lineCapTruncated) {
      if (upstreamCapped) {
        lineCapNotice = String.format(Locale.ROOT,
            "Showing the last %,d lines; older matching lines were omitted by the %,d-line safety cap.",
            keptLines.size(), maxLines);
      } else {
        lineCapNotice = String.format(Locale.ROOT,
            "Showing the last %,d of %,d matching lines (%,d older lines omitted by the %,d-line safety cap).",
            keptLines.size(), totalMatchingLines, omitted, maxLines);
      }
    }

    return new FilteredLogs(
        window,
        keptLines,
        totalMatchingLines,
        lineCapTruncated,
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
