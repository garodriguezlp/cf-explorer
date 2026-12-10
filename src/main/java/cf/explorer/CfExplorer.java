///usr/bin/env jbang "$0" "$@" ; exit $?

//JAVA 17+

//COMPILE_OPTIONS -encoding UTF-8
//RUNTIME_OPTIONS -Dfile.encoding=UTF-8

//DEPS org.jline:jline:3.25.1
//DEPS dev.tamboui:tamboui-toolkit:0.7.0
//DEPS dev.tamboui:tamboui-jline3-backend:0.7.0
//DEPS info.picocli:picocli:4.7.6
//DEPS com.fasterxml.jackson.core:jackson-databind:2.19.1
//DEPS org.slf4j:slf4j-api:2.0.17
//DEPS org.slf4j:slf4j-jdk14:2.0.17
//DEPS org.apache.sshd:sshd-common:2.12.1
//DEPS org.apache.sshd:sshd-core:2.12.1

//SOURCES ExplorerCommands.java
//SOURCES ExplorerScreen.java
//SOURCES browser/AppsManagerUrl.java
//SOURCES browser/BrowserLauncher.java
//SOURCES catalog/AppStatus.java
//SOURCES catalog/AppStatusService.java
//SOURCES catalog/ApplicationCatalog.java
//SOURCES catalog/CachedCatalogService.java
//SOURCES catalog/CatalogCacheStore.java
//SOURCES catalog/CatalogProgress.java
//SOURCES catalog/CloudFoundryCatalogClient.java
//SOURCES catalog/CloudFoundryException.java
//SOURCES catalog/HttpExchangeLogger.java
//SOURCES config/EnvProcessor.java
//SOURCES config/ExplorerConfig.java
//SOURCES env/EnvDraft.java
//SOURCES env/EnvEditorService.java
//SOURCES env/JsonFormatter.java
//SOURCES export/EnvExportService.java
//SOURCES export/EnvFileWriter.java
//SOURCES export/EnvKeyNormalizer.java
//SOURCES info/AppInfoService.java
//SOURCES io/ClipboardSupport.java
//SOURCES io/LogSetup.java
//SOURCES io/PasswordFile.java
//SOURCES keystore/KeystoreEntry.java
//SOURCES keystore/KeystoreService.java
//SOURCES lifecycle/AppDeletionService.java
//SOURCES lifecycle/AppLifecycleService.java
//SOURCES logs/AppLogWriter.java
//SOURCES logs/LogCache.java
//SOURCES logs/LogCaptureService.java
//SOURCES logs/LogWindow.java
//SOURCES logs/RecentLogsFilter.java
//SOURCES logs/RetryAfter.java
//SOURCES logs/TailDeduplicator.java
//SOURCES model/Activity.java
//SOURCES model/ShellCommand.java
//SOURCES model/ShellCommands.java
//SOURCES model/ShellPage.java
//SOURCES model/ShellState.java
//SOURCES truststore/AppSshClient.java
//SOURCES truststore/HostKeyFingerprint.java
//SOURCES truststore/TruststoreConverter.java
//SOURCES truststore/TruststoreService.java
//SOURCES ui/AppDeletePage.java
//SOURCES ui/AppLogsPage.java
//SOURCES ui/ApplicationCatalogPage.java
//SOURCES ui/CertificateListView.java
//SOURCES ui/EnvEditorPage.java
//SOURCES ui/EnvExportPage.java
//SOURCES ui/ErrorMessages.java
//SOURCES ui/ExportModePage.java
//SOURCES ui/ExportTruststorePage.java
//SOURCES ui/InfoPage.java
//SOURCES ui/KeystoreViewPage.java
//SOURCES ui/JsonHighlighter.java
//SOURCES ui/LoadingView.java
//SOURCES ui/ShellView.java
//SOURCES ui/TruststoreConvertPage.java
//SOURCES ui/TruststorePathPage.java
//SOURCES ui/TruststoreViewPage.java
//SOURCES update/UpdateChecker.java

package cf.explorer;

import cf.explorer.config.EnvProcessor;
import cf.explorer.config.ExplorerConfig;
import cf.explorer.io.LogSetup;
import cf.explorer.update.UpdateChecker;
import java.util.Locale;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParseResult;
import picocli.CommandLine.PropertiesDefaultProvider;
import picocli.CommandLine.Spec;

/**
 * Command-line entry point shared by Maven and JBang. Every JBang directive for the application
 * lives in this file; see {@code DependencyAlignmentTest}.
 */
@Command(name = "cf-explorer", mixinStandardHelpOptions = true,
    defaultValueProvider = PropertiesDefaultProvider.class,
    version = "cf-explorer " + CfExplorer.VERSION,
    description = "Interactive Cloud Foundry environment browser.",
    footer = {"",
        "Defaults can also be set in ~/.cf-explorer.properties using option names without",
        "leading dashes, for example: cf-api-url=https://api.sys.example.com"})
public class CfExplorer implements Callable<Integer> {
  private static final Logger LOG = LoggerFactory.getLogger(CfExplorer.class);

  /** Kept in sync with the Maven project version by {@code DependencyAlignmentTest}. */
  static final String VERSION = "0.1.4";

  @Spec
  CommandSpec spec;

  @Option(names = "--env",
      description = "Profile name (letters, digits, hyphens, underscores). "
          + "Reads CF_*_<ENV> variables first and scopes local files to ~/.cf-explorer/<env>/.")
  String env;

  @Option(names = "--cf-api-url",
      defaultValue = "${CF_API_URL:-http://localhost:9090}",
      description = "Cloud Foundry API URL. Env: CF_API_URL[_<ENV>].")
  String cfApiUrl;

  @Option(names = "--uaa-url", defaultValue = "${CF_UAA_URL:-http://localhost:9090}",
      description = "UAA URL. Env: CF_UAA_URL[_<ENV>].")
  String uaaUrl;

  @Option(names = "--cf-username", defaultValue = "${CF_USERNAME:-admin}",
      description = "Cloud Foundry username. Env: CF_USERNAME[_<ENV>].")
  String username;

  @Option(names = "--cf-password", defaultValue = "${CF_PASSWORD:-admin}",
      description = "Cloud Foundry password. Env: CF_PASSWORD[_<ENV>].")
  String password;

  @Option(names = "--cf-web-url", defaultValue = "${CF_WEB_URL:-http://localhost:9090}",
      description = "CF Apps Manager base URL. Env: CF_WEB_URL[_<ENV>].")
  String cfWebUrl;

  @Option(names = "--skip-ssl-validation", negatable = true,
      defaultValue = "${CF_SKIP_SSL_VALIDATION:-false}", fallbackValue = "true",
      description = "Do not verify TLS certificates or host names (self-signed foundations). "
          + "Env: CF_SKIP_SSL_VALIDATION[_<ENV>]. Default: false.")
  boolean skipSslValidation;

  @Option(names = "--fresh",
      description = "Ignore local catalog cache and fetch fresh data from Cloud Foundry.")
  boolean fresh;

  @Option(names = "--exclude-key",
      description = "Keys to exclude from .env export (exact, case-sensitive). Repeatable.",
      defaultValue = ExplorerConfig.DEFAULT_EXCLUDE_KEY)
  List<String> excludeKeys;

  @Option(names = "--post-process",
      description = "Apply a named post-processor to specific keys. Format: KEY=PROCESSOR.",
      defaultValue = "SPRING_APPLICATION_JSON=JSON")
  Map<String, EnvProcessor> postProcessors;

  @Option(names = "--keystore-var",
      description = "CF env var holding the base64-encoded JKS keystore.",
      defaultValue = "${KEYSTORE_VAR:-KEYSTORE}")
  String keystoreVar;

  @Option(names = "--keystore-password-var",
      description = "CF env var holding the base64-encoded keystore password.",
      defaultValue = "${KEYSTORE_PASSWORD_VAR:-KEYSTORE_PASSWORD}")
  String keystorePasswordVar;

  @Option(names = "--copy-to-clipboard",
      negatable = true,
      description = "Copy exported file paths to the system clipboard. Default: true.",
      defaultValue = "true",
      fallbackValue = "true")
  boolean copyToClipboard;

  @Option(names = "--log-max-lines", defaultValue = "${CF_LOG_MAX_LINES:-4000}",
      description = "Maximum lines retained in a cached log download (positive integer). "
          + "Env: CF_LOG_MAX_LINES[_<ENV>]. Default: 4000.")
  String logMaxLines;

  @Option(names = "--update-check", negatable = true,
      defaultValue = "${CF_UPDATE_CHECK:-true}", fallbackValue = "true",
      description = "Check GitHub at startup for a newer release (sends no local data). "
          + "Env: CF_UPDATE_CHECK[_<ENV>]. Default: true.")
  boolean updateCheck;

  @Option(names = "--debug", negatable = true,
      defaultValue = "${CF_DEBUG:-false}", fallbackValue = "true",
      description = "Enable debug logging including full HTTP requests, responses, and exception "
          + "details (may write sensitive data to cf-explorer.log). "
          + "Env: CF_DEBUG[_<ENV>]. Default: false.")
  boolean debug;

  public static void main(String[] args) {
    System.exit(new CommandLine(new CfExplorer()).execute(args));
  }

  @Override
  public Integer call() throws Exception {
    if (!ExplorerConfig.isValidEnv(env)) {
      String message =
          "Error: --env value must contain only letters, digits, hyphens, or underscores.";
      if (spec != null && spec.commandLine() != null) {
        spec.commandLine().getErr().println(message);
      } else {
        System.err.println(message);
      }
      return 1;
    }
    ExplorerConfig config;
    try {
      config = buildConfig();
    } catch (InvalidLogLimitException ex) {
      if (spec != null && spec.commandLine() != null) {
        spec.commandLine().getErr().println(ex.getMessage());
      } else {
        System.err.println(ex.getMessage());
      }
      return 1;
    }
    LogSetup.toFile(config.logsDir(), config.debug());
    LOG.info(
        "Session started: version={} java={} os={} env={} api={} uaa={} web={} skipSsl={} fresh={} debug={}",
        VERSION,
        System.getProperty("java.version"),
        System.getProperty("os.name"),
        config.env() != null ? config.env() : "default",
        config.cfApiUrl(),
        config.uaaUrl(),
        config.cfWebUrl(),
        config.skipSslValidation(),
        config.fresh(),
        config.debug());
    if (config.debug()) {
      LOG.warn(
          "DEBUG MODE ACTIVE: full HTTP requests, responses, and sensitive data may be written to {}",
          config.logFile().toAbsolutePath());
    }
    try {
      showScreen(config);
    } finally {
      LOG.info("Session ended");
      LogSetup.close();
    }
    return 0;
  }

  ExplorerConfig buildConfig() {
    return buildConfig(System::getProperty, System::getenv);
  }

  ExplorerConfig buildConfig(Function<String, String> systemProperties,
      Function<String, String> environment) {
    String suffix = ExplorerConfig.envSuffix(env);
    ParseResult parseResult = spec != null && spec.commandLine() != null
        ? spec.commandLine().getParseResult() : null;
    return new ExplorerConfig(
        env,
        resolveOption(parseResult, "--uaa-url", uaaUrl, "CF_UAA_URL", suffix,
            ExplorerConfig.DEFAULT_URL, systemProperties, environment),
        resolveOption(parseResult, "--cf-api-url", cfApiUrl, "CF_API_URL", suffix,
            ExplorerConfig.DEFAULT_URL, systemProperties, environment),
        resolveOption(parseResult, "--cf-username", username, "CF_USERNAME", suffix,
            ExplorerConfig.DEFAULT_USERNAME, systemProperties, environment),
        resolveOption(parseResult, "--cf-password", password, "CF_PASSWORD", suffix,
            ExplorerConfig.DEFAULT_PASSWORD, systemProperties, environment),
        resolveOption(parseResult, "--cf-web-url", cfWebUrl, "CF_WEB_URL", suffix,
            ExplorerConfig.DEFAULT_URL, systemProperties, environment),
        resolveFlag(parseResult, "--skip-ssl-validation", skipSslValidation,
            "CF_SKIP_SSL_VALIDATION", suffix, systemProperties, environment),
        fresh,
        excludeKeys != null ? excludeKeys : List.of(ExplorerConfig.DEFAULT_EXCLUDE_KEY),
        postProcessors != null ? postProcessors : Map.of("SPRING_APPLICATION_JSON", EnvProcessor.JSON),
        keystoreVar != null ? keystoreVar : ExplorerConfig.DEFAULT_KEYSTORE_VAR,
        keystorePasswordVar != null ? keystorePasswordVar
            : ExplorerConfig.DEFAULT_KEYSTORE_PASSWORD_VAR,
        copyToClipboard,
        resolveFlag(parseResult, "--debug", debug,
            "CF_DEBUG", suffix, systemProperties, environment),
        resolveLogLimit(resolveOption(parseResult, "--log-max-lines", logMaxLines,
            "CF_LOG_MAX_LINES", suffix, String.valueOf(ExplorerConfig.DEFAULT_LOG_MAX_LINES),
            systemProperties, environment)),
        ExplorerConfig.profileDir(systemProperties.apply("user.home"), env));
  }

  private static int resolveLogLimit(String value) {
    try {
      int limit = Integer.parseInt(value.trim());
      if (limit > 0) {
        return limit;
      }
    } catch (NumberFormatException ignored) {
      // Report a safe configuration error without exposing environment values.
    }
    throw new InvalidLogLimitException();
  }

  private static final class InvalidLogLimitException extends IllegalArgumentException {
    private InvalidLogLimitException() {
      super("Error: --log-max-lines / CF_LOG_MAX_LINES must be a positive integer.");
    }
  }

  private static String resolveOption(ParseResult parseResult, String optionName,
      String parsedValue, String baseVar, String envSuffix, String fallback,
      Function<String, String> systemProperties, Function<String, String> environment) {
    if (parseResult != null && parseResult.hasMatchedOption(optionName)) {
      return parsedValue;
    }
    if (!envSuffix.isEmpty()) {
      String profileKey = baseVar + envSuffix;
      String sysVal = systemProperties.apply(profileKey);
      if (sysVal != null && !sysVal.isBlank()) {
        return sysVal;
      }
      String envVal = environment.apply(profileKey);
      if (envVal != null && !envVal.isBlank()) {
        return envVal;
      }
    }
    return parsedValue != null && !parsedValue.isBlank() ? parsedValue : fallback;
  }

  private static boolean resolveFlag(ParseResult parseResult, String optionName,
      boolean parsedValue, String baseVar, String envSuffix,
      Function<String, String> systemProperties, Function<String, String> environment) {
    if (parseResult != null && parseResult.hasMatchedOption(optionName)) {
      return parsedValue;
    }
    String resolved = resolveOption(null, optionName, String.valueOf(parsedValue), baseVar,
        envSuffix, String.valueOf(parsedValue), systemProperties, environment);
    return Boolean.parseBoolean(resolved.trim().toLowerCase(Locale.ROOT));
  }

  boolean updateCheckEnabled(Function<String, String> systemProperties,
      Function<String, String> environment) {
    ParseResult parseResult = spec != null && spec.commandLine() != null
        ? spec.commandLine().getParseResult() : null;
    return resolveFlag(parseResult, "--update-check", updateCheck, "CF_UPDATE_CHECK",
        ExplorerConfig.envSuffix(env), systemProperties, environment);
  }

  void showScreen(ExplorerConfig config) throws Exception {
    ExplorerScreen screen = new ExplorerScreen(config,
        updateCheckEnabled(System::getProperty, System::getenv) ? new UpdateChecker(VERSION) : null);
    screen.run();
    screen.quitNotices().forEach(System.out::println);
  }
}
