package cf.explorer.logs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cf.explorer.logs.RecentLogsFilter.FilteredLogs;
import cf.explorer.logs.RecentLogsFilter.LogEntry;
import cf.explorer.logs.RecentLogsFilter.ParsedTimestampLine;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RecentLogsFilterTest {
  private static final Instant NOW_UTC = Instant.parse("2026-12-02T20:30:00Z");
  private static final ZoneId NEW_YORK = ZoneId.of("America/New_York"); // UTC-05:00 in December

  @Test
  void parsesValidRfc3339LeadingTimestampsToUtcAndRejectsNonTimestampLines() {
    Optional<ParsedTimestampLine> utcNano = RecentLogsFilter.parseTimestampedLine(
        "   2026-12-02T20:28:12.123456789Z [APP/PROC/WEB/0] OUT hello");
    assertTrue(utcNano.isPresent());
    assertEquals(Instant.parse("2026-12-02T20:28:12.123456789Z"), utcNano.get().timestamp());
    assertEquals("[APP/PROC/WEB/0] OUT hello", utcNano.get().remainder());

    Optional<ParsedTimestampLine> negativeOffset = RecentLogsFilter.parseTimestampedLine(
        "2026-12-02T15:29:50.10-05:00 [RTR/0] OUT POST /v1/charges");
    assertTrue(negativeOffset.isPresent());
    assertEquals(Instant.parse("2026-12-02T20:29:50.100Z"), negativeOffset.get().timestamp());
    assertEquals("[RTR/0] OUT POST /v1/charges", negativeOffset.get().remainder());

    Optional<ParsedTimestampLine> positiveOffsetLowercase = RecentLogsFilter.parseTimestampedLine(
        "\t2026-12-02t22:30:00+02:00 [API/0] OUT Updated app");
    assertTrue(positiveOffsetLowercase.isPresent());
    assertEquals(Instant.parse("2026-12-02T20:30:00Z"), positiveOffsetLowercase.get().timestamp());

    Optional<ParsedTimestampLine> ansiColored = RecentLogsFilter.parseTimestampedLine(
        "\u001B[36m   2026-12-02T20:25:00Z [APP/0] OUT colored\u001B[0m");
    assertTrue(ansiColored.isPresent());
    assertEquals(Instant.parse("2026-12-02T20:25:00Z"), ansiColored.get().timestamp());
    assertEquals("[APP/0] OUT colored", ansiColored.get().remainder());

    assertTrue(RecentLogsFilter.parseTimestampedLine(
        "\tat com.example.billing.PaymentGateway.charge(PaymentGateway.java:142)").isEmpty());
    assertTrue(RecentLogsFilter.parseTimestampedLine(
        "Caused by: java.io.IOException: Upstream reset").isEmpty());
    assertTrue(RecentLogsFilter.parseTimestampedLine(
        "2026-12-02 20:28:12.456 ERROR MissingTAndOffset").isEmpty());
    assertTrue(RecentLogsFilter.parseTimestampedLine(
        "2026-02-30T10:00:00Z [APP/0] OUT impossible calendar date").isEmpty());
    assertTrue(RecentLogsFilter.parseTimestampedLine("").isEmpty());
    assertTrue(RecentLogsFilter.parseTimestampedLine(null).isEmpty());
  }

  @Test
  void attachesUntimestampedContinuationLinesAndIgnoresCliPreambleInFixture() throws Exception {
    String fixture = readFixture("recent-mixed-stacktrace.log");
    List<LogEntry> entries = RecentLogsFilter.parseText(fixture);

    assertEquals(6, entries.size(), "CLI header and blank preamble must not become entries");
    assertEquals(2, entries.get(0).continuationLines().size(),
        "stale exception keeps its two continuation lines attached");
    assertEquals(List.of(
        "    at com.example.billing.PaymentGateway.charge(PaymentGateway.java:142)",
        "    at com.example.billing.PaymentController.createCharge(PaymentController.java:67)",
        "Caused by: java.io.IOException: Upstream TLS handshake reset",
        "    at com.example.billing.TlsTransport.open(TlsTransport.java:88)",
        "    ... 14 common frames omitted"),
        entries.get(4).continuationLines());
  }

  @Test
  void filtersWindowsInUtcKeepsBoundaryAndStackTraceAndDisplaysLocalTimezone() throws Exception {
    String fixture = readFixture("recent-mixed-stacktrace.log");

    // 5-minute window: cutoff = 2026-12-02T20:25:00Z (15:25:00-05:00)
    FilteredLogs fiveMin = RecentLogsFilter.filterText(
        fixture, LogWindow.LAST_5_MINUTES, NOW_UTC, NEW_YORK);
    assertFalse(fiveMin.isEmpty());
    assertNull(fiveMin.bufferTruncationNotice(),
        "oldest buffered entry (19:50Z) precedes 20:25Z cutoff, so buffer is not truncated");
    assertNull(fiveMin.lineCapNotice());
    // Kept: 20:25:00Z (1 line) + 20:28:12Z (1 + 5 stack trace lines) + 15:29:50-05:00 (1 line) = 8
    assertEquals(8, fiveMin.lines().size(), fiveMin.lines().toString());
    assertTrue(fiveMin.lines().get(0).startsWith("2026-12-02T15:25:00.000-05:00 [APP/PROC/WEB/0]"),
        fiveMin.lines().get(0));
    assertTrue(fiveMin.lines().get(1).startsWith("2026-12-02T15:28:12.456-05:00 [APP/PROC/WEB/0] ERR"),
        fiveMin.lines().get(1));
    assertEquals("    at com.example.billing.PaymentGateway.charge(PaymentGateway.java:142)",
        fiveMin.lines().get(2));
    assertEquals("    ... 14 common frames omitted", fiveMin.lines().get(6));
    assertTrue(fiveMin.lines().get(7).startsWith("2026-12-02T15:29:50.100-05:00 [RTR/0] OUT"),
        fiveMin.lines().get(7));
    assertTrue(fiveMin.lines().stream().noneMatch(l -> l.contains("LegacyBatchJob")),
        "older entry and its stack trace must be excluded together");

    // 15-minute window adds 20:18:30Z (total 9 lines)
    FilteredLogs fifteenMin = RecentLogsFilter.filterText(
        fixture, LogWindow.LAST_15_MINUTES, NOW_UTC, NEW_YORK);
    assertEquals(9, fifteenMin.lines().size());
    assertNull(fifteenMin.bufferTruncationNotice());

    // 30-minute window adds 20:05:10.500Z (total 10 lines)
    FilteredLogs thirtyMin = RecentLogsFilter.filterText(
        fixture, LogWindow.LAST_30_MINUTES, NOW_UTC, NEW_YORK);
    assertEquals(10, thirtyMin.lines().size());
    assertNull(thirtyMin.bufferTruncationNotice());

    // Full buffer includes 19:50:00Z + its 2 continuation lines (total 13 lines)
    FilteredLogs full = RecentLogsFilter.filterText(
        fixture, LogWindow.FULL_BUFFER, NOW_UTC, NEW_YORK);
    assertEquals(13, full.lines().size());
    assertNull(full.bufferTruncationNotice());
  }

  @Test
  void emitsTruncationNoticeInLocalTimezoneWhenOldestBufferedLineIsNewerThanCutoff()
      throws Exception {
    String fixture = readFixture("recent-short-buffer.log");

    FilteredLogs fiveMin = RecentLogsFilter.filterText(
        fixture, LogWindow.LAST_5_MINUTES, NOW_UTC, NEW_YORK);
    assertEquals(4, fiveMin.lines().size());
    assertEquals(
        "Buffer starts at 15:27:45, which is later than the requested window. "
            + "For older logs use Splunk or the CF web app.",
        fiveMin.bufferTruncationNotice());

    FilteredLogs thirtyMinUtcDisplay = RecentLogsFilter.filterText(
        fixture, LogWindow.LAST_30_MINUTES, NOW_UTC, ZoneOffset.UTC);
    assertEquals(
        "Buffer starts at 20:27:45, which is later than the requested window. "
            + "For older logs use Splunk or the CF web app.",
        thirtyMinUtcDisplay.bufferTruncationNotice());

    FilteredLogs fullBuffer = RecentLogsFilter.filterText(
        fixture, LogWindow.FULL_BUFFER, NOW_UTC, NEW_YORK);
    assertNull(fullBuffer.bufferTruncationNotice(),
        "Full buffer has no requested cutoff window");
  }

  @Test
  void appliesSafetyCapKeepingMostRecentLinesAndReportingOmittedCount() throws Exception {
    assertEquals(2_000, RecentLogsFilter.DEFAULT_MAX_LINES);

    String fixture = readFixture("recent-mixed-stacktrace.log");
    FilteredLogs cappedAtFive = RecentLogsFilter.filterText(
        fixture, LogWindow.LAST_5_MINUTES, NOW_UTC, NEW_YORK, 5);
    assertTrue(cappedAtFive.lineCapTruncated());
    assertEquals(8, cappedAtFive.totalMatchingLines());
    assertEquals(3, cappedAtFive.omittedLineCount());
    assertEquals(5, cappedAtFive.lines().size());
    assertEquals("    at com.example.billing.PaymentController.createCharge(PaymentController.java:67)",
        cappedAtFive.lines().get(0));
    assertEquals("Caused by: java.io.IOException: Upstream TLS handshake reset",
        cappedAtFive.lines().get(1));
    assertTrue(cappedAtFive.lines().get(4).contains("POST /v1/charges"));
    assertNotNull(cappedAtFive.lineCapNotice());
    assertTrue(cappedAtFive.lineCapNotice().contains("last 5 of 8 matching lines"),
        cappedAtFive.lineCapNotice());

    // Default 2,000-line cap against 2,250 matching lines
    List<String> bulk = new ArrayList<>(2_250);
    for (int i = 0; i < 2_250; i++) {
      bulk.add("2026-12-02T20:29:00Z [APP/PROC/WEB/0] OUT line-" + i);
    }
    FilteredLogs defaultCapped = RecentLogsFilter.filter(
        RecentLogsFilter.parseLines(bulk),
        LogWindow.LAST_5_MINUTES,
        NOW_UTC,
        NEW_YORK,
        RecentLogsFilter.DEFAULT_MAX_LINES);
    assertTrue(defaultCapped.lineCapTruncated());
    assertEquals(2_000, defaultCapped.lines().size());
    assertEquals(250, defaultCapped.omittedLineCount());
    assertTrue(defaultCapped.lines().get(0).endsWith("line-250"));
    assertTrue(defaultCapped.lines().get(1_999).endsWith("line-2249"));
    assertTrue(defaultCapped.lineCapNotice().contains("2,000 of 2,250"),
        defaultCapped.lineCapNotice());
  }

  @Test
  void reportsClearEmptyWindowMessageWithoutFalseTruncationNoticeWhenBufferOnlyHasOlderLogs() {
    List<String> onlyStale = List.of(
        "2026-12-02T18:00:00Z [APP/PROC/WEB/0] OUT Quiet app startup two hours ago");
    FilteredLogs result = RecentLogsFilter.filter(
        RecentLogsFilter.parseLines(onlyStale),
        LogWindow.LAST_5_MINUTES,
        NOW_UTC,
        NEW_YORK,
        RecentLogsFilter.DEFAULT_MAX_LINES);

    assertTrue(result.isEmpty());
    assertEquals("No log entries in the last 5 minutes.", result.emptyMessage());
    assertNull(result.bufferTruncationNotice(),
        "buffer started 2h ago, earlier than 5m cutoff");
    assertNull(result.lineCapNotice());
  }

  @Test
  void convertsMultiLineLogCacheEnvelopesWithSourceTypeAndInstanceFormatting() {
    long tsNanos = Instant.parse("2026-12-02T20:29:15.500Z").getEpochSecond() * 1_000_000_000L
        + 500_000_000L;
    LogCache.Envelope errEnvelope = new LogCache.Envelope(
        tsNanos,
        "app-guid",
        "2",
        Map.of("source_type", "APP/PROC/WEB"),
        null,
        "ERR",
        "Unhandled exception\n\tat com.example.App.main(App.java:19)\n");

    LogEntry entry = RecentLogsFilter.fromEnvelope(errEnvelope);
    assertEquals("[APP/PROC/WEB/2] ERR Unhandled exception", entry.headerAndFirstLine());
    assertEquals(List.of("    at com.example.App.main(App.java:19)"), entry.continuationLines());
  }

  private static String readFixture(String name) throws IOException {
    String resource = "/cf/explorer/logs/fixtures/" + name;
    try (InputStream in = RecentLogsFilterTest.class.getResourceAsStream(resource)) {
      Objects.requireNonNull(in, "Missing fixture: " + resource);
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
