package cf.explorer.catalog;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class AppStatusServiceTest {
  private static ApplicationCatalog.App app(String guid, String state) {
    return new ApplicationCatalog.App(guid, "same-name", state, "s-" + guid, "space", "o",
        "org", "2024-01-01", "2024-01-02");
  }

  @Test
  void derivesStatusFromInstanceStates() {
    assertEquals(AppStatus.Kind.RUNNING,
        AppStatus.fromInstanceStates(List.of("RUNNING", "RUNNING")).kind());
    assertEquals(AppStatus.Kind.CRASHED,
        AppStatus.fromInstanceStates(List.of("CRASHED")).kind());
    AppStatus crashedSome = AppStatus.fromInstanceStates(List.of("RUNNING", "CRASHED", "RUNNING"));
    assertEquals(AppStatus.Kind.CRASHED, crashedSome.kind());
    assertEquals("CRASHED 2/3", crashedSome.label());
    assertEquals("STARTING 1/3",
        AppStatus.fromInstanceStates(List.of("RUNNING", "STARTING", "DOWN")).label());
    assertEquals("DEGRADED 1/2",
        AppStatus.fromInstanceStates(List.of("RUNNING", "DOWN")).label());
    assertEquals(AppStatus.UNKNOWN, AppStatus.fromInstanceStates(List.of()));
    assertEquals(AppStatus.UNKNOWN, AppStatus.fromInstanceStates(null));
  }

  @Test
  void failuresBecomeUnknownAndAreNotCached() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    AppStatusService service = new AppStatusService(guid -> {
      calls.incrementAndGet();
      throw new IOException("forbidden");
    }, 2, Duration.ofMinutes(1), System::nanoTime);
    Map<String, AppStatus> results = new ConcurrentHashMap<>();
    CountDownLatch done = new CountDownLatch(2);
    var sink = (java.util.function.BiConsumer<String, AppStatus>) (guid, status) -> {
      results.put(guid, status);
      done.countDown();
    };
    service.track(List.of(app("a", "STARTED")), false, () -> true, sink);
    service.track(List.of(app("a", "STARTED")), false, () -> true, sink);
    assertTrue(done.await(5, TimeUnit.SECONDS));
    assertEquals(AppStatus.UNKNOWN, results.get("a"));
    assertEquals(2, calls.get());
  }

  @Test
  void stoppedAppsNeedNoCallAndStatusIsKeyedByGuid() throws Exception {
    Map<String, AppStatus> results = new ConcurrentHashMap<>();
    CountDownLatch done = new CountDownLatch(2);
    List<String> called = new java.util.concurrent.CopyOnWriteArrayList<>();
    AppStatusService service = new AppStatusService(guid -> {
      called.add(guid);
      return guid.equals("one") ? List.of("RUNNING") : List.of("CRASHED");
    });
    service.track(List.of(app("one", "STARTED"), app("two", "STARTED"), app("three", "STOPPED")),
        false, () -> true, (guid, status) -> {
          results.put(guid, status);
          done.countDown();
        });
    assertTrue(done.await(5, TimeUnit.SECONDS));
    assertEquals(AppStatus.Kind.RUNNING, results.get("one").kind());
    assertEquals(AppStatus.Kind.CRASHED, results.get("two").kind());
    assertFalse(called.contains("three"));
  }

  @Test
  void limitsConcurrencyAndUsesCacheUntilItExpires() throws Exception {
    AtomicInteger active = new AtomicInteger();
    AtomicInteger peak = new AtomicInteger();
    AtomicInteger calls = new AtomicInteger();
    AtomicLong clock = new AtomicLong();
    AppStatusService service = new AppStatusService(guid -> {
      peak.accumulateAndGet(active.incrementAndGet(), Math::max);
      calls.incrementAndGet();
      Thread.sleep(20);
      active.decrementAndGet();
      return List.of("RUNNING");
    }, 3, Duration.ofSeconds(60), clock::get);
    List<ApplicationCatalog.App> apps = java.util.stream.IntStream.range(0, 24)
        .mapToObj(i -> app("g" + i, "STARTED")).toList();

    CountDownLatch first = new CountDownLatch(apps.size());
    service.track(apps, false, () -> true, (guid, status) -> first.countDown());
    assertTrue(first.await(10, TimeUnit.SECONDS));
    assertTrue(peak.get() <= 3, "peak concurrency " + peak.get());
    assertEquals(24, calls.get());

    AtomicInteger cached = new AtomicInteger();
    service.track(apps, false, () -> true, (guid, status) -> cached.incrementAndGet());
    assertEquals(24, cached.get());
    assertEquals(24, calls.get());

    clock.set(Duration.ofSeconds(61).toNanos());
    CountDownLatch expired = new CountDownLatch(apps.size());
    service.track(apps, false, () -> true, (guid, status) -> expired.countDown());
    assertTrue(expired.await(10, TimeUnit.SECONDS));
    assertEquals(48, calls.get());
  }

  @Test
  void skipsQueuedLookupsOnceNoLongerWanted() throws Exception {
    AtomicInteger calls = new AtomicInteger();
    AppStatusService service = new AppStatusService(guid -> {
      calls.incrementAndGet();
      return List.of("RUNNING");
    }, 1, Duration.ofMinutes(1), System::nanoTime);
    service.track(List.of(app("a", "STARTED"), app("b", "STARTED")), false, () -> false,
        (guid, status) -> fail("stale result delivered"));
    Thread.sleep(100);
    assertEquals(0, calls.get());
  }
}
