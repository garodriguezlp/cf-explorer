package cf.explorer.logs;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Delayed;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/** Deterministic fakes shared by the log capture tests. */
final class LogCaptureTestSupport {
  static final long NANOS_PER_SECOND = 1_000_000_000L;

  private LogCaptureTestSupport() {}

  static LogCache.Envelope envelope(long timestamp, String message) {
    return envelope(timestamp, "app-guid", "instance-1", message);
  }

  static LogCache.Envelope envelope(long timestamp, String sourceId, String instanceId,
      String message) {
    return new LogCache.Envelope(timestamp, sourceId, instanceId,
        java.util.Map.of("source", "test"), null, "OUT", message);
  }

  static long instantNanos(Instant instant) {
    return LogCaptureService.epochNanos(instant);
  }

  static <T> T await(BlockingQueue<T> queue, Predicate<T> predicate, String description)
      throws InterruptedException {    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (true) {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) {
        throw new AssertionError("Timed out waiting for " + description);
      }
      T value = queue.poll(remaining, TimeUnit.NANOSECONDS);
      if (value == null) {
        throw new AssertionError("Timed out waiting for " + description);
      }
      if (predicate.test(value)) {
        return value;
      }
    }
  }

  static final class MutableClock extends Clock {
    private final AtomicReferenceHolder now;
    private final ZoneId zone;

    MutableClock(Instant now) {
      this(new AtomicReferenceHolder(now), ZoneOffset.UTC);
    }

    private MutableClock(AtomicReferenceHolder now, ZoneId zone) {
      this.now = now;
      this.zone = zone;
    }

    void advance(Duration duration) {
      now.set(now.get().plus(duration));
    }

    @Override
    public ZoneId getZone() {
      return zone;
    }

    @Override
    public Clock withZone(ZoneId newZone) {
      return new MutableClock(now, newZone);
    }

    @Override
    public Instant instant() {
      return now.get();
    }

    private static final class AtomicReferenceHolder {
      private final java.util.concurrent.atomic.AtomicReference<Instant> value;

      AtomicReferenceHolder(Instant initial) {
        value = new java.util.concurrent.atomic.AtomicReference<>(initial);
      }

      Instant get() {
        return value.get();
      }

      void set(Instant next) {
        value.set(next);
      }
    }
  }

  /** Collects scheduled work and delays; tests decide when a scheduled task runs. */
  static class ManualScheduler implements ScheduledExecutorService {
    private final BlockingQueue<Task> tasks = new LinkedBlockingQueue<>();
    private final BlockingQueue<Long> delays = new LinkedBlockingQueue<>();
    private final AtomicBoolean shutdown = new AtomicBoolean();

    long takeDelay() throws InterruptedException {
      Long delay = delays.poll(5, TimeUnit.SECONDS);
      if (delay == null) {
        throw new AssertionError("Timed out waiting for a scheduled delay");
      }
      return delay;
    }

    void runNext() throws InterruptedException {
      while (true) {
        Task task = tasks.poll(5, TimeUnit.SECONDS);
        if (task == null) {
          throw new AssertionError("Timed out waiting for a scheduled task");
        }
        if (!task.future.isCancelled()) {
          task.command.run();
          return;
        }
      }
    }

    int pendingTasks() {
      return tasks.size();
    }

    private ScheduledFuture<?> enqueue(Runnable command, long delay, TimeUnit unit) {
      if (shutdown.get()) {
        throw new RejectedExecutionException("scheduler is shut down");
      }
      ManualFuture<?> future = new ManualFuture<>();
      long nanos = Math.max(0, unit.toNanos(delay));
      tasks.add(new Task(command, future));
      delays.add(nanos);
      return future;
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
      return enqueue(command, delay, unit);
    }

    @Override
    public <V> ScheduledFuture<V> schedule(Callable<V> callable, long delay, TimeUnit unit) {
      ManualFuture<V> future = new ManualFuture<>();
      if (shutdown.get()) {
        throw new RejectedExecutionException("scheduler is shut down");
      }
      long nanos = Math.max(0, unit.toNanos(delay));
      tasks.add(new Task(() -> {
        try {
          future.value = callable.call();
        } catch (Exception ex) {
          future.failure = ex;
        }
      }, future));
      delays.add(nanos);
      return future;
    }

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay,
        long period, TimeUnit unit) {
      throw new UnsupportedOperationException();
    }

    @Override
    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay,
        long delay, TimeUnit unit) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void shutdown() {
      shutdown.set(true);
    }

    @Override
    public List<Runnable> shutdownNow() {
      shutdown.set(true);
      List<Runnable> pending = new ArrayList<>();
      tasks.forEach(task -> pending.add(task.command));
      tasks.clear();
      return pending;
    }

    @Override
    public boolean isShutdown() {
      return shutdown.get();
    }

    @Override
    public boolean isTerminated() {
      return shutdown.get() && tasks.isEmpty();
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
      return isTerminated();
    }

    @Override
    public <T> Future<T> submit(Callable<T> task) {
      @SuppressWarnings("unchecked")
      Future<T> future = (Future<T>) enqueue(() -> {
        try {
          task.call();
        } catch (Exception ignored) {
          // The production service never submits callables to this fake.
        }
      }, 0, TimeUnit.NANOSECONDS);
      return future;
    }

    @Override
    public <T> Future<T> submit(Runnable task, T result) {
      return submit(() -> {
        task.run();
        return result;
      });
    }

    @Override
    public Future<?> submit(Runnable task) {
      return submit(task, null);
    }

    @Override
    public <T> List<Future<T>> invokeAll(java.util.Collection<? extends Callable<T>> tasks) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T> List<Future<T>> invokeAll(java.util.Collection<? extends Callable<T>> tasks,
        long timeout, TimeUnit unit) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T> T invokeAny(java.util.Collection<? extends Callable<T>> tasks) {
      throw new UnsupportedOperationException();
    }

    @Override
    public <T> T invokeAny(java.util.Collection<? extends Callable<T>> tasks, long timeout,
        TimeUnit unit) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void execute(Runnable command) {
      enqueue(command, 0, TimeUnit.NANOSECONDS);
    }

    private record Task(Runnable command, ManualFuture<?> future) {}

    private static final class ManualFuture<T> implements ScheduledFuture<T> {
      private volatile boolean cancelled;
      private volatile T value;
      private volatile Exception failure;

      @Override
      public long getDelay(TimeUnit unit) {
        return 0;
      }

      @Override
      public int compareTo(Delayed other) {
        return 0;
      }

      @Override
      public boolean cancel(boolean mayInterruptIfRunning) {
        cancelled = true;
        return true;
      }

      @Override
      public boolean isCancelled() {
        return cancelled;
      }

      @Override
      public boolean isDone() {
        return cancelled || value != null || failure != null;
      }

      @Override
      public T get() throws InterruptedException, ExecutionException {
        if (failure != null) {
          throw new ExecutionException(failure);
        }
        return value;
      }

      @Override
      public T get(long timeout, TimeUnit unit)
          throws InterruptedException, ExecutionException, TimeoutException {
        return get();
      }
    }
  }

  /** Serves a mutable in-memory data set with Log Cache range/limit semantics. */
  static final class RangeCache implements LogCache {
    private final List<Envelope> data = new CopyOnWriteArrayList<>();
    private final List<long[]> reads = new CopyOnWriteArrayList<>();
    private final Deque<Optional<Metadata>> metadataResponses = new ConcurrentLinkedDeque<>();
    private volatile Optional<Metadata> defaultMetadata = Optional.empty();
    private final AtomicInteger metadataCalls = new AtomicInteger();

    RangeCache add(Envelope... envelopes) {
      for (Envelope envelope : envelopes) {
        data.add(envelope);
      }
      return this;
    }

    RangeCache metadata(Optional<Metadata> metadata) {
      defaultMetadata = metadata;
      return this;
    }

    RangeCache metadataResponse(Optional<Metadata> metadata) {
      metadataResponses.add(metadata);
      return this;
    }

    List<long[]> reads() {
      return List.copyOf(reads);
    }

    int metadataCalls() {
      return metadataCalls.get();
    }

    @Override
    public Optional<Metadata> metadata() {
      metadataCalls.incrementAndGet();
      Optional<Metadata> response = metadataResponses.pollFirst();
      return response != null ? response : defaultMetadata;
    }

    @Override
    public List<Envelope> read(long start, long end) {
      reads.add(new long[] {start, end});
      return data.stream()
          .filter(envelope -> envelope.timestamp() >= start && envelope.timestamp() < end)
          .sorted(Comparator.comparingLong(Envelope::timestamp))
          .limit(LIMIT)
          .toList();
    }
  }

  /** Returns scripted responses or failures in order. */
  static final class ScriptedCache implements LogCache {
    private final BlockingQueue<Object> responses = new LinkedBlockingQueue<>();
    private final List<long[]> reads = new CopyOnWriteArrayList<>();
    private final Deque<Optional<Metadata>> metadataResponses = new ConcurrentLinkedDeque<>();
    private volatile Optional<Metadata> defaultMetadata = Optional.empty();

    ScriptedCache respond(List<Envelope> envelopes) {
      responses.add(envelopes);
      return this;
    }

    ScriptedCache fail(Throwable failure) {
      responses.add(failure);
      return this;
    }

    ScriptedCache metadata(Optional<Metadata> metadata) {
      defaultMetadata = metadata;
      return this;
    }

    ScriptedCache metadataResponse(Optional<Metadata> metadata) {
      metadataResponses.add(metadata);
      return this;
    }

    List<long[]> reads() {
      return List.copyOf(reads);
    }

    @Override
    public Optional<Metadata> metadata() {
      Optional<Metadata> response = metadataResponses.pollFirst();
      return response != null ? response : defaultMetadata;
    }

    @Override
    public List<Envelope> read(long start, long end) throws IOException, InterruptedException {
      reads.add(new long[] {start, end});
      Object response = responses.poll();
      if (response == null) {
        return List.of();
      }
      if (response instanceof IOException io) {
        throw io;
      }
      if (response instanceof InterruptedException interrupted) {
        throw interrupted;
      }
      if (response instanceof RuntimeException runtime) {
        throw runtime;
      }
      @SuppressWarnings("unchecked")
      List<Envelope> envelopes = (List<Envelope>) response;
      return envelopes;
    }
  }

  /** Blocks inside read until cancelled and records the interrupt. */
  static final class BlockingCache implements LogCache {
    private final CountDownLatch entered = new CountDownLatch(1);
    private final CountDownLatch interrupted = new CountDownLatch(1);
    private final List<long[]> reads = new CopyOnWriteArrayList<>();

    boolean awaitEntered() throws InterruptedException {
      return entered.await(5, TimeUnit.SECONDS);
    }

    boolean awaitInterrupted() throws InterruptedException {
      return interrupted.await(5, TimeUnit.SECONDS);
    }

    List<long[]> reads() {
      return List.copyOf(reads);
    }

    @Override
    public Optional<Metadata> metadata() {
      return Optional.empty();
    }

    @Override
    public List<Envelope> read(long start, long end) throws InterruptedException {
      reads.add(new long[] {start, end});
      entered.countDown();
      try {
        new CountDownLatch(1).await();
        return List.of();
      } catch (InterruptedException ex) {
        interrupted.countDown();
        throw ex;
      }
    }
  }

  static ExecutorService worker(String name) {
    return java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
      Thread thread = new Thread(runnable, name);
      thread.setDaemon(true);
      return thread;
    });
  }

  static Optional<LogCache.Metadata> metadata(long count, long oldest, long newest) {
    return Optional.of(new LogCache.Metadata(count, oldest, newest, null));
  }
}
