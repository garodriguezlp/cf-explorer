package cf.explorer.catalog;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Looks up the runtime status of STARTED apps with bounded concurrency and a short-lived cache
 * keyed by app GUID. A failed lookup yields {@link AppStatus#UNKNOWN} and is never cached.
 */
public final class AppStatusService {
  private static final Logger LOG = LoggerFactory.getLogger(AppStatusService.class);
  public static final int DEFAULT_CONCURRENCY = 6;
  public static final Duration DEFAULT_TTL = Duration.ofSeconds(60);

  /** Returns the per-instance states of the app's web process; runs on a status thread. */
  @FunctionalInterface
  public interface InstanceSource {
    List<String> instanceStates(String appGuid) throws IOException, InterruptedException;
  }

  private record Entry(AppStatus status, long atNanos) {}

  private final InstanceSource source;
  private final long ttlNanos;
  private final LongSupplier nanoClock;
  private final ExecutorService pool;
  private final Map<String, Entry> cache = new ConcurrentHashMap<>();

  public AppStatusService(InstanceSource source) {
    this(source, DEFAULT_CONCURRENCY, DEFAULT_TTL, System::nanoTime);
  }

  public AppStatusService(InstanceSource source, int maxConcurrency, Duration ttl,
      LongSupplier nanoClock) {
    if (maxConcurrency < 1) {
      throw new IllegalArgumentException("maxConcurrency must be positive");
    }
    this.source = Objects.requireNonNull(source);
    this.ttlNanos = Objects.requireNonNull(ttl).toNanos();
    this.nanoClock = Objects.requireNonNull(nanoClock);
    AtomicInteger counter = new AtomicInteger();
    this.pool = Executors.newFixedThreadPool(maxConcurrency, runnable -> {
      Thread thread = new Thread(runnable, "cf-app-status-" + counter.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    });
  }

  /** Drops the cached status of one app, e.g. after a start, stop, or restart. */
  public void invalidate(String appGuid) {
    cache.remove(appGuid);
  }

  /**
   * Reports the status of every STARTED app to {@code sink}: fresh cache hits immediately and the
   * rest as queued lookups complete. Other apps need no lookup and are skipped. The sink is called on
   * the calling thread or a status thread, so it must hand work to the render thread itself.
   * Queued lookups are skipped once {@code wanted} turns false.
   *
   * @param fresh bypass the cache
   */
  public void track(List<ApplicationCatalog.App> apps, boolean fresh, BooleanSupplier wanted,
      BiConsumer<String, AppStatus> sink) {
    Objects.requireNonNull(wanted);
    Objects.requireNonNull(sink);
    for (ApplicationCatalog.App app : apps) {
      if (!AppStatus.needsInstanceStates(app)) {
        continue;
      }
      Entry hit = fresh ? null : cache.get(app.guid());
      if (hit != null && nanoClock.getAsLong() - hit.atNanos() < ttlNanos) {
        sink.accept(app.guid(), hit.status());
        continue;
      }
      try {
        pool.execute(() -> lookup(app.guid(), wanted, sink));
      } catch (RejectedExecutionException ex) {
        sink.accept(app.guid(), AppStatus.UNKNOWN);
      }
    }
  }

  private void lookup(String guid, BooleanSupplier wanted, BiConsumer<String, AppStatus> sink) {
    if (!wanted.getAsBoolean()) {
      return;
    }
    AppStatus status;
    try {
      status = AppStatus.fromInstanceStates(source.instanceStates(guid));
      if (status.kind() != AppStatus.Kind.UNKNOWN) {
        cache.put(guid, new Entry(status, nanoClock.getAsLong()));
      }
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      return;
    } catch (IOException | RuntimeException ex) {
      LOG.debug("Runtime status lookup failed for app {}", guid, ex);
      status = AppStatus.UNKNOWN;
    }
    if (wanted.getAsBoolean()) {
      sink.accept(guid, status);
    }
  }
}
