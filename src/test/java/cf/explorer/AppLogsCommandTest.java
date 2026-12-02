package cf.explorer;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.catalog.CloudFoundryCatalogClient;
import cf.explorer.export.EnvExportService;
import cf.explorer.io.ClipboardSupport;
import cf.explorer.keystore.KeystoreService;
import cf.explorer.logs.LogCache;
import cf.explorer.logs.LogCaptureService;
import cf.explorer.model.ShellPage;
import cf.explorer.model.ShellState;
import cf.explorer.ui.ApplicationCatalogPage;
import cf.explorer.ui.ShellView;
import com.github.tomakehurst.wiremock.WireMockServer;
import dev.tamboui.buffer.Buffer;
import dev.tamboui.layout.Rect;
import dev.tamboui.terminal.Frame;
import dev.tamboui.toolkit.Toolkit;
import dev.tamboui.toolkit.element.DefaultRenderContext;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.tui.event.KeyModifiers;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class AppLogsCommandTest {
  private static final ApplicationCatalog.App APP = app("guid-before", "production");
  private static final String PAYLOAD = "these logs are sensitive\nsecond line";
  private static final String UNSAFE_ERROR = "raw metadata response contents";

  @TempDir Path temp;
  private final ManualScheduler timers = new ManualScheduler();
  private final Queue<Runnable> worker = new ArrayDeque<>();
  private final Queue<Runnable> render = new ArrayDeque<>();
  private final List<String> targets = new ArrayList<>();
  private final List<String> clipboard = new ArrayList<>();
  private final ApplicationCatalogPage catalog = new ApplicationCatalogPage();
  private final AtomicBoolean quit = new AtomicBoolean();
  private ShellState state;
  private Path appLogs;
  private FakeCache cache;

  @AfterEach
  void shutdown() {
    timers.shutdownNow();
  }

  @Test
  void failedMetadataDoesNotDisableDefaultDownloadOrRetargetAfterRedeployment() throws Exception {
    setup(Optional.empty(), true);
    state.type('/');
    assertFalse(state.suggestions().stream().anyMatch(c -> c.name().equals("logs")));
    state.cancel();
    catalog.loaded(new ApplicationCatalog(1, 1, List.of(APP)));
    command("/logs");
    assertTrue(screen().contains("Loading Log Cache metadata for billing-api"));
    assertTrue(targets.isEmpty(), "no metadata lookup on the render thread");
    catalog.loaded(new ApplicationCatalog(1, 1, List.of(app("guid-after", "other-space"))));
    drain();

    String chooser = screen();
    assertTrue(chooser.contains("Org: finance"), chooser);
    assertTrue(chooser.contains("Space: production"), chooser);
    assertTrue(chooser.contains("Profile: example"), chooser);
    assertTrue(chooser.contains("Cache metadata unavailable"), chooser);
    assertFalse(chooser.contains(UNSAFE_ERROR), chooser);
    assertTrue(chooser.contains("> Download cached logs"), chooser);
    assertTrue(chooser.contains("Tail new logs"), chooser);

    // Selecting Download cached logs opens the time-window selector (Last 5 minutes default)
    press(KeyCode.ENTER);
    assertTrue(screen().contains("> Last 5 minutes (default)"));
    press(KeyCode.ENTER);
    assertTrue(cache.starts.isEmpty(), "no log reads on the render thread");
    assertFalse(Files.exists(appLogs), "no file creation on the render thread");
    drain();
    String summary = screen();
    assertTrue(summary.contains("Downloaded available cached logs (Last 5 minutes)"), summary);
    assertTrue(summary.contains("Captured oldest:"), summary);
    assertTrue(summary.contains("Records written: 1"), summary);
    assertTrue(summary.contains("File path copied to clipboard."), summary);
    assertFalse(summary.contains("these logs are sensitive"), summary);
    assertEquals(List.of("guid-before"), targets);
    assertEquals(2, cache.starts.size());
    assertEquals(0L, cache.starts.get(0));
    assertTrue(cache.starts.get(1) > 0, "download starts at the selected window");
    Path output = onlyOutput();
    assertTrue(output.getFileName().toString().endsWith("-cached.log"));
    String written = Files.readString(output);
    assertTrue(written.contains("these logs are sensitive\nsecond line"), written);
    assertFalse(written.contains("source_id"), "plain-text lines without JSON envelope");
    assertEquals(List.of(output.toString()), clipboard);
  }

  @Test
  void presentsAdvisoryMetadataAndDiscardsSetupCompletedAfterNavigation() {
    setup(Optional.of(new LogCache.Metadata(12, 1, 2_000_000_001, 3L)), false);
    catalog.loaded(new ApplicationCatalog(1, 1, List.of(APP)));
    command("/logs");
    worker.remove().run();
    ShellPage newer = () -> Toolkit.text("Newer page");
    state.openPage(newer);
    drain();
    assertSame(newer, state.activePage());
    state.back();
    command("/logs");
    drain();

    String chooser = screen();
    assertTrue(chooser.contains("Advertised oldest: 1970-01-01T00:00:00.000Z"), chooser);
    assertTrue(chooser.contains("Advertised newest: 1970-01-01T00:00:02.000Z"), chooser);
    assertTrue(chooser.contains("Span: PT2S"), chooser);
    assertTrue(chooser.contains("12 logs + metrics"), chooser);
    assertTrue(chooser.contains("older logs may already be gone"), chooser);
  }

  @ParameterizedTest
  @EnumSource(value = KeyCode.class, names = {"ENTER", "ESCAPE"})
  void tailStopsInPlaceAndShowsResult(KeyCode stopKey) throws Exception {
    setup(Optional.empty(), false);
    tailOnePoll();
    press(stopKey);
    assertTrue(screen().contains("Closing capture"));
    drain();
    String summary = screen();
    assertTrue(summary.contains("Stopped tailing; saved captured logs"), summary);
    assertTrue(summary.contains("Records written: 1"), summary);
    assertEquals(List.of(onlyOutput().toString()), clipboard);
    assertEquals(1, cache.starts.size());
  }

  @Test
  void backStopsTailButOnlyItsOwnStatusCanBeReplaced() throws Exception {
    setup(Optional.empty(), false);
    tailOnePoll();
    command("/back");
    assertSame(catalog, state.activePage());
    assertTrue(state.status().contains("Closing app log capture"));
    drain();
    assertEquals("", state.status());
    assertEquals(onlyOutput().toString(), state.backgroundNotice().path());
  }

  @Test
  void backThenImmediateCommandEntryKeepsTheDetachedResultAndItsPath() throws Exception {
    setup(Optional.empty(), false);
    tailOnePoll();
    command("/back");
    state.type('/');
    state.type('r');
    assertNull(state.backgroundNotice());
    drain();
    Path output = onlyOutput();
    assertEquals("r", state.command());
    assertSame(catalog, state.activePage());
    assertEquals(output.toString(), state.backgroundNotice().path());
    assertEquals(ShellState.StatusKind.SUCCESS, state.backgroundNotice().kind());
    String completion = screen();
    assertTrue(completion.contains("Stopped tailing; saved captured logs"), completion);
    assertTrue(completion.contains(output.toString()), completion);
    assertEquals(List.of(output.toString()), clipboard);
  }

  @Test
  void anUnexpectedHttp200CannotBecomeASuccessfulEmptyTailPoll() throws Exception {
    WireMockServer server = new WireMockServer(wireMockConfig().dynamicPort());
    server.start();
    try {
      server.stubFor(post(urlEqualTo("/oauth/token"))
          .willReturn(okJson("{\"access_token\":\"test-token\"}")));
      server.stubFor(get(urlEqualTo("/")).willReturn(okJson(
          "{\"links\":{\"log_cache\":{\"href\":\"" + server.baseUrl() + "\"}}}")));
      server.stubFor(get(urlEqualTo("/api/v1/meta")).willReturn(okJson("{\"meta\":{}}")));
      String read = "/api/v1/read/" + APP.guid();
      server.stubFor(get(urlPathEqualTo(read)).willReturn(okJson(
          "{\"status\":\"error\",\"message\":\"" + UNSAFE_ERROR + "\"}")));

      CloudFoundryCatalogClient client = new CloudFoundryCatalogClient(
          server.baseUrl(), server.baseUrl(), "test-user", "test-password");
      setup(guid -> LogCache.forApp(client, guid));
      catalog.loaded(new ApplicationCatalog(1, 1, List.of(APP)));
      command("/logs");
      drain();
      press(KeyCode.DOWN);
      press(KeyCode.ENTER);
      drain();
      timers.fire();
      drain();

      String result = screen();
      assertTrue(result.contains("App log capture failed"), result);
      assertFalse(result.contains("No log records captured"), result);
      assertFalse(result.contains(UNSAFE_ERROR), result);
      assertNull(state.activePage().activity());
      assertTrue(timers.queue.isEmpty(), "protocol failures must not retry or advance");
      assertTrue(onlyOutput().toString().endsWith(".part"));
      assertTrue(clipboard.isEmpty());
      server.verify(1, getRequestedFor(urlPathEqualTo(read)));
    } finally {
      server.stop();
    }
  }

  @Test
  void tailHonorsRetryAfterAndStopsAfterFiveUnsuccessfulTokenRefreshRetries() throws Exception {
    WireMockServer server = new WireMockServer(wireMockConfig().dynamicPort());
    server.start();
    try {
      String uaa = "/oauth/token";
      String read = "/api/v1/read/" + APP.guid();
      server.stubFor(post(urlEqualTo(uaa)).inScenario("token").whenScenarioStateIs(STARTED)
          .willSetStateTo("refreshing").willReturn(okJson("{\"access_token\":\"stale-token\"}")));
      server.stubFor(post(urlEqualTo(uaa)).inScenario("token").whenScenarioStateIs("refreshing")
          .willReturn(aResponse().withStatus(503).withHeader("Retry-After", "9")));
      server.stubFor(get(urlEqualTo("/")).willReturn(okJson(
          "{\"links\":{\"log_cache\":{\"href\":\"" + server.baseUrl() + "\"}}}")));
      server.stubFor(get(urlEqualTo("/api/v1/meta")).willReturn(okJson("{\"meta\":{}}")));
      server.stubFor(get(urlPathEqualTo(read))
          .withHeader("Authorization", equalTo("Bearer stale-token"))
          .willReturn(aResponse().withStatus(401)));

      CloudFoundryCatalogClient client = new CloudFoundryCatalogClient(
          server.baseUrl(), server.baseUrl(), "test-user", "test-password");
      setup(guid -> LogCache.forApp(client, guid));
      catalog.loaded(new ApplicationCatalog(1, 1, List.of(APP)));
      command("/logs");
      drain();
      press(KeyCode.DOWN);
      press(KeyCode.ENTER);
      drain();
      timers.fire();
      drain();
      for (int retry = 1; retry <= 5; retry++) {
        assertTrue(screen().contains("Retrying Log Cache in 9s (retry " + retry + " of 5)"));
        assertTrue(screen().contains("Last successful poll: Not yet"));
        timers.fireAfter(9);
        drain();
      }

      String summary = screen();
      assertTrue(summary.contains("App log capture failed"), summary);
      assertTrue(summary.contains("after five retries"), summary);
      assertFalse(summary.contains("stale-token"), summary);
      assertTrue(timers.queue.isEmpty());
      assertTrue(clipboard.isEmpty());
      assertEquals(1, server.findAll(getRequestedFor(urlPathEqualTo(read))).stream()
          .map(event -> event.getUrl()).distinct().count(), "all retries use the fixed failed range");
      server.verify(7, postRequestedFor(urlEqualTo(uaa)));
    } finally {
      server.stop();
    }
  }

  @Test
  void lateResultCannotReplaceANewerViewOrStatus() throws Exception {
    setup(Optional.empty(), false);
    tailOnePoll();
    ShellPage newer = () -> Toolkit.text("Another view");
    state.openPage(newer);
    state.showStatus("Newer status");
    drain();
    assertSame(newer, state.activePage());
    assertEquals("Newer status", state.status());
    assertEquals(onlyOutput().toString(), state.backgroundNotice().path());
    assertTrue(onlyOutput().getFileName().toString().endsWith("-tail.log"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void quitWaitsForTailFinalizationEvenIfAlreadyNavigatedAway(boolean backFirst) throws Exception {
    setup(Optional.empty(), false);
    tailOnePoll();
    if (backFirst) {
      command("/back");
      command("/quit");
    } else {
      ShellView.handleKey(KeyEvent.ofChar('c', KeyModifiers.CTRL), state, () -> quit.set(true));
    }
    assertTrue(state.quitRequested());
    assertFalse(quit.get(), "renderer must not quit while cleanup is pending");
    if (backFirst) {
      assertTrue(state.status().contains("Finishing background cleanup"));
    }
    assertTrue(state.quitNotices().isEmpty());
    drain();
    assertTrue(quit.get());
    assertTrue(state.quitNotices().stream()
        .anyMatch(notice -> notice.contains("Stopped tailing; saved captured logs")));
    assertTrue(state.quitNotices().stream().anyMatch(notice -> notice.contains("-tail.log")));
    assertTrue(onlyOutput().getFileName().toString().endsWith("-tail.log"));
  }

  @Test
  void cachedDownloadShowsPresetsFullBufferWarningTruncationNoticeAndPlainTextFile()
      throws Exception {
    java.time.Instant fixedNow = java.time.Instant.parse("2026-12-02T20:30:00Z");
    java.time.ZoneId newYork = java.time.ZoneId.of("America/New_York");
    // Oldest buffered line is 20:28:15Z (15:28:15 in New York), newer than 5m cutoff (20:25:00Z)
    long baseNanos = java.time.Instant.parse("2026-12-02T20:28:15Z").getEpochSecond()
        * 1_000_000_000L;
    List<LogCache.Envelope> sample = List.of(
        new LogCache.Envelope(baseNanos, APP.guid(), "0",
            Map.of("source_type", "APP/PROC/WEB"), null, "OUT", "Started billing batch"),
        new LogCache.Envelope(baseNanos + 10_000_000_000L, APP.guid(), "0",
            Map.of("source_type", "APP/PROC/WEB"), null, "ERR",
            "Charge failed\n\tat com.example.Service.handle(Service.java:77)"));

    setupWithClock(guid -> new StaticCache(sample), Clock.fixed(fixedNow, newYork));
    catalog.loaded(new ApplicationCatalog(1, 1, List.of(APP)));
    command("/logs");
    drain();

    assertTrue(screen().contains("> Download cached logs"));
    press(KeyCode.ENTER);

    String presets = screen();
    assertTrue(presets.contains("> Last 5 minutes (default)"), presets);
    assertTrue(presets.contains("  Last 15 minutes"), presets);
    assertTrue(presets.contains("  Last 30 minutes"), presets);
    assertTrue(presets.contains("  Full buffer (warning: may be large)"), presets);
    assertTrue(presets.contains("Download capped at the last 4,000 lines."), presets);
    assertTrue(presets.contains("For older logs beyond the buffer, use Splunk or the CF web app"),
        presets);

    // Esc steps back to the Download/Tail chooser; Enter re-opens presets
    press(KeyCode.ESCAPE);
    assertTrue(screen().contains("> Download cached logs"));
    press(KeyCode.ENTER);

    // Highlighting Full buffer displays the explicit large-buffer warning
    press(KeyCode.DOWN);
    press(KeyCode.DOWN);
    press(KeyCode.DOWN);
    String fullSelected = screen();
    assertTrue(fullSelected.contains("> Full buffer (warning: may be large)"), fullSelected);
    assertTrue(fullSelected.contains("Warning: Full buffer fetches the entire Log Cache buffer"),
        fullSelected);
    assertTrue(fullSelected.contains("Download capped at the last 4,000 lines."), fullSelected);

    // Return to Last 5 minutes and download
    press(KeyCode.UP);
    press(KeyCode.UP);
    press(KeyCode.UP);
    assertTrue(screen().contains("> Last 5 minutes (default)"));
    press(KeyCode.ENTER);
    drain();

    String result = screen();
    assertTrue(result.contains("Downloaded available cached logs (Last 5 minutes)"), result);
    assertTrue(result.contains("Buffer starts at 15:28:15, which is later than the requested window."
        + " For older logs use Splunk or the CF web app."), result);
    assertTrue(result.contains("For older logs beyond the buffer, use Splunk or the CF web app"),
        result);
    assertFalse(result.contains("Charge failed"), "log payloads must never render in TUI");

    Path saved = onlyOutput();
    List<String> lines = Files.readAllLines(saved);
    assertEquals(List.of(
        "2026-12-02T15:28:15.000-05:00 [APP/PROC/WEB/0] OUT Started billing batch",
        "2026-12-02T15:28:25.000-05:00 [APP/PROC/WEB/0] ERR Charge failed",
        "    at com.example.Service.handle(Service.java:77)"),
        lines);
  }

  @Test
  void cachedDownloadReportsWindowSpecificEmptyResultWithoutCompletedFile() throws Exception {
    java.time.Instant fixedNow = java.time.Instant.parse("2026-12-02T20:30:00Z");
    java.time.ZoneId newYork = java.time.ZoneId.of("America/New_York");
    long twentyMinsAgoNanos = java.time.Instant.parse("2026-12-02T20:10:00Z").getEpochSecond()
        * 1_000_000_000L;
    List<LogCache.Envelope> olderOnly = List.of(
        new LogCache.Envelope(twentyMinsAgoNanos, APP.guid(), "0",
            Map.of("source_type", "APP/PROC/WEB"), null, "OUT", "Twenty minutes ago event"));

    setupWithClock(guid -> new StaticCache(olderOnly), Clock.fixed(fixedNow, newYork));
    catalog.loaded(new ApplicationCatalog(1, 1, List.of(APP)));
    command("/logs");
    drain();
    press(KeyCode.ENTER); // Download cached logs -> preset selector
    press(KeyCode.ENTER); // Last 5 minutes
    drain();

    String emptyFive = screen();
    assertTrue(emptyFive.contains("No log entries in the last 5 minutes. No completed export."),
        emptyFive);
    assertFalse(emptyFive.contains("Buffer starts at"), emptyFive);
    assertFalse(emptyFive.contains("File path copied to clipboard."), emptyFive);
    try (var files = Files.list(appLogs)) {
      assertEquals(List.of(), files.toList());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void clipboardConfirmationOnlyAppearsAfterSuccessfulCopy(boolean copyEnabled) throws Exception {
    cache = new FakeCache(Optional.empty(), false);
    setupWithClock(guid -> cache, Clock.systemUTC(), copyEnabled, text -> false);
    catalog.loaded(new ApplicationCatalog(1, 1, List.of(APP)));
    command("/logs");
    drain();
    press(KeyCode.ENTER);
    press(KeyCode.ENTER);
    drain();

    String result = screen();
    assertTrue(result.contains("Downloaded available cached logs"), result);
    assertFalse(result.contains("File path copied to clipboard."), result);
    assertEquals(copyEnabled, result.contains("copying its path to the clipboard failed"));
  }

  private void setup(Optional<LogCache.Metadata> metadata, boolean failMeta) {
    cache = new FakeCache(metadata, failMeta);
    setup(guid -> cache);
  }

  private void setup(Function<String, LogCache> cacheForApp) {
    setupWithClock(cacheForApp, Clock.systemUTC());
  }

  private void setupWithClock(Function<String, LogCache> cacheForApp, Clock logsClock) {
    setupWithClock(cacheForApp, logsClock, true, clipboard::add);
  }

  private void setupWithClock(Function<String, LogCache> cacheForApp, Clock logsClock,
      boolean copyEnabled, ClipboardSupport clipboardSupport) {
    appLogs = temp.resolve("example/logs/apps");
    Clock pollClock = Clock.offset(logsClock, Duration.ofSeconds(10));
    LogCaptureService capture = new LogCaptureService(appLogs, copyEnabled,
        clipboardSupport, pollClock, worker::add, timers);
    state = new ShellState(catalog, ExplorerCommands.create(
        catalog, progress -> new ApplicationCatalog(0, 0, List.of()),
        new EnvExportService(guid -> Map.of(), temp, List.of(), Map.of(), false, t -> false),
        "https://apps.example.test", url -> {},
        new KeystoreService(guid -> Map.of(), "KS", "PW", temp, false, t -> false),
        null, null, null, null, guid -> {
          targets.add(guid);
          return cacheForApp.apply(guid);
        }, capture, logsClock, "example", worker::add, render::add), worker::add, render::add);
  }

  private void tailOnePoll() {
    catalog.loaded(new ApplicationCatalog(1, 1, List.of(APP)));
    command("/logs");
    drain();
    assertTrue(screen().contains("Cache metadata unavailable"));
    press(KeyCode.DOWN);
    assertTrue(screen().contains("> Tail new logs"));
    press(KeyCode.ENTER);
    drain();
    assertTrue(cache.starts.isEmpty(), "tail waits for its first scheduled poll");
    timers.fire();
    drain();
    assertEquals(1, cache.starts.size());
    assertTrue(cache.starts.get(0) > 0, "tail must not request prior history");
    String progress = screen();
    assertTrue(progress.contains("Last successful poll:"), progress);
    assertFalse(progress.contains("Last successful poll: Not yet"), progress);
    assertTrue(progress.contains("Records written: 1"), progress);
    assertTrue(progress.contains("Destination:"), progress);
    assertFalse(progress.contains(PAYLOAD), progress);
  }

  private Path onlyOutput() throws IOException {
    try (var paths = Files.list(appLogs)) {
      List<Path> files = paths.toList();
      assertEquals(1, files.size(), files.toString());
      return files.get(0);
    }
  }

  private void command(String command) {
    command.codePoints().forEach(state::type);
    press(KeyCode.ENTER);
  }

  private void press(KeyCode key) {
    ShellView.handleKey(KeyEvent.ofKey(key), state, () -> quit.set(true));
  }

  private void drain() {
    while (!worker.isEmpty() || !render.isEmpty()) {
      if (!worker.isEmpty()) {
        worker.remove().run();
      }
      while (!render.isEmpty()) {
        render.remove().run();
      }
    }
  }

  private String screen() {
    Rect area = new Rect(0, 0, 160, 28);
    Buffer buffer = Buffer.empty(area);
    ShellView.render(state, () -> {})
        .render(Frame.forTesting(buffer), area, DefaultRenderContext.createEmpty());
    StringBuilder result = new StringBuilder();
    for (int y = 0; y < area.height(); y++) {
      for (int x = 0; x < area.width(); x++) {
        result.append(buffer.get(x, y).symbol());
      }
      result.append('\n');
    }
    return result.toString();
  }

  private static ApplicationCatalog.App app(String guid, String space) {
    return new ApplicationCatalog.App(guid, "billing-api", "STARTED", "s", space, "o",
        "finance", "", "");
  }

  private static final class FakeCache implements LogCache {
    private final Optional<Metadata> metadata;
    private final boolean failMeta;
    private final List<Long> starts = new ArrayList<>();

    private FakeCache(Optional<Metadata> metadata, boolean failMeta) {
      this.metadata = metadata;
      this.failMeta = failMeta;
    }

    @Override
    public Optional<Metadata> metadata() throws IOException {
      if (failMeta) {
        throw new IOException(UNSAFE_ERROR);
      }
      return metadata;
    }

    @Override
    public List<Envelope> read(long start, long end) {
      starts.add(start);
      return List.of(new Envelope(end - 1, APP.guid(), "0", Map.of(), null, "OUT", PAYLOAD));
    }
  }

  private static final class StaticCache implements LogCache {
    private final List<Envelope> envelopes;

    private StaticCache(List<Envelope> envelopes) {
      this.envelopes = List.copyOf(envelopes);
    }

    @Override
    public Optional<Metadata> metadata() {
      return Optional.empty();
    }

    @Override
    public List<Envelope> read(long start, long end) {
      return envelopes.stream()
          .filter(e -> e.timestamp() >= start && e.timestamp() < end)
          .limit(LIMIT)
          .toList();
    }
  }

  private static final class ManualScheduler extends ScheduledThreadPoolExecutor {
    private final Queue<Timer<?>> queue = new ArrayDeque<>();

    private ManualScheduler() {
      super(1);
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
      return schedule(Executors.callable(task, null), delay, unit);
    }

    @Override
    public <V> ScheduledFuture<V> schedule(Callable<V> task, long delay, TimeUnit unit) {
      Timer<V> timer = new Timer<>(task, unit.toNanos(delay));
      queue.add(timer);
      return timer;
    }

    void fire() {
      fireAfter(2);
    }

    void fireAfter(long seconds) {
      Timer<?> timer = queue.remove();
      assertEquals(TimeUnit.SECONDS.toNanos(seconds), timer.delayNanos);
      timer.run();
    }
  }

  private static final class Timer<V> extends FutureTask<V> implements ScheduledFuture<V> {
    private final long delayNanos;

    private Timer(Callable<V> callable, long delayNanos) {
      super(callable);
      this.delayNanos = delayNanos;
    }

    @Override
    public long getDelay(TimeUnit unit) {
      return unit.convert(delayNanos, TimeUnit.NANOSECONDS);
    }

    @Override
    public int compareTo(Delayed other) {
      return Long.compare(delayNanos, other.getDelay(TimeUnit.NANOSECONDS));
    }
  }
}
