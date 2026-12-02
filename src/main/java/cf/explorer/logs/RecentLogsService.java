package cf.explorer.logs;

import cf.explorer.catalog.CloudFoundryException;
import cf.explorer.logs.RecentLogsFilter.FilteredLogs;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reads recent application logs from {@link LogCache} and filters them client-side for interactive
 * viewing, without writing log payloads to disk or stdout.
 */
public final class RecentLogsService {
  private static final Logger LOG = LoggerFactory.getLogger(RecentLogsService.class);
  private static final long NANOS_PER_SECOND = 1_000_000_000L;
  private static final int FETCH_MULTIPLIER = 5;
  private static final int MIN_FETCH_CEILING = 10_000;

  @FunctionalInterface
  interface Sleeper {
    void sleep(Duration delay) throws InterruptedException;
  }

  private final Clock clock;
  private final int maxLines;
  private final Sleeper sleeper;

  public RecentLogsService(Clock clock) {
    this(clock, RecentLogsFilter.DEFAULT_MAX_LINES,
        delay -> Thread.sleep(Math.max(0L, delay.toMillis())));
  }

  RecentLogsService(Clock clock, int maxLines, Sleeper sleeper) {
    this.clock = Objects.requireNonNull(clock, "clock");
    if (maxLines < 1) {
      throw new IllegalArgumentException("maxLines must be >= 1");
    }
    this.maxLines = maxLines;
    this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
  }

  public int maxLines() {
    return maxLines;
  }

  /**
   * Fetches the recent log buffer from {@code cache}, filters entries to {@code window} in UTC,
   * formats display timestamps in {@code clock.getZone()}, and caps output to {@link #maxLines()}.
   */
  public FilteredLogs fetch(LogCache cache, LogWindow window)
      throws IOException, InterruptedException {
    Objects.requireNonNull(cache, "cache");
    Objects.requireNonNull(window, "window");

    Instant nowUtc = clock.instant();
    long nowNanos = LogCaptureService.epochNanos(nowUtc);
    long endExclusive = nowNanos == Long.MAX_VALUE ? Long.MAX_VALUE : nowNanos + 1L;

    List<LogCache.Envelope> firstBatch = readWithRetry(cache, 0L, endExclusive);
    if (firstBatch.isEmpty()) {
      LOG.info("Fetched 0 recent log envelopes (window={})", window);
      return RecentLogsFilter.filter(
          List.of(), window, nowUtc, clock.getZone(), maxLines, null, false);
    }

    Instant oldestBuffered = toInstant(firstBatch.get(0).timestamp());
    if (firstBatch.size() < LogCache.LIMIT) {
      LOG.info("Fetched {} recent log envelopes in single read (window={})",
          firstBatch.size(), window);
      return RecentLogsFilter.filter(
          RecentLogsFilter.fromEnvelopes(firstBatch),
          window,
          nowUtc,
          clock.getZone(),
          maxLines,
          oldestBuffered,
          false);
    }

    long cutoffNanos = window.cutoff(nowUtc)
        .map(RecentLogsService::clampNonNegativeNanos)
        .orElse(0L);
    if (cutoffNanos >= endExclusive) {
      return RecentLogsFilter.filter(
          List.of(), window, nowUtc, clock.getZone(), maxLines, oldestBuffered, false);
    }

    int fetchCeiling = Math.max(maxLines * FETCH_MULTIPLIER, MIN_FETCH_CEILING);
    Deque<Interval> stack = new ArrayDeque<>();
    Deque<List<LogCache.Envelope>> newestChunks = new ArrayDeque<>();
    int collectedLines = 0;
    boolean upstreamCapped = false;

    long firstTimestamp = firstBatch.get(0).timestamp();
    if (cutoffNanos <= firstTimestamp) {
      Interval whole = new Interval(firstTimestamp, endExclusive);
      if (whole.width() <= 1L) {
        newestChunks.addFirst(firstBatch);
        upstreamCapped = true;
      } else {
        long mid = whole.start() + whole.width() / 2L;
        stack.addFirst(new Interval(whole.start(), mid));
        stack.addFirst(new Interval(mid, whole.end()));
      }
    } else {
      stack.addFirst(new Interval(cutoffNanos, endExclusive));
    }

    while (!stack.isEmpty()) {
      if (Thread.currentThread().isInterrupted()) {
        throw new InterruptedException("Recent log fetch interrupted");
      }
      Interval interval = stack.removeFirst();
      if (interval.start() >= interval.end()) {
        continue;
      }
      List<LogCache.Envelope> batch = readWithRetry(cache, interval.start(), interval.end());
      if (batch.size() >= LogCache.LIMIT) {
        if (interval.width() <= 1L) {
          newestChunks.addFirst(batch);
          collectedLines += estimateLines(batch);
          upstreamCapped = true;
        } else {
          long mid = interval.start() + interval.width() / 2L;
          stack.addFirst(new Interval(interval.start(), mid));
          stack.addFirst(new Interval(mid, interval.end()));
          continue;
        }
      } else if (!batch.isEmpty()) {
        newestChunks.addFirst(batch);
        collectedLines += estimateLines(batch);
      }

      if (!stack.isEmpty() && collectedLines >= fetchCeiling) {
        upstreamCapped = true;
        break;
      }
    }

    List<LogCache.Envelope> collected = new ArrayList<>();
    for (List<LogCache.Envelope> chunk : newestChunks) {
      collected.addAll(chunk);
    }
    LOG.info("Fetched {} recent log envelopes across bisected reads (window={}, upstreamCapped={})",
        collected.size(), window, upstreamCapped);
    return RecentLogsFilter.filter(
        RecentLogsFilter.fromEnvelopes(collected),
        window,
        nowUtc,
        clock.getZone(),
        maxLines,
        oldestBuffered,
        upstreamCapped);
  }

  private List<LogCache.Envelope> readWithRetry(LogCache cache, long start, long end)
      throws IOException, InterruptedException {
    int retries = 0;
    while (true) {
      if (Thread.currentThread().isInterrupted()) {
        throw new InterruptedException("Recent log fetch interrupted");
      }
      try {
        List<LogCache.Envelope> batch = cache.read(start, end);
        return batch == null ? List.of() : batch;
      } catch (LogCache.RetryableFailure retryable) {
        if (retries >= RetryAfter.maxRetries()) {
          throw new CloudFoundryException(
              "Log Cache did not become available after five retries.", retryable);
        }
        retries++;
        Duration delay = RetryAfter.delay(retryable, retries, clock.instant());
        sleeper.sleep(delay);
      }
    }
  }

  private static int estimateLines(List<LogCache.Envelope> batch) {
    int count = 0;
    for (LogCache.Envelope envelope : batch) {
      String msg = envelope.message();
      if (msg == null || msg.isEmpty()) {
        count++;
      } else {
        int lines = 1;
        for (int i = 0; i < msg.length(); i++) {
          if (msg.charAt(i) == '\n' && i + 1 < msg.length()) {
            lines++;
          }
        }
        count += lines;
      }
    }
    return count;
  }

  private static Instant toInstant(long nanos) {
    return Instant.ofEpochSecond(
        Math.floorDiv(nanos, NANOS_PER_SECOND),
        Math.floorMod(nanos, NANOS_PER_SECOND));
  }

  private static long clampNonNegativeNanos(Instant instant) {
    if (instant.getEpochSecond() < 0) {
      return 0L;
    }
    return LogCaptureService.epochNanos(instant);
  }

  private record Interval(long start, long end) {
    long width() {
      return end - start;
    }
  }
}
