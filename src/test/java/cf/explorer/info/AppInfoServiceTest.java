package cf.explorer.info;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.catalog.CloudFoundryCatalogClient;
import cf.explorer.truststore.TruststoreService;
import cf.explorer.truststore.TruststoreService.CommandOutput;
import cf.explorer.truststore.TruststoreService.SafeTruststoreException;
import cf.explorer.truststore.TruststoreService.Target;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class AppInfoServiceTest {
  private static final ApplicationCatalog.App APP = new ApplicationCatalog.App(
      "a1", "orders", "STARTED", "s1", "dev", "o1", "acme", "2024-01-01", "2024-01-02");

  private final AtomicReference<Target> target = new AtomicReference<>();
  private final AtomicReference<List<String>> commands = new AtomicReference<>();

  private static CommandOutput out(int status, String text) {
    return new CommandOutput(status, text.getBytes(StandardCharsets.UTF_8), false, "");
  }

  private AppInfoService service(boolean sshEnabled, CommandOutput manifest,
      CommandOutput archives) {
    TruststoreService.Api sshApi = new TruststoreService.Api() {
      @Override
      public CloudFoundryCatalogClient.SshEnabled fetchSshEnabled(String guid) {
        return new CloudFoundryCatalogClient.SshEnabled(sshEnabled, "disabled\nby admin");
      }

      @Override
      public CloudFoundryCatalogClient.SshInfo fetchSshInfo() {
        return new CloudFoundryCatalogClient.SshInfo("ssh.test", 2222, null, "ssh-proxy");
      }

      @Override
      public String fetchWebProcessGuid(String guid) {
        return "proc-1";
      }

      @Override
      public String requestSshCode(String client) {
        return "one-time";
      }

      @Override
      public Map<String, String> fetchEnvironmentVariables(String guid) {
        throw new AssertionError("not used");
      }
    };
    AppInfoService.Api api = new AppInfoService.Api() {
      @Override
      public List<CloudFoundryCatalogClient.InstanceInfo> fetchInstances(String guid)
          throws IOException {
        throw new IOException("unused");
      }

      @Override
      public List<CloudFoundryCatalogClient.RouteInfo> fetchRoutes(String guid)
          throws IOException {
        throw new IOException("unused");
      }
    };
    return new AppInfoService(api, sshApi, (t, cmds, max) -> {
      target.set(t);
      commands.set(cmds);
      return List.of(manifest, archives);
    });
  }

  @Test
  void parsesManifestFromInstanceZeroAndJoinsContinuationLines() throws Exception {
    String text = "/home/vcap/app/META-INF/MANIFEST.MF\n"
        + "Manifest-Version: 1.0\r\n"
        + "Start-Class: com.acme.Or\r\n ders\r\n"
        + "Spring-Boot-Version: 3.2.1\r\n\r\n"
        + "Name: other\r\nIgnored: section\r\n";
    AppInfoService.Manifest manifest =
        service(true, out(0, text), out(0, "")).manifest(APP);

    assertEquals(AppInfoService.Status.FOUND, manifest.status());
    assertEquals("/home/vcap/app/META-INF/MANIFEST.MF", manifest.path());
    assertEquals(List.of(
        new AppInfoService.Attribute("Manifest-Version", "1.0"),
        new AppInfoService.Attribute("Start-Class", "com.acme.Orders"),
        new AppInfoService.Attribute("Spring-Boot-Version", "3.2.1")), manifest.attributes());
    assertEquals("cf:proc-1/0", target.get().username());
    assertEquals(List.of(AppInfoService.FIND_MANIFEST, AppInfoService.FIND_ARCHIVES),
        commands.get());
  }

  @Test
  void reportsArchiveOnlyWhenManifestIsNotOnDisk() throws Exception {
    AppInfoService.Manifest manifest = service(true, out(0, ""),
        out(0, "/home/vcap/app/orders.jar\n")).manifest(APP);

    assertEquals(AppInfoService.Status.ARCHIVE_ONLY, manifest.status());
    assertEquals(List.of("/home/vcap/app/orders.jar"), manifest.archives());
    assertNull(manifest.path());
  }

  @Test
  void reportsNotFoundWhenNothingIsThere() throws Exception {
    AppInfoService.Manifest manifest =
        service(true, out(0, ""), out(1, "")).manifest(APP);

    assertEquals(AppInfoService.Status.NOT_FOUND, manifest.status());
    assertTrue(manifest.archives().isEmpty());
  }

  @Test
  void stripsControlCharactersFromRemoteText() throws Exception {
    AppInfoService.Manifest manifest = service(true,
        out(0, "/home/vcap/app/META-INF/MANIFEST.MF\nMain-Class: a\u001b[31mb\n"), out(0, ""))
        .manifest(APP);

    String value = manifest.attributes().get(0).value();
    assertFalse(value.contains("\u001b"), value);
  }

  @Test
  void failsClearlyWhenSshIsUnavailable() {
    ApplicationCatalog.App stopped = APP.withState("STOPPED", null);
    SafeTruststoreException notRunning = assertThrows(SafeTruststoreException.class,
        () -> service(true, out(0, ""), out(0, "")).manifest(stopped));
    assertTrue(notRunning.getMessage().contains("not running"));

    SafeTruststoreException disabled = assertThrows(SafeTruststoreException.class,
        () -> service(false, out(0, ""), out(0, "")).manifest(APP));
    assertEquals("SSH is disabled: disabled by admin", disabled.getMessage());

    assertThrows(SafeTruststoreException.class,
        () -> service(true, out(2, ""), out(0, "")).manifest(APP));
  }
}
