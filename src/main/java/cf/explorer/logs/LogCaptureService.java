package cf.explorer.logs;

import cf.explorer.catalog.CloudFoundryException;
import cf.explorer.io.ClipboardSupport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Captures an application's Log Cache log records into a profile-isolated plain-text UTF-8 file.
 *
 * <p>{@link #start} is safe to call on the render thread: file creation, HTTP reads, writes,
 * flushing, finalization, and clipboard submission run on {@code worker}. Clipboard providers are
 * optional and may block, so the path copy runs on a single daemon thread with a bounded wait
 * after publication. Tail polling is scheduled through {@code scheduler} with at most one poll
 * scheduled or in flight. The returned {@link Handle} is non-blocking and idempotent. A cancelled
 * in-flight HTTP read is interrupted, while disk writes, flushes, closes, and renames are never
 * interrupted.
 *
 * <p>Progress and result objects contain only capture metadata: never log payloads, credentials,
 * or raw exception messages.
 */
public final class LogCaptureService {
  private static final Logger LOG = LoggerFactory.getLogger(LogCaptureService.class);

  static final long NANOS_PER_SECOND = 1_000_000_000L;
  static final long TAIL_OVERLAP_NANOS = 2 * NANOS_PER_SECOND;
  static final Duration POLL_INTERVAL = Duration.ofSeconds(2);
  static final String TAIL_WARNING =
      "Tail capture is best-effort; records that arrive late or are evicted can be missing.";
  static final String TRUNCATION_WARNING =
      "Log Cache returned a full 1,000-envelope batch with the same timestamp; "
          + "the capture may be truncated.";
  private static final Duration DEFAULT_CLIPBOARD_TIMEOUT = Duration.ofSeconds(2);
  private static final ScheduledThreadPoolExecutor CLIPBOARD_EXECUTOR =
      createClipboardExecutor();

  private final Path appsDir;
  private final boolean copyToClipboard;
  private final ClipboardSupport clipboard;
  private final Clock clock;
  private final Executor worker;
  private final ScheduledExecutorService scheduler;
  private final Duration clipboardTimeout;
  private final int maxCachedLines;

  public LogCaptureService(Path appsDir, boolean copyToClipboard, ClipboardSupport clipboard,
      Clock clock, Executor worker, ScheduledExecutorService scheduler) {
    this(appsDir, copyToClipboard, clipboard, clock, worker, scheduler,
        DEFAULT_CLIPBOARD_TIMEOUT, RecentLogsFilter.DEFAULT_MAX_LINES);
  }

  public LogCaptureService(Path appsDir, boolean copyToClipboard, ClipboardSupport clipboard,
      Clock clock, Executor worker, ScheduledExecutorService scheduler, int maxCachedLines) {
    this(appsDir, copyToClipboard, clipboard, clock, worker, scheduler,
        DEFAULT_CLIPBOARD_TIMEOUT, maxCachedLines);
  }

  LogCaptureService(Path appsDir, boolean copyToClipboard, ClipboardSupport clipboard,
      Clock clock, Executor worker, ScheduledExecutorService scheduler,
      Duration clipboardTimeout) {
    this(appsDir, copyToClipboard, clipboard, clock, worker, scheduler,
        clipboardTimeout, RecentLogsFilter.DEFAULT_MAX_LINES);
  }

  LogCaptureService(Path appsDir, boolean copyToClipboard, ClipboardSupport clipboard,
      Clock clock, Executor worker, ScheduledExecutorService scheduler,
      Duration clipboardTimeout, int maxCachedLines) {
    this.appsDir = Objects.requireNonNull(appsDir, "appsDir");
    this.copyToClipboard = copyToClipboard;
    this.clipboard = Objects.requireNonNull(clipboard, "clipboard");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.worker = Objects.requireNonNull(worker, "worker");
    this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    this.clipboardTimeout = Objects.requireNonNull(clipboardTimeout, "clipboardTimeout");
    if (maxCachedLines < 1) {
      throw new IllegalArgumentException("maxCachedLines must be >= 1");
    }
    this.maxCachedLines = maxCachedLines;
  }

  public int maxCachedLines() {
    return maxCachedLines;
  }

  private static ScheduledThreadPoolExecutor createClipboardExecutor() {
    ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, runnable -> {
      Thread thread = new Thread(runnable, "cf-log-clipboard");
      thread.setDaemon(true);
      return thread;
    });
    executor.setRemoveOnCancelPolicy(true);
    executor.setKeepAliveTime(30, TimeUnit.SECONDS);
    executor.allowCoreThreadTimeOut(true);
    return executor;
  }

  /**
   * Starts a capture using {@link LogWindow#FULL_BUFFER} for cached downloads. Never performs
   * blocking work and never throws for operational failures; failures arrive via {@code onResult}.
   */
  public Handle start(LogCache cache, String appName, String appGuid, Mode mode, Instant startedAt,
      Optional<LogCache.Metadata> before, Consumer<Progress> onProgress,
      Consumer<Result> onResult) {
    return start(cache, appName, appGuid, mode, LogWindow.FULL_BUFFER, startedAt, before,
        onProgress, onResult);
  }

  /**
   * Starts a capture with an explicit {@link LogWindow} for {@link Mode#CACHED}. Never performs
   * blocking work and never throws for operational failures; failures arrive via {@code onResult}.
   */
  public Handle start(LogCache cache, String appName, String appGuid, Mode mode, LogWindow window,
      Instant startedAt, Optional<LogCache.Metadata> before, Consumer<Progress> onProgress,
      Consumer<Result> onResult) {
    Objects.requireNonNull(cache, "cache");
    Objects.requireNonNull(appName, "appName");
    Objects.requireNonNull(appGuid, "appGuid");
    Objects.requireNonNull(mode, "mode");
    Objects.requireNonNull(window, "window");
    Objects.requireNonNull(startedAt, "startedAt");
    Objects.requireNonNull(before, "before");
    CaptureSession session = new CaptureSession(cache, appName, appGuid, mode, window, startedAt,
        before, onProgress != null ? onProgress : progress -> { },
        onResult != null ? onResult : result -> { });
    session.begin();
    return session;
  }

  public enum Mode {
    CACHED,
    TAIL
  }

  public interface Handle {
    /** Tail: finalize normally. Cached: cancel and keep the partial file. */
    void stop();

    /** Cancel and keep whatever records were already flushed to the partial file. */
    void cancel();
  }

  public record Progress(String state, Path path, long records, long bytes,
      Instant lastSuccessfulPoll) {
    public Progress {
      Objects.requireNonNull(state, "state");
    }
  }

  public enum Outcome {
    COMPLETE,
    NO_DATA,
    CANCELLED,
    FAILED
  }

  public record Result(Outcome outcome, Path path, long records, long bytes,
      Long oldestTimestamp, Long newestTimestamp, String coverageWarning, Throwable error,
      boolean clipboardCopied, boolean clipboardFailed) {
    public Result {
      Objects.requireNonNull(outcome, "outcome");
    }
  }

  private enum IoPhase {
    IDLE,
    READING,
    WRITING
  }

  private record Interval(long start, long end, boolean probe) {
    Interval(long start, long end) {
      this(start, end, false);
    }
  }

  private record CappedLine(String text, long envelopeId, long timestampNanos) {}

  private final class CaptureSession implements Handle {
    private final LogCache cache;
    private final String appName;
    private final String appGuid;
    private final Mode mode;
    private final LogWindow window;
    private final Instant startedAt;
    private final Optional<LogCache.Metadata> before;
    private final Consumer<Progress> onProgress;
    private final Consumer<Result> onResult;

    private final Object lock = new Object();
    private volatile boolean stopRequested;
    private volatile boolean cancelRequested;
    private volatile boolean terminal;
    private boolean workerActive;
    private boolean workQueued;
    private ScheduledFuture<?> scheduled;
    private IoPhase ioPhase = IoPhase.IDLE;
    private Thread httpThread;
    private volatile boolean readInterrupted;

    // Only the current worker (or its rejected-dispatch replacement) accesses capture data.
    private AppLogWriter writer;
    private boolean setupDone;
    private boolean finished;
    private final Deque<Interval> pending = new ArrayDeque<>();
    private final Deque<CappedLine> cachedTailBuffer = new ArrayDeque<>();
    private Instant windowCutoffUtc;
    private Instant oldestBufferedUtc;
    private int totalMatchingLines;
    private long envelopeSequence;
    private String bufferWindowWarning;
    private String lineCapWarning;
    private long cutoff;
    private long tailStart;
    private long cursor;
    private boolean tailPollInProgress;
    private long pollEnd;
    private Instant lastSuccessfulPoll;
    private int retries;
    private TailDeduplicator deduplicator;
    private boolean truncation;
    private String evictionWarning;
    private Long oldestTimestamp;
    private Long newestTimestamp;

    private CaptureSession(LogCache cache, String appName, String appGuid, Mode mode,
        LogWindow window, Instant startedAt, Optional<LogCache.Metadata> before,
        Consumer<Progress> onProgress, Consumer<Result> onResult) {
      this.cache = cache;
      this.appName = appName;
      this.appGuid = appGuid;
      this.mode = mode;
      this.window = window;
      this.startedAt = startedAt;
      this.before = before;
      this.onProgress = onProgress;
      this.onResult = onResult;
    }

    private void begin() {
      dispatchWork();
    }

    @Override
    public void stop() {
      requestStop(mode == Mode.CACHED);
    }

    @Override
    public void cancel() {
      requestStop(true);
    }

    private void requestStop(boolean cancel) {
      ScheduledFuture<?> scheduledToCancel;
      boolean idle;
      synchronized (lock) {
        if (finished || terminal || stopRequested) {
          return;
        }
        stopRequested = true;
        if (cancel) {
          cancelRequested = true;
        }
        if (ioPhase == IoPhase.READING && httpThread != null) {
          readInterrupted = true;
          httpThread.interrupt();
        }
        scheduledToCancel = scheduled;
        scheduled = null;
        idle = !workerActive;
        if (!idle) {
          workQueued = true;
        }
      }
      if (scheduledToCancel != null) {
        scheduledToCancel.cancel(false);
      }
      if (idle) {
        dispatchWork();
      }
    }

    private void dispatchWork() {
      synchronized (lock) {
        if (finished || terminal) {
          return;
        }
        if (workerActive) {
          workQueued = true;
          return;
        }
        workerActive = true;
      }
      try {
        worker.execute(this::runWorker);
      } catch (RuntimeException ex) {
        Thread cleanup = new Thread(() -> finish(Outcome.FAILED,
            safeFailure(ex, "Could not continue the app log capture worker.")),
            "cf-log-capture-cleanup");
        cleanup.setDaemon(true);
        cleanup.start();
      }
    }

    private void runWorker() {
      while (true) {
        try {
          runStep();
        } catch (Throwable error) {
          if (isStopCaused(error)) {
            finishStopped();
          } else {
            finishFailure(error);
          }
        }
        synchronized (lock) {
          if (!terminal && workQueued) {
            workQueued = false;
            continue;
          }
          workerActive = false;
          return;
        }
      }
    }

    private void runStep() throws IOException {
      if (terminal) {
        return;
      }
      if (!setupDone) {
        doSetup();
        if (terminal) {
          return;
        }
        if (mode == Mode.TAIL) {
          if (stopRequested) {
            finishStopped();
            return;
          }
          scheduleNextPoll();
          return;
        }
      }
      if (mode == Mode.CACHED) {
        runCached();
      } else {
        runTail();
      }
    }

    private void doSetup() {
      try {
        writer = AppLogWriter.create(appsDir, appName, appGuid, mode == Mode.TAIL, startedAt,
            clock.getZone());
        setupDone = true;
        emitProgress("Preparing app log capture");
        long startNanos = epochNanos(startedAt);
        if (mode == Mode.CACHED) {
          cutoff = startNanos;
          windowCutoffUtc = window.cutoff(startedAt).orElse(null);
          long start = windowCutoffUtc == null || !windowCutoffUtc.isAfter(Instant.EPOCH)
              ? 0 : epochNanos(windowCutoffUtc);
          if (windowCutoffUtc != null && before.isPresent() && before.get().count() > 0) {
            oldestBufferedUtc = instantOfNanos(before.get().oldestTimestamp());
          } else if (windowCutoffUtc != null && start > 0) {
            pending.addLast(new Interval(0, start, true));
          }
          pending.addLast(new Interval(start, cutoff));
        } else {
          tailStart = startNanos;
          cursor = tailStart;
          deduplicator = new TailDeduplicator();
        }
      } catch (Throwable error) {
        finishFailure(error);
      }
    }

    private void runCached() throws IOException {
      emitProgress("Downloading cached logs");
      while (true) {
        if (stopRequested) {
          finishStopped();
          return;
        }
        Interval interval = pending.peekFirst();
        if (interval == null) {
          finishCachedComplete();
          return;
        }
        if (interval.start() >= interval.end()) {
          pending.removeFirst();
          continue;
        }
        List<LogCache.Envelope> envelopes;
        try {
          envelopes = read(interval.start(), interval.end());
        } catch (LogCache.RetryableFailure retryable) {
          if (retries < RetryAfter.maxRetries()) {
            retries++;
            scheduleRetry(retryable, retries);
            return;
          }
          throw new CloudFoundryException(
              "Log Cache did not become available after five retries.", retryable);
        } catch (InterruptedException interrupted) {
          if (stopRequested) {
            finishStopped();
            return;
          }
          throw new CloudFoundryException(
              "The app log capture was interrupted before it completed.", interrupted);
        }
        retries = 0;
        pending.removeFirst();
        if (stopRequested) {
          finishStopped();
          return;
        }
        if (interval.probe()) {
          if (!envelopes.isEmpty()) {
            oldestBufferedUtc = instantOfNanos(envelopes.get(0).timestamp());
          }
        } else {
          processEnvelopes(envelopes, interval, pending);
        }
        emitProgress("Downloading cached logs");
      }
    }

    private void finishCachedComplete() throws IOException {
      if (stopRequested) {
        finishStopped();
        return;
      }
      if (totalMatchingLines > maxCachedLines && writer != null) {
        applyCachedSafetyCap();
      }
      bufferWindowWarning = RecentLogsFilter.formatBufferTruncationNotice(
          window, startedAt, oldestBufferedUtc, clock.getZone());
      emitProgress("Checking Log Cache for possible eviction");
      compareMetadata();
      if (stopRequested) {
        finishStopped();
        return;
      }
      finish(Outcome.COMPLETE, null);
    }

    private void applyCachedSafetyCap() throws IOException {
      List<String> cappedLines = new ArrayList<>(cachedTailBuffer.size());
      Set<Long> distinctEnvelopes = new HashSet<>();
      Long cappedOldest = null;
      Long cappedNewest = null;
      for (CappedLine item : cachedTailBuffer) {
        cappedLines.add(item.text());
        distinctEnvelopes.add(item.envelopeId());
        if (cappedOldest == null || item.timestampNanos() < cappedOldest) {
          cappedOldest = item.timestampNanos();
        }
        if (cappedNewest == null || item.timestampNanos() > cappedNewest) {
          cappedNewest = item.timestampNanos();
        }
      }
      markWriting();
      try {
        writer.replaceWithLines(cappedLines, distinctEnvelopes.size());
        writer.flush();
        oldestTimestamp = cappedOldest;
        newestTimestamp = cappedNewest;
        lineCapWarning = RecentLogsFilter.formatLineCapNotice(
            cappedLines.size(), totalMatchingLines, maxCachedLines);
      } finally {
        markIdle();
      }
    }

    private void runTail() throws IOException {
      if (stopRequested) {
        finishStopped();
        return;
      }
      if (!tailPollInProgress) {
        Instant now;
        long end;
        try {
          now = clock.instant();
          end = epochNanos(now);
        } catch (RuntimeException error) {
          throw new CloudFoundryException("The tail capture time range is out of range.", error);
        }
        long overlapStart = cursor > TAIL_OVERLAP_NANOS ? cursor - TAIL_OVERLAP_NANOS : 0;
        long start = Math.max(tailStart, overlapStart);
        if (end <= start) {
          scheduleNextPoll();
          return;
        }
        deduplicator.pruneBefore(start);
        pollEnd = end;
        pending.clear();
        pending.addLast(new Interval(start, end));
        tailPollInProgress = true;
        retries = 0;
      }

      emitProgress("Polling Log Cache for new logs");
      while (!pending.isEmpty()) {
        if (stopRequested) {
          finishStopped();
          return;
        }
        Interval interval = pending.peekFirst();
        List<LogCache.Envelope> envelopes;
        try {
          envelopes = read(interval.start(), interval.end());
        } catch (LogCache.RetryableFailure retryable) {
          if (retries < RetryAfter.maxRetries()) {
            retries++;
            scheduleRetry(retryable, retries);
            return;
          }
          throw new CloudFoundryException(
              "Log Cache did not become available after five retries.", retryable);
        } catch (InterruptedException interrupted) {
          if (stopRequested) {
            finishStopped();
            return;
          }
          throw new CloudFoundryException(
              "The tail capture was interrupted before it completed.", interrupted);
        }
        retries = 0;
        pending.removeFirst();
        if (stopRequested) {
          finishStopped();
          return;
        }
        processEnvelopes(envelopes, interval, pending);
        emitProgress("Tailing new logs");
      }

      if (stopRequested) {
        finishStopped();
        return;
      }
      cursor = Math.max(cursor, pollEnd);
      lastSuccessfulPoll = clock.instant();
      tailPollInProgress = false;
      long nextStart = Math.max(tailStart,
          cursor > TAIL_OVERLAP_NANOS ? cursor - TAIL_OVERLAP_NANOS : 0);
      deduplicator.pruneBefore(nextStart);
      emitProgress("Waiting for new logs");
      scheduleNextPoll();
    }

    private void processEnvelopes(List<LogCache.Envelope> envelopes, Interval interval,
        Deque<Interval> queue) throws IOException {
      List<LogCache.Envelope> rows = envelopes == null ? List.of() : envelopes;
      if (rows.size() >= LogCache.LIMIT) {
        long last = rows.get(rows.size() - 1).timestamp();
        int boundary = rows.size() - 1;
        while (boundary > 0 && rows.get(boundary - 1).timestamp() == last) {
          boundary--;
        }
        if (boundary == 0) {
          truncation = true;
          throw new CloudFoundryException(TRUNCATION_WARNING);
        }
        writeTailAware(rows.subList(0, boundary));
        queue.addFirst(new Interval(last, interval.end()));
        return;
      }
      writeTailAware(rows);
    }

    private void writeTailAware(List<LogCache.Envelope> rows) throws IOException {
      if (mode == Mode.TAIL) {
        TailDeduplicator.Plan plan = deduplicator.plan(rows);
        writeRows(plan.toWrite());
        plan.commit();
      } else {
        List<LogCache.Envelope> matching = new ArrayList<>(rows.size());
        for (LogCache.Envelope envelope : rows) {
          Instant envUtc = instantOfNanos(envelope.timestamp());
          if (oldestBufferedUtc == null || envUtc.isBefore(oldestBufferedUtc)) {
            oldestBufferedUtc = envUtc;
          }
          if (windowCutoffUtc == null || !envUtc.isBefore(windowCutoffUtc)) {
            matching.add(envelope);
          }
        }
        writeRows(matching);
      }
    }

    private void writeRows(List<LogCache.Envelope> rows) throws IOException {
      if (rows.isEmpty()) {
        return;
      }
      markWriting();
      try {
        for (LogCache.Envelope envelope : rows) {
          writer.writeEnvelope(envelope);
          if (oldestTimestamp == null || envelope.timestamp() < oldestTimestamp) {
            oldestTimestamp = envelope.timestamp();
          }
          if (newestTimestamp == null || envelope.timestamp() > newestTimestamp) {
            newestTimestamp = envelope.timestamp();
          }
          if (mode == Mode.CACHED) {
            long envId = ++envelopeSequence;
            List<String> formatted = RecentLogsFilter.formatEnvelopeLines(
                envelope, clock.getZone());
            totalMatchingLines += formatted.size();
            for (String line : formatted) {
              cachedTailBuffer.addLast(new CappedLine(line, envId, envelope.timestamp()));
              if (cachedTailBuffer.size() > maxCachedLines) {
                cachedTailBuffer.removeFirst();
              }
            }
          }
        }
        writer.flush();
      } finally {
        markIdle();
      }
    }

    private List<LogCache.Envelope> read(long start, long end)
        throws IOException, InterruptedException {
      enterRead();
      try {
        List<LogCache.Envelope> envelopes = cache.read(start, end);
        return envelopes == null ? List.of() : envelopes;
      } finally {
        exitRead();
      }
    }

    private LogCache.Metadata readMetadata() throws IOException, InterruptedException {
      enterRead();
      try {
        return cache.metadata().orElse(null);
      } finally {
        exitRead();
      }
    }

    private void compareMetadata() {
      if (before.isEmpty() || writer == null) {
        return;
      }
      try {
        LogCache.Metadata after = readMetadata();
        if (after != null && after.oldestTimestamp() > before.get().oldestTimestamp()) {
          evictionWarning = "Advertised Log Cache oldest timestamp advanced from "
              + instantLabel(before.get().oldestTimestamp()) + " to "
              + instantLabel(after.oldestTimestamp())
              + "; older logs may have been evicted and the download may contain gaps.";
        }
      } catch (InterruptedException interrupted) {
        // Advisory only; stopping is handled by the caller after this returns.
      } catch (IOException | RuntimeException ignored) {
        // Metadata is advisory and never invalidates an otherwise complete download.
      }
    }

    private void enterRead() throws InterruptedException {
      synchronized (lock) {
        if (stopRequested) {
          throw new InterruptedException("App log capture stopped");
        }
        readInterrupted = false;
        ioPhase = IoPhase.READING;
        httpThread = Thread.currentThread();
      }
    }

    private void exitRead() {
      synchronized (lock) {
        ioPhase = IoPhase.IDLE;
        httpThread = null;
        Thread.interrupted();
      }
    }

    private void markWriting() {
      synchronized (lock) {
        readInterrupted = false;
        ioPhase = IoPhase.WRITING;
        Thread.interrupted();
      }
    }

    private void markIdle() {
      synchronized (lock) {
        ioPhase = IoPhase.IDLE;
      }
    }

    private void scheduleNextPoll() {
      schedule(POLL_INTERVAL);
    }

    private void scheduleRetry(LogCache.RetryableFailure failure, int retryNumber) {
      Duration delay = RetryAfter.delay(failure, retryNumber, clock.instant());
      emitProgress("Retrying Log Cache in " + Math.max(0, delay.toSeconds())
          + "s (retry " + retryNumber + " of " + RetryAfter.maxRetries() + ")");
      schedule(delay);
    }

    private void schedule(Duration delay) {
      if (terminal) {
        return;
      }
      if (stopRequested) {
        dispatchWork();
        return;
      }
      ScheduledFuture<?> future;
      try {
        future = scheduler.schedule(this::onScheduled,
            RetryAfter.toNanosSaturated(delay), TimeUnit.NANOSECONDS);
      } catch (RuntimeException error) {
        if (stopRequested) {
          finishStopped();
        } else {
          finishFailure(error);
        }
        return;
      }
      boolean cancelNow = false;
      synchronized (lock) {
        if (terminal || stopRequested) {
          cancelNow = true;
        } else {
          ScheduledFuture<?> previous = scheduled;
          if (previous != null) {
            previous.cancel(false);
          }
          scheduled = future;
        }
      }
      if (cancelNow) {
        future.cancel(false);
        dispatchWork();
      }
    }

    private void onScheduled() {
      synchronized (lock) {
        scheduled = null;
      }
      dispatchWork();
    }

    private void emitProgress(String state) {
      if (terminal || stopRequested) {
        return;
      }
      Progress progress = new Progress(state,
          writer == null ? null : writer.partPath(),
          writer == null ? 0 : writer.records(),
          writer == null ? 0 : writer.bytes(),
          lastSuccessfulPoll);
      try {
        onProgress.accept(progress);
      } catch (RuntimeException error) {
        LOG.debug("App log progress callback failed", error);
      }
    }

    private void finishStopped() {
      if (mode == Mode.CACHED || cancelRequested) {
        finish(Outcome.CANCELLED, null);
      } else {
        finish(Outcome.COMPLETE, null);
      }
    }

    private boolean isStopCaused(Throwable error) {
      if (!stopRequested) {
        return false;
      }
      if (readInterrupted) {
        return true;
      }
      for (Throwable current = error; current != null; current = current.getCause()) {
        if (current instanceof InterruptedException
            || current instanceof java.nio.channels.ClosedByInterruptException) {
          return true;
        }
      }
      return false;
    }

    private void finishFailure(Throwable error) {
      finish(Outcome.FAILED,
          safeFailure(error, "Could not capture application logs."));
    }

    private void finish(Outcome requestedOutcome, Throwable requestedError) {
      synchronized (lock) {
        if (finished || terminal) {
          return;
        }
        finished = true;
        if (requestedOutcome == Outcome.COMPLETE && stopRequested
            && (mode == Mode.CACHED || cancelRequested)) {
          requestedOutcome = Outcome.CANCELLED;
        }
      }
      Outcome outcome = requestedOutcome;
      Throwable error = requestedError;
      Path resultPath = writer == null ? null : writer.partPath();
      boolean clipboardCopied = false;
      boolean clipboardFailed = false;

      markWriting();
      try {
        if (writer != null) {
          try {
            if (outcome == Outcome.COMPLETE) {
              if (writer.records() == 0) {
                writer.discard();
                resultPath = null;
                outcome = Outcome.NO_DATA;
              } else {
                resultPath = writer.publish();
              }
            } else {
              writer.close();
              resultPath = existingPath(writer.partPath());
            }
          } catch (IOException | RuntimeException failure) {
            Throwable safe = safeFailure(failure,
                "Could not finalize the app log capture file.");
            if (outcome != Outcome.FAILED || error == null) {
              outcome = Outcome.FAILED;
              error = safe;
            }
            resultPath = existingPath(writer.partPath());
          }
        } else if (outcome == Outcome.COMPLETE) {
          outcome = Outcome.FAILED;
          error = new CloudFoundryException("Could not create the app log capture file.");
        }
      } finally {
        markIdle();
      }

      if (outcome == Outcome.COMPLETE && resultPath != null && copyToClipboard) {
        clipboardCopied = copyPathToClipboard(resultPath);
        clipboardFailed = !clipboardCopied;
      }

      long finalRecords = writer == null ? 0 : writer.records();
      long finalBytes = writer == null ? 0 : writer.bytes();
      Long finalOldest = finalRecords > 0 ? oldestTimestamp : null;
      Long finalNewest = finalRecords > 0 ? newestTimestamp : null;
      Result result = new Result(outcome, resultPath, finalRecords, finalBytes, finalOldest,
          finalNewest, warning(), error, clipboardCopied, clipboardFailed);

      synchronized (lock) {
        terminal = true;
        workQueued = false;
        ScheduledFuture<?> future = scheduled;
        scheduled = null;
        if (future != null) {
          future.cancel(false);
        }
      }
      LOG.info("App log capture finished: mode={} window={} outcome={} records={} bytes={} path={}",
          mode, window, outcome, finalRecords, finalBytes, resultPath);
      if (error != null) {
        LOG.debug("App log capture failure", error);
      }
      invokeResult(result);
    }

    private String warning() {
      List<String> warnings = new ArrayList<>();
      if (bufferWindowWarning != null) {
        warnings.add(bufferWindowWarning);
      }
      if (lineCapWarning != null) {
        warnings.add(lineCapWarning);
      }
      if (truncation) {
        warnings.add(TRUNCATION_WARNING);
      }
      if (evictionWarning != null) {
        warnings.add(evictionWarning);
      }
      if (mode == Mode.TAIL) {
        warnings.add(TAIL_WARNING);
      }
      return warnings.isEmpty() ? null : String.join(" ", warnings);
    }

    private void invokeResult(Result result) {
      try {
        onResult.accept(result);
      } catch (RuntimeException error) {
        LOG.debug("App log result callback failed", error);
      }
    }

    private boolean copyPathToClipboard(Path path) {
      Future<Boolean> copy;
      try {
        copy = CLIPBOARD_EXECUTOR.submit(
            () -> clipboard.copy(path.toAbsolutePath().toString()));
      } catch (RuntimeException failure) {
        LOG.debug("Copying the app log path to the clipboard could not start", failure);
        return false;
      }
      long timeoutMillis;
      try {
        timeoutMillis = Math.max(1L, clipboardTimeout.toMillis());
      } catch (ArithmeticException overflow) {
        timeoutMillis = Long.MAX_VALUE;
      }
      try {
        return Boolean.TRUE.equals(copy.get(timeoutMillis, TimeUnit.MILLISECONDS));
      } catch (TimeoutException timeout) {
        copy.cancel(true);
        LOG.debug("Copying the app log path to the clipboard timed out after {} ms",
            timeoutMillis);
        return false;
      } catch (InterruptedException interrupted) {
        copy.cancel(true);
        Thread.currentThread().interrupt();
        return false;
      } catch (ExecutionException | RuntimeException failure) {
        copy.cancel(true);
        LOG.debug("Copying the app log path to the clipboard failed", failure);
        return false;
      }
    }

    private Path existingPath(Path path) {
      return path != null && Files.exists(path, LinkOption.NOFOLLOW_LINKS) ? path : null;
    }
  }

  static long epochNanos(Instant instant) {
    try {
      return Math.addExact(Math.multiplyExact(instant.getEpochSecond(), NANOS_PER_SECOND),
          instant.getNano());
    } catch (ArithmeticException error) {
      throw new IllegalArgumentException("Instant is outside the nanosecond range", error);
    }
  }

  private static Instant instantOfNanos(long nanos) {
    return Instant.ofEpochSecond(Math.floorDiv(nanos, NANOS_PER_SECOND),
        Math.floorMod(nanos, NANOS_PER_SECOND));
  }

  private static String instantLabel(long nanos) {
    return instantOfNanos(nanos).toString();
  }

  private static CloudFoundryException safeFailure(Throwable error, String fallback) {
    if (error instanceof CloudFoundryException safe) {
      return safe;
    }
    if (error instanceof InterruptedException) {
      return new CloudFoundryException(
          "The app log capture was interrupted before it completed.", error);
    }
    return new CloudFoundryException(fallback, error);
  }
}
