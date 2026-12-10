package cf.explorer;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.text;

import cf.explorer.browser.AppsManagerUrl;
import cf.explorer.browser.BrowserLauncher;
import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.env.EnvEditorService;
import cf.explorer.export.EnvExportService;
import cf.explorer.export.EnvKeyNormalizer;
import cf.explorer.info.AppInfoService;
import cf.explorer.keystore.KeystoreService;
import cf.explorer.lifecycle.AppDeletionService;
import cf.explorer.lifecycle.AppLifecycleService;
import cf.explorer.lifecycle.AppLifecycleService.Operation;
import cf.explorer.logs.LogCache;
import cf.explorer.logs.LogCaptureService;
import cf.explorer.model.Activity;
import cf.explorer.model.ShellCommand;
import cf.explorer.model.ShellCommands;
import cf.explorer.model.ShellPage;
import cf.explorer.model.ShellState;
import cf.explorer.truststore.TruststoreConverter;
import cf.explorer.truststore.TruststoreService;
import cf.explorer.ui.AppDeletePage;
import cf.explorer.ui.AppLogsPage;
import cf.explorer.ui.ApplicationCatalogPage;
import cf.explorer.io.ClipboardSupport;
import cf.explorer.ui.EnvEditorPage;
import cf.explorer.ui.EnvExportPage;
import cf.explorer.ui.ErrorMessages;
import cf.explorer.ui.ExportModePage;
import cf.explorer.ui.ExportTruststorePage;
import cf.explorer.ui.InfoPage;
import cf.explorer.ui.KeystoreViewPage;
import cf.explorer.ui.LoadingView;
import cf.explorer.ui.TruststoreConvertPage;
import cf.explorer.ui.TruststorePathPage;
import cf.explorer.ui.TruststoreViewPage;
import dev.tamboui.style.Color;
import dev.tamboui.toolkit.element.Element;
import dev.tamboui.toolkit.event.EventResult;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/** Registers all Cloud Foundry shell commands against the active typed selection and workspace. */
public final class ExplorerCommands {
  private static final Logger LOG = LoggerFactory.getLogger(ExplorerCommands.class);

  private ExplorerCommands() {}

  public static List<ShellCommand> create(
      ApplicationCatalogPage catalogPage,
      Supplier<ApplicationCatalog> refreshLoader,
      EnvExportService envExportService,
      String cfWebUrl,
      BrowserLauncher browserLauncher,
      KeystoreService keystoreService,
      Executor worker,
      Consumer<Runnable> dispatch) {
    Objects.requireNonNull(refreshLoader);
    return create(catalogPage, progress -> refreshLoader.get(), envExportService, cfWebUrl,
        browserLauncher, keystoreService, null, null, worker, dispatch);
  }

  /** Registers the commands; {@code refreshLoader} reports progress to the catalog page. */
  public static List<ShellCommand> create(
      ApplicationCatalogPage catalogPage,
      ApplicationCatalogPage.ProgressLoader refreshLoader,
      EnvExportService envExportService,
      String cfWebUrl,
      BrowserLauncher browserLauncher,
      KeystoreService keystoreService,
      Executor worker,
      Consumer<Runnable> dispatch) {
    return create(catalogPage, refreshLoader, envExportService, cfWebUrl, browserLauncher,
        keystoreService, null, null, worker, dispatch);
  }

  /**
   * Registers all commands including application lifecycle operations ({@code /start},
   * {@code /stop}, {@code /restart}, {@code /restage}) when {@code lifecycleService} is provided.
   */
  public static List<ShellCommand> create(
      ApplicationCatalogPage catalogPage,
      ApplicationCatalogPage.ProgressLoader refreshLoader,
      EnvExportService envExportService,
      String cfWebUrl,
      BrowserLauncher browserLauncher,
      KeystoreService keystoreService,
      AppLifecycleService lifecycleService,
      String envProfile,
      Executor worker,
      Consumer<Runnable> dispatch) {
    return create(catalogPage, refreshLoader, envExportService, cfWebUrl, browserLauncher,
        keystoreService, lifecycleService, null, envProfile, worker, dispatch);
  }

  /**
   * Registers all commands including lifecycle operations and the interactive {@code /env} editor
   * when {@code envEditorService} is provided.
   */
  public static List<ShellCommand> create(
      ApplicationCatalogPage catalogPage,
      ApplicationCatalogPage.ProgressLoader refreshLoader,
      EnvExportService envExportService,
      String cfWebUrl,
      BrowserLauncher browserLauncher,
      KeystoreService keystoreService,
      AppLifecycleService lifecycleService,
      EnvEditorService envEditorService,
      String envProfile,
      Executor worker,
      Consumer<Runnable> dispatch) {
    return create(catalogPage, refreshLoader, envExportService, cfWebUrl, browserLauncher,
        keystoreService, lifecycleService, envEditorService, null, envProfile, worker, dispatch);
  }

  /**
   * Registers all commands, including the two-step {@code /delete} for applications when
   * {@code deletionService} is provided.
   */
  public static List<ShellCommand> create(
      ApplicationCatalogPage catalogPage,
      ApplicationCatalogPage.ProgressLoader refreshLoader,
      EnvExportService envExportService,
      String cfWebUrl,
      BrowserLauncher browserLauncher,
      KeystoreService keystoreService,
      AppLifecycleService lifecycleService,
      EnvEditorService envEditorService,
      AppDeletionService deletionService,
      String envProfile,
      Executor worker,
      Consumer<Runnable> dispatch) {
    return create(catalogPage, refreshLoader, envExportService, cfWebUrl, browserLauncher,
        keystoreService, lifecycleService, envEditorService, deletionService, null, envProfile,
        worker, dispatch);
  }

  /**
   * Registers all commands, including {@code /truststore} and truststore download during
   * {@code /export} when {@code truststoreService} is provided.
   */
  public static List<ShellCommand> create(
      ApplicationCatalogPage catalogPage,
      ApplicationCatalogPage.ProgressLoader refreshLoader,
      EnvExportService envExportService,
      String cfWebUrl,
      BrowserLauncher browserLauncher,
      KeystoreService keystoreService,
      AppLifecycleService lifecycleService,
      EnvEditorService envEditorService,
      AppDeletionService deletionService,
      TruststoreService truststoreService,
      String envProfile,
      Executor worker,
      Consumer<Runnable> dispatch) {
    return create(catalogPage, refreshLoader, envExportService, cfWebUrl, browserLauncher,
        keystoreService, lifecycleService, envEditorService, deletionService, truststoreService,
        null, null, envProfile, worker, dispatch);
  }

  static List<ShellCommand> create(
      ApplicationCatalogPage catalogPage,
      ApplicationCatalogPage.ProgressLoader refreshLoader,
      EnvExportService envExportService,
      String cfWebUrl,
      BrowserLauncher browserLauncher,
      KeystoreService keystoreService,
      AppLifecycleService lifecycleService,
      EnvEditorService envEditorService,
      AppDeletionService deletionService,
      TruststoreService truststoreService,
      Function<String, LogCache> appLogs,
      LogCaptureService logCaptureService,
      String envProfile,
      Executor worker,
      Consumer<Runnable> dispatch) {
    return create(catalogPage, refreshLoader, envExportService, cfWebUrl, browserLauncher,
        keystoreService, lifecycleService, envEditorService, deletionService, truststoreService,
        appLogs, logCaptureService, Clock.systemDefaultZone(), envProfile, worker, dispatch);
  }

  static List<ShellCommand> create(
      ApplicationCatalogPage catalogPage,
      ApplicationCatalogPage.ProgressLoader refreshLoader,
      EnvExportService envExportService,
      String cfWebUrl,
      BrowserLauncher browserLauncher,
      KeystoreService keystoreService,
      AppLifecycleService lifecycleService,
      EnvEditorService envEditorService,
      AppDeletionService deletionService,
      TruststoreService truststoreService,
      Function<String, LogCache> appLogs,
      LogCaptureService logCaptureService,
      Clock logsClock,
      String envProfile,
      Executor worker,
      Consumer<Runnable> dispatch) {
    return create(catalogPage, refreshLoader, envExportService, cfWebUrl, browserLauncher,
        keystoreService, lifecycleService, envEditorService, deletionService, truststoreService,
        appLogs, logCaptureService, logsClock, ClipboardSupport.system(), envProfile, worker,
        dispatch);
  }

  static List<ShellCommand> create(
      ApplicationCatalogPage catalogPage,
      ApplicationCatalogPage.ProgressLoader refreshLoader,
      EnvExportService envExportService,
      String cfWebUrl,
      BrowserLauncher browserLauncher,
      KeystoreService keystoreService,
      AppLifecycleService lifecycleService,
      EnvEditorService envEditorService,
      AppDeletionService deletionService,
      TruststoreService truststoreService,
      Function<String, LogCache> appLogs,
      LogCaptureService logCaptureService,
      Clock logsClock,
      ClipboardSupport clipboard,
      String envProfile,
      Executor worker,
      Consumer<Runnable> dispatch) {
    return create(catalogPage, refreshLoader, envExportService, cfWebUrl, browserLauncher,
        keystoreService, lifecycleService, envEditorService, deletionService, truststoreService,
        null, appLogs, logCaptureService, logsClock, clipboard, envProfile, worker, dispatch);
  }

  /** Registers all commands, including {@code /info} when {@code infoService} is provided. */
  static List<ShellCommand> create(
      ApplicationCatalogPage catalogPage,
      ApplicationCatalogPage.ProgressLoader refreshLoader,
      EnvExportService envExportService,
      String cfWebUrl,
      BrowserLauncher browserLauncher,
      KeystoreService keystoreService,
      AppLifecycleService lifecycleService,
      EnvEditorService envEditorService,
      AppDeletionService deletionService,
      TruststoreService truststoreService,
      AppInfoService infoService,
      Function<String, LogCache> appLogs,
      LogCaptureService logCaptureService,
      Clock logsClock,
      ClipboardSupport clipboard,
      String envProfile,
      Executor worker,
      Consumer<Runnable> dispatch) {
    Objects.requireNonNull(catalogPage);
    Objects.requireNonNull(refreshLoader);
    Objects.requireNonNull(envExportService);
    Objects.requireNonNull(cfWebUrl);
    Objects.requireNonNull(browserLauncher);
    Objects.requireNonNull(keystoreService);
    Objects.requireNonNull(worker);
    Objects.requireNonNull(dispatch);

    EnvEditorPage.Copier copier = (text, onDone) -> {
      try {
        worker.execute(() -> {
          boolean ok = clipboard.copy(text);
          dispatch.accept(() -> onDone.accept(ok));
        });
      } catch (RejectedExecutionException ex) {
        onDone.accept(false);
      }
    };

    List<ShellCommand> commands = new ArrayList<>();
    if (envEditorService != null) {
      commands.add(new ShellCommand(
          "env",
          'l',
          "Edit selected app environment variables",
          state -> state.selected(ApplicationCatalog.App.class) != null,
          state -> {
            ApplicationCatalog.App app = state.selected(ApplicationCatalog.App.class);
            if (app == null) {
              return;
            }
            state.openAsyncPage("Loading environment for " + app.name(), () -> {
              try (var opMdc = MDC.putCloseable("op", "env");
                   var appMdc = MDC.putCloseable("app", app.name())) {
                return new EnvEditorPage(app, envEditorService.loadDraft(app), state, copier);
              } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new CompletionException(ex);
              } catch (IOException ex) {
                LOG.warn("Environment load failed for {} ({})", app.name(), app.guid(), ex);
                return safeErrorPage(" Environment Error ",
                    "Environment load failed: " + ErrorMessages.describe(ex));
              }
            });
          }));
    }
    commands.add(new ShellCommand(
        "export",
        'e',
        "Export selected app environment to a .env file",
        state -> state.selected(ApplicationCatalog.App.class) != null,
        state -> {
          ApplicationCatalog.App app = state.selected(ApplicationCatalog.App.class);
          if (app == null) {
            return;
          }
          state.openPage(new ExportModePage(
              app, mode -> runEnvExport(app, mode, envExportService, truststoreService, state)));
        }));

    commands.add(new ShellCommand(
        "open",
        'o',
        "Open selected app in Apps Manager",
        state -> AppsManagerUrl.canBuild(state.selected(ApplicationCatalog.App.class)),
        state -> {
          ApplicationCatalog.App app = state.selected(ApplicationCatalog.App.class);
          if (!AppsManagerUrl.canBuild(app)) {
            return;
          }
          String url = AppsManagerUrl.build(cfWebUrl, app);
          state.showProgress("Opening " + app.name() + " in Apps Manager...");
          try {
            CompletableFuture.runAsync(() -> {
              try {
                browserLauncher.open(url);
                LOG.info("Opened Apps Manager URL for {} ({}): {}", app.name(), app.guid(), url);
              } catch (IOException ex) {
                throw new CompletionException(ex);
              }
            }, worker).whenComplete((ignored, error) -> {
              if (error != null) {
                LOG.warn("Browser launch failed for {} ({})", app.name(), url, unwrap(error));
              }
              try {
                dispatch.accept(() -> {
                  if (!state.quitRequested()) {
                    state.showStatus(error == null
                        ? "Opened " + app.name() + " in Apps Manager."
                        : "Could not open browser. Apps Manager URL: " + url);
                  }
                });
              } catch (RuntimeException ex) {
                LOG.warn("Render dispatch failed", ex);
              }
            });
          } catch (RejectedExecutionException ex) {
            LOG.warn("Browser launch rejected for {}", app.name(), ex);
            state.showStatus("Could not open browser. Apps Manager URL: " + url);
          }
        }));

    commands.add(new ShellCommand(
        "keystore",
        'k',
        "Export and inspect selected app JKS keystore",
        state -> state.selected(ApplicationCatalog.App.class) != null,
        state -> {
          ApplicationCatalog.App app = state.selected(ApplicationCatalog.App.class);
          if (app == null) {
            return;
          }
          state.openAsyncPage("Inspecting keystore for " + app.name(), () -> {
            try (var opMdc = MDC.putCloseable("op", "keystore");
                 var appMdc = MDC.putCloseable("app", app.name())) {
              return new KeystoreViewPage(keystoreService.exportAndInspect(app));
            } catch (KeystoreService.SafeKeystoreException ex) {
              LOG.warn("Keystore validation failed for {} ({}): {}",
                  app.name(), app.guid(), ex.getMessage());
              return safeErrorPage(" Keystore Error ", ex.getMessage());
            } catch (InterruptedException ex) {
              Thread.currentThread().interrupt();
              throw new CompletionException(ex);
            } catch (IOException ex) {
              LOG.warn("Keystore export failed for {} ({})", app.name(), app.guid(), ex);
              return safeErrorPage(" Keystore Error ",
                  "Keystore export failed: " + ErrorMessages.describe(ex));
            }
          });
        }));

    if (truststoreService != null) {
      commands.add(new ShellCommand(
          "truststore",
          "Download and inspect selected app CA truststore over SSH",
          state -> state.selected(ApplicationCatalog.App.class) != null,
          state -> {
            ApplicationCatalog.App app = state.selected(ApplicationCatalog.App.class);
            if (app == null) {
              return;
            }
            beginTruststore(app, truststoreService, envProfile, state);
          }));
    }

    if (infoService != null) {
      commands.add(new ShellCommand(
          "info",
          "Show instances, routes, pom.properties and manifest of the selected app",
          state -> state.selected(ApplicationCatalog.App.class) != null,
          state -> {
            ApplicationCatalog.App app = state.selected(ApplicationCatalog.App.class);
            if (app == null) {
              return;
            }
            InfoPage page = new InfoPage(app, infoService, worker, dispatch);
            state.openPage(page);
            page.start();
          }));
    }

    if (appLogs != null && logCaptureService != null) {
      Clock resolvedClock = logsClock != null ? logsClock : Clock.systemDefaultZone();
      commands.add(new ShellCommand(
          "logs",
          "Capture selected app logs from Log Cache",
          state -> state.selected(ApplicationCatalog.App.class) != null,
          state -> {
            ApplicationCatalog.App app = state.selected(ApplicationCatalog.App.class);
            if (app == null) {
              return;
            }
            state.openAsyncPage("Loading Log Cache metadata for " + app.name(), () -> {
              try {
                return AppLogsPage.load(app, envProfile, appLogs.apply(app.guid()),
                    logCaptureService, resolvedClock, state, dispatch);
              } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new CompletionException(ex);
              }
            }, true);
          }));
    }

    if (lifecycleService != null) {
      commands.add(lifecycleCommand(Operation.START, "Start selected app",
          app -> !"STARTED".equalsIgnoreCase(app.state()),
          catalogPage, lifecycleService, envProfile, worker, dispatch));
      commands.add(lifecycleCommand(Operation.STOP, "Stop selected app",
          app -> !"STOPPED".equalsIgnoreCase(app.state()),
          catalogPage, lifecycleService, envProfile, worker, dispatch));
      commands.add(lifecycleCommand(Operation.RESTART, "Restart selected app",
          app -> true, catalogPage, lifecycleService, envProfile, worker, dispatch));
      commands.add(lifecycleCommand(Operation.RESTAGE,
          "Restage selected app from its latest ready package",
          app -> true, catalogPage, lifecycleService, envProfile, worker, dispatch));
    }

    if (envEditorService != null) {
      commands.add(new ShellCommand(
          "new",
          'n',
          "Stage a new environment variable",
          state -> {
            EnvEditorPage ed = activeEnvEditor(state);
            return ed != null && !ed.isApplying();
          },
          state -> {
            EnvEditorPage ed = activeEnvEditor(state);
            if (ed != null && !ed.isApplying()) {
              ed.beginNew(state);
            }
          }));
      commands.add(new ShellCommand(
          "set",
          "Update selected environment variable value",
          state -> {
            EnvEditorPage ed = activeEnvEditor(state);
            return ed != null && !ed.isApplying() && ed.selected() != null;
          },
          state -> {
            EnvEditorPage ed = activeEnvEditor(state);
            if (ed != null && !ed.isApplying() && ed.selected() != null) {
              ed.beginSet(state);
            }
          }));
    }
    if (envEditorService != null) {
      commands.add(new ShellCommand(
          "copy",
          "Copy key, value, or both of the selected environment variable",
          state -> {
            EnvEditorPage ed = activeEnvEditor(state);
            return ed != null && !ed.isApplying() && ed.selected() != null;
          },
          state -> {
            EnvEditorPage ed = activeEnvEditor(state);
            if (ed != null && !ed.isApplying() && ed.selected() != null) {
              ed.beginCopy(state);
            }
          }));
      commands.add(new ShellCommand(
          "view",
          "View the full value of the selected environment variable",
          state -> {
            EnvEditorPage ed = activeEnvEditor(state);
            return ed != null && !ed.isApplying() && ed.selected() != null;
          },
          state -> {
            EnvEditorPage ed = activeEnvEditor(state);
            if (ed != null && !ed.isApplying() && ed.selected() != null) {
              ed.beginView(state);
            }
          }));
    }
    if (envEditorService != null || deletionService != null) {
      commands.add(new ShellCommand(
          "delete",
          envEditorService == null ? "Delete selected app from Cloud Foundry (asks twice)"
              : deletionService == null ? "Stage deletion of selected environment variable"
              : "Delete selected app (asks twice); in /env, stage variable deletion",
          state -> envDeleteAvailable(state)
              || appDeleteAvailable(state, catalogPage, deletionService),
          state -> {
            EnvEditorPage ed = activeEnvEditor(state);
            if (envDeleteAvailable(state)) {
              ed.beginDelete(state);
            } else if (appDeleteAvailable(state, catalogPage, deletionService)) {
              beginAppDeletion(state.selected(ApplicationCatalog.App.class), catalogPage,
                  deletionService, envProfile, state, worker, dispatch);
            }
          }));
    }
    if (envEditorService != null) {
      commands.add(new ShellCommand(
          "undo",
          "Revert staged change on selected variable",
          state -> {
            EnvEditorPage ed = activeEnvEditor(state);
            return ed != null && !ed.isApplying()
                && ed.selected() != null && ed.selected().isChanged();
          },
          state -> {
            EnvEditorPage ed = activeEnvEditor(state);
            if (ed != null && !ed.isApplying()) {
              ed.undoSelected(state);
            }
          }));
      commands.add(new ShellCommand(
          "apply",
          'y',
          "Apply all staged environment changes to Cloud Foundry",
          state -> {
            EnvEditorPage ed = activeEnvEditor(state);
            return ed != null && !ed.isApplying() && ed.draft().hasChanges();
          },
          state -> {
            EnvEditorPage ed = activeEnvEditor(state);
            if (ed == null || ed.isApplying() || !ed.draft().hasChanges()) {
              return;
            }
            int count = ed.draft().changeCount();
            String noun = count == 1 ? "change" : "changes";
            String prompt = "Apply " + count + " env " + noun + " ("
                + ed.draft().summaryBreakdown() + ") to " + appTarget(ed.app(), envProfile) + "?";
            state.requestConfirmation(prompt, () -> runEnvApply(
                ed, envEditorService, catalogPage, lifecycleService, envProfile,
                state, worker, dispatch));
          }));
    }

    commands.add(new ShellCommand(
        "refresh",
        'r',
        "Reload catalog from Cloud Foundry",
        state -> state.page() == null,
        state -> catalogPage.startRefresh(
            refreshLoader, worker, dispatch, () -> !state.quitRequested(), state::showStatus)));

    commands.addAll(ShellCommands.create());
    return List.copyOf(commands);
  }

  private static ShellCommand lifecycleCommand(
      Operation op,
      String description,
      Predicate<ApplicationCatalog.App> statePredicate,
      ApplicationCatalogPage catalogPage,
      AppLifecycleService lifecycleService,
      String envProfile,
      Executor worker,
      Consumer<Runnable> dispatch) {
    Predicate<ShellState> available = state -> {
      ApplicationCatalog.App app = state.selected(ApplicationCatalog.App.class);
      return app != null && !catalogPage.isOperationInFlight(app.guid())
          && statePredicate.test(app);
    };
    return new ShellCommand(
        op.commandName(),
        op.shortcut(),
        description,
        available,
        state -> {
          ApplicationCatalog.App app = state.selected(ApplicationCatalog.App.class);
          if (app == null || catalogPage.isOperationInFlight(app.guid())
              || !statePredicate.test(app)) {
            return;
          }
          String prompt = op.verb() + " " + appTarget(app, envProfile) + "?";
          state.requestConfirmation(prompt, () -> runLifecycleOperation(
              op, app, catalogPage, lifecycleService, state, worker, dispatch));
        });
  }

  private static String appTarget(ApplicationCatalog.App app, String envProfile) {
    String envSuffix = envProfile != null && !envProfile.isBlank()
        ? " [" + envProfile + "]" : "";
    return app.name() + " in " + app.orgName() + " \u203a " + app.spaceName() + envSuffix;
  }

  private static EnvEditorPage activeEnvEditor(ShellState state) {
    return state.activePage() instanceof EnvEditorPage editor ? editor : null;
  }

  private static boolean envDeleteAvailable(ShellState state) {
    EnvEditorPage ed = activeEnvEditor(state);
    return ed != null && !ed.isApplying() && ed.selected() != null && !ed.selected().isDeleted();
  }

  private static boolean appDeleteAvailable(ShellState state, ApplicationCatalogPage catalogPage,
      AppDeletionService deletionService) {
    if (deletionService == null || state.page() != null) {
      return false;
    }
    ApplicationCatalog.App app = state.selected(ApplicationCatalog.App.class);
    return app != null && !catalogPage.isOperationInFlight(app.guid());
  }

  /**
   * Step 1 of 2: a red inline prompt that defaults to No (Enter cancels; only {@code y}
   * continues). Continuing opens {@link AppDeletePage}, where the user must type {@code yes}.
   */
  private static void beginAppDeletion(
      ApplicationCatalog.App app,
      ApplicationCatalogPage catalogPage,
      AppDeletionService deletionService,
      String envProfile,
      ShellState state,
      Executor worker,
      Consumer<Runnable> dispatch) {
    state.requestDangerousConfirmation(
        "Step 1/2: Delete " + appTarget(app, envProfile) + "?",
        () -> {
          if (catalogPage.isOperationInFlight(app.guid())) {
            state.showError("Another operation is running on " + app.name() + ". Try again later.");
            return;
          }
          state.openPage(new AppDeletePage(app, envProfile, state, () -> runAppDeletion(
              app, catalogPage, deletionService, state, worker, dispatch)));
          state.showStatus("Step 2 of 2: type " + AppDeletePage.CONFIRMATION_WORD
              + " and press Enter to delete " + app.name() + ", or press Esc to cancel.");
        });
  }

  private static void runAppDeletion(
      ApplicationCatalog.App app,
      ApplicationCatalogPage catalogPage,
      AppDeletionService deletionService,
      ShellState state,
      Executor worker,
      Consumer<Runnable> dispatch) {
    if (state.activePage() instanceof AppDeletePage) {
      state.backNow();
    }
    if (catalogPage.isOperationInFlight(app.guid())) {
      state.showError("Another operation is running on " + app.name() + ". Try again later.");
      return;
    }
    String location = app.orgName() + " \u203a " + app.spaceName();
    Activity started = catalogPage.startOperation(app, "DELETING");
    state.showProgress("Deleting " + app.name() + " in background...");
    try {
      CompletableFuture.runAsync(() -> {
        try (var opMdc = MDC.putCloseable("op", "delete");
             var appMdc = MDC.putCloseable("app", app.name())) {
          deletionService.delete(app, () -> !state.quitRequested());
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
          throw new CompletionException(ex);
        } catch (IOException ex) {
          throw new CompletionException(ex);
        }
      }, worker).whenComplete((ignored, error) -> {
        Throwable cause = error == null ? null : unwrap(error);
        if (cause != null && !(cause instanceof CancellationException)) {
          LOG.warn("Delete failed for {} ({})", app.name(), app.guid(), cause);
        }
        started.afterAtLeast(catalogPage.minimumWait(), () -> {
          try {
            dispatch.accept(() -> {
              if (state.quitRequested()) {
                return;
              }
              if (cause == null) {
                catalogPage.removeApp(app.guid());
                long seconds = started.elapsed().toSeconds();
                String took = seconds >= 1
                    ? " (" + LoadingView.shortDuration(started.elapsed()) + ")" : "";
                state.showSuccess("Deleted " + app.name() + " from " + location + took);
              } else {
                catalogPage.finishOperation(app.guid(), null);
                if (!(cause instanceof CancellationException)) {
                  state.showError("Delete failed for " + app.name() + ": "
                      + ErrorMessages.describe(cause));
                }
              }
            });
          } catch (RuntimeException ex) {
            LOG.warn("Render dispatch failed", ex);
          }
        });
      });
    } catch (RejectedExecutionException ex) {
      LOG.warn("Delete rejected for {} ({})", app.name(), app.guid(), ex);
      catalogPage.finishOperation(app.guid(), null);
      state.showError("Delete failed for " + app.name()
          + ": The background worker is unavailable.");
    }
  }

  private static void runEnvApply(
      EnvEditorPage editor,
      EnvEditorService envEditorService,
      ApplicationCatalogPage catalogPage,
      AppLifecycleService lifecycleService,
      String envProfile,
      ShellState state,
      Executor worker,
      Consumer<Runnable> dispatch) {
    if (editor.isApplying() || !editor.draft().hasChanges()) {
      return;
    }
    ApplicationCatalog.App app = editor.app();
    int count = editor.draft().changeCount();
    String noun = count == 1 ? "change" : "changes";
    String progressLabel = "Applying " + count + " env " + noun + " to " + app.name() + "...";
    Activity started = editor.startApplying(progressLabel);
    state.showProgress(progressLabel);
    try {
      CompletableFuture.runAsync(() -> {
        try (var opMdc = MDC.putCloseable("op", "env-apply");
             var appMdc = MDC.putCloseable("app", app.name())) {
          envEditorService.apply(app, editor.draft());
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
          throw new CompletionException(ex);
        } catch (IOException ex) {
          throw new CompletionException(ex);
        }
      }, worker).whenComplete((ignored, error) -> {
        Throwable cause = error == null ? null : unwrap(error);
        if (cause != null) {
          LOG.warn("Environment update failed for {} ({})", app.name(), app.guid(), cause);
        }
        started.afterAtLeast(catalogPage.minimumWait(), () -> {
          try {
            dispatch.accept(() -> {
              if (state.quitRequested()) {
                return;
              }
              editor.finishApplying();
              if (cause == null) {
                if (state.activePage() == editor) {
                  state.backNow();
                }
                String summary = "Applied " + count + " env " + noun + " to " + app.name();
                if (lifecycleService != null && !catalogPage.isOperationInFlight(app.guid())) {
                  ApplicationCatalog.App targetApp = catalogPage.selected() != null
                      && catalogPage.selected().guid().equals(app.guid())
                      ? catalogPage.selected() : app;
                  state.requestConfirmation(
                      summary + ". Restart " + appTarget(targetApp, envProfile) + " now?",
                      () -> runLifecycleOperation(Operation.RESTART, targetApp, catalogPage,
                          lifecycleService, state, worker, dispatch),
                      () -> state.showSuccess(
                          summary + " (restart skipped; run /restart or /restage when ready)."));
                } else {
                  state.showSuccess(summary + ".");
                }
              } else {
                state.showError("Environment update failed for " + app.name() + ": "
                    + ErrorMessages.describe(cause));
              }
            });
          } catch (RuntimeException ex) {
            LOG.warn("Render dispatch failed", ex);
          }
        });
      });
    } catch (RejectedExecutionException ex) {
      LOG.warn("Environment update rejected for {} ({})", app.name(), app.guid(), ex);
      editor.finishApplying();
      state.showError("Environment update failed for " + app.name()
          + ": The background worker is unavailable.");
    }
  }

  private static void runLifecycleOperation(
      Operation op,
      ApplicationCatalog.App app,
      ApplicationCatalogPage catalogPage,
      AppLifecycleService lifecycleService,
      ShellState state,
      Executor worker,
      Consumer<Runnable> dispatch) {
    if (catalogPage.isOperationInFlight(app.guid())) {
      return;
    }
    Activity started = catalogPage.startOperation(app, op.badgeLabel());
    state.showProgress(op.presentParticiple() + " " + app.name() + " in background...");
    Consumer<String> stepListener = stepBadge -> {
      try {
        dispatch.accept(() -> {
          if (!state.quitRequested()) {
            catalogPage.updateOperationBadge(app.guid(), stepBadge);
          }
        });
      } catch (RuntimeException ex) {
        LOG.warn("Render dispatch failed", ex);
      }
    };
    try {
      CompletableFuture.supplyAsync(() -> {
        try (var opMdc = MDC.putCloseable("op", op.commandName());
             var appMdc = MDC.putCloseable("app", app.name())) {
          return Objects.requireNonNull(
              lifecycleService.execute(op, app, stepListener, () -> !state.quitRequested()));
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
          throw new CompletionException(ex);
        } catch (IOException ex) {
          throw new CompletionException(ex);
        }
      }, worker).whenComplete((updated, error) -> {
        Throwable cause = error == null ? null : unwrap(error);
        if (cause != null && !(cause instanceof CancellationException)) {
          LOG.warn("{} failed for {} ({})", op.verb(), app.name(), app.guid(), cause);
        }
        started.afterAtLeast(catalogPage.minimumWait(), () -> {
          try {
            dispatch.accept(() -> {
              if (state.quitRequested()) {
                return;
              }
              if (cause == null) {
                catalogPage.finishOperation(app.guid(), updated);
                long seconds = started.elapsed().toSeconds();
                String took = seconds >= 1
                    ? " (" + LoadingView.shortDuration(started.elapsed()) + ")" : "";
                state.showSuccess(op.pastParticiple() + " " + app.name()
                    + " \u2192 " + updated.state() + took);
              } else {
                catalogPage.finishOperation(app.guid(), null);
                if (!(cause instanceof CancellationException)) {
                  state.showError(op.verb() + " failed for " + app.name() + ": "
                      + ErrorMessages.describe(cause));
                }
              }
            });
          } catch (RuntimeException ex) {
            LOG.warn("Render dispatch failed", ex);
          }
        });
      });
    } catch (RejectedExecutionException ex) {
      LOG.warn("{} rejected for {} ({})", op.verb(), app.name(), app.guid(), ex);
      catalogPage.finishOperation(app.guid(), null);
      state.showError(op.verb() + " failed for " + app.name()
          + ": The background worker is unavailable.");
    }
  }

  private static void beginTruststore(
      ApplicationCatalog.App app,
      TruststoreService truststoreService,
      String envProfile,
      ShellState state) {
    state.openAsyncPage("Checking SSH access for " + app.name(), () -> {
      try (var opMdc = MDC.putCloseable("op", "truststore");
           var appMdc = MDC.putCloseable("app", app.name())) {
        TruststoreService.Preflight preflight = truststoreService.preflight(app);
        return new TruststorePathPage(
            preflight,
            envProfile,
            preflight.detectedRemotePath(),
            truststoreService.outputDir(),
            state,
            remotePath -> runTruststorePull(preflight, remotePath, truststoreService, state));
      } catch (TruststoreService.SafeTruststoreException ex) {
        LOG.warn("Truststore preflight failed for {} ({}): {}",
            app.name(), app.guid(), ex.getMessage());
        return backOnEnterErrorPage(" Truststore Error ", ex.getMessage(), state);
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        throw new CompletionException(ex);
      } catch (IOException ex) {
        LOG.warn("Truststore preflight failed for {} ({})", app.name(), app.guid(), ex);
        return backOnEnterErrorPage(" Truststore Error ",
            "Truststore check failed: " + ErrorMessages.describe(ex), state);
      }
    });
  }

  private static void runTruststorePull(
      TruststoreService.Preflight preflight,
      String remotePath,
      TruststoreService truststoreService,
      ShellState state) {
    if (state.activePage() instanceof TruststorePathPage) {
      state.backNow();
    }
    ApplicationCatalog.App app = preflight.app();
    state.openAsyncPage("Downloading truststore from " + app.name(), () -> {
      try (var opMdc = MDC.putCloseable("op", "truststore");
           var appMdc = MDC.putCloseable("app", app.name())) {
        TruststoreService.PullResult pulled = truststoreService.pull(preflight, remotePath);
        return new TruststoreConvertPage(
            pulled,
            state,
            password -> runTruststoreConversion(pulled, password, state),
            () -> {
              if (state.activePage() instanceof TruststoreConvertPage) {
                state.backNow();
              }
              state.openPage(new TruststoreViewPage(pulled));
            });
      } catch (TruststoreService.SafeTruststoreException ex) {
        LOG.warn("Truststore download failed for {} ({}): {}",
            app.name(), app.guid(), ex.getMessage());
        return backOnEnterErrorPage(" Truststore Error ", ex.getMessage(), state);
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        throw new CompletionException(ex);
      } catch (IOException ex) {
        LOG.warn("Truststore download failed for {} ({})", app.name(), app.guid(), ex);
        return backOnEnterErrorPage(" Truststore Error ",
            "Truststore download failed: " + ErrorMessages.describe(ex), state);
      }
    });
  }

  private static void runTruststoreConversion(
      TruststoreService.PullResult pulled,
      String password,
      ShellState state) {
    if (state.activePage() instanceof TruststoreConvertPage) {
      state.backNow();
    }
    state.openAsyncPage("Converting truststore to JKS", () -> {
      try (var opMdc = MDC.putCloseable("op", "truststore");
           var appMdc = MDC.putCloseable("app", pulled.appName())) {
        TruststoreConverter.Conversion conversion =
            TruststoreConverter.convert(pulled.savedPath(), password);
        LOG.info("Converted truststore for {} to {} ({} certificate(s))",
            pulled.appName(), conversion.jksPath(), conversion.certificateCount());
        return new TruststoreViewPage(pulled, conversion);
      } catch (TruststoreService.SafeTruststoreException ex) {
        LOG.warn("Truststore conversion failed for {}: {}", pulled.appName(), ex.getMessage());
        return new TruststoreViewPage(pulled, null,
            "JKS conversion failed: " + ex.getMessage(), Clock.systemDefaultZone());
      } catch (IOException ex) {
        LOG.warn("Truststore conversion failed for {}", pulled.appName(), ex);
        return new TruststoreViewPage(pulled, null,
            "JKS conversion failed: " + ErrorMessages.describe(ex), Clock.systemDefaultZone());
      }
    });
  }

  private static void runEnvExport(
      ApplicationCatalog.App app,
      EnvKeyNormalizer.Mode mode,
      EnvExportService envExportService,
      TruststoreService truststoreService,
      ShellState state) {
    if (state.activePage() instanceof ExportModePage) {
      state.backNow();
    }
    state.openAsyncPage("Exporting environment for " + app.name(), () -> {
      try (var opMdc = MDC.putCloseable("op", "export");
           var appMdc = MDC.putCloseable("app", app.name())) {
        EnvExportService.Prepared prepared = envExportService.prepare(app, mode);
        Optional<String> remotePath = truststoreService != null
            ? truststoreRemotePath(prepared) : Optional.empty();
        if (remotePath.isEmpty()) {
          return finishEnvExport(prepared, Map.of(), null, envExportService);
        }
        String resolvedPath = remotePath.get();
        LOG.info("Detected truststore env key '{}' for app {} ({}); offering SSH download from {}",
            prepared.truststoreKey().orElseThrow(), app.name(), app.guid(), resolvedPath);
        return new ExportTruststorePage(
            app,
            resolvedPath,
            download -> continueEnvExport(
                prepared, resolvedPath, download, envExportService, truststoreService, state));
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        throw new CompletionException(ex);
      } catch (IOException ex) {
        LOG.warn("Environment export failed for {} ({})", app.name(), app.guid(), ex);
        return safeErrorPage(" Export Error ", "Export failed: " + ErrorMessages.describe(ex));
      }
    });
  }

  private static void continueEnvExport(
      EnvExportService.Prepared prepared,
      String remotePath,
      boolean download,
      EnvExportService envExportService,
      TruststoreService truststoreService,
      ShellState state) {
    if (state.activePage() instanceof ExportTruststorePage) {
      state.backNow();
    }
    ApplicationCatalog.App app = prepared.app();
    String label = download
        ? "Downloading truststore and exporting " + app.name()
        : "Exporting environment for " + app.name();
    state.openAsyncPage(label, () -> {
      try (var opMdc = MDC.putCloseable("op", "export");
           var appMdc = MDC.putCloseable("app", app.name())) {
        if (!download) {
          LOG.info("Skipping truststore download during /export for app {} ({})",
              app.name(), app.guid());
          return finishEnvExport(prepared, Map.of(),
              "Download skipped; TRUSTSTORE was not exported.", envExportService);
        }
        try {
          TruststoreService.Preflight preflight =
              truststoreService.preflight(app, prepared.vars());
          TruststoreService.PullResult pulled = truststoreService.pull(preflight, remotePath);
          String localPath = pulled.savedPath().toAbsolutePath().toString();
          String key = prepared.truststoreKey().orElseThrow();
          LOG.info("Overriding '{}' in exported .env for app {} ({}) with downloaded truststore {}",
              key, app.name(), app.guid(), localPath);
          return finishEnvExport(prepared, Map.of(key, localPath), null, envExportService);
        } catch (TruststoreService.SafeTruststoreException ex) {
          LOG.warn("Truststore download during export failed for {} ({}): {}",
              app.name(), app.guid(), ex.getMessage());
          return finishEnvExport(prepared, Map.of(),
              "Truststore not downloaded: " + ex.getMessage(), envExportService);
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
          throw new CompletionException(ex);
        } catch (IOException ex) {
          LOG.warn("Truststore download during export failed for {} ({})",
              app.name(), app.guid(), ex);
          return finishEnvExport(prepared, Map.of(),
              "Truststore not downloaded: " + ErrorMessages.describe(ex), envExportService);
        }
      }
    });
  }

  private static ShellPage finishEnvExport(
      EnvExportService.Prepared prepared,
      Map<String, String> overrides,
      String truststoreNote,
      EnvExportService envExportService) {
    try {
      return new EnvExportPage(envExportService.finish(prepared, overrides, truststoreNote));
    } catch (IOException ex) {
      LOG.warn("Environment export failed for {} ({})",
          prepared.app().name(), prepared.app().guid(), ex);
      return safeErrorPage(" Export Error ", "Export failed: " + ErrorMessages.describe(ex));
    }
  }

  private static Optional<String> truststoreRemotePath(EnvExportService.Prepared prepared) {
    if (prepared.truststoreKey().isEmpty()) {
      return Optional.empty();
    }
    String key = prepared.truststoreKey().get();
    Optional<String> raw = prepared.truststoreRemotePath();
    if (raw.isEmpty()) {
      LOG.info("Env variable '{}' for app {} ({}) is blank; skipping truststore download prompt",
          key, prepared.app().name(), prepared.app().guid());
      return Optional.empty();
    }
    try {
      return Optional.of(TruststoreService.validateRemotePath(raw.get()));
    } catch (TruststoreService.SafeTruststoreException ex) {
      LOG.info("Env variable '{}' for app {} ({}) is not a valid absolute remote path; "
          + "skipping truststore download prompt",
          key, prepared.app().name(), prepared.app().guid());
      return Optional.empty();
    }
  }

  private static ShellPage safeErrorPage(String title, String message) {
    return () -> panel(column(
        text(" " + message).fg(Color.LIGHT_YELLOW),
        text(""),
        text(" Press Esc or /back to return to the app catalog.").dim()))
        .title(title).rounded().borderColor(Color.RED).fill();
  }

  private static ShellPage backOnEnterErrorPage(String title, String message, ShellState state) {
    return new ShellPage() {
      @Override
      public EventResult handleKey(KeyEvent event) {
        if (event.isKey(KeyCode.ENTER)) {
          state.backNow();
          return EventResult.HANDLED;
        }
        return EventResult.UNHANDLED;
      }

      @Override
      public Element render() {
        return panel(column(
            text(" " + message).fg(Color.LIGHT_YELLOW),
            text(""),
            text(" Press Enter, Esc, or /back to return to the app catalog.").dim()))
            .title(title).rounded().borderColor(Color.RED).fill();
      }
    };
  }

  private static Throwable unwrap(Throwable error) {
    return error instanceof CompletionException && error.getCause() != null
        ? error.getCause() : error;
  }
}
