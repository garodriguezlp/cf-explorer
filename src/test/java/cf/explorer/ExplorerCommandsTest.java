package cf.explorer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.catalog.CloudFoundryCatalogClient;
import cf.explorer.catalog.CloudFoundryException;
import cf.explorer.env.EnvEditorService;
import cf.explorer.export.EnvExportService;
import cf.explorer.export.EnvKeyNormalizer;
import cf.explorer.keystore.KeystoreService;
import cf.explorer.lifecycle.AppDeletionService;
import cf.explorer.lifecycle.AppLifecycleService;
import cf.explorer.model.ShellCommand;
import cf.explorer.model.ShellState;
import cf.explorer.truststore.TruststoreConverter;
import cf.explorer.truststore.TruststoreService;
import cf.explorer.ui.AppDeletePage;
import cf.explorer.ui.ApplicationCatalogPage;
import cf.explorer.ui.EnvExportPage;
import cf.explorer.ui.ExportModePage;
import cf.explorer.ui.ExportTruststorePage;
import cf.explorer.ui.ShellView;
import cf.explorer.ui.TruststoreConvertPage;
import cf.explorer.ui.TruststorePathPage;
import cf.explorer.ui.TruststoreViewPage;
import dev.tamboui.buffer.Buffer;
import dev.tamboui.layout.Rect;
import dev.tamboui.terminal.Frame;
import dev.tamboui.toolkit.element.DefaultRenderContext;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.tui.event.KeyModifiers;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExplorerCommandsTest {
  @TempDir Path temp;

  private static final ApplicationCatalog.App APP = new ApplicationCatalog.App(
      "app-1", "billing-api", "STARTED", "space-1", "production", "org-1", "finance",
      "2024-01-01", "2024-01-02");

  @Test
  void commandsExposeAvailabilityAndExecuteExportOpenKeystoreAndRefreshOffRenderThread() {
    Queue<Runnable> worker = new ArrayDeque<>();
    Queue<Runnable> dispatch = new ArrayDeque<>();
    AtomicReference<String> openedUrl = new AtomicReference<>();

    ApplicationCatalogPage catalogPage = new ApplicationCatalogPage();
    EnvExportService envService = new EnvExportService(
        guid -> Map.of("SECRET", "do-not-display", "APP_ENV", "prod"),
        temp.resolve("envs"), List.of(), Map.of(), true, text -> false);
    KeystoreService ksService = new KeystoreService(
        guid -> Map.of(
            "KEYSTORE", Base64.getEncoder().encodeToString("bad-jks".getBytes(StandardCharsets.UTF_8)),
            "KEYSTORE_PASSWORD", Base64.getEncoder().encodeToString("s3cr3t".getBytes(StandardCharsets.UTF_8))),
        "KEYSTORE", "KEYSTORE_PASSWORD", temp.resolve("jks"), false, text -> true);

    List<ShellCommand> commands = ExplorerCommands.create(
        catalogPage,
        () -> new ApplicationCatalog(1, 1, List.of(APP)),
        envService,
        "https://apps.example.com",
        openedUrl::set,
        ksService,
        worker::add,
        dispatch::add);

    ShellState state = new ShellState(catalogPage, commands, worker::add, dispatch::add);

    // Before catalog loads: only refresh and quit are available
    type(state, "/");
    assertEquals(List.of("refresh", "quit"),
        state.suggestions().stream().map(ShellCommand::name).toList());
    state.cancel();

    // Load catalog
    catalogPage.loaded(new ApplicationCatalog(1, 1, List.of(APP)));
    type(state, "/");
    assertEquals(List.of("export", "open", "keystore", "refresh", "quit"),
        state.suggestions().stream().map(ShellCommand::name).toList());
    String commandView = render(state);
    assertTrue(commandView.contains("/export    Ctrl+E  Export selected app environment"),
        commandView);
    assertTrue(commandView.contains("/open      Ctrl+O  Open selected app"), commandView);
    assertTrue(commandView.contains("/keystore  Ctrl+K  Export and inspect"), commandView);
    assertTrue(commandView.contains("/refresh   Ctrl+R  Reload catalog"), commandView);
    assertTrue(commandView.contains("/quit      Ctrl+X  Exit cf-explorer"), commandView);
    state.cancel();
    String footer = render(state);
    assertFalse(footer.contains("Ctrl+E"), "shortcuts are listed only in the command view");

    // /open runs off render thread and reports success
    type(state, "/open");
    state.confirm();
    assertEquals("Opening billing-api in Apps Manager...", state.status());
    assertTrue(state.statusActivity() != null, "the status line spins while the browser opens");
    worker.remove().run();
    dispatch.remove().run();
    assertNull(state.statusActivity());
    assertEquals("https://apps.example.com/organizations/org-1/spaces/space-1/applications/app-1",
        openedUrl.get());
    assertEquals("Opened billing-api in Apps Manager.", state.status());

    // /export opens mode chooser, then runs off render thread and renders safe summary without leaking values
    type(state, "/export");
    state.confirm();
    assertTrue(state.activePage() instanceof ExportModePage);
    assertTrue(worker.isEmpty());
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(render(state).contains("Exporting environment for billing-api..."));
    worker.remove().run();
    dispatch.remove().run();
    String exportScreen = render(state);
    assertTrue(exportScreen.contains("Environment Exported"), exportScreen);
    assertTrue(exportScreen.contains("billing-api"), exportScreen);
    assertTrue(exportScreen.contains("Raw (original names)"), exportScreen);
    assertTrue(exportScreen.contains("copying path to clipboard failed"), exportScreen);
    assertFalse(exportScreen.contains("do-not-display"), exportScreen);
    state.cancel();

    // /keystore runs off render thread and shows partial-success safely without leaking password
    type(state, "/keystore");
    state.confirm();
    assertTrue(render(state).contains("Inspecting keystore for billing-api..."));
    worker.remove().run();
    dispatch.remove().run();
    String ksScreen = render(state);
    assertTrue(ksScreen.contains("Keystore Saved (Inspection Failed)"), ksScreen);
    assertTrue(ksScreen.contains("Password in:"), ksScreen);
    assertTrue(ksScreen.contains(".jks.password"), ksScreen);
    assertFalse(ksScreen.contains("s3cr3t"), ksScreen);
    state.cancel();

    // /refresh reloads catalog
    type(state, "/refresh");
    state.confirm();
    worker.remove().run();
    dispatch.remove().run();
    assertEquals("Catalog refreshed.", state.status());

    // Ctrl+R refreshes from the catalog without opening the command view
    assertTrue(state.runShortcut('r'));
    assertEquals("Refreshing catalog...", state.status());
    worker.remove().run();
    dispatch.remove().run();
    assertEquals("Catalog refreshed.", state.status());

    // Ctrl+E opens the mode chooser, then export page, where Ctrl+R is unavailable and Ctrl+B returns
    assertTrue(state.runShortcut('e'));
    assertTrue(state.activePage() instanceof ExportModePage);
    ShellView.handleKey(KeyEvent.ofChar('r'), state, () -> {});
    assertTrue(render(state).contains("Exporting environment for billing-api"));
    worker.remove().run();
    dispatch.remove().run();
    assertTrue(render(state).contains("Environment Exported"));
    assertTrue(state.runShortcut('r'));
    assertEquals("Command unavailable: /refresh", state.status());
    assertTrue(state.runShortcut('b'));
    assertEquals(APP, state.selected(ApplicationCatalog.App.class));
  }

  @Test
  void browserLauncherFailureReportsSafeFallbackUrl() {
    Queue<Runnable> worker = new ArrayDeque<>();
    Queue<Runnable> dispatch = new ArrayDeque<>();
    ApplicationCatalogPage catalogPage = new ApplicationCatalogPage();
    catalogPage.loaded(new ApplicationCatalog(1, 1, List.of(APP)));

    List<ShellCommand> commands = ExplorerCommands.create(
        catalogPage,
        () -> new ApplicationCatalog(1, 1, List.of(APP)),
        new EnvExportService(g -> Map.of(), temp.resolve("envs"), List.of(), Map.of(), false, t -> true),
        "https://apps.example.com",
        url -> { throw new IOException("no browser"); },
        new KeystoreService(g -> Map.of(), "K", "P", temp.resolve("jks"), false, t -> true),
        worker::add,
        dispatch::add);

    ShellState state = new ShellState(catalogPage, commands, worker::add, dispatch::add);

    type(state, "/open");
    state.confirm();
    worker.remove().run();
    dispatch.remove().run();
    assertEquals(
        "Could not open browser. Apps Manager URL: "
            + "https://apps.example.com/organizations/org-1/spaces/space-1/applications/app-1",
        state.status());
  }

  @Test
  void keystoreMissingVariableShowsSafeErrorWithoutLeakingSecrets() {
    ApplicationCatalogPage catalogPage = new ApplicationCatalogPage();
    catalogPage.loaded(new ApplicationCatalog(1, 1, List.of(APP)));

    List<ShellCommand> commands = ExplorerCommands.create(
        catalogPage,
        () -> new ApplicationCatalog(1, 1, List.of(APP)),
        new EnvExportService(g -> Map.of(), temp.resolve("envs"), List.of(), Map.of(), false, t -> true),
        "https://apps.example.com",
        url -> {},
        new KeystoreService(g -> Map.of(), "CUSTOM_KS", "CUSTOM_PW", temp.resolve("jks"), false, t -> true),
        Runnable::run,
        Runnable::run);

    ShellState state = new ShellState(catalogPage, commands, Runnable::run, Runnable::run);

    type(state, "/keystore");
    state.confirm();
    String screen = render(state);
    assertTrue(screen.contains("Keystore Error"), screen);
    assertTrue(screen.contains("CUSTOM_KS"), screen);
    state.cancel();
    assertEquals(APP, state.selected(ApplicationCatalog.App.class));
  }

  @Test
  void lifecycleCommandsConfirmInlineAnimateRowsConcurrentlyAndNotifyOnCompletion() {
    var startedApp = new ApplicationCatalog.App(
        "app-1", "billing-api", "STARTED", "space-1", "production", "org-1", "finance",
        "2024-01-01", "2024-01-02");
    var stoppedApp = new ApplicationCatalog.App(
        "app-2", "auth-worker", "STOPPED", "space-1", "production", "org-1", "finance",
        "2024-01-01", "2024-01-02");

    Queue<Runnable> worker = new ArrayDeque<>();
    Queue<Runnable> dispatch = new ArrayDeque<>();
    AtomicReference<Boolean> failNextStop = new AtomicReference<>(false);

    AppLifecycleService.Api api = new AppLifecycleService.Api() {
      @Override
      public CloudFoundryCatalogClient.AppStateResult startApp(String appGuid) {
        return new CloudFoundryCatalogClient.AppStateResult(
            appGuid, "STARTED", "2026-06-01T12:00:00Z", null);
      }

      @Override
      public CloudFoundryCatalogClient.AppStateResult stopApp(String appGuid) throws IOException {
        if (failNextStop.get()) {
          throw new CloudFoundryException("Stop app was rejected (HTTP 403).");
        }
        return new CloudFoundryCatalogClient.AppStateResult(
            appGuid, "STOPPED", "2026-06-01T12:01:00Z", null);
      }

      @Override
      public CloudFoundryCatalogClient.AppStateResult restartApp(String appGuid) {
        return new CloudFoundryCatalogClient.AppStateResult(
            appGuid, "STARTED", "2026-06-01T12:02:00Z", null);
      }

      @Override
      public String findLatestReadyPackageGuid(String appGuid) {
        return "pkg-1";
      }

      @Override
      public CloudFoundryCatalogClient.BuildResult createBuild(String packageGuid) {
        return new CloudFoundryCatalogClient.BuildResult("bld-1", "STAGING", null);
      }

      @Override
      public CloudFoundryCatalogClient.BuildResult getBuild(String buildGuid) {
        return new CloudFoundryCatalogClient.BuildResult(buildGuid, "STAGED", "drp-1");
      }

      @Override
      public void setCurrentDroplet(String appGuid, String dropletGuid) {}
    };

    ApplicationCatalogPage catalogPage = new ApplicationCatalogPage();
    catalogPage.loaded(new ApplicationCatalog(1, 1, List.of(startedApp, stoppedApp)));
    AppLifecycleService lifecycle = new AppLifecycleService(
        api, node -> {}, Duration.ofMillis(1), 5, d -> {});

    List<ShellCommand> commands = ExplorerCommands.create(
        catalogPage,
        progress -> new ApplicationCatalog(1, 1, List.of(startedApp, stoppedApp)),
        new EnvExportService(g -> Map.of(), temp.resolve("envs"), List.of(), Map.of(), false, t -> true),
        "https://apps.example.com",
        url -> {},
        new KeystoreService(g -> Map.of(), "K", "P", temp.resolve("jks"), false, t -> true),
        lifecycle,
        "prod",
        worker::add,
        dispatch::add);

    ShellState state = new ShellState(catalogPage, commands, worker::add, dispatch::add);

    // For STARTED app: stop, restart, restage available; start is not
    type(state, "/");
    assertEquals(
        List.of("export", "open", "keystore", "stop", "restart", "restage", "refresh", "quit"),
        state.suggestions().stream().map(ShellCommand::name).toList());
    state.cancel();

    // Filter stays intact when Ctrl+P triggers inline confirmation, and 'n' cancels cleanly
    for (char c : "finance".toCharArray()) {
      ShellView.handleKey(KeyEvent.ofChar(c), state, () -> {});
    }
    ShellView.handleKey(KeyEvent.ofChar('p', KeyModifiers.CTRL), state, () -> {});
    String confirmScreen = render(state);
    assertTrue(confirmScreen.contains(" Confirm "), confirmScreen);
    assertTrue(
        confirmScreen.contains("Stop billing-api in finance \u203a production [prod]?"),
        confirmScreen);
    assertTrue(confirmScreen.contains("[Enter/y] confirm  [Esc/n] cancel"), confirmScreen);
    ShellView.handleKey(KeyEvent.ofChar('n'), state, () -> {});
    assertNull(state.confirmation());
    assertEquals("Cancelled.", state.status());
    assertEquals("finance", catalogPage.inputValue());
    assertTrue(worker.isEmpty());

    // Confirming Ctrl+P starts background stop; user stays in catalog with live row & header badge
    ShellView.handleKey(KeyEvent.ofChar('p', KeyModifiers.CTRL), state, () -> {});
    ShellView.handleKey(KeyEvent.ofChar('y'), state, () -> {});
    assertNull(state.confirmation());
    assertEquals(1, worker.size());
    String inFlightSingle = render(state);
    assertTrue(inFlightSingle.contains("STOPPING"), inFlightSingle);
    assertTrue(inFlightSingle.contains("billing-api: stopping]"), inFlightSingle);

    // Duplicate mutations on billing-api are locked while in flight, but user can move to
    // auth-worker and concurrently start it with Ctrl+U -> Enter!
    assertTrue(state.runShortcut('t'));
    assertEquals("Command unavailable: /restart", state.status());
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.DOWN), state, () -> {});
    assertEquals("auth-worker", state.selected(ApplicationCatalog.App.class).name());
    ShellView.handleKey(KeyEvent.ofChar('u', KeyModifiers.CTRL), state, () -> {});
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertEquals(2, worker.size());
    String inFlightMulti = render(state);
    assertTrue(inFlightMulti.contains("STARTING"), inFlightMulti);
    assertTrue(inFlightMulti.contains("2 ops running]"), inFlightMulti);

    // First background job completes -> billing-api flips to STOPPED and shows green ✓ notice
    worker.remove().run();
    dispatch.remove().run();
    assertEquals("\u2713 Stopped billing-api \u2192 STOPPED", state.status());
    assertEquals(ShellState.StatusKind.SUCCESS, state.statusKind());

    // Second background job completes -> auth-worker flips to STARTED
    worker.remove().run();
    dispatch.remove().run();
    assertEquals("\u2713 Started auth-worker \u2192 STARTED", state.status());

    // Move back up to billing-api (now STOPPED): /start is now available, /stop is not
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.UP), state, () -> {});
    assertEquals("STOPPED", state.selected(ApplicationCatalog.App.class).state());
    type(state, "/");
    assertTrue(state.suggestions().stream().anyMatch(c -> c.name().equals("start")));
    assertFalse(state.suggestions().stream().anyMatch(c -> c.name().equals("stop")));
    state.cancel();

    // /restage (Ctrl+G) updates step badges on the render thread and restarts into STARTED
    ShellView.handleKey(KeyEvent.ofChar('g', KeyModifiers.CTRL), state, () -> {});
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    worker.remove().run();
    // Drain step updates + final completion on render thread
    dispatch.remove().run();
    assertTrue(render(state).contains("STAGING 1/4"));
    while (!dispatch.isEmpty()) {
      dispatch.remove().run();
    }
    assertEquals("\u2713 Restaged billing-api \u2192 STARTED", state.status());
    assertEquals("STARTED", state.selected(ApplicationCatalog.App.class).state());

    // Safe failure reporting sets ERROR status without altering app state
    failNextStop.set(true);
    ShellView.handleKey(KeyEvent.ofChar('p', KeyModifiers.CTRL), state, () -> {});
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    worker.remove().run();
    dispatch.remove().run();
    assertEquals(ShellState.StatusKind.ERROR, state.statusKind());
    assertTrue(state.status().startsWith("\u2717 Stop failed for billing-api: Stop app was rejected"));
    assertEquals("STARTED", state.selected(ApplicationCatalog.App.class).state());
  }

  @Test
  void envEditorSupportsFuzzySearchCrudConventionsConfirmationsDirtyGuardAndRestartHandoff() {
    Queue<Runnable> worker = new ArrayDeque<>();
    Queue<Runnable> dispatch = new ArrayDeque<>();
    AtomicReference<Map<String, String>> appliedPatch = new AtomicReference<>();
    AtomicBoolean failNextPatch = new AtomicBoolean(false);
    AtomicBoolean restarted = new AtomicBoolean(false);

    Map<String, String> remoteVars = new LinkedHashMap<>();
    remoteVars.put("APP_ENV", "dev");
    remoteVars.put("DATABASE_URL", "postgres://db.internal:5432/billing");
    remoteVars.put("LEGACY_SECRET", "old-value");

    EnvEditorService envEditorService = new EnvEditorService(
        guid -> Map.copyOf(remoteVars),
        (guid, patch) -> {
          if (failNextPatch.get()) {
            throw new CloudFoundryException("Update environment variables was rejected (HTTP 403).");
          }
          appliedPatch.set(new LinkedHashMap<>(patch));
          return Map.of();
        });

    AppLifecycleService.Api lifecycleApi = new AppLifecycleService.Api() {
      @Override
      public CloudFoundryCatalogClient.AppStateResult startApp(String guid) {
        return new CloudFoundryCatalogClient.AppStateResult(guid, "STARTED", null, null);
      }

      @Override
      public CloudFoundryCatalogClient.AppStateResult stopApp(String guid) {
        return new CloudFoundryCatalogClient.AppStateResult(guid, "STOPPED", null, null);
      }

      @Override
      public CloudFoundryCatalogClient.AppStateResult restartApp(String guid) {
        restarted.set(true);
        return new CloudFoundryCatalogClient.AppStateResult(
            guid, "STARTED", "2026-06-02T00:00:00Z", null);
      }

      @Override
      public String findLatestReadyPackageGuid(String guid) { return "pkg-1"; }

      @Override
      public CloudFoundryCatalogClient.BuildResult createBuild(String pkg) {
        return new CloudFoundryCatalogClient.BuildResult("b1", "STAGED", "d1");
      }

      @Override
      public CloudFoundryCatalogClient.BuildResult getBuild(String bld) {
        return new CloudFoundryCatalogClient.BuildResult(bld, "STAGED", "d1");
      }

      @Override
      public void setCurrentDroplet(String app, String droplet) {}
    };

    ApplicationCatalogPage catalogPage = new ApplicationCatalogPage();
    catalogPage.loaded(new ApplicationCatalog(1, 1, List.of(APP)));
    AppLifecycleService lifecycle = new AppLifecycleService(
        lifecycleApi, node -> {}, Duration.ofMillis(1), 3, d -> {});

    List<ShellCommand> commands = ExplorerCommands.create(
        catalogPage,
        progress -> new ApplicationCatalog(1, 1, List.of(APP)),
        new EnvExportService(g -> Map.of(), temp.resolve("envs"), List.of(), Map.of(), false, t -> true),
        "https://apps.example.com",
        url -> {},
        new KeystoreService(g -> Map.of(), "K", "P", temp.resolve("jks"), false, t -> true),
        lifecycle,
        envEditorService,
        "prod",
        worker::add,
        dispatch::add);

    ShellState state = new ShellState(catalogPage, commands, worker::add, dispatch::add);

    // Open /env via Ctrl+L and inspect unmasked keys + values
    ShellView.handleKey(KeyEvent.ofChar('l', KeyModifiers.CTRL), state, () -> {});
    assertTrue(render(state).contains("Loading environment for billing-api..."));
    worker.remove().run();
    dispatch.remove().run();

    String editorScreen = render(state);
    assertTrue(editorScreen.contains("Env: billing-api  3/3"), editorScreen);
    assertTrue(editorScreen.contains("postgres://db.internal:5432/billing"), editorScreen);
    assertTrue(editorScreen.contains("old-value"), editorScreen);

    // Inside /env, contextual commands replace catalog commands
    type(state, "/");
    assertEquals(List.of("new", "set", "copy", "view", "delete", "back", "quit"),
        state.suggestions().stream().map(ShellCommand::name).toList());
    state.cancel();

    // Fuzzy value search selects DATABASE_URL in the editor.
    for (char c : "pgrs".toCharArray()) {
      ShellView.handleKey(KeyEvent.ofChar(c), state, () -> {});
    }
    assertTrue(render(state).contains("Env: billing-api  1/3"));
    assertTrue(render(state).contains("DATABASE_URL"));
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});

    // Fuzzy search "dburl" selects DATABASE_URL; pressing Enter starts /set pre-filled and allows '/'
    for (char c : "dburl".toCharArray()) {
      ShellView.handleKey(KeyEvent.ofChar(c), state, () -> {});
    }
    assertTrue(render(state).contains("Env: billing-api  1/3"));
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(render(state).contains("Edit Value for DATABASE_URL"));
    // Append "/v2" — '/' must NOT open command mode while editing a value!
    for (char c : "/v2".toCharArray()) {
      ShellView.handleKey(KeyEvent.ofChar(c), state, () -> {});
    }
    assertNull(state.command());
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(render(state).contains("Stage update to DATABASE_URL"));
    ShellView.handleKey(KeyEvent.ofChar('y'), state, () -> {});
    assertTrue(render(state).contains("[~1 updated]"));

    // First Esc clears the "dburl" filter without leaving the page
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertTrue(render(state).contains("Env: billing-api  3/3"));

    // Stage a new variable via KEY=VALUE convention with Ctrl+N (/new)
    ShellView.handleKey(KeyEvent.ofChar('n', KeyModifiers.CTRL), state, () -> {});
    for (char c : "VCAP_SERVICES=bad".toCharArray()) {
      ShellView.handleKey(KeyEvent.ofChar(c), state, () -> {});
    }
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(state.status().contains("Cannot modify Cloud Foundry system variable"), state.status());
    // Clear invalid input and enter valid API_URL=https://internal/api?k=v
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    ShellView.handleKey(KeyEvent.ofChar('n', KeyModifiers.CTRL), state, () -> {});
    for (char c : "API_URL=https://internal/api?k=v".toCharArray()) {
      ShellView.handleKey(KeyEvent.ofChar(c), state, () -> {});
    }
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(render(state).contains("Stage new variable API_URL"));
    ShellView.handleKey(KeyEvent.ofChar('y'), state, () -> {});
    assertTrue(render(state).contains("Env: billing-api  4/4"));

    // A name without '=' is rejected; KEY=VALUE stages, and /undo reverts it
    ShellView.handleKey(KeyEvent.ofChar('n', KeyModifiers.CTRL), state, () -> {});
    for (char c : "TEMP_FLAG".toCharArray()) {
      ShellView.handleKey(KeyEvent.ofChar(c), state, () -> {});
    }
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(state.status().contains("must be followed by '='"), state.status());
    for (char c : "=enabled".toCharArray()) {
      ShellView.handleKey(KeyEvent.ofChar(c), state, () -> {});
    }
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertEquals(5, ((cf.explorer.ui.EnvEditorPage) state.activePage()).draft().entries().size());
    type(state, "/undo");
    state.confirm();
    assertEquals("Reverted staged change on TEMP_FLAG.", state.status());

    // Filter to LEGACY_SECRET and stage deletion via /delete
    for (char c : "legacy".toCharArray()) {
      ShellView.handleKey(KeyEvent.ofChar(c), state, () -> {});
    }
    type(state, "/delete");
    state.confirm();
    assertTrue(render(state).contains("Stage deletion of LEGACY_SECRET from billing-api?"));
    ShellView.handleKey(KeyEvent.ofChar('y'), state, () -> {});
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {}); // clear "legacy" filter

    String summaryScreen = render(state);
    assertTrue(summaryScreen.contains("[+1 new, ~1 updated, -1 deleted]"), summaryScreen);

    // Pressing Esc with empty filter asks to confirm discarding 3 unapplied changes; 'n' stays!
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertTrue(render(state).contains("Discard 3 unapplied env changes for billing-api?"));
    ShellView.handleKey(KeyEvent.ofChar('n'), state, () -> {});
    assertTrue(state.activePage() instanceof cf.explorer.ui.EnvEditorPage);

    // Failed PATCH keeps user on EnvEditorPage with all staged edits preserved
    failNextPatch.set(true);
    ShellView.handleKey(KeyEvent.ofChar('y', KeyModifiers.CTRL), state, () -> {});
    assertTrue(render(state).contains(
        "Apply 3 env changes (+1 new, ~1 updated, -1 deleted) to billing-api in finance \u203a production [prod]?"));
    ShellView.handleKey(KeyEvent.ofChar('y'), state, () -> {});
    worker.remove().run();
    dispatch.remove().run();
    assertEquals(ShellState.StatusKind.ERROR, state.statusKind());
    assertTrue(state.activePage() instanceof cf.explorer.ui.EnvEditorPage);

    // Successful PATCH pops back to catalog and suggests restarting the app!
    failNextPatch.set(false);
    ShellView.handleKey(KeyEvent.ofChar('y', KeyModifiers.CTRL), state, () -> {});
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    worker.remove().run();
    dispatch.remove().run();

    assertNull(state.page(), "Editor closes back to catalog after apply succeeds");
    Map<String, String> expectedPatch = new HashMap<>();
    expectedPatch.put("API_URL", "https://internal/api?k=v");
    expectedPatch.put("DATABASE_URL", "postgres://db.internal:5432/billing/v2");
    expectedPatch.put("LEGACY_SECRET", null);
    assertEquals(expectedPatch, appliedPatch.get());

    String restartConfirm = render(state);
    assertTrue(restartConfirm.contains(
        "Applied 3 env changes to billing-api. Restart billing-api in finance \u203a production [prod] now?"),
        restartConfirm);

    // Accepting restart runs background RESTARTING on catalog and completes
    ShellView.handleKey(KeyEvent.ofChar('y'), state, () -> {});
    assertTrue(render(state).contains("RESTARTING"));
    worker.remove().run();
    dispatch.remove().run();
    assertTrue(restarted.get());
    assertEquals("\u2713 Restarted billing-api \u2192 STARTED", state.status());
  }

  @Test
  void deleteAppAsksDefaultNoInlineThenRequiresTypedYesOnDedicatedPage() {
    var billing = APP;
    var worker2 = new ApplicationCatalog.App(
        "app-2", "auth-worker", "STOPPED", "space-1", "production", "org-1", "finance",
        "2024-01-01", "2024-01-02");
    Queue<Runnable> worker = new ArrayDeque<>();
    Queue<Runnable> dispatch = new ArrayDeque<>();
    List<String> deleteRequests = new ArrayList<>();
    List<String> cacheRemovals = new ArrayList<>();
    AtomicBoolean failDelete = new AtomicBoolean(false);

    AppDeletionService.Api api = new AppDeletionService.Api() {
      @Override
      public String deleteApp(String appGuid) throws IOException {
        if (failDelete.get()) {
          throw new CloudFoundryException("Delete app was rejected (HTTP 403).");
        }
        deleteRequests.add(appGuid);
        return "job-1";
      }

      @Override
      public CloudFoundryCatalogClient.JobResult getJob(String jobGuid) {
        return new CloudFoundryCatalogClient.JobResult(jobGuid, "COMPLETE", null);
      }
    };
    AppDeletionService deletion = new AppDeletionService(
        api, cacheRemovals::add, Duration.ofMillis(1), 3, d -> {});

    ApplicationCatalogPage catalogPage = new ApplicationCatalogPage();
    catalogPage.loaded(new ApplicationCatalog(1, 1, List.of(billing, worker2)));
    List<ShellCommand> commands = ExplorerCommands.create(
        catalogPage,
        progress -> new ApplicationCatalog(1, 1, List.of(billing, worker2)),
        new EnvExportService(g -> Map.of(), temp.resolve("envs"), List.of(), Map.of(), false, t -> true),
        "https://apps.example.com",
        url -> {},
        new KeystoreService(g -> Map.of(), "K", "P", temp.resolve("jks"), false, t -> true),
        null,
        null,
        deletion,
        "prod",
        worker::add,
        dispatch::add);
    ShellState state = new ShellState(catalogPage, commands, worker::add, dispatch::add);

    type(state, "/");
    assertEquals(List.of("export", "open", "keystore", "delete", "refresh", "quit"),
        state.suggestions().stream().map(ShellCommand::name).toList());
    state.cancel();

    // Step 1: red inline prompt; Enter is the default and means No
    type(state, "/delete");
    state.confirm();
    String danger = render(state);
    assertTrue(danger.contains(" Danger "), danger);
    assertTrue(danger.contains("Step 1/2: Delete billing-api in finance \u203a production [prod]?"),
        danger);
    assertTrue(danger.contains("[y] continue  [Enter/Esc/n] cancel (default: No)"), danger);
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertNull(state.confirmation());
    assertNull(state.page());
    assertEquals("Cancelled.", state.status());

    // 'y' continues to the dedicated Step 2 page
    type(state, "/delete");
    state.confirm();
    ShellView.handleKey(KeyEvent.ofChar('y'), state, () -> {});
    assertTrue(state.activePage() instanceof AppDeletePage);
    String page = render(state);
    assertTrue(page.contains("Delete Application: Step 2 of 2"), page);
    assertTrue(page.contains("YOU ARE ABOUT TO PERMANENTLY DELETE AN APPLICATION"), page);
    assertTrue(page.contains("billing-api"), page);
    assertTrue(page.contains("prod"), page);
    assertTrue(page.contains("This cannot be undone."), page);
    assertTrue(page.contains("Type yes to delete billing-api"), page);
    assertTrue(page.contains("Not armed"), page);

    // App commands are unavailable on the delete page, and '/' is typed, not a command
    assertTrue(state.runShortcut('e'));
    assertEquals("Command unavailable: /export", state.status());
    ShellView.handleKey(KeyEvent.ofChar('/'), state, () -> {});
    assertNull(state.command());
    assertEquals("/", state.activePage().inputValue());

    // Enter without exactly "yes" never deletes and clears the box
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(state.status().contains("Not deleted: you must type yes exactly"), state.status());
    assertEquals("", state.activePage().inputValue());
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(state.status().contains("Type yes and press Enter to delete billing-api"),
        state.status());
    ShellView.handleKey(KeyEvent.ofChar('y'), state, () -> {});
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(state.activePage() instanceof AppDeletePage);
    assertTrue(worker.isEmpty());

    // Esc leaves without deleting
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertNull(state.page());
    assertEquals("Deletion cancelled. billing-api was not deleted.", state.status());
    assertTrue(deleteRequests.isEmpty());

    // Full flow: y, type "yes", Enter -> back to catalog with a DELETING badge
    type(state, "/delete");
    state.confirm();
    ShellView.handleKey(KeyEvent.ofChar('y'), state, () -> {});
    for (char c : "yes".toCharArray()) {
      ShellView.handleKey(KeyEvent.ofChar(c), state, () -> {});
    }
    assertTrue(render(state).contains("ARMED: Enter will delete billing-api now."));
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertNull(state.page());
    assertEquals(1, worker.size());
    String deleting = render(state);
    assertTrue(deleting.contains("DELETING"), deleting);
    type(state, "/");
    assertFalse(state.suggestions().stream().anyMatch(c -> c.name().equals("delete")),
        "a second delete is locked while the first is in flight");
    state.cancel();

    worker.remove().run();
    dispatch.remove().run();
    assertEquals(List.of("app-1"), deleteRequests);
    assertEquals(List.of("app-1"), cacheRemovals);
    assertEquals("\u2713 Deleted billing-api from finance \u203a production", state.status());
    assertEquals("auth-worker", state.selected(ApplicationCatalog.App.class).name());
    assertTrue(render(state).contains("Apps  1/1"), "billing-api left the catalog");

    // Failures are reported safely and keep the app in the catalog
    failDelete.set(true);
    type(state, "/delete");
    state.confirm();
    ShellView.handleKey(KeyEvent.ofChar('Y'), state, () -> {});
    for (char c : "YES".toCharArray()) {
      ShellView.handleKey(KeyEvent.ofChar(c), state, () -> {});
    }
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    worker.remove().run();
    dispatch.remove().run();
    assertEquals(ShellState.StatusKind.ERROR, state.statusKind());
    assertTrue(state.status().startsWith(
        "\u2717 Delete failed for auth-worker: Delete app was rejected"), state.status());
    assertEquals("auth-worker", state.selected(ApplicationCatalog.App.class).name());
  }

  @Test
  void exportModeChooserSupportsSelectionShortcutsCancellationAndSafeOutcomeReporting() {
    Queue<Runnable> worker = new ArrayDeque<>();
    Queue<Runnable> dispatch = new ArrayDeque<>();
    AtomicReference<String> copiedPath = new AtomicReference<>();

    Map<String, String> vars = new LinkedHashMap<>();
    vars.put("APP_ENV", "prod-secret-value");
    vars.put("my.app-url", "https://secret-host.internal/token=123");
    vars.put("spring.datasource.url", "jdbc:postgresql://secret-db:5432/app");
    vars.put("dup.key-a", "collision-secret-1");
    vars.put("dup.keya", "collision-secret-2");

    ApplicationCatalogPage catalogPage = new ApplicationCatalogPage();
    catalogPage.loaded(new ApplicationCatalog(1, 1, List.of(APP)));
    EnvExportService envService = new EnvExportService(
        guid -> vars, temp.resolve("envs"), List.of(), Map.of(),
        true, text -> { copiedPath.set(text); return true; });

    List<ShellCommand> commands = ExplorerCommands.create(
        catalogPage,
        () -> new ApplicationCatalog(1, 1, List.of(APP)),
        envService,
        "https://apps.example.com",
        url -> {},
        new KeystoreService(g -> Map.of(), "K", "P", temp.resolve("jks"), false, t -> true),
        worker::add,
        dispatch::add);

    ShellState state = new ShellState(catalogPage, commands, worker::add, dispatch::add);

    // /export opens mode chooser; Esc cancels cleanly without running export
    type(state, "/export");
    state.confirm();
    assertTrue(state.activePage() instanceof ExportModePage);
    ExportModePage chooser = (ExportModePage) state.activePage();
    assertEquals(EnvKeyNormalizer.Mode.RAW, chooser.selectedMode());
    String chooserScreen = render(state);
    assertTrue(chooserScreen.contains("Export Environment"), chooserScreen);
    assertTrue(chooserScreen.contains("Raw (keep original names)"), chooserScreen);
    assertTrue(chooserScreen.contains("Normalized (shell-safe, Spring-style)"), chooserScreen);
    assertTrue(worker.isEmpty());

    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertNull(state.page());
    assertEquals("Export cancelled.", state.status());
    assertEquals(APP, state.selected(ApplicationCatalog.App.class));
    assertTrue(worker.isEmpty());

    // Ctrl+E -> Down / Up / Down + Enter starts async normalized export
    ShellView.handleKey(KeyEvent.ofChar('e', KeyModifiers.CTRL), state, () -> {});
    ExportModePage chooser2 = (ExportModePage) state.activePage();
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.DOWN), state, () -> {});
    assertEquals(EnvKeyNormalizer.Mode.NORMALIZED, chooser2.selectedMode());
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.UP), state, () -> {});
    assertEquals(EnvKeyNormalizer.Mode.RAW, chooser2.selectedMode());
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.DOWN), state, () -> {});
    assertEquals(EnvKeyNormalizer.Mode.NORMALIZED, chooser2.selectedMode());
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});

    assertTrue(render(state).contains("Exporting environment for billing-api..."));
    worker.remove().run();
    dispatch.remove().run();

    assertTrue(state.activePage() instanceof EnvExportPage);
    assertTrue(copiedPath.get().endsWith("-normalized.env"), copiedPath.get());
    String normalizedScreen = render(state);
    assertTrue(normalizedScreen.contains("Environment Exported"), normalizedScreen);
    assertTrue(normalizedScreen.contains("Normalized (shell-safe, Spring-style)"), normalizedScreen);
    assertTrue(normalizedScreen.contains(copiedPath.get()), normalizedScreen);
    assertTrue(normalizedScreen.contains("5 variable(s) (2 renamed, 2 collisions)"), normalizedScreen);
    assertTrue(normalizedScreen.contains("my.app-url -> MY_APPURL"), normalizedScreen);
    assertTrue(normalizedScreen.contains("spring.datasource.url -> SPRING_DATASOURCE_URL"),
        normalizedScreen);
    assertTrue(normalizedScreen.contains("Left unchanged due to collisions (2):"), normalizedScreen);
    assertTrue(normalizedScreen.contains("dup.key-a"), normalizedScreen);
    assertTrue(normalizedScreen.contains("dup.keya"), normalizedScreen);
    assertTrue(normalizedScreen.contains("collides on DUP_KEYA"), normalizedScreen);
    assertTrue(normalizedScreen.contains("File path copied to clipboard."), normalizedScreen);
    // Never leak variable values in the result UI
    assertFalse(normalizedScreen.contains("prod-secret-value"), normalizedScreen);
    assertFalse(normalizedScreen.contains("secret-host.internal"), normalizedScreen);
    assertFalse(normalizedScreen.contains("secret-db"), normalizedScreen);
    assertFalse(normalizedScreen.contains("collision-secret-1"), normalizedScreen);
    assertFalse(normalizedScreen.contains("collision-secret-2"), normalizedScreen);

    // Esc returns directly to the catalog (not back to ExportModePage)
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertNull(state.page());
    assertEquals(APP, state.selected(ApplicationCatalog.App.class));

    // 'n' shortcut starts normalized export directly; Esc during async load cancels and drops result
    ShellView.handleKey(KeyEvent.ofChar('e', KeyModifiers.CTRL), state, () -> {});
    ShellView.handleKey(KeyEvent.ofChar('n'), state, () -> {});
    assertTrue(render(state).contains("Exporting environment for billing-api..."));
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertNull(state.page());
    assertEquals("Cancelled: Exporting environment for billing-api.", state.status());
    worker.remove().run();
    dispatch.remove().run();
    assertNull(state.page());
    assertEquals(APP, state.selected(ApplicationCatalog.App.class));
  }

  @Test
  void truststoreCommandRunsPreflightPathEditDownloadErrorPageAndDropsStaleResults()
      throws Exception {
    Queue<Runnable> worker = new ArrayDeque<>();
    Queue<Runnable> dispatch = new ArrayDeque<>();
    ApplicationCatalogPage catalogPage = new ApplicationCatalogPage();
    catalogPage.loaded(new ApplicationCatalog(1, 1, List.of(APP)));

    byte[] pemBundle = loadFirstJdkCertPem();
    String pemSha = sha256Hex(pemBundle);
    AtomicBoolean sshEnabledFlag = new AtomicBoolean(false);
    AtomicReference<Map<String, String>> envVarsRef =
        new AtomicReference<>(Map.of("TRUSTSTORE", "/etc/ssl/certs/ca-certificates.crt"));
    AtomicReference<String> lastRemoteCmd = new AtomicReference<>();

    TruststoreService.Api api = new TruststoreService.Api() {
      @Override
      public CloudFoundryCatalogClient.SshEnabled fetchSshEnabled(String appGuid) {
        return new CloudFoundryCatalogClient.SshEnabled(
            sshEnabledFlag.get(), sshEnabledFlag.get() ? "" : "Disabled at the space level");
      }

      @Override
      public CloudFoundryCatalogClient.SshInfo fetchSshInfo() {
        return new CloudFoundryCatalogClient.SshInfo("ssh.sys.example", 2222, "fp", "ssh-proxy");
      }

      @Override
      public String fetchWebProcessGuid(String appGuid) {
        return "proc-web-1";
      }

      @Override
      public String requestSshCode(String oauthClient) {
        return "code-1";
      }

      @Override
      public Map<String, String> fetchEnvironmentVariables(String appGuid) {
        return envVarsRef.get();
      }
    };
    TruststoreService.SshExecutor ssh = (target, cmds, max) -> {
      lastRemoteCmd.set(cmds.get(0));
      return List.of(
          new TruststoreService.CommandOutput(0, pemBundle, false, ""),
          new TruststoreService.CommandOutput(0,
              (pemSha + "  /etc/ssl/certs/ca-certificates.crt\n").getBytes(StandardCharsets.UTF_8),
              false, ""));
    };
    TruststoreService truststoreService = new TruststoreService(
        api, ssh, temp.resolve("ts-jks"), true, s -> true);

    List<ShellCommand> commands = ExplorerCommands.create(
        catalogPage,
        p -> new ApplicationCatalog(1, 1, List.of(APP)),
        new EnvExportService(g -> Map.of(), temp.resolve("envs"), List.of(), Map.of(), false, t -> true),
        "https://apps.example.com",
        url -> {},
        new KeystoreService(g -> Map.of(), "K", "P", temp.resolve("jks"), false, t -> true),
        null, null, null, truststoreService, "prod", worker::add, dispatch::add);

    ShellState state = new ShellState(catalogPage, commands, worker::add, dispatch::add);

    // Suggestion list includes /truststore right after /keystore with no shortcut
    type(state, "/");
    assertEquals(List.of("export", "open", "keystore", "truststore", "refresh", "quit"),
        state.suggestions().stream().map(ShellCommand::name).toList());
    state.cancel();

    // 1. Preflight failure shows error page; Enter returns to catalog
    type(state, "/truststore");
    state.confirm();
    assertTrue(render(state).contains("Checking SSH access for billing-api..."));
    worker.remove().run();
    dispatch.remove().run();
    String errScreen = render(state);
    assertTrue(errScreen.contains("Truststore Error"), errScreen);
    assertTrue(errScreen.contains("Disabled at the space level"), errScreen);
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertNull(state.page());
    assertEquals(APP, state.selected(ApplicationCatalog.App.class));

    // 2. Preflight success -> TruststorePathPage -> edit mode ('e'), bad path stays in edit mode,
    //    Esc discards edit, '/' enters edit mode, valid path downloads -> TruststoreViewPage
    sshEnabledFlag.set(true);
    type(state, "/truststore");
    state.confirm();
    worker.remove().run();
    dispatch.remove().run();
    assertTrue(state.activePage() instanceof TruststorePathPage);
    String pathScreen = render(state);
    assertTrue(pathScreen.contains("billing-api"), pathScreen);
    assertTrue(pathScreen.contains("ssh.sys.example:2222"), pathScreen);
    assertTrue(pathScreen.contains("/etc/ssl/certs/ca-certificates.crt"), pathScreen);

    // Press 'e' -> edit mode with pre-filled path
    ShellView.handleKey(KeyEvent.ofChar('e'), state, () -> {});
    TruststorePathPage pathPage = (TruststorePathPage) state.activePage();
    assertTrue(pathPage.isEditing());
    assertEquals("/etc/ssl/certs/ca-certificates.crt", pathPage.inputValue());
    // Type an invalid character ';' and press Enter -> stays in edit mode with error
    ShellView.handleKey(KeyEvent.ofChar(';'), state, () -> {});
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(pathPage.isEditing());
    assertTrue(state.status().contains("Invalid path"), state.status());
    // Esc discards edit and stays on path page
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertFalse(pathPage.isEditing());
    assertTrue(state.activePage() instanceof TruststorePathPage);

    // Typing '/' enters edit mode starting with '/'
    ShellView.handleKey(KeyEvent.ofChar('/'), state, () -> {});
    assertTrue(pathPage.isEditing());
    assertEquals("/", pathPage.inputValue());
    for (char c : "custom/ca.pem".toCharArray()) {
      ShellView.handleKey(KeyEvent.ofChar(c), state, () -> {});
    }
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(render(state).contains("Downloading truststore from billing-api..."));
    worker.remove().run();
    dispatch.remove().run();

    assertEquals("cat '/custom/ca.pem'", lastRemoteCmd.get());
    assertTrue(state.activePage() instanceof TruststoreConvertPage);
    TruststoreConvertPage convertPage = (TruststoreConvertPage) state.activePage();
    assertEquals(TruststoreConverter.DEFAULT_PASSWORD, convertPage.inputValue());
    assertEquals(TruststoreConverter.DEFAULT_PASSWORD.length(), convertPage.inputCursor());
    assertEquals("JKS Password", convertPage.inputTitle());
    String convertScreen = render(state);
    assertTrue(convertScreen.contains("billing-api"), convertScreen);
    assertTrue(convertScreen.contains(convertPage.result().savedPath().getFileName().toString()),
        convertScreen);
    assertTrue(convertScreen.contains("Enter convert to JKS | Esc skip"), convertScreen);

    // Append a character to the default password and submit conversion
    ShellView.handleKey(KeyEvent.ofChar('!'), state, () -> {});
    assertEquals("start123!", convertPage.inputValue());
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(render(state).contains("Converting truststore to JKS..."));
    worker.remove().run();
    dispatch.remove().run();

    assertTrue(state.activePage() instanceof TruststoreViewPage);
    TruststoreViewPage viewPage = (TruststoreViewPage) state.activePage();
    assertTrue(viewPage.conversion() != null);
    assertEquals("start123!",
        java.nio.file.Files.readString(viewPage.conversion().passwordPath(),
            StandardCharsets.UTF_8));
    String viewScreen = render(state);
    assertTrue(viewScreen.contains("SHA-256 verified"), viewScreen);
    assertTrue(viewScreen.contains("/custom/ca.pem"), viewScreen);
    assertTrue(viewScreen.contains("1 certificate(s)"), viewScreen);
    assertTrue(viewScreen.contains("JKS:"), viewScreen);
    assertTrue(viewScreen.contains(viewPage.conversion().jksPath().getFileName().toString()),
        viewScreen);
    assertTrue(viewScreen.contains("JKS password:"), viewScreen);
    assertTrue(viewScreen.contains(viewPage.conversion().passwordPath().getFileName().toString()),
        viewScreen);
    assertFalse(viewScreen.contains("start123!"), viewScreen);
    // Esc returns directly to catalog (path and convert pages were replaced)
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertNull(state.page());

    // 3. Stale download result is dropped when user cancels mid-download
    type(state, "/truststore");
    state.confirm();
    worker.remove().run();
    dispatch.remove().run();
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(render(state).contains("Downloading truststore from billing-api..."));
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertNull(state.page());
    worker.remove().run();
    dispatch.remove().run();
    assertNull(state.page());

    // 4. When TRUSTSTORE env var is absent, TruststorePathPage prompts immediately;
    //    Enter with empty input stays in prompt mode with error, Esc stops the flow,
    //    and entering a valid path proceeds to download
    envVarsRef.set(Map.of("APP_ENV", "prod"));
    type(state, "/truststore");
    state.confirm();
    worker.remove().run();
    dispatch.remove().run();
    assertTrue(state.activePage() instanceof TruststorePathPage);
    TruststorePathPage promptedPage = (TruststorePathPage) state.activePage();
    assertTrue(promptedPage.isEditing());
    assertEquals("", promptedPage.inputValue());
    assertNull(promptedPage.remotePath());
    assertTrue(render(state).contains("No valid TRUSTSTORE env variable was found"), render(state));

    // Empty Enter cannot proceed
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(promptedPage.isEditing());
    assertTrue(worker.isEmpty());
    assertTrue(state.status().contains("Enter the absolute path"), state.status());

    // Esc immediately cancels and returns to catalog
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertNull(state.page());
    assertEquals("Truststore download cancelled.", state.status());

    // Re-open without TRUSTSTORE, enter a valid path, download succeeds, Esc skips JKS conversion
    type(state, "/truststore");
    state.confirm();
    worker.remove().run();
    dispatch.remove().run();
    for (char c : "/var/certs/manual.pem".toCharArray()) {
      ShellView.handleKey(KeyEvent.ofChar(c), state, () -> {});
    }
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    worker.remove().run();
    dispatch.remove().run();
    assertEquals("cat '/var/certs/manual.pem'", lastRemoteCmd.get());
    assertTrue(state.activePage() instanceof TruststoreConvertPage);
    Path skippedPem = ((TruststoreConvertPage) state.activePage()).result().savedPath();
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertTrue(state.activePage() instanceof TruststoreViewPage);
    TruststoreViewPage skippedView = (TruststoreViewPage) state.activePage();
    assertNull(skippedView.conversion());
    assertFalse(java.nio.file.Files.exists(TruststoreConverter.jksPathFor(skippedPem)));
    String skippedScreen = render(state);
    assertTrue(skippedScreen.contains("/var/certs/manual.pem"), skippedScreen);
    assertFalse(skippedScreen.contains("JKS password:"), skippedScreen);
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertNull(state.page());
  }

  @Test
  void truststoreConvertRejectsEmptyPasswordAndShowsPemViewWithWarningOnConversionFailure()
      throws Exception {
    Queue<Runnable> worker = new ArrayDeque<>();
    Queue<Runnable> dispatch = new ArrayDeque<>();
    ApplicationCatalogPage catalogPage = new ApplicationCatalogPage();
    catalogPage.loaded(new ApplicationCatalog(1, 1, List.of(APP)));

    byte[] badPem = "not a valid pem bundle".getBytes(StandardCharsets.UTF_8);
    String badSha = sha256Hex(badPem);
    TruststoreService.Api api = new TruststoreService.Api() {
      @Override
      public CloudFoundryCatalogClient.SshEnabled fetchSshEnabled(String appGuid) {
        return new CloudFoundryCatalogClient.SshEnabled(true, "");
      }

      @Override
      public CloudFoundryCatalogClient.SshInfo fetchSshInfo() {
        return new CloudFoundryCatalogClient.SshInfo("ssh.sys.example", 2222, "cf-ssh", "fp");
      }

      @Override
      public String fetchWebProcessGuid(String appGuid) {
        return "proc-guid-0001";
      }

      @Override
      public String requestSshCode(String oauthClient) {
        return "one-time-code";
      }

      @Override
      public Map<String, String> fetchEnvironmentVariables(String appGuid) {
        return Map.of("TRUSTSTORE", "/etc/ssl/certs/broken.pem");
      }
    };
    TruststoreService.SshExecutor ssh = (target, cmds, maxBytes) -> List.of(
        new TruststoreService.CommandOutput(0, badPem, false, ""),
        new TruststoreService.CommandOutput(0,
            (badSha + "  /etc/ssl/certs/broken.pem\n").getBytes(StandardCharsets.UTF_8),
            false, ""));
    TruststoreService tsService = new TruststoreService(
        api, ssh, temp.resolve("certs-fail"), false, text -> false);

    ShellState state = new ShellState(
        catalogPage,
        ExplorerCommands.create(
            catalogPage,
            progress -> new ApplicationCatalog(1, 1, List.of(APP)),
            new EnvExportService(guid -> Map.of(), temp.resolve("envs"), List.of(), Map.of(),
                false, t -> false),
            "https://apps.example",
            url -> {},
            new KeystoreService(guid -> Map.of(), "K", "P", temp.resolve("ks"), false, t -> false),
            null,
            null,
            null,
            tsService,
            "prod",
            worker::add,
            dispatch::add),
        worker::add,
        dispatch::add);

    type(state, "/truststore");
    state.confirm();
    worker.remove().run();
    dispatch.remove().run();
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    worker.remove().run();
    dispatch.remove().run();

    // Conversion prompt still appears even when PEM inspection reported failure
    assertTrue(state.activePage() instanceof TruststoreConvertPage);
    TruststoreConvertPage convertPage = (TruststoreConvertPage) state.activePage();
    assertTrue(convertPage.result().inspectionFailed());

    // Clearing the password and pressing Enter stays on the prompt with an error
    for (int i = 0; i < TruststoreConverter.DEFAULT_PASSWORD.length(); i++) {
      ShellView.handleKey(KeyEvent.ofKey(KeyCode.BACKSPACE), state, () -> {});
    }
    assertEquals("", convertPage.inputValue());
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(state.activePage() instanceof TruststoreConvertPage);
    assertTrue(worker.isEmpty());
    assertTrue(state.status().contains("The JKS password must not be empty."), state.status());

    // Entering a secret password and submitting fails safely onto TruststoreViewPage with warning
    for (char c : "top-secret-pw".toCharArray()) {
      ShellView.handleKey(KeyEvent.ofChar(c), state, () -> {});
    }
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(render(state).contains("Converting truststore to JKS..."));
    worker.remove().run();
    dispatch.remove().run();

    assertTrue(state.activePage() instanceof TruststoreViewPage);
    TruststoreViewPage viewPage = (TruststoreViewPage) state.activePage();
    assertNull(viewPage.conversion());
    assertTrue(viewPage.conversionError() != null);
    String viewScreen = render(state);
    assertTrue(viewScreen.contains("JKS warning:"), viewScreen);
    assertTrue(viewScreen.contains("/etc/ssl/certs/broken.pem"), viewScreen);
    assertFalse(viewScreen.contains("top-secret-pw"), viewScreen);
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertNull(state.page());
  }

  @Test
  void exportOffersTruststoreDownloadAndWritesItsLocalPathIntoTheEnvFile() throws Exception {
    Queue<Runnable> worker = new ArrayDeque<>();
    Queue<Runnable> dispatch = new ArrayDeque<>();
    ApplicationCatalogPage catalogPage = new ApplicationCatalogPage();
    catalogPage.loaded(new ApplicationCatalog(1, 1, List.of(APP)));

    byte[] pemBundle = loadFirstJdkCertPem();
    String pemSha = sha256Hex(pemBundle);
    AtomicBoolean sshEnabled = new AtomicBoolean(true);
    List<String> clipboardCopies = new ArrayList<>();

    EnvExportService envService = new EnvExportService(
        guid -> {
          Map<String, String> vars = new LinkedHashMap<>();
          vars.put("SECRET_TOKEN", "do-not-leak-value");
          vars.put("TRUSTSTORE", "/etc/ssl/certs/ca-certificates.crt");
          return vars;
        },
        temp.resolve("exp-envs"),
        List.of("TRUSTSTORE"),
        Map.of(),
        true,
        text -> {
          clipboardCopies.add(text);
          return true;
        });
    TruststoreService.Api api = new TruststoreService.Api() {
      @Override
      public CloudFoundryCatalogClient.SshEnabled fetchSshEnabled(String appGuid) {
        return new CloudFoundryCatalogClient.SshEnabled(
            sshEnabled.get(), sshEnabled.get() ? "" : "Disabled at the app level");
      }

      @Override
      public CloudFoundryCatalogClient.SshInfo fetchSshInfo() {
        return new CloudFoundryCatalogClient.SshInfo("ssh.example", 2222, "fp", "ssh-proxy");
      }

      @Override
      public String fetchWebProcessGuid(String appGuid) {
        return "proc-1";
      }

      @Override
      public String requestSshCode(String oauthClient) {
        return "code-1";
      }

      @Override
      public Map<String, String> fetchEnvironmentVariables(String appGuid) {
        throw new AssertionError("Should reuse prepared env vars during /export");
      }
    };
    TruststoreService.SshExecutor ssh = (target, cmds, max) -> List.of(
        new TruststoreService.CommandOutput(0, pemBundle, false, ""),
        new TruststoreService.CommandOutput(0,
            (pemSha + "  /etc/ssl/certs/ca-certificates.crt\n").getBytes(StandardCharsets.UTF_8),
            false, ""));
    Path jksDir = temp.resolve("exp-jks");
    TruststoreService truststoreService = new TruststoreService(
        api, ssh, jksDir, true, text -> {
          clipboardCopies.add(text);
          return true;
        });

    List<ShellCommand> commands = ExplorerCommands.create(
        catalogPage,
        p -> new ApplicationCatalog(1, 1, List.of(APP)),
        envService,
        "https://apps.example.com",
        url -> {},
        new KeystoreService(g -> Map.of(), "K", "P", temp.resolve("ks"), false, t -> true),
        null, null, null, truststoreService, "prod", worker::add, dispatch::add);
    ShellState state = new ShellState(catalogPage, commands, worker::add, dispatch::add);

    // 1. Answer 'n' first: writes .env without TRUSTSTORE and creates no jks/ dir
    type(state, "/export");
    state.confirm();
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    worker.remove().run();
    dispatch.remove().run();
    assertTrue(state.activePage() instanceof ExportTruststorePage);
    String promptScreen = render(state);
    assertTrue(promptScreen.contains("Export Truststore"), promptScreen);
    assertTrue(promptScreen.contains("/etc/ssl/certs/ca-certificates.crt"), promptScreen);
    assertFalse(promptScreen.contains("do-not-leak-value"), promptScreen);

    ShellView.handleKey(KeyEvent.ofChar('n'), state, () -> {});
    worker.remove().run();
    dispatch.remove().run();
    assertTrue(state.activePage() instanceof EnvExportPage);
    String skippedScreen = render(state);
    assertTrue(skippedScreen.contains("Download skipped; TRUSTSTORE was not exported."), skippedScreen);
    assertFalse(skippedScreen.contains("do-not-leak-value"), skippedScreen);
    assertFalse(java.nio.file.Files.exists(jksDir));
    String skippedEnv = java.nio.file.Files.readString(Path.of(clipboardCopies.get(0)));
    assertTrue(skippedEnv.contains("SECRET_TOKEN='do-not-leak-value'"));
    assertFalse(skippedEnv.contains("TRUSTSTORE="));
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertNull(state.page());

    // 2. Answer 'y': downloads truststore, writes local path into .env, clipboard ends with .env
    clipboardCopies.clear();
    type(state, "/export");
    state.confirm();
    ShellView.handleKey(KeyEvent.ofChar('r'), state, () -> {});
    worker.remove().run();
    dispatch.remove().run();
    assertTrue(state.activePage() instanceof ExportTruststorePage);
    ShellView.handleKey(KeyEvent.ofChar('y'), state, () -> {});
    assertTrue(render(state).contains("Downloading truststore and exporting billing-api..."));
    worker.remove().run();
    dispatch.remove().run();
    assertTrue(state.activePage() instanceof EnvExportPage);
    assertEquals(2, clipboardCopies.size());
    String savedTruststore = clipboardCopies.get(0);
    String savedEnv = clipboardCopies.get(1);
    assertTrue(savedTruststore.endsWith("ca-certificates.crt"), savedTruststore);
    assertTrue(savedEnv.endsWith(".env"), savedEnv);
    assertTrue(java.nio.file.Files.exists(Path.of(savedTruststore)));
    String envContent = java.nio.file.Files.readString(Path.of(savedEnv));
    assertEquals(
        "SECRET_TOKEN='do-not-leak-value'\n"
            + "TRUSTSTORE='" + savedTruststore + "'\n",
        envContent);
    String downloadedScreen = render(state);
    assertTrue(downloadedScreen.contains("Truststore:"), downloadedScreen);
    assertFalse(downloadedScreen.contains("do-not-leak-value"), downloadedScreen);
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertNull(state.page());

    // 3. SSH disabled still exports .env and shows "Truststore not downloaded:"
    sshEnabled.set(false);
    type(state, "/export");
    state.confirm();
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    worker.remove().run();
    dispatch.remove().run();
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    worker.remove().run();
    dispatch.remove().run();
    assertTrue(state.activePage() instanceof EnvExportPage);
    String failedTsScreen = render(state);
    assertTrue(failedTsScreen.contains("Truststore not downloaded:"), failedTsScreen);
    assertTrue(failedTsScreen.contains("Disabled at the app level"), failedTsScreen);
    assertFalse(failedTsScreen.contains("do-not-leak-value"), failedTsScreen);
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertNull(state.page());

    // 4. Esc on ExportTruststorePage cancels without writing anything
    long envCountBefore = java.nio.file.Files.list(temp.resolve("exp-envs")).count();
    type(state, "/export");
    state.confirm();
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    worker.remove().run();
    dispatch.remove().run();
    assertTrue(state.activePage() instanceof ExportTruststorePage);
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});
    assertNull(state.page());
    assertEquals("Export cancelled.", state.status());
    assertEquals(envCountBefore, java.nio.file.Files.list(temp.resolve("exp-envs")).count());
  }

  @Test
  void exportWithoutTruststoreVariableSkipsThePrompt() {
    ApplicationCatalogPage catalogPage = new ApplicationCatalogPage();
    catalogPage.loaded(new ApplicationCatalog(1, 1, List.of(APP)));

    TruststoreService.Api untouchedApi = new TruststoreService.Api() {
      @Override public CloudFoundryCatalogClient.SshEnabled fetchSshEnabled(String g) {
        throw new AssertionError("Should not touch SSH API");
      }
      @Override public CloudFoundryCatalogClient.SshInfo fetchSshInfo() {
        throw new AssertionError("Should not touch SSH API");
      }
      @Override public String fetchWebProcessGuid(String g) {
        throw new AssertionError("Should not touch SSH API");
      }
      @Override public String requestSshCode(String c) {
        throw new AssertionError("Should not touch SSH API");
      }
      @Override public Map<String, String> fetchEnvironmentVariables(String g) {
        throw new AssertionError("Should not touch SSH API");
      }
    };
    TruststoreService.SshExecutor untouchedSsh = (t, cmds, m) -> {
      throw new AssertionError("Should not touch SSH executor");
    };
    TruststoreService truststoreService = new TruststoreService(
        untouchedApi, untouchedSsh, temp.resolve("no-ts-jks"), false, s -> true);
    AtomicReference<Map<String, String>> envVars =
        new AtomicReference<>(Map.of("APP_ENV", "prod"));
    EnvExportService envService = new EnvExportService(
        g -> envVars.get(), temp.resolve("no-ts-envs"),
        List.of("TRUSTSTORE"), Map.of(), false, s -> true);

    List<ShellCommand> commands = ExplorerCommands.create(
        catalogPage,
        p -> new ApplicationCatalog(1, 1, List.of(APP)),
        envService,
        "https://apps.example.com",
        url -> {},
        new KeystoreService(g -> Map.of(), "K", "P", temp.resolve("ks"), false, t -> true),
        null, null, null, truststoreService, "prod", Runnable::run, Runnable::run);
    ShellState state = new ShellState(catalogPage, commands, Runnable::run, Runnable::run);

    // 1. Absent TRUSTSTORE skips the prompt
    type(state, "/export");
    state.confirm();
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(state.activePage() instanceof EnvExportPage);
    assertFalse(render(state).contains("Truststore:"));
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE), state, () -> {});

    // 2. Non-path TRUSTSTORE value also skips the prompt (no hardcoded default fallback)
    envVars.set(Map.of("APP_ENV", "prod", "TRUSTSTORE", "MIIBpDCCAQ2gAwIBAgIJAMvkKTI=="));
    type(state, "/export");
    state.confirm();
    ShellView.handleKey(KeyEvent.ofKey(KeyCode.ENTER), state, () -> {});
    assertTrue(state.activePage() instanceof EnvExportPage);
    assertFalse(render(state).contains("Truststore:"));
  }

  private static byte[] loadFirstJdkCertPem() throws Exception {
    Path cacerts = Path.of(System.getProperty("java.home"), "lib", "security", "cacerts");
    java.security.KeyStore ks = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType());
    try (java.io.InputStream in = java.nio.file.Files.newInputStream(cacerts)) {
      ks.load(in, "changeit".toCharArray());
    }
    Base64.Encoder mime = Base64.getMimeEncoder(64, new byte[] {'\n'});
    for (String alias : java.util.Collections.list(ks.aliases())) {
      java.security.cert.Certificate cert = ks.getCertificate(alias);
      if (cert instanceof java.security.cert.X509Certificate x509) {
        return ("-----BEGIN CERTIFICATE-----\n"
            + mime.encodeToString(x509.getEncoded())
            + "\n-----END CERTIFICATE-----\n").getBytes(StandardCharsets.UTF_8);
      }
    }
    throw new IllegalStateException("No X.509 certificates in JDK cacerts");
  }

  private static String sha256Hex(byte[] bytes) throws Exception {
    byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
    StringBuilder sb = new StringBuilder(digest.length * 2);
    for (byte b : digest) {
      sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
      sb.append(Character.forDigit(b & 0xF, 16));
    }
    return sb.toString();
  }

  private static void type(ShellState state, String input) {
    input.codePoints().forEach(state::type);
  }

  private static String render(ShellState state) {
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
}
