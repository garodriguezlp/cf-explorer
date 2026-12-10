package cf.explorer.ui;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.catalog.CloudFoundryCatalogClient;
import cf.explorer.info.AppInfoService;
import cf.explorer.truststore.TruststoreService;
import cf.explorer.truststore.TruststoreService.CommandOutput;
import dev.tamboui.text.Line;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class InfoPageTest {
  private static final ApplicationCatalog.App APP = new ApplicationCatalog.App(
      "a1", "orders", "STARTED", "s1", "dev", "o1", "acme", "2024-01-01", "2024-01-02");

  private static String text(List<Line> lines) {
    return lines.stream().map(Line::rawContent).collect(Collectors.joining("\n"));
  }

  private static AppInfoService service(boolean routesFail) {
    AppInfoService.Api api = new AppInfoService.Api() {
      @Override
      public List<CloudFoundryCatalogClient.InstanceInfo> fetchInstances(String guid) {
        return List.of(new CloudFoundryCatalogClient.InstanceInfo(
            0, "RUNNING", 3_700, 0.25, 512L << 20, 1L << 30, 100L << 20, 1L << 30));
      }

      @Override
      public List<CloudFoundryCatalogClient.RouteInfo> fetchRoutes(String guid)
          throws IOException {
        if (routesFail) {
          throw new IOException("secret-body");
        }
        return List.of(new CloudFoundryCatalogClient.RouteInfo("orders.example.test", "http1"));
      }
    };
    TruststoreService.Api sshApi = new TruststoreService.Api() {
      @Override
      public CloudFoundryCatalogClient.SshEnabled fetchSshEnabled(String guid) {
        return new CloudFoundryCatalogClient.SshEnabled(true, null);
      }

      @Override
      public CloudFoundryCatalogClient.SshInfo fetchSshInfo() {
        return new CloudFoundryCatalogClient.SshInfo("ssh.test", 2222, null, "ssh-proxy");
      }

      @Override
      public String fetchWebProcessGuid(String guid) {
        return "p1";
      }

      @Override
      public String requestSshCode(String client) {
        return "code";
      }

      @Override
      public Map<String, String> fetchEnvironmentVariables(String guid) {
        return Map.of();
      }
    };
    return new AppInfoService(api, sshApi, (t, cmds, max) -> List.of(
        new CommandOutput(0, "/home/vcap/app/META-INF/maven/g/orders/pom.properties\nversion=1.2\n"
            .getBytes(StandardCharsets.UTF_8), false, ""),
        new CommandOutput(0, "/home/vcap/app/META-INF/MANIFEST.MF\nStart-Class: Orders\n"
            .getBytes(StandardCharsets.UTF_8), false, ""),
        new CommandOutput(0, new byte[0], false, "")));
  }

  @Test
  void showsLoadingThenAllSections() {
    InfoPage page = new InfoPage(APP, service(false), Runnable::run, Runnable::run);
    String before = text(page.lines(100));
    assertTrue(before.contains("orders"));

    page.start();

    String after = text(page.lines(100));
    assertNull(page.activity());
    assertTrue(after.contains("orders   STARTED  (RUNNING)"), after);
    assertTrue(after.contains("acme   o1"), after);
    assertTrue(after.contains("created 2024-01-01   updated 2024-01-02"), after);
    assertTrue(after.contains("#0  RUNNING  up 1h 1m  cpu 25.0%  mem 512.0 MB / 1.0 GB"), after);
    assertTrue(after.contains("orders.example.test  (http1)"), after);
    int pom = after.indexOf("pom.properties found at "
        + "/home/vcap/app/META-INF/maven/g/orders/pom.properties");
    int manifest = after.indexOf("MANIFEST.MF found at /home/vcap/app/META-INF/MANIFEST.MF");
    assertTrue(pom >= 0 && manifest > pom, after);
    assertTrue(after.contains("    version=1.2"), after);
    assertTrue(after.contains("    Start-Class: Orders"), after);
  }

  @Test
  void aFailingSectionDoesNotBlankTheOthers() {
    InfoPage page = new InfoPage(APP, service(true), Runnable::run, Runnable::run);
    page.start();

    String shown = text(page.lines(100));
    assertTrue(shown.contains("#0  RUNNING"), shown);
    assertTrue(shown.contains("MANIFEST.MF found at"), shown);
    assertTrue(shown.contains("Unexpected error (IOException)."), shown);
    assertTrue(!shown.contains("secret-body"), shown);
  }

  @Test
  void staysLoadingUntilTheWorkerReports() {
    java.util.ArrayList<Runnable> queued = new java.util.ArrayList<>();
    InfoPage page = new InfoPage(APP, service(false), queued::add, Runnable::run);
    page.start();

    assertNotNull(page.activity());
    assertTrue(text(page.lines(100)).contains("Loading routes..."));
    queued.forEach(Runnable::run);
    assertNull(page.activity());
    assertEquals(3, queued.size());
  }
}
