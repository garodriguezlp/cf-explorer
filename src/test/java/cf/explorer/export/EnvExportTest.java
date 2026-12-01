package cf.explorer.export;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.catalog.CloudFoundryCatalogClient;
import cf.explorer.config.EnvProcessor;
import com.github.tomakehurst.wiremock.WireMockServer;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EnvExportTest {
  @TempDir Path temp;

  @Test
  void writesSortedQuotedExcludedAndPostProcessedEnvFile() throws Exception {
    var app = new ApplicationCatalog.App("g1", "my app/v1", "STARTED", "s1", "dev", "o1", "org",
        "2024-01-01", "2024-01-02");
    Map<String, String> vars = new LinkedHashMap<>();
    vars.put("Z_KEY", "plain");
    vars.put("A_EMPTY", "");
    vars.put("GREETING", "it's alive!");
    vars.put("QUOTED", "\"already quoted\"");
    vars.put("TRUSTSTORE", "should-be-excluded");
    vars.put("truststore", "case-sensitive-kept");
    vars.put("SPRING_APPLICATION_JSON",
        "\"{\\\"host\\\":\\\"db.internal\\\",   \\\"port\\\":5432}\"");

    Path envsDir = temp.resolve("prod").resolve("envs");
    EnvFileWriter.WriteResult result = EnvFileWriter.write(
        app, vars, List.of("TRUSTSTORE"), Map.of("SPRING_APPLICATION_JSON", EnvProcessor.JSON),
        envsDir, LocalDateTime.of(2026, 3, 15, 9, 8, 7));

    assertEquals(envsDir.resolve("my-app-v1-20260315-090807.env"), result.path());
    assertEquals(6, result.writtenCount());
    assertEquals(List.of("TRUSTSTORE"), result.excludedKeys());
    assertEquals(List.of("SPRING_APPLICATION_JSON"), result.postProcessedKeys());

    String content = Files.readString(result.path());
    assertEquals(
        "A_EMPTY=''\n"
            + "GREETING='it'\\''s alive!'\n"
            + "QUOTED='already quoted'\n"
            + "SPRING_APPLICATION_JSON='{\"host\":\"db.internal\", \"port\":5432}'\n"
            + "Z_KEY='plain'\n"
            + "truststore='case-sensitive-kept'\n",
        content);
  }

  @Test
  void reportsClipboardOutcomesSeparatelyFromFileWriteAndHandlesWireMockEnvVars() throws Exception {
    Path mappings = Files.createDirectory(temp.resolve("mappings"));
    try (var files = Files.list(Path.of("wiremock", "mappings"))) {
      for (Path file : files.toList()) {
        Files.copy(file, mappings.resolve(file.getFileName()));
      }
    }
    WireMockServer server = new WireMockServer(wireMockConfig().dynamicPort()
        .usingFilesUnderDirectory(temp.toString()));
    server.start();
    try {
      CloudFoundryCatalogClient client = new CloudFoundryCatalogClient(
          server.baseUrl(), server.baseUrl(), "admin", "admin");
      ApplicationCatalog catalog = client.load();
      ApplicationCatalog.App app = catalog.apps().get(0);

      AtomicReference<String> copiedText = new AtomicReference<>();
      EnvExportService okClipboard = new EnvExportService(
          client::fetchEnvironmentVariables, temp.resolve("envs"),
          List.of("TRUSTSTORE"), Map.of("SPRING_APPLICATION_JSON", EnvProcessor.JSON),
          true, text -> { copiedText.set(text); return true; });
      EnvExportService.ExportResult ok = okClipboard.export(app);
      assertTrue(Files.exists(ok.path()));
      assertTrue(ok.clipboardRequested());
      assertTrue(ok.clipboardCopied());
      assertEquals(ok.path().toAbsolutePath().toString(), copiedText.get());
      assertEquals(List.of("TRUSTSTORE"), ok.excludedKeys());
      assertEquals(List.of("SPRING_APPLICATION_JSON"), ok.postProcessedKeys());
      String written = Files.readString(ok.path());
      assertFalse(written.contains("TRUSTSTORE="));
      assertTrue(written.contains("GREETING='it'\\''s alive!'"));

      EnvExportService failedClipboard = new EnvExportService(
          client::fetchEnvironmentVariables, temp.resolve("envs2"),
          List.of("TRUSTSTORE"), Map.of("SPRING_APPLICATION_JSON", EnvProcessor.JSON),
          true, text -> false);
      EnvExportService.ExportResult partial = failedClipboard.export(app);
      assertTrue(Files.exists(partial.path()));
      assertTrue(partial.clipboardRequested());
      assertFalse(partial.clipboardCopied());

      EnvExportService failingApi = new EnvExportService(
          guid -> { throw new IOException("API unavailable"); }, temp.resolve("envs3"),
          List.of(), Map.of(), true, text -> true);
      assertThrows(IOException.class, () -> failingApi.export(app));
    } finally {
      server.stop();
    }
  }

  @Test
  void writesNormalizedEnvFileUsingOriginalKeysForExclusionsAndPostProcessors() throws Exception {
    var app = new ApplicationCatalog.App("g1", "billing-api", "STARTED", "s1", "dev", "o1", "org",
        "2024-01-01", "2024-01-02");
    Map<String, String> vars = new LinkedHashMap<>();
    vars.put("APP_ENV", "prod");
    vars.put("truststore", "keep-lowercase-valid-id");
    vars.put("my.app-url", "https://api.example.com");
    vars.put("my.json-cfg", "\"{\\\"host\\\":\\\"db.internal\\\",   \\\"port\\\":5432}\"");
    vars.put("secret.api-key", "should-be-excluded");
    vars.put("secret.apikey", "kept-without-collision-after-exclusion");

    Path envsDir = temp.resolve("normalized-envs");
    EnvFileWriter.WriteResult result = EnvFileWriter.write(
        app,
        vars,
        List.of("secret.api-key"),
        Map.of("my.json-cfg", EnvProcessor.JSON),
        envsDir,
        EnvKeyNormalizer.Mode.NORMALIZED,
        LocalDateTime.of(2026, 3, 15, 9, 8, 7));

    assertEquals(envsDir.resolve("billing-api-20260315-090807-normalized.env"), result.path());
    assertEquals(EnvKeyNormalizer.Mode.NORMALIZED, result.mode());
    assertEquals(5, result.writtenCount());
    assertEquals(List.of("secret.api-key"), result.excludedKeys());
    assertEquals(List.of("my.json-cfg"), result.postProcessedKeys());
    assertEquals(
        List.of(
            new EnvKeyNormalizer.Rename("my.app-url", "MY_APPURL"),
            new EnvKeyNormalizer.Rename("my.json-cfg", "MY_JSONCFG"),
            new EnvKeyNormalizer.Rename("secret.apikey", "SECRET_APIKEY")),
        result.renamedKeys());
    assertTrue(result.collisions().isEmpty());

    String content = Files.readString(result.path());
    assertEquals(
        "APP_ENV='prod'\n"
            + "MY_APPURL='https://api.example.com'\n"
            + "MY_JSONCFG='{\"host\":\"db.internal\", \"port\":5432}'\n"
            + "SECRET_APIKEY='kept-without-collision-after-exclusion'\n"
            + "truststore='keep-lowercase-valid-id'\n",
        content);
  }

  @Test
  void normalizedExportKeepsCollidingKeysUnchangedAndReportsThemWithoutDroppingOrOverwriting()
      throws Exception {
    var app = new ApplicationCatalog.App("g1", "billing-api", "STARTED", "s1", "dev", "o1", "org",
        "2024-01-01", "2024-01-02");
    Map<String, String> vars = new LinkedHashMap<>();
    vars.put("MY_APPURL", "from-existing");
    vars.put("my.app-url", "from-dotted");
    vars.put("dup.key-a", "first-dup");
    vars.put("dup.keya", "second-dup");
    vars.put("spring.profiles.active", "cloud");

    EnvFileWriter.WriteResult result = EnvFileWriter.write(
        app,
        vars,
        List.of(),
        Map.of(),
        temp.resolve("collision-envs"),
        EnvKeyNormalizer.Mode.NORMALIZED,
        LocalDateTime.of(2026, 3, 15, 9, 8, 7));

    assertEquals(
        temp.resolve("collision-envs").resolve("billing-api-20260315-090807-normalized.env"),
        result.path());
    assertEquals(5, result.writtenCount());
    assertEquals(
        List.of(new EnvKeyNormalizer.Rename("spring.profiles.active", "SPRING_PROFILES_ACTIVE")),
        result.renamedKeys());
    assertEquals(
        List.of(
            new EnvKeyNormalizer.Collision("dup.key-a", "DUP_KEYA"),
            new EnvKeyNormalizer.Collision("dup.keya", "DUP_KEYA"),
            new EnvKeyNormalizer.Collision("my.app-url", "MY_APPURL")),
        result.collisions());

    String content = Files.readString(result.path());
    assertEquals(
        "MY_APPURL='from-existing'\n"
            + "SPRING_PROFILES_ACTIVE='cloud'\n"
            + "dup.key-a='first-dup'\n"
            + "dup.keya='second-dup'\n"
            + "my.app-url='from-dotted'\n",
        content);
  }

  @Test
  void serviceExportsRawAndNormalizedModesWhilePreservingClipboardBehavior() throws Exception {
    var app = new ApplicationCatalog.App("g1", "billing-api", "STARTED", "s1", "dev", "o1", "org",
        "2024-01-01", "2024-01-02");
    Map<String, String> vars = new LinkedHashMap<>();
    vars.put("my.app-url", "https://api.example.com");
    vars.put("dup.key-a", "a");
    vars.put("dup.keya", "b");

    AtomicReference<String> copiedText = new AtomicReference<>();
    EnvExportService service = new EnvExportService(
        guid -> vars, temp.resolve("svc-envs"), List.of(), Map.of(),
        true, text -> { copiedText.set(text); return true; });

    EnvExportService.ExportResult raw = service.export(app, EnvKeyNormalizer.Mode.RAW);
    assertEquals(EnvKeyNormalizer.Mode.RAW, raw.mode());
    assertTrue(raw.path().getFileName().toString().endsWith(".env"));
    assertFalse(raw.path().getFileName().toString().endsWith("-normalized.env"));
    assertTrue(raw.renamedKeys().isEmpty());
    assertTrue(raw.collisions().isEmpty());
    assertTrue(raw.clipboardCopied());
    assertEquals(raw.path().toAbsolutePath().toString(), copiedText.get());
    assertTrue(Files.readString(raw.path()).contains("my.app-url='https://api.example.com'"));

    EnvExportService.ExportResult normalized =
        service.export(app, EnvKeyNormalizer.Mode.NORMALIZED);
    assertEquals(EnvKeyNormalizer.Mode.NORMALIZED, normalized.mode());
    assertTrue(normalized.path().getFileName().toString().endsWith("-normalized.env"));
    assertEquals(List.of(new EnvKeyNormalizer.Rename("my.app-url", "MY_APPURL")),
        normalized.renamedKeys());
    assertEquals(
        List.of(
            new EnvKeyNormalizer.Collision("dup.key-a", "DUP_KEYA"),
            new EnvKeyNormalizer.Collision("dup.keya", "DUP_KEYA")),
        normalized.collisions());
    assertTrue(normalized.clipboardCopied());
    assertEquals(normalized.path().toAbsolutePath().toString(), copiedText.get());
    String normalizedContent = Files.readString(normalized.path());
    assertTrue(normalizedContent.contains("MY_APPURL='https://api.example.com'"));
    assertTrue(normalizedContent.contains("dup.key-a='a'"));
    assertTrue(normalizedContent.contains("dup.keya='b'"));
  }

  @Test
  void overridesReplaceExcludedKeyWithSingleQuotingSkippingPostProcessorsAndIgnoreAbsentKeys()
      throws Exception {
    var app = new ApplicationCatalog.App("g1", "billing-api", "STARTED", "s1", "dev", "o1", "org",
        "2024-01-01", "2024-01-02");
    Map<String, String> vars = new LinkedHashMap<>();
    vars.put("APP_ENV", "prod");
    vars.put("TRUSTSTORE", "/etc/ssl/certs/ca-certificates.crt");
    vars.put("SPRING_APPLICATION_JSON", "{\"a\":1}");

    String windowsLocalPath = "C:\\Users\\o'connor\\.cf-explorer\\jks\\ca.crt";
    EnvFileWriter.WriteResult result = EnvFileWriter.write(
        app,
        vars,
        List.of("TRUSTSTORE"),
        Map.of("TRUSTSTORE", EnvProcessor.JSON, "SPRING_APPLICATION_JSON", EnvProcessor.JSON),
        temp.resolve("override-envs"),
        EnvKeyNormalizer.Mode.RAW,
        LocalDateTime.of(2026, 6, 1, 10, 0, 0),
        Map.of("TRUSTSTORE", windowsLocalPath, "ABSENT_KEY", "should-be-ignored"));

    assertEquals(3, result.writtenCount());
    assertTrue(result.excludedKeys().isEmpty());
    assertEquals(List.of("SPRING_APPLICATION_JSON"), result.postProcessedKeys());
    String content = Files.readString(result.path());
    assertEquals(
        "APP_ENV='prod'\n"
            + "SPRING_APPLICATION_JSON='{\"a\":1}'\n"
            + "TRUSTSTORE='C:\\Users\\o'\\''connor\\.cf-explorer\\jks\\ca.crt'\n",
        content);
    assertFalse(content.contains("ABSENT_KEY"));
  }

  @Test
  void preparedDetectsTruststoreCaseInsensitivelySortedFirstAndExposesRemotePath()
      throws Exception {
    var app = new ApplicationCatalog.App("g1", "billing-api", "STARTED", "s1", "dev", "o1", "org",
        "2024-01-01", "2024-01-02");

    EnvExportService bothSvc = new EnvExportService(
        g -> Map.of("truststore", "/lower/path.crt", "TRUSTSTORE", "/upper/path.crt"),
        temp.resolve("p1"), List.of("TRUSTSTORE"), Map.of(), false, t -> true);
    EnvExportService.Prepared both = bothSvc.prepare(app, EnvKeyNormalizer.Mode.RAW);
    assertEquals("TRUSTSTORE", both.truststoreKey().orElseThrow());
    assertEquals("/upper/path.crt", both.truststoreRemotePath().orElseThrow());

    EnvExportService lowerSvc = new EnvExportService(
        g -> Map.of("truststore", "  /custom/ca.pem  "),
        temp.resolve("p2"), List.of("TRUSTSTORE"), Map.of(), false, t -> true);
    EnvExportService.Prepared lower = lowerSvc.prepare(app, EnvKeyNormalizer.Mode.RAW);
    assertEquals("truststore", lower.truststoreKey().orElseThrow());
    assertEquals("/custom/ca.pem", lower.truststoreRemotePath().orElseThrow());

    EnvExportService blankSvc = new EnvExportService(
        g -> Map.of("TRUSTSTORE", "   "),
        temp.resolve("p3"), List.of("TRUSTSTORE"), Map.of(), false, t -> true);
    EnvExportService.Prepared blank = blankSvc.prepare(app, EnvKeyNormalizer.Mode.RAW);
    assertEquals("TRUSTSTORE", blank.truststoreKey().orElseThrow());
    assertTrue(blank.truststoreRemotePath().isEmpty());

    EnvExportService absentSvc = new EnvExportService(
        g -> Map.of("APP_ENV", "prod"),
        temp.resolve("p4"), List.of("TRUSTSTORE"), Map.of(), false, t -> true);
    EnvExportService.Prepared absent = absentSvc.prepare(app, EnvKeyNormalizer.Mode.RAW);
    assertTrue(absent.truststoreKey().isEmpty());
    assertTrue(absent.truststoreRemotePath().isEmpty());
  }
}
