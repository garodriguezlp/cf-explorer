package cf.explorer.logs;

import static cf.explorer.logs.LogCaptureTestSupport.NANOS_PER_SECOND;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cf.explorer.catalog.CloudFoundryException;
import cf.explorer.io.ClipboardSupport;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LogCaptureServiceTest {
  private static final long T0 = 1000L * NANOS_PER_SECOND;
  private static final Instant CUTOFF = Instant.ofEpochSecond(100);
  private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
      new com.fasterxml.jackson.databind.ObjectMapper();

  @TempDir Path temp;

  private ExecutorService worker;
  private LogCaptureTestSupport.ManualScheduler scheduler;

  @BeforeEach
  void setUp() {
    worker = LogCaptureTestSupport.worker("log-capture-test");
    scheduler = new LogCaptureTestSupport.ManualScheduler();
  }

  @AfterEach
  void tearDown() {
    worker.shutdownNow();
    scheduler.shutdownNow();
  }

  @Test
  void cachedDownloadPagesForwardAndPreservesBoundaryTies() throws Exception {
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache();
    long cutoffNanos = LogCaptureTestSupport.instantNanos(CUTOFF);
    for (int i = 0; i < 998; i++) {
      cache.add(LogCaptureTestSupport.envelope(i * 50_000_000L, "old-" + i));
    }
    for (int i = 0; i < 3; i++) {
      cache.add(LogCaptureTestSupport.envelope(60L * NANOS_PER_SECOND, "tie-" + i));
    }
    for (int i = 0; i < 500; i++) {
      cache.add(LogCaptureTestSupport.envelope(
          60L * NANOS_PER_SECOND + (i + 1) * 50_000_000L, "new-" + i));
    }

    Capture capture = new Capture();
    LogCaptureService service = cachedService(temp.resolve("apps"));
    capture.handle = service.start(cache, "my app", "guid-1", LogCaptureService.Mode.CACHED,
        CUTOFF, Optional.empty(), capture.progress::add, capture.results::add);
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
    assertEquals(1501, result.records());
    assertEquals(Files.size(result.path()), result.bytes());
    assertEquals(0L, result.oldestTimestamp());
    assertTrue(result.newestTimestamp() > 50L * NANOS_PER_SECOND);
    assertFalse(Files.exists(Path.of(result.path() + ".part")));
    assertNull(result.coverageWarning());

    List<long[]> reads = cache.reads();
    assertEquals(2, reads.size());
    assertEquals(0L, reads.get(0)[0]);
    assertEquals(cutoffNanos, reads.get(0)[1]);
    assertEquals(60L * NANOS_PER_SECOND, reads.get(1)[0]);
    assertEquals(cutoffNanos, reads.get(1)[1]);
    assertEquals(List.of("tie-0", "tie-1", "tie-2"),
        readMessages(result.path()).subList(998, 1001));

    List<Long> timestamps = readTimestamps(result.path());
    assertEquals(1501, timestamps.size());
    for (int i = 1; i < timestamps.size(); i++) {
      assertTrue(timestamps.get(i - 1) <= timestamps.get(i),
          "records must remain oldest first at index " + i);
    }
  }

  @Test
  void fullBufferPagesEfficientlyWhenLogsAreNearPresentDay() throws Exception {
    Instant now = Instant.parse("2026-12-02T20:30:00Z");
    long end = LogCaptureTestSupport.instantNanos(now);
    long first = end - NANOS_PER_SECOND;
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache();
    for (int i = 0; i < 5001; i++) {
      cache.add(LogCaptureTestSupport.envelope(first + i, "msg-" + i));
    }
    Capture capture = new Capture();
    capture.handle = cachedService(temp.resolve("many-pages")).start(cache, "app", "guid",
        LogCaptureService.Mode.CACHED, now, Optional.empty(),
        capture.progress::add, capture.results::add);
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
    assertEquals(6, cache.reads().size());
    assertEquals(0, cache.reads().get(0)[0]);
    assertEquals(first + 999, cache.reads().get(1)[0]);
    assertEquals(4000, result.records());
    List<String> messages = readMessages(result.path());
    assertEquals("msg-1001", messages.get(0));
    assertEquals("msg-5000", messages.get(messages.size() - 1));
  }

  @Test
  void configuredLimitKeepsNewestCachedLinesAndCopiesPath() throws Exception {
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache()
        .add(LogCaptureTestSupport.envelope(1, "one"),
            LogCaptureTestSupport.envelope(2, "two"),
            LogCaptureTestSupport.envelope(3, "three"));
    AtomicReference<String> copiedPath = new AtomicReference<>();
    LogCaptureService service = new LogCaptureService(temp.resolve("configured"), true,
        text -> {
          copiedPath.set(text);
          return true;
        }, new LogCaptureTestSupport.MutableClock(CUTOFF), worker, scheduler, 2);
    Capture capture = new Capture();
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, CUTOFF,
        Optional.empty(), capture.progress::add, capture.results::add);
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
    assertEquals(List.of("two", "three"), readMessages(result.path()));
    assertTrue(result.coverageWarning().contains("last 2 of 3"));
    assertEquals(result.path().toAbsolutePath().toString(), copiedPath.get());
    assertTrue(result.clipboardCopied());
    assertFalse(result.clipboardFailed());
  }

  @Test
  void sameTimestampSaturationStopsWithPartialFailureAndNoNewerReads() throws Exception {
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache();
    for (int i = 0; i < 1500; i++) {
      cache.add(LogCaptureTestSupport.envelope(42L, "same-" + i));
    }
    Capture capture = new Capture();
    LogCaptureService service = cachedService(temp.resolve("apps"));
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, CUTOFF,
        Optional.empty(), capture.progress::add, capture.results::add);
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.FAILED, result.outcome());
    assertEquals(0, result.records());
    assertNotNull(result.error());
    assertTrue(result.error().getMessage().contains("truncated"));
    assertNotNull(result.coverageWarning());
    assertTrue(result.coverageWarning().contains("truncated"));
    assertNotNull(result.path());
    assertTrue(result.path().getFileName().toString().endsWith(".log.part"));
    assertTrue(Files.exists(result.path()));
    assertEquals(0, Files.size(result.path()));
    try (var files = Files.list(temp.resolve("apps"))) {
      assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".log")));
    }

    List<long[]> reads = cache.reads();
    long[] saturationRead = reads.get(reads.size() - 1);
    assertEquals(1, reads.size());
    assertEquals(0L, saturationRead[0]);
    assertEquals(LogCaptureTestSupport.instantNanos(CUTOFF), saturationRead[1]);
  }

  @Test
  void saturationAfterEarlierRecordsPreservesThePartialCapture() throws Exception {
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache()
        .add(LogCaptureTestSupport.envelope(1L, "earlier"));
    long saturatedTimestamp = LogCaptureTestSupport.instantNanos(CUTOFF) - 1;
    for (int i = 0; i < 1500; i++) {
      cache.add(LogCaptureTestSupport.envelope(saturatedTimestamp, "same-" + i));
    }
    Capture capture = new Capture();
    LogCaptureService service = cachedService(temp.resolve("apps"));
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, CUTOFF,
        Optional.empty(), capture.progress::add, capture.results::add);
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.FAILED, result.outcome());
    assertEquals(1, result.records());
    assertNotNull(result.coverageWarning());
    assertTrue(result.coverageWarning().contains("truncated"));
    assertTrue(result.path().getFileName().toString().endsWith(".log.part"));
    assertEquals(1, Files.readAllLines(result.path(), StandardCharsets.UTF_8).size());
    assertEquals("earlier", readMessages(result.path()).get(0));
  }

  @Test
  void filenameUsesTheCaptureStartTimeRatherThanTheWorkerClock() throws Exception {
    LogCaptureTestSupport.MutableClock clock =
        new LogCaptureTestSupport.MutableClock(Instant.parse("2026-06-07T08:09:10.011Z"));
    Instant startedAt = Instant.ofEpochSecond(100);
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache()
        .add(LogCaptureTestSupport.envelope(10, "one"));
    Capture capture = new Capture();
    LogCaptureService service = new LogCaptureService(temp.resolve("apps"), false,
        ClipboardSupport.system(), clock, worker, scheduler);
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, startedAt,
        Optional.empty(), capture.progress::add, capture.results::add);
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
    assertEquals(AppLogWriter.fileBaseName("app", "guid", false, startedAt) + ".log",
        result.path().getFileName().toString());
    assertFalse(result.path().getFileName().toString().contains("20260607"));
  }

  @Test
  void emptyCachedDownloadProducesNoCompletedFile() throws Exception {
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache();
    Capture capture = new Capture();
    LogCaptureService service = cachedService(temp.resolve("apps"));
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, CUTOFF,
        Optional.empty(), capture.progress::add, capture.results::add);
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.NO_DATA, result.outcome());
    assertNull(result.path());
    assertEquals(0, result.records());
    assertEquals(0, result.bytes());
    assertNull(result.error());
    try (var files = Files.list(temp.resolve("apps"))) {
      assertEquals(List.of(), files.toList());
    }
  }

  @Test
  void protocolFailureRetainsAlreadyWrittenPartialFile() throws Exception {
    LogCaptureTestSupport.ScriptedCache cache = new LogCaptureTestSupport.ScriptedCache();
    List<LogCache.Envelope> firstPage = new ArrayList<>();
    for (int i = 0; i < 1000; i++) {
      firstPage.add(LogCaptureTestSupport.envelope(i, "first-" + i));
    }
    cache.respond(firstPage);
    cache.fail(new CloudFoundryException("Log Cache read failed."));

    Capture capture = new Capture();
    LogCaptureService service = cachedService(temp.resolve("apps"));
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, CUTOFF,
        Optional.empty(), capture.progress::add, capture.results::add);
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.FAILED, result.outcome());
    assertEquals(999, result.records());
    assertNotNull(result.error());
    assertTrue(result.path().getFileName().toString().endsWith(".log.part"));
    assertTrue(Files.exists(result.path()));
    assertEquals(999, Files.readAllLines(result.path(), StandardCharsets.UTF_8).size());
    try (var files = Files.list(temp.resolve("apps"))) {
      assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".log")));
    }
  }

  @Test
  void cachedRetryableFailureIsRetriedWithBackoffWithoutAdvancingWork() throws Exception {
    LogCaptureTestSupport.ScriptedCache cache = new LogCaptureTestSupport.ScriptedCache();
    cache.fail(new LogCache.RetryableFailure(null, new IOException("temporary")));
    cache.respond(List.of(LogCaptureTestSupport.envelope(5, "after retry")));

    Capture capture = new Capture();
    LogCaptureService service = cachedService(temp.resolve("apps"));
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, CUTOFF,
        Optional.empty(), capture.progress::add, capture.results::add);

    assertEquals(TimeUnit.SECONDS.toNanos(2), scheduler.takeDelay());
    scheduler.runNext();
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
    assertEquals(1, result.records());
    assertEquals(2, cache.reads().size());
    assertEquals(cache.reads().get(0)[0], cache.reads().get(1)[0]);
    assertEquals(cache.reads().get(0)[1], cache.reads().get(1)[1]);
  }

  @Test
  void cachedStopCancelsAndRetainsAnInterruptedPartialFile() throws Exception {
    LogCaptureTestSupport.BlockingCache cache = new LogCaptureTestSupport.BlockingCache();
    Capture capture = new Capture();
    LogCaptureService service = cachedService(temp.resolve("apps"));
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, CUTOFF,
        Optional.empty(), capture.progress::add, capture.results::add);
    assertTrue(cache.awaitEntered());

    capture.handle.stop();

    assertTrue(cache.awaitInterrupted());
    LogCaptureService.Result result = capture.awaitResult();
    assertEquals(LogCaptureService.Outcome.CANCELLED, result.outcome());
    assertNull(result.error());
    assertNotNull(result.path());
    assertTrue(result.path().getFileName().toString().endsWith(".log.part"));
    assertTrue(Files.exists(result.path()));
    assertEquals(0, result.records());
  }

  @Test
  void metadataOldestAdvanceAddsEvictionWarningButNeverFailsDownload() throws Exception {
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache()
        .add(LogCaptureTestSupport.envelope(10, "one"));
    cache.metadataResponse(LogCaptureTestSupport.metadata(2, 300, 400));
    Capture capture = new Capture();
    LogCaptureService service = cachedService(temp.resolve("apps"));
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, CUTOFF,
        LogCaptureTestSupport.metadata(1, 100, 200), capture.progress::add,
        capture.results::add);
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
    assertNotNull(result.coverageWarning());
    assertTrue(result.coverageWarning().contains("evicted"));
    assertEquals(1, cache.metadataCalls());
  }

  @Test
  void cachedNoDataStillComparesMetadataAndWarnsWithoutACompletedFile() throws Exception {
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache();
    cache.metadataResponse(LogCaptureTestSupport.metadata(0, 300, 400));
    Capture capture = new Capture();
    LogCaptureService service = cachedService(temp.resolve("apps"));
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, CUTOFF,
        LogCaptureTestSupport.metadata(1, 100, 200), capture.progress::add,
        capture.results::add);
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.NO_DATA, result.outcome());
    assertNull(result.path());
    assertEquals(0, result.records());
    assertEquals(0, result.bytes());
    assertNotNull(result.coverageWarning());
    assertTrue(result.coverageWarning().contains("evicted"));
    assertEquals(1, cache.metadataCalls());
    try (var files = Files.list(temp.resolve("apps"))) {
      assertEquals(List.of(), files.toList());
    }
  }

  @Test
  void clipboardReceivesOnlyTheCompletedAbsolutePath() throws Exception {
    AtomicReference<String> copied = new AtomicReference<>();
    ClipboardSupport clipboard = text -> {
      copied.set(text);
      return true;
    };
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache()
        .add(LogCaptureTestSupport.envelope(10, "secret payload"));
    Capture capture = new Capture();
    LogCaptureService service = cachedService(temp.resolve("apps"), clipboard);
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, CUTOFF,
        Optional.empty(), capture.progress::add, capture.results::add);
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
    assertEquals(result.path().toAbsolutePath().toString(), copied.get());
    assertTrue(copied.get().endsWith(".log"));
    assertFalse(copied.get().contains("secret payload"));
    assertFalse(result.clipboardFailed());
  }

  @Test
  void clipboardFailureDoesNotInvalidateACompletedExport() throws Exception {
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache()
        .add(LogCaptureTestSupport.envelope(10, "one"));
    Capture capture = new Capture();
    LogCaptureService service = cachedService(temp.resolve("apps"), text -> false);
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, CUTOFF,
        Optional.empty(), capture.progress::add, capture.results::add);
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
    assertTrue(result.clipboardFailed());
    assertTrue(Files.exists(result.path()));
  }

  @Test
  void clipboardExceptionDoesNotInvalidateACompletedExport() throws Exception {
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache()
        .add(LogCaptureTestSupport.envelope(10, "one"));
    Capture capture = new Capture();
    LogCaptureService service = cachedService(temp.resolve("apps"), text -> {
      throw new IllegalStateException("clipboard unavailable");
    });
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, CUTOFF,
        Optional.empty(), capture.progress::add, capture.results::add);
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
    assertTrue(result.clipboardFailed());
    assertTrue(Files.exists(result.path()));
  }

  @Test
  void blockedClipboardIsBoundedAndDoesNotInvalidatePublishedFile() throws Exception {
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    CountDownLatch exited = new CountDownLatch(1);
    AtomicReference<String> copied = new AtomicReference<>();
    ClipboardSupport clipboard = text -> {
      copied.set(text);
      started.countDown();
      try {
        release.await();
      } catch (InterruptedException ignored) {
        try {
          release.await();
        } catch (InterruptedException alsoIgnored) {
          // Keep the task blocked until the test releases it.
        }
      }
      exited.countDown();
      return true;
    };
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache()
        .add(LogCaptureTestSupport.envelope(10, "one"));
    Capture capture = new Capture();
    LogCaptureService service = cachedService(temp.resolve("apps"), true, clipboard,
        Duration.ofMillis(150));
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, CUTOFF,
        Optional.empty(), capture.progress::add, capture.results::add);
    try {
      assertTrue(started.await(5, TimeUnit.SECONDS));
      LogCaptureService.Result result = capture.awaitResult();

      assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
      assertTrue(result.clipboardFailed());
      assertNotNull(result.path());
      assertTrue(Files.exists(result.path()));
      assertEquals(result.path().toAbsolutePath().toString(), copied.get());
    } finally {
      release.countDown();
    }
    assertTrue(exited.await(5, TimeUnit.SECONDS));
  }

  @Test
  void anOccupiedFinalNameIsSkippedBeforeThePartIsOpened() throws Exception {
    Path appsDir = temp.resolve("apps");
    Files.createDirectories(appsDir);
    Instant created = CUTOFF;
    Path occupiedFinal = appsDir.resolve(
        AppLogWriter.fileBaseName("app", "guid", false, created) + ".log");
    Files.writeString(occupiedFinal, "sentinel");
    AtomicReference<String> copied = new AtomicReference<>();
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache()
        .add(LogCaptureTestSupport.envelope(10, "one"));
    Capture capture = new Capture();
    LogCaptureService service = cachedService(appsDir, text -> {
      copied.set(text);
      return true;
    });
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, CUTOFF,
        Optional.empty(), capture.progress::add, capture.results::add);
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
    assertNull(result.error());
    assertEquals("sentinel", Files.readString(occupiedFinal));
    assertNotNull(result.path());
    assertFalse(result.path().equals(occupiedFinal));
    assertTrue(Files.exists(result.path()));
    assertFalse(Files.exists(Path.of(result.path() + ".part")));
    assertEquals(1, result.records());
    assertEquals(result.path().toAbsolutePath().toString(), copied.get());
  }

  @Test
  void rejectedWorkerAfterSetupRetainsThePartAndReportsItsActualPath() throws Exception {
    LogCaptureTestSupport.MutableClock clock =
        new LogCaptureTestSupport.MutableClock(Instant.ofEpochSecond(1000));
    ExecutorService realWorker = LogCaptureTestSupport.worker("log-capture-reject-test");
    AtomicInteger executeCalls = new AtomicInteger();
    Executor rejectingAfterSetup = command -> {
      if (executeCalls.getAndIncrement() == 0) {
        realWorker.execute(command);
      } else {
        throw new RejectedExecutionException("worker is shut down");
      }
    };
    LogCaptureTestSupport.ScriptedCache cache = new LogCaptureTestSupport.ScriptedCache();
    Capture capture = new Capture();
    LogCaptureService service = new LogCaptureService(temp.resolve("apps"), false,
        ClipboardSupport.system(), clock, rejectingAfterSetup, scheduler);
    try {
      capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.TAIL,
          clock.instant(), Optional.empty(), capture.progress::add, capture.results::add);
      assertEquals(TimeUnit.SECONDS.toNanos(2), scheduler.takeDelay());
      realWorker.submit(() -> {}).get(5, TimeUnit.SECONDS);
      scheduler.runNext(); // The poll dispatch is rejected; cleanup runs off-thread.

      LogCaptureService.Result result = capture.awaitResult();
      assertEquals(LogCaptureService.Outcome.FAILED, result.outcome());
      assertNotNull(result.error());
      assertNotNull(result.path());
      assertTrue(result.path().getFileName().toString().endsWith(".log.part"));
      assertTrue(Files.exists(result.path()));
      assertEquals(0, result.records());
    } finally {
      realWorker.shutdownNow();
    }
  }

  @Test
  void rejectedNextPollCleanupReportsRecordsAlreadyInThePart() throws Exception {
    LogCaptureTestSupport.MutableClock clock =
        new LogCaptureTestSupport.MutableClock(Instant.ofEpochSecond(1000));
    ExecutorService realWorker = LogCaptureTestSupport.worker("log-capture-reject-data");
    AtomicInteger executeCalls = new AtomicInteger();
    Executor allowSetupAndFirstPoll = command -> {
      if (executeCalls.getAndIncrement() < 2) {
        realWorker.execute(command);
      } else {
        throw new RejectedExecutionException("worker is shut down");
      }
    };
    LogCaptureTestSupport.ScriptedCache cache = new LogCaptureTestSupport.ScriptedCache()
        .respond(List.of(LogCaptureTestSupport.envelope(T0 + NANOS_PER_SECOND, "one")));
    Capture capture = new Capture();
    LogCaptureService service = new LogCaptureService(temp.resolve("apps"), false,
        ClipboardSupport.system(), clock, allowSetupAndFirstPoll, scheduler);
    try {
      capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.TAIL,
          clock.instant(), Optional.empty(), capture.progress::add, capture.results::add);
      assertEquals(TimeUnit.SECONDS.toNanos(2), scheduler.takeDelay());
      realWorker.submit(() -> {}).get(5, TimeUnit.SECONDS);
      clock.advance(Duration.ofSeconds(2));
      scheduler.runNext();
      capture.awaitProgress(progress -> progress.records() == 1
          && progress.lastSuccessfulPoll() != null);

      assertEquals(TimeUnit.SECONDS.toNanos(2), scheduler.takeDelay());
      realWorker.submit(() -> {}).get(5, TimeUnit.SECONDS);
      scheduler.runNext(); // The next poll dispatch is rejected.

      LogCaptureService.Result result = capture.awaitResult();
      assertEquals(LogCaptureService.Outcome.FAILED, result.outcome());
      assertEquals(1, result.records());
      assertNotNull(result.path());
      assertTrue(result.path().getFileName().toString().endsWith(".log.part"));
      assertEquals(1, Files.readAllLines(result.path(), StandardCharsets.UTF_8).size());
      try (var files = Files.list(temp.resolve("apps"))) {
        assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".log")));
      }
    } finally {
      realWorker.shutdownNow();
    }
  }

  @Test
  void rejectedFinalizationDispatchStillClosesThePart() throws Exception {
    LogCaptureTestSupport.MutableClock clock =
        new LogCaptureTestSupport.MutableClock(Instant.ofEpochSecond(1000));
    ExecutorService realWorker = LogCaptureTestSupport.worker("log-capture-finalize-reject");
    AtomicInteger executeCalls = new AtomicInteger();
    Executor rejectingAfterSetup = command -> {
      if (executeCalls.getAndIncrement() == 0) {
        realWorker.execute(command);
      } else {
        throw new RejectedExecutionException("worker is shut down");
      }
    };
    Capture capture = new Capture();
    AtomicReference<Thread> completingThread = new AtomicReference<>();
    LogCaptureService service = new LogCaptureService(temp.resolve("apps"), false,
        ClipboardSupport.system(), clock, rejectingAfterSetup, scheduler);
    try {
      capture.handle = service.start(new LogCaptureTestSupport.ScriptedCache(), "app", "guid",
          LogCaptureService.Mode.TAIL, clock.instant(), Optional.empty(),
          capture.progress::add, result -> {
            completingThread.set(Thread.currentThread());
            capture.results.add(result);
          });
      assertEquals(TimeUnit.SECONDS.toNanos(2), scheduler.takeDelay());
      realWorker.submit(() -> {}).get(5, TimeUnit.SECONDS);
      scheduler.shutdown();

      capture.handle.stop(); // No poll is in flight, so finalization dispatch is rejected.

      LogCaptureService.Result result = capture.awaitResult();
      assertEquals(LogCaptureService.Outcome.FAILED, result.outcome());
      assertFalse(Thread.currentThread() == completingThread.get());
      assertNotNull(result.path());
      assertTrue(result.path().getFileName().toString().endsWith(".log.part"));
      assertTrue(Files.exists(result.path()));
    } finally {
      realWorker.shutdownNow();
    }
  }

  @Test
  void stopDuringTheScheduledPollTransitionStillFinalizes() throws Exception {
    CountDownLatch scheduleEntered = new CountDownLatch(1);
    CountDownLatch releaseSchedule = new CountDownLatch(1);
    LogCaptureTestSupport.ManualScheduler transitionScheduler =
        new LogCaptureTestSupport.ManualScheduler() {
          @Override
          public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
            ScheduledFuture<?> future = super.schedule(command, delay, unit);
            scheduleEntered.countDown();
            try {
              releaseSchedule.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
              Thread.currentThread().interrupt();
            }
            return future;
          }
        };
    scheduler = transitionScheduler;
    LogCaptureTestSupport.MutableClock clock =
        new LogCaptureTestSupport.MutableClock(Instant.ofEpochSecond(1000));
    Capture capture = new Capture();
    LogCaptureService service = new LogCaptureService(temp.resolve("apps"), false,
        ClipboardSupport.system(), clock, worker, transitionScheduler);
    capture.handle = service.start(new LogCaptureTestSupport.ScriptedCache(), "app", "guid",
        LogCaptureService.Mode.TAIL, clock.instant(), Optional.empty(),
        capture.progress::add, capture.results::add);
    try {
      assertTrue(scheduleEntered.await(5, TimeUnit.SECONDS));
      capture.handle.stop();
    } finally {
      releaseSchedule.countDown();
    }

    LogCaptureService.Result result = capture.awaitResult();
    assertEquals(LogCaptureService.Outcome.NO_DATA, result.outcome());
    assertNull(result.path());
  }

  @Test
  void cancellationDoesNotCopyAPartialPathToTheClipboard() throws Exception {
    AtomicReference<String> copied = new AtomicReference<>();
    LogCaptureTestSupport.BlockingCache cache = new LogCaptureTestSupport.BlockingCache();
    Capture capture = new Capture();
    LogCaptureService service = cachedService(temp.resolve("apps"), text -> {
      copied.set(text);
      return true;
    });
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.CACHED, CUTOFF,
        Optional.empty(), capture.progress::add, capture.results::add);
    assertTrue(cache.awaitEntered());
    capture.handle.cancel();
    assertTrue(cache.awaitInterrupted());
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.CANCELLED, result.outcome());
    assertNull(copied.get());
  }

  @Test
  void tailUsesBoundedOccurrenceDeduplicationWithOverlapAndLateArrivals() throws Exception {
    LogCaptureTestSupport.MutableClock clock =
        new LogCaptureTestSupport.MutableClock(Instant.ofEpochSecond(1000));
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache()
        .add(LogCaptureTestSupport.envelope(T0 + NANOS_PER_SECOND, "A"))
        .add(LogCaptureTestSupport.envelope(T0 + NANOS_PER_SECOND, "A"))
        .add(LogCaptureTestSupport.envelope(T0 + NANOS_PER_SECOND / 2, "B"));
    Capture capture = new Capture();
    LogCaptureService service = new LogCaptureService(temp.resolve("apps"), false,
        ClipboardSupport.system(), clock, worker, scheduler);
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.TAIL,
        clock.instant(), Optional.empty(), capture.progress::add, capture.results::add);

    assertEquals(TimeUnit.SECONDS.toNanos(2), scheduler.takeDelay());
    clock.advance(Duration.ofSeconds(2));
    scheduler.runNext();
    capture.awaitProgress(progress -> progress.records() == 3
        && progress.lastSuccessfulPoll() != null);

    cache.add(LogCaptureTestSupport.envelope(T0 + 3 * NANOS_PER_SECOND / 2, "late C"));
    assertEquals(TimeUnit.SECONDS.toNanos(2), scheduler.takeDelay());
    clock.advance(Duration.ofSeconds(2));
    scheduler.runNext();
    capture.awaitProgress(progress -> progress.records() == 4
        && progress.lastSuccessfulPoll() != null);

    cache.add(LogCaptureTestSupport.envelope(T0 + 9 * NANOS_PER_SECOND / 2, "new A"));
    assertEquals(TimeUnit.SECONDS.toNanos(2), scheduler.takeDelay());
    clock.advance(Duration.ofSeconds(2));
    scheduler.runNext();
    capture.awaitProgress(progress -> progress.records() == 5
        && progress.lastSuccessfulPoll() != null);

    capture.handle.stop();
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
    assertEquals(5, result.records());
    assertNotNull(result.coverageWarning());
    assertTrue(result.path().getFileName().toString().endsWith("-tail.log"));
    assertEquals(List.of("B", "A", "A", "late C", "new A"), readMessages(result.path()));

    List<long[]> reads = cache.reads();
    assertEquals(3, reads.size());
    assertEquals(T0, reads.get(0)[0]);
    assertEquals(T0 + 2 * NANOS_PER_SECOND, reads.get(0)[1]);
    assertEquals(T0, reads.get(1)[0]);
    assertEquals(T0 + 4 * NANOS_PER_SECOND, reads.get(1)[1]);
    assertEquals(T0 + 2 * NANOS_PER_SECOND, reads.get(2)[0]);
    assertEquals(T0 + 6 * NANOS_PER_SECOND, reads.get(2)[1]);
  }

  @Test
  void lastSuccessfulPollIsRecordedWhenTheFullPollCompletes() throws Exception {
    LogCaptureTestSupport.MutableClock clock =
        new LogCaptureTestSupport.MutableClock(Instant.ofEpochSecond(1000));
    LogCache cache = new LogCache() {
      @Override
      public Optional<Metadata> metadata() {
        return Optional.empty();
      }

      @Override
      public List<Envelope> read(long start, long end) {
        clock.advance(Duration.ofSeconds(5));
        return List.of(LogCaptureTestSupport.envelope(T0 + NANOS_PER_SECOND, "one"));
      }
    };
    Capture capture = new Capture();
    LogCaptureService service = new LogCaptureService(temp.resolve("apps"), false,
        ClipboardSupport.system(), clock, worker, scheduler);
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.TAIL,
        clock.instant(), Optional.empty(), capture.progress::add, capture.results::add);

    assertEquals(TimeUnit.SECONDS.toNanos(2), scheduler.takeDelay());
    clock.advance(Duration.ofSeconds(2));
    scheduler.runNext();
    LogCaptureService.Progress progress = capture.awaitProgress(
        value -> value.lastSuccessfulPoll() != null);
    assertEquals(Instant.ofEpochSecond(1007), progress.lastSuccessfulPoll());

    capture.handle.stop();
    capture.awaitResult();
  }

  @Test
  void tailRetryResumesTheFailedPageWithoutReplayingCommittedOlderRecords()
      throws Exception {
    LogCaptureTestSupport.MutableClock clock =
        new LogCaptureTestSupport.MutableClock(Instant.ofEpochSecond(1000));
    List<LogCache.Envelope> forcedPage = new ArrayList<>();
    for (int i = 0; i < 1000; i++) {
      forcedPage.add(LogCaptureTestSupport.envelope(T0 + i, "parent-" + i));
    }
    List<LogCache.Envelope> newer = List.of(
        LogCaptureTestSupport.envelope(T0 + 999, "parent-999"),
        LogCaptureTestSupport.envelope(T0 + NANOS_PER_SECOND + NANOS_PER_SECOND / 5, "new"),
        LogCaptureTestSupport.envelope(T0 + NANOS_PER_SECOND + NANOS_PER_SECOND / 4, "new"));
    LogCaptureTestSupport.ScriptedCache cache = new LogCaptureTestSupport.ScriptedCache()
        .respond(forcedPage)
        .fail(new LogCache.RetryableFailure(null, new IOException("temporary")))
        .respond(newer);
    Capture capture = new Capture();
    LogCaptureService service = new LogCaptureService(temp.resolve("apps"), false,
        ClipboardSupport.system(), clock, worker, scheduler);
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.TAIL,
        clock.instant(), Optional.empty(), capture.progress::add, capture.results::add);

    assertEquals(TimeUnit.SECONDS.toNanos(2), scheduler.takeDelay());
    clock.advance(Duration.ofSeconds(2));
    scheduler.runNext();

    assertEquals(TimeUnit.SECONDS.toNanos(2), scheduler.takeDelay());
    capture.awaitProgress(progress -> progress.state().startsWith("Retrying"));
    scheduler.runNext();
    capture.awaitProgress(progress -> progress.records() == 1002
        && progress.lastSuccessfulPoll() != null);

    capture.handle.stop();
    LogCaptureService.Result result = capture.awaitResult();
    assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
    assertEquals(1002, result.records());
    List<String> messages = readMessages(result.path());
    assertEquals("parent-0", messages.get(0));
    assertEquals(List.of("parent-999", "new", "new"), messages.subList(999, 1002));

    List<long[]> reads = cache.reads();
    assertEquals(3, reads.size());
    assertEquals(T0, reads.get(0)[0]);
    assertEquals(T0 + 2 * NANOS_PER_SECOND, reads.get(0)[1]);
    assertEquals(T0 + 999, reads.get(1)[0]);
    assertEquals(T0 + 2 * NANOS_PER_SECOND, reads.get(1)[1]);
    assertEquals(T0 + 999, reads.get(2)[0]);
    assertEquals(T0 + 2 * NANOS_PER_SECOND, reads.get(2)[1]);
    assertEquals(reads.get(1)[0], reads.get(2)[0]);
    assertEquals(reads.get(1)[1], reads.get(2)[1]);
  }

  @Test
  void boundedDownloadsStartAtTheRequestedWindowRegardlessOfMetadata() throws Exception {
    Instant now = Instant.parse("2026-12-02T20:30:00Z");
    for (LogWindow window : List.of(LogWindow.LAST_5_MINUTES, LogWindow.LAST_15_MINUTES,
        LogWindow.LAST_30_MINUTES)) {
      long start = LogCaptureTestSupport.instantNanos(window.cutoff(now).orElseThrow());
      long end = LogCaptureTestSupport.instantNanos(now);
      LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache()
          .add(LogCaptureTestSupport.envelope(start - 1, "outside"),
              LogCaptureTestSupport.envelope(start, "boundary"),
              LogCaptureTestSupport.envelope(end - 1, "inside"),
              LogCaptureTestSupport.envelope(end, "after"));
      Capture capture = new Capture();
      capture.handle = cachedService(temp.resolve(window.name())).start(cache, "app", "guid",
          LogCaptureService.Mode.CACHED, window, now,
          LogCaptureTestSupport.metadata(1, end + 1, end + 1),
          capture.progress::add, capture.results::add);
      LogCaptureService.Result result = capture.awaitResult();

      assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
      assertEquals(List.of("boundary", "inside"), readMessages(result.path()));
      assertEquals(1, cache.reads().size());
      assertEquals(start, cache.reads().get(0)[0]);
      assertEquals(end, cache.reads().get(0)[1]);
      assertNull(result.coverageWarning());
    }
  }

  @Test
  void boundedDownloadProbesOlderLogsOnceWhenMetadataIsUnavailable() throws Exception {
    Instant now = Instant.parse("2026-12-02T20:30:00Z");
    long start = LogCaptureTestSupport.instantNanos(now.minus(Duration.ofMinutes(5)));
    long end = LogCaptureTestSupport.instantNanos(now);
    LogCaptureTestSupport.RangeCache cache = new LogCaptureTestSupport.RangeCache();
    for (int i = 0; i < 1200; i++) {
      cache.add(LogCaptureTestSupport.envelope(start - 1200 + i, "outside-" + i));
    }
    cache.add(LogCaptureTestSupport.envelope(start, "inside"));
    Capture capture = new Capture();
    capture.handle = cachedService(temp.resolve("probe")).start(cache, "app", "guid",
        LogCaptureService.Mode.CACHED, LogWindow.LAST_5_MINUTES, now, Optional.empty(),
        capture.progress::add, capture.results::add);
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
    assertEquals(List.of("inside"), readMessages(result.path()));
    assertNull(result.coverageWarning());
    assertEquals(2, cache.reads().size());
    assertEquals(0, cache.reads().get(0)[0]);
    assertEquals(start, cache.reads().get(0)[1]);
    assertEquals(start, cache.reads().get(1)[0]);
    assertEquals(end, cache.reads().get(1)[1]);
  }

  @Test
  void tailRetryHonorsRetryAfterAndResumesTheSameFixedInterval() throws Exception {
    LogCaptureTestSupport.MutableClock clock =
        new LogCaptureTestSupport.MutableClock(Instant.ofEpochSecond(1000));
    LogCaptureTestSupport.ScriptedCache cache = new LogCaptureTestSupport.ScriptedCache()
        .fail(new LogCache.RetryableFailure("7", new IOException("temporary")))
        .respond(List.of(LogCaptureTestSupport.envelope(T0 + NANOS_PER_SECOND, "after retry")));
    Capture capture = new Capture();
    LogCaptureService service = new LogCaptureService(temp.resolve("apps"), false,
        ClipboardSupport.system(), clock, worker, scheduler);
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.TAIL,
        clock.instant(), Optional.empty(), capture.progress::add, capture.results::add);

    assertEquals(TimeUnit.SECONDS.toNanos(2), scheduler.takeDelay());
    clock.advance(Duration.ofSeconds(2));
    scheduler.runNext();
    assertEquals(TimeUnit.SECONDS.toNanos(7), scheduler.takeDelay());
    capture.awaitProgress(progress -> progress.state().startsWith("Retrying"));

    scheduler.runNext();
    capture.awaitProgress(progress -> progress.records() == 1
        && progress.lastSuccessfulPoll() != null);

    capture.handle.stop();
    LogCaptureService.Result result = capture.awaitResult();
    assertEquals(LogCaptureService.Outcome.COMPLETE, result.outcome());
    assertEquals(1, result.records());
    assertEquals(2, cache.reads().size());
    assertEquals(T0, cache.reads().get(0)[0]);
    assertEquals(T0 + 2 * NANOS_PER_SECOND, cache.reads().get(0)[1]);
    assertEquals(cache.reads().get(0)[0], cache.reads().get(1)[0]);
    assertEquals(cache.reads().get(0)[1], cache.reads().get(1)[1]);
  }

  @Test
  void tailStopsAfterFiveRetriesWithSafeFailure() throws Exception {
    LogCaptureTestSupport.MutableClock clock =
        new LogCaptureTestSupport.MutableClock(Instant.ofEpochSecond(1000));
    LogCaptureTestSupport.ScriptedCache cache = new LogCaptureTestSupport.ScriptedCache();
    for (int i = 0; i < 6; i++) {
      cache.fail(new LogCache.RetryableFailure(null, new IOException("temporary")));
    }
    Capture capture = new Capture();
    LogCaptureService service = new LogCaptureService(temp.resolve("apps"), false,
        ClipboardSupport.system(), clock, worker, scheduler);
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.TAIL,
        clock.instant(), Optional.empty(), capture.progress::add, capture.results::add);

    assertEquals(TimeUnit.SECONDS.toNanos(2), scheduler.takeDelay());
    clock.advance(Duration.ofSeconds(2));
    long[] expected = {2, 4, 8, 16, 30};
    for (long seconds : expected) {
      scheduler.runNext();
      assertEquals(TimeUnit.SECONDS.toNanos(seconds), scheduler.takeDelay());
    }
    scheduler.runNext();
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.FAILED, result.outcome());
    assertTrue(result.error().getMessage().contains("five retries"));
    assertEquals(6, cache.reads().size());
    assertTrue(result.path().getFileName().toString().endsWith(".log.part"));
    assertTrue(Files.exists(result.path()));
  }

  @Test
  void stoppingDuringRetryBackoffCancelsTheNextPoll() throws Exception {
    LogCaptureTestSupport.MutableClock clock =
        new LogCaptureTestSupport.MutableClock(Instant.ofEpochSecond(1000));
    LogCaptureTestSupport.ScriptedCache cache = new LogCaptureTestSupport.ScriptedCache()
        .fail(new LogCache.RetryableFailure(null, new IOException("temporary")));
    Capture capture = new Capture();
    LogCaptureService service = new LogCaptureService(temp.resolve("apps"), false,
        ClipboardSupport.system(), clock, worker, scheduler);
    capture.handle = service.start(cache, "app", "guid", LogCaptureService.Mode.TAIL,
        clock.instant(), Optional.empty(), capture.progress::add, capture.results::add);

    assertEquals(TimeUnit.SECONDS.toNanos(2), scheduler.takeDelay());
    clock.advance(Duration.ofSeconds(2));
    scheduler.runNext();
    assertEquals(TimeUnit.SECONDS.toNanos(2), scheduler.takeDelay());

    capture.handle.stop();
    LogCaptureService.Result result = capture.awaitResult();

    assertEquals(LogCaptureService.Outcome.NO_DATA, result.outcome());
    assertEquals(1, cache.reads().size());
    assertNull(result.path());
  }

  @Test
  void cachedWindowFiltersInUtcFormatsLocalTimeCapsLinesAndReportsBufferTruncation()
      throws Exception {
    Instant nowUtc = Instant.parse("2026-12-02T20:30:00Z");
    java.time.ZoneId newYork = java.time.ZoneId.of("America/New_York");
    LogCaptureTestSupport.MutableClock nyClock =
        (LogCaptureTestSupport.MutableClock) new LogCaptureTestSupport.MutableClock(nowUtc)
            .withZone(newYork);

    // 1) Buffer starts at 20:28:15Z (15:28:15 in NY), newer than 5m cutoff (20:25:00Z),
    //    and has 7 lines total while safety cap is 5 lines.
    long base = Instant.parse("2026-12-02T20:28:15Z").getEpochSecond() * NANOS_PER_SECOND;
    LogCaptureTestSupport.RangeCache shortBuf = new LogCaptureTestSupport.RangeCache();
    for (int i = 0; i < 5; i++) {
      shortBuf.add(LogCaptureTestSupport.envelope(base + i * NANOS_PER_SECOND, "msg-" + i));
    }
    shortBuf.add(LogCaptureTestSupport.envelope(
        base + 6 * NANOS_PER_SECOND, "boom\n\tat com.example.Svc.call(Svc.java:21)"));

    LogCaptureService cappedService = new LogCaptureService(
        temp.resolve("capped"), false, ClipboardSupport.system(), nyClock, worker, scheduler,
        Duration.ofSeconds(2), 5);
    Capture first = new Capture();
    first.handle = cappedService.start(shortBuf, "app", "guid", LogCaptureService.Mode.CACHED,
        LogWindow.LAST_5_MINUTES, nowUtc, Optional.empty(),
        first.progress::add, first.results::add);
    LogCaptureService.Result cappedResult = first.awaitResult();

    assertEquals(LogCaptureService.Outcome.COMPLETE, cappedResult.outcome());
    List<String> written = Files.readAllLines(cappedResult.path(), StandardCharsets.UTF_8);
    assertEquals(5, written.size(), written.toString());
    assertTrue(written.get(0).startsWith("2026-12-02T15:28:17.000-05:00 [APP/instance-1] OUT msg-2"),
        written.get(0));
    assertTrue(written.get(3).contains("boom"), written.get(3));
    assertEquals("    at com.example.Svc.call(Svc.java:21)", written.get(4));
    assertNotNull(cappedResult.coverageWarning());
    assertTrue(cappedResult.coverageWarning().contains(
        "Buffer starts at 15:28:15, which is later than the requested window. "
            + "For older logs use Splunk or the CF web app."),
        cappedResult.coverageWarning());
    assertTrue(cappedResult.coverageWarning().contains("Capped at the last 5 of 7 matching lines"),
        cappedResult.coverageWarning());

    // 2) Buffer has only 45m-old logs -> 5m window yields NO_DATA and no truncation warning
    long stale = nowUtc.minus(Duration.ofMinutes(45)).getEpochSecond() * NANOS_PER_SECOND;
    LogCaptureTestSupport.RangeCache staleBuf = new LogCaptureTestSupport.RangeCache()
        .add(LogCaptureTestSupport.envelope(stale, "stale-only"));
    Capture second = new Capture();
    second.handle = cappedService.start(staleBuf, "app", "guid", LogCaptureService.Mode.CACHED,
        LogWindow.LAST_5_MINUTES, nowUtc, Optional.empty(),
        second.progress::add, second.results::add);
    LogCaptureService.Result emptyWindow = second.awaitResult();

    assertEquals(LogCaptureService.Outcome.NO_DATA, emptyWindow.outcome());
    assertNull(emptyWindow.path());
    assertNull(emptyWindow.coverageWarning());
  }

  private LogCaptureService cachedService(Path appsDir) {
    return cachedService(appsDir, false, text -> true);
  }

  private LogCaptureService cachedService(Path appsDir, ClipboardSupport clipboard) {
    return cachedService(appsDir, true, clipboard);
  }

  private LogCaptureService cachedService(Path appsDir, boolean copyToClipboard,
      ClipboardSupport clipboard) {
    return new LogCaptureService(appsDir, copyToClipboard, clipboard,
        new LogCaptureTestSupport.MutableClock(CUTOFF), worker, scheduler);
  }

  private LogCaptureService cachedService(Path appsDir, boolean copyToClipboard,
      ClipboardSupport clipboard, Duration clipboardTimeout) {
    return new LogCaptureService(appsDir, copyToClipboard, clipboard,
        new LogCaptureTestSupport.MutableClock(CUTOFF), worker, scheduler, clipboardTimeout);
  }

  private static List<Long> readTimestamps(Path path) throws IOException {
    List<Long> timestamps = new ArrayList<>();
    for (RecentLogsFilter.LogEntry entry : RecentLogsFilter.parseText(
        Files.readString(path, StandardCharsets.UTF_8))) {
      timestamps.add(LogCaptureService.epochNanos(entry.timestamp()));
    }
    return timestamps;
  }

  private static List<String> readMessages(Path path) throws IOException {
    List<String> messages = new ArrayList<>();
    for (RecentLogsFilter.LogEntry entry : RecentLogsFilter.parseText(
        Files.readString(path, StandardCharsets.UTF_8))) {
      String rest = entry.headerAndFirstLine();
      int closeBracket = rest.indexOf(']');
      if (closeBracket >= 0) {
        String afterSource = rest.substring(closeBracket + 1).stripLeading();
        int spaceAfterType = afterSource.indexOf(' ');
        rest = spaceAfterType >= 0 ? afterSource.substring(spaceAfterType + 1) : "";
      }
      if (entry.continuationLines().isEmpty()) {
        messages.add(rest);
      } else {
        List<String> joined = new ArrayList<>(1 + entry.continuationLines().size());
        joined.add(rest);
        joined.addAll(entry.continuationLines());
        messages.add(String.join("\n", joined));
      }
    }
    return messages;
  }

  private static final class Capture {
    private final BlockingQueue<LogCaptureService.Progress> progress = new LinkedBlockingQueue<>();
    private final BlockingQueue<LogCaptureService.Result> results = new LinkedBlockingQueue<>();
    private LogCaptureService.Handle handle;

    LogCaptureService.Result awaitResult() throws InterruptedException {
      LogCaptureService.Result result = results.poll(5, TimeUnit.SECONDS);
      if (result == null) {
        throw new AssertionError("Timed out waiting for the capture result");
      }
      return result;
    }

    LogCaptureService.Progress awaitProgress(Predicate<LogCaptureService.Progress> predicate)
        throws InterruptedException {
      return LogCaptureTestSupport.await(progress, predicate, "capture progress");
    }
  }
}
