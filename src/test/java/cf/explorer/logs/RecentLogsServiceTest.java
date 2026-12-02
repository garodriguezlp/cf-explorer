package cf.explorer.logs;

import static cf.explorer.logs.LogCaptureTestSupport.NANOS_PER_SECOND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cf.explorer.catalog.CloudFoundryException;
import cf.explorer.logs.RecentLogsFilter.FilteredLogs;
import java.net.ConnectException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RecentLogsServiceTest {
  private static final Instant NOW_UTC = Instant.parse("2026-12-02T20:30:00Z");
  private static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

  @Test
  void fetchesSingleBatchFiltersByWindowAndReportsBufferTruncationInLocalZone() throws Exception {
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache()
        .add(envelopeAt("2026-12-02T20:28:05Z", "OUT", "Started request"))
        .add(envelopeAt("2026-12-02T20:29:10Z", "ERR",
            "Database timeout\n\tat com.example.Repo.query(Repo.java:44)"));

    RecentLogsService service = new RecentLogsService(
        Clock.fixed(NOW_UTC, NEW_YORK), RecentLogsFilter.DEFAULT_MAX_LINES, delay -> {});

    FilteredLogs result = service.fetch(cache, LogWindow.LAST_15_MINUTES);
    assertEquals(1, cache.reads().size(), "small buffer completes in one Log Cache read");
    assertEquals(3, result.lines().size());
    assertTrue(result.lines().get(0).startsWith("2026-12-02T15:28:05.000-05:00"));
    assertEquals("    at com.example.Repo.query(Repo.java:44)", result.lines().get(2));
    assertEquals(
        "Buffer starts at 15:28:05, which is later than the requested window. "
            + "For older logs use Splunk or the CF web app.",
        result.bufferTruncationNotice());
  }

  @Test
  void bisectsLargeBuffersPreservesChronologicalOrderAndAppliesSafetyCap() throws Exception {
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache();
    // 600 envelopes 45 minutes ago (outside 5m window, proves buffer starts before cutoff)
    Instant oldBase = NOW_UTC.minus(Duration.ofMinutes(45));
    for (int i = 0; i < 600; i++) {
      cache.add(envelopeNanos(
          LogCaptureService.epochNanos(oldBase) + i * 1_000_000L, "OUT", "stale-" + i));
    }
    // 2,100 envelopes within the last 4 minutes (exceeds both 1,000 batch limit and 2,000 cap)
    Instant recentBase = NOW_UTC.minus(Duration.ofMinutes(4));
    for (int i = 0; i < 2_100; i++) {
      cache.add(envelopeNanos(
          LogCaptureService.epochNanos(recentBase) + i * 10_000_000L, "OUT", "recent-" + i));
    }

    RecentLogsService service = new RecentLogsService(
        Clock.fixed(NOW_UTC, NEW_YORK), RecentLogsFilter.DEFAULT_MAX_LINES, delay -> {});

    FilteredLogs result = service.fetch(cache, LogWindow.LAST_5_MINUTES);
    assertNull(result.bufferTruncationNotice(),
        "oldest buffered envelope is 45m old, well before 5m cutoff");
    assertTrue(result.lineCapTruncated());
    assertEquals(2_000, result.lines().size());
    assertTrue(result.lines().get(0).endsWith("recent-100"), result.lines().get(0));
    assertTrue(result.lines().get(1_999).endsWith("recent-2099"), result.lines().get(1_999));
    assertNotNull(result.lineCapNotice());
  }

  @Test
  void retriesTransientFailuresAndFailsCleanlyAfterMaxRetries() throws Exception {
    List<Duration> backoff = new ArrayList<>();
    LogCaptureTestSupport.ScriptedCache recovering = new LogCaptureTestSupport.ScriptedCache()
        .fail(new LogCache.RetryableFailure("3", new ConnectException("reset")))
        .respond(List.of(envelopeAt("2026-12-02T20:29:59Z", "OUT", "recovered")));

    RecentLogsService service = new RecentLogsService(
        Clock.fixed(NOW_UTC, NEW_YORK), 2_000, backoff::add);

    FilteredLogs ok = service.fetch(recovering, LogWindow.LAST_5_MINUTES);
    assertEquals(1, ok.lines().size());
    assertEquals(List.of(Duration.ofSeconds(3)), backoff);

    LogCaptureTestSupport.ScriptedCache exhausted = new LogCaptureTestSupport.ScriptedCache();
    for (int i = 0; i < 6; i++) {
      exhausted.fail(new LogCache.RetryableFailure("1", new ConnectException("down")));
    }
    CloudFoundryException ex = assertThrows(
        CloudFoundryException.class,
        () -> service.fetch(exhausted, LogWindow.LAST_5_MINUTES));
    assertTrue(ex.getMessage().contains("five retries"), ex.getMessage());
  }

  @Test
  void emptyBufferReturnsWindowSpecificEmptyMessageWithoutNotices() throws Exception {
    LogCaptureTestSupport.RangeCache empty = new LogCaptureTestSupport.RangeCache();
    RecentLogsService service = new RecentLogsService(
        Clock.fixed(NOW_UTC, NEW_YORK), 2_000, delay -> {});

    FilteredLogs fiveMin = service.fetch(empty, LogWindow.LAST_5_MINUTES);
    assertTrue(fiveMin.isEmpty());
    assertEquals("No log entries in the last 5 minutes.", fiveMin.emptyMessage());
    assertNull(fiveMin.bufferTruncationNotice());
    assertNull(fiveMin.lineCapNotice());
  }

  private static LogCache.Envelope envelopeAt(String isoUtc, String type, String message) {
    Instant instant = Instant.parse(isoUtc);
    long nanos = instant.getEpochSecond() * NANOS_PER_SECOND + instant.getNano();
    return envelopeNanos(nanos, type, message);
  }

  private static LogCache.Envelope envelopeNanos(long nanos, String type, String message) {
    return new LogCache.Envelope(
        nanos, "app-guid", "0", Map.of("source_type", "APP/PROC/WEB"), null, type, message);
  }
}
