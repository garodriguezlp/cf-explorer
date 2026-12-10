package cf.explorer;

import cf.explorer.browser.BrowserLauncher;
import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.catalog.AppStatusService;
import cf.explorer.catalog.CachedCatalogService;
import cf.explorer.catalog.CatalogCacheStore;
import cf.explorer.catalog.CatalogProgress;
import cf.explorer.catalog.CloudFoundryCatalogClient;
import cf.explorer.config.ExplorerConfig;
import cf.explorer.env.EnvEditorService;
import cf.explorer.export.EnvExportService;
import cf.explorer.info.AppInfoService;
import cf.explorer.io.ClipboardSupport;
import cf.explorer.keystore.KeystoreService;
import cf.explorer.lifecycle.AppDeletionService;
import cf.explorer.lifecycle.AppLifecycleService;
import cf.explorer.logs.LogCache;
import cf.explorer.logs.LogCaptureService;
import cf.explorer.model.ShellState;
import cf.explorer.truststore.AppSshClient;
import cf.explorer.truststore.TruststoreService;
import cf.explorer.update.UpdateChecker;
import cf.explorer.ui.ApplicationCatalogPage;
import cf.explorer.ui.ShellView;
import dev.tamboui.toolkit.app.ToolkitApp;
import dev.tamboui.toolkit.element.Element;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.function.Consumer;

/** Wires configuration, services, and commands into the TamboUI application. */
final class ExplorerScreen extends ToolkitApp {
  /** Shortest time a wait state stays up, so fast responses do not flicker. */
  static final Duration MINIMUM_WAIT = Duration.ofMillis(350);
  private final ExplorerConfig config;
  private final CachedCatalogService catalogService;
  private final AppStatusService statusService;
  private final ApplicationCatalogPage catalog = new ApplicationCatalogPage(MINIMUM_WAIT);
  private final ScheduledThreadPoolExecutor logPolls = new ScheduledThreadPoolExecutor(1, task -> {
    Thread thread = new Thread(task, "cf-log-polls");
    thread.setDaemon(true);
    return thread;
  });
  private final ShellState state;
  private final UpdateChecker updateChecker;

  ExplorerScreen(ExplorerConfig config) {
    this(config, null);
  }

  /** {@code updateChecker} may be null to skip the startup release check. */
  ExplorerScreen(ExplorerConfig config, UpdateChecker updateChecker) {
    this.config = Objects.requireNonNull(config);
    this.updateChecker = updateChecker;
    CloudFoundryCatalogClient client = new CloudFoundryCatalogClient(
        config.uaaUrl(), config.cfApiUrl(), config.cfUsername(), config.cfPassword(),
        config.skipSslValidation());
    this.catalogService = new CachedCatalogService(client, new CatalogCacheStore(config.cacheDir()));
    ClipboardSupport clipboard = ClipboardSupport.system();
    EnvExportService envExportService = new EnvExportService(
        client::fetchEnvironmentVariables, config.envsDir(), config.excludeKeys(),
        config.postProcessors(), config.copyToClipboard(), clipboard);
    KeystoreService keystoreService = new KeystoreService(
        client::fetchEnvironmentVariables, config.keystoreVar(), config.keystorePasswordVar(),
        config.keystoresDir(), config.copyToClipboard(), clipboard);
    AppLifecycleService lifecycleService = new AppLifecycleService(
        client, catalogService::updateCachedApp);
    EnvEditorService envEditorService = new EnvEditorService(
        client::fetchEnvironmentVariables, client::patchEnvironmentVariables);
    AppDeletionService deletionService = new AppDeletionService(
        client, catalogService::removeCachedApp);
    TruststoreService truststoreService = new TruststoreService(
        TruststoreService.Api.fromClient(client),
        new AppSshClient(config.skipSslValidation()),
        config.certsDir(),
        config.copyToClipboard(),
        clipboard);
    AppInfoService infoService = new AppInfoService(
        AppInfoService.Api.fromClient(client),
        TruststoreService.Api.fromClient(client),
        new AppSshClient(config.skipSslValidation()));
    this.statusService = new AppStatusService(client::fetchWebInstanceStates);
    Executor worker = ForkJoinPool.commonPool();
    logPolls.setRemoveOnCancelPolicy(true);
    Clock logsClock = Clock.systemDefaultZone();
    LogCaptureService logCaptureService = new LogCaptureService(config.appLogsDir(),
        config.copyToClipboard(), clipboard, logsClock, worker, logPolls, config.logMaxLines());
    Consumer<Runnable> dispatch = action -> runner().runOnRenderThread(action);
    this.state = new ShellState(
        catalog,
        ExplorerCommands.create(
            catalog,
            this::refreshCatalog,
            envExportService,
            config.cfWebUrl(),
            BrowserLauncher.system(),
            keystoreService,
            lifecycleService,
            envEditorService,
            deletionService,
            truststoreService,
            infoService,
            guid -> LogCache.forApp(client, guid),
            logCaptureService,
            logsClock,
            clipboard,
            config.env(),
            worker,
            dispatch),
        worker,
        dispatch,
        MINIMUM_WAIT,
        config.debug() ? config.logFile().toAbsolutePath().toString() : null);
  }

  @Override
  protected void onStart() {
    catalog.trackStatus(statusService, action -> runner().runOnRenderThread(action),
        () -> !state.quitRequested());
    catalog.startLoading(
        this::loadInitialCatalog,
        ForkJoinPool.commonPool(),
        action -> runner().runOnRenderThread(action),
        () -> !state.quitRequested());
    checkForUpdate();
  }

  private void checkForUpdate() {
    if (updateChecker == null) {
      return;
    }
    // Dedicated daemon thread so the lookup never competes with catalog loading for pool workers.
    Thread thread = new Thread(() -> {
      try {
        updateChecker.check().ifPresent(release -> runner().runOnRenderThread(() -> {
          if (!state.quitRequested()) {
            state.showUpdateAvailable("Update available: v" + release.version()
                + " \u2014 download at " + release.url());
          }
        }));
      } catch (Throwable ignored) {
        // Best effort: nothing may reach stderr while the TUI runs.
      }
    }, "cf-update-check");
    thread.setDaemon(true);
    thread.start();
  }

  @Override
  protected Element render() {
    return ShellView.render(state, this::quit);
  }

  @Override
  protected void onStop() {
    state.requestQuit();
    logPolls.shutdownNow();
  }

  List<String> quitNotices() {
    return state.quitNotices();
  }

  private ApplicationCatalog loadInitialCatalog(CatalogProgress progress) {
    try {
      return catalogService.load(config.fresh(), progress);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new CompletionException(ex);
    } catch (IOException ex) {
      throw new CompletionException(ex);
    }
  }

  private ApplicationCatalog refreshCatalog(CatalogProgress progress) {
    try {
      return catalogService.refresh(progress);
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      throw new CompletionException(ex);
    } catch (IOException ex) {
      throw new CompletionException(ex);
    }
  }
}
