package cf.explorer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cf.explorer.config.EnvProcessor;
import cf.explorer.config.ExplorerConfig;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

class CfExplorerTest {
  @TempDir Path home;

  @Test
  void readsPropertyDefaultsAndAllowsCommandLineOverrides() throws Exception {
    String previousHome = System.getProperty("user.home");
    String previousPath = System.getProperty("picocli.defaults.cf-explorer.path");
    String previousUrl = System.getProperty("CF_API_URL");
    try {
      System.setProperty("user.home", home.toString());
      System.clearProperty("picocli.defaults.cf-explorer.path");
      System.setProperty("CF_API_URL", "https://system.example");
      assertEquals("https://system.example", parseUrl());

      Files.writeString(home.resolve(".cf-explorer.properties"),
          "cf-api-url=https://configured.example\n");
      assertEquals("https://configured.example", parseUrl());
      assertEquals("https://cli.example", parseUrl("--cf-api-url", "https://cli.example"));

      Path custom = home.resolve("custom.properties");
      Files.writeString(custom, "cf-api-url=https://custom.example\n");
      System.setProperty("picocli.defaults.cf-explorer.path", custom.toString());
      assertEquals("https://custom.example", parseUrl());
      Files.writeString(custom, "unrelated=value\n");
      assertEquals("https://system.example", parseUrl());
    } finally {
      System.setProperty("user.home", previousHome);
      if (previousPath == null) {
        System.clearProperty("picocli.defaults.cf-explorer.path");
      } else {
        System.setProperty("picocli.defaults.cf-explorer.path", previousPath);
      }
      if (previousUrl == null) {
        System.clearProperty("CF_API_URL");
      } else {
        System.setProperty("CF_API_URL", previousUrl);
      }
    }
  }

  @Test
  void readsTheEnvironmentVariable() throws Exception {
    ProcessBuilder builder = new ProcessBuilder(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-Duser.home=" + home, "-cp",
        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
        EnvironmentProbe.class.getName());
    builder.environment().put("CF_API_URL", "https://environment.example");
    builder.environment().remove("JAVA_TOOL_OPTIONS");
    Process process = builder.redirectErrorStream(true).start();
    try {
      assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Environment probe timed out");
      String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      assertEquals(0, process.exitValue(), output);
      assertEquals("https://environment.example", output.strip());
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly();
        process.waitFor();
      }
    }
  }

  public static class EnvironmentProbe {
    public static void main(String[] args) {
      CfExplorer app = new CfExplorer();
      new CommandLine(app).parseArgs(args);
      System.out.println(app.cfApiUrl);
    }
  }

  public static class LogLimitProbe {
    public static void main(String[] args) {
      CfExplorer app = new CfExplorer();
      new CommandLine(app).parseArgs(args);
      System.out.println(app.buildConfig().logMaxLines());
    }
  }

  @Test
  void logLimitResolvesEnvironmentPropertiesProfileAndCli() throws Exception {
    Path properties = home.resolve(".cf-explorer.properties");
    ProcessBuilder builder = new ProcessBuilder(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-Duser.home=" + home, "-cp",
        System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
        LogLimitProbe.class.getName());
    builder.environment().remove("JAVA_TOOL_OPTIONS");
    builder.environment().put("CF_LOG_MAX_LINES", "6000");
    builder.environment().put("CF_LOG_MAX_LINES_PROD", "7000");

    assertEquals("6000", runProbe(builder));
    Files.writeString(properties, "log-max-lines=6500\n");
    assertEquals("6500", runProbe(builder));
    builder.command().addAll(List.of("--env", "prod"));
    assertEquals("7000", runProbe(builder));
    builder.command().addAll(List.of("--log-max-lines", "8000"));
    assertEquals("8000", runProbe(builder));
  }

  private static String runProbe(ProcessBuilder builder) throws Exception {
    Process process = builder.redirectErrorStream(true).start();
    try {
      assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Environment probe timed out");
      String output = new String(process.getInputStream().readAllBytes(),
          java.nio.charset.StandardCharsets.UTF_8);
      assertEquals(0, process.exitValue(), output);
      return output.strip();
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly();
        process.waitFor();
      }
    }
  }

  @Test
  void logLimitRejectsInvalidValuesWithoutEchoingThem() {
    for (String value : List.of("0", "-1", "abc-secret", "2147483648")) {
      StringWriter error = new StringWriter();
      CommandLine command = new CommandLine(new CfExplorer()).setErr(new PrintWriter(error));
      assertEquals(1, command.execute("--log-max-lines", value));
      assertTrue(error.toString().contains("--log-max-lines"));
      assertFalse(error.toString().contains(value));
    }
    CfExplorer profile = new CfExplorer();
    new CommandLine(profile).parseArgs("--env", "prod");
    assertThrows(IllegalArgumentException.class,
        () -> profile.buildConfig(Map.of("user.home", home.toString())::get,
            Map.of("CF_LOG_MAX_LINES_PROD", "0")::get));
  }

  private String parseUrl(String... args) {
    CfExplorer app = new CfExplorer();
    new CommandLine(app).parseArgs(args);
    return app.cfApiUrl;
  }

  @Test
  void startsTheScreenWithoutOptions() {
    AtomicBoolean started = new AtomicBoolean();
    AtomicReference<ExplorerConfig> captured = new AtomicReference<>();
    CommandLine command = new CommandLine(new CfExplorer() {
      @Override
      void showScreen(ExplorerConfig config) {
        started.set(true);
        captured.set(config);
      }
    });

    assertEquals(0, command.execute());
    assertTrue(started.get());
    ExplorerConfig config = captured.get();
    assertNotNull(config);
    assertFalse(config.fresh());
    assertFalse(config.debug());
    assertEquals(4_000, config.logMaxLines());
    assertTrue(config.copyToClipboard());
    assertEquals(List.of("TRUSTSTORE"), config.excludeKeys());
    assertEquals(Map.of("SPRING_APPLICATION_JSON", EnvProcessor.JSON), config.postProcessors());
    assertEquals("KEYSTORE", config.keystoreVar());
    assertEquals("KEYSTORE_PASSWORD", config.keystorePasswordVar());
  }

  @Test
  void validatesProfileNameAndResolvesProfilePrecedenceAndPaths() {
    StringWriter error = new StringWriter();
    CommandLine invalid = new CommandLine(new CfExplorer() {
      @Override
      void showScreen(ExplorerConfig config) {}
    }).setErr(new PrintWriter(error));
    assertEquals(1, invalid.execute("--env", "../bad/profile"));
    assertTrue(error.toString().contains("--env"));

    CfExplorer app = new CfExplorer();
    new CommandLine(app).parseArgs("--env", "prod", "--cf-api-url", "https://cli-api.example",
        "--fresh", "--no-copy-to-clipboard",
        "--exclude-key", "A", "--exclude-key", "B",
        "--post-process", "CUSTOM=JSON",
        "--keystore-var", "KS", "--keystore-password-var", "KS_PASS");

    Map<String, String> sysProps = Map.of(
        "user.home", home.toString(),
        "CF_UAA_URL_PROD", "https://sys-uaa-prod.example");
    Map<String, String> envVars = Map.of(
        "CF_UAA_URL_PROD", "https://env-uaa-prod.example",
        "CF_API_URL_PROD", "https://env-api-prod.example",
        "CF_USERNAME_PROD", "prod-user",
        "CF_PASSWORD_PROD", "prod-pass",
        "CF_WEB_URL_PROD", "https://apps-prod.example");

    ExplorerConfig config = app.buildConfig(sysProps::get, envVars::get);
    assertEquals("prod", config.env());
    assertEquals("https://cli-api.example", config.cfApiUrl());
    assertEquals("https://sys-uaa-prod.example", config.uaaUrl());
    assertEquals("prod-user", config.cfUsername());
    assertEquals("prod-pass", config.cfPassword());
    assertEquals("https://apps-prod.example", config.cfWebUrl());
    assertTrue(config.fresh());
    assertFalse(config.copyToClipboard());
    assertEquals(List.of("A", "B"), config.excludeKeys());
    assertEquals(Map.of("CUSTOM", EnvProcessor.JSON), config.postProcessors());
    assertEquals("KS", config.keystoreVar());
    assertEquals("KS_PASS", config.keystorePasswordVar());
    assertEquals(home.resolve(".cf-explorer").resolve("prod"), config.profileDir());
    assertEquals(home.resolve(".cf-explorer").resolve("prod").resolve("cache"), config.cacheDir());
    assertEquals(home.resolve(".cf-explorer").resolve("prod").resolve("envs"), config.envsDir());
    assertEquals(home.resolve(".cf-explorer").resolve("prod").resolve("keystores"),
        config.keystoresDir());
    assertEquals(home.resolve(".cf-explorer").resolve("prod").resolve("certs"), config.certsDir());
    assertEquals(home.resolve(".cf-explorer").resolve("prod").resolve("logs"), config.logsDir());
    assertEquals(config.logsDir().resolve("apps"), config.appLogsDir());
    assertEquals(home.resolve(".cf-explorer").resolve("prod").resolve("logs")
        .resolve("cf-explorer.log"), config.logFile());
  }

  @Test
  void rejectsUnknownOptions() {
    StringWriter error = new StringWriter();
    CommandLine command = new CommandLine(new CfExplorer()).setErr(new PrintWriter(error));

    assertEquals(2, command.execute("--unknown"));
    assertTrue(error.toString().contains("--unknown"));
  }

  @Test
  void skipSslValidationIsOffByDefaultAndResolvesPerProfile() {
    Map<String, String> sysProps = Map.of("user.home", home.toString());

    CfExplorer defaults = new CfExplorer();
    new CommandLine(defaults).parseArgs();
    assertFalse(defaults.buildConfig(sysProps::get, k -> null).skipSslValidation());

    CfExplorer profile = new CfExplorer();
    new CommandLine(profile).parseArgs("--env", "lab");
    assertTrue(profile.buildConfig(sysProps::get,
        Map.of("CF_SKIP_SSL_VALIDATION_LAB", "true")::get).skipSslValidation());

    CfExplorer explicit = new CfExplorer();
    new CommandLine(explicit).parseArgs("--env", "lab", "--no-skip-ssl-validation");
    assertFalse(explicit.buildConfig(sysProps::get,
        Map.of("CF_SKIP_SSL_VALIDATION_LAB", "true")::get).skipSslValidation());

    CfExplorer flag = new CfExplorer();
    new CommandLine(flag).parseArgs("--skip-ssl-validation");
    assertTrue(flag.buildConfig(sysProps::get, k -> null).skipSslValidation());
  }

  @Test
  void debugIsOffByDefaultAndResolvesPerProfileAndCli() {
    Map<String, String> sysProps = Map.of("user.home", home.toString());

    CfExplorer defaults = new CfExplorer();
    new CommandLine(defaults).parseArgs();
    assertFalse(defaults.buildConfig(sysProps::get, k -> null).debug());

    CfExplorer profile = new CfExplorer();
    new CommandLine(profile).parseArgs("--env", "lab");
    ExplorerConfig labConfig = profile.buildConfig(
        sysProps::get, Map.of("CF_DEBUG_LAB", "true")::get);
    assertTrue(labConfig.debug());
    assertEquals(
        home.resolve(".cf-explorer").resolve("lab").resolve("logs").resolve("cf-explorer.log"),
        labConfig.logFile());

    CfExplorer negated = new CfExplorer();
    new CommandLine(negated).parseArgs("--env", "lab", "--no-debug");
    assertFalse(negated.buildConfig(
        sysProps::get, Map.of("CF_DEBUG_LAB", "true")::get).debug());

    CfExplorer enabled = new CfExplorer();
    new CommandLine(enabled).parseArgs("--debug");
    assertTrue(enabled.buildConfig(sysProps::get, k -> null).debug());
  }

  @Test
  void updateCheckCanBeDisabledByEnvironmentAndOverriddenByFlag() {
    Map<String, String> off = Map.of("CF_UPDATE_CHECK", "false");

    CfExplorer app = new CfExplorer();
    new CommandLine(app).parseArgs();
    assertTrue(app.updateCheckEnabled(k -> null, k -> null));

    CfExplorer prod = new CfExplorer();
    new CommandLine(prod).parseArgs("--env", "prod");
    assertFalse(prod.updateCheckEnabled(k -> null, Map.of("CF_UPDATE_CHECK_PROD", "false")::get));

    CfExplorer flagged = new CfExplorer();
    new CommandLine(flagged).parseArgs("--update-check");
    assertTrue(flagged.updateCheckEnabled(k -> null, off::get));
  }
}
