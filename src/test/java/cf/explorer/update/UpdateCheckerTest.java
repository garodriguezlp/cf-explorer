package cf.explorer.update;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import java.net.URI;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class UpdateCheckerTest {
  private WireMockServer server;

  @BeforeEach
  void start() {
    server = new WireMockServer(WireMockConfiguration.options().dynamicPort());
    server.start();
  }

  @AfterEach
  void stop() {
    server.stop();
  }

  private UpdateChecker checker(String current) {
    return new UpdateChecker(current, URI.create(server.baseUrl() + "/latest"));
  }

  private void latest(int status, String body) {
    server.stubFor(get(urlEqualTo("/latest")).willReturn(aResponse().withStatus(status)
        .withHeader("Content-Type", "application/json").withBody(body)));
  }

  @Test
  void reportsNewerRelease() {
    latest(200, "{\"tag_name\":\"v0.10.0\"}");
    var release = checker("0.9.7").check();
    assertTrue(release.isPresent());
    assertEquals("0.10.0", release.get().version());
  }

  @Test
  void quietWhenCurrentOrAhead() {
    latest(200, "{\"tag_name\":\"v0.2.0\"}");
    assertTrue(checker("0.2.0").check().isEmpty());
    assertTrue(checker("0.3.0").check().isEmpty());
  }

  @Test
  void quietForSnapshotBuildsAndFailures() {
    latest(200, "{\"tag_name\":\"v9.0.0\"}");
    assertTrue(checker("0.1.0-SNAPSHOT").check().isEmpty());
    latest(500, "oops");
    assertTrue(checker("0.1.0").check().isEmpty());
    latest(200, "not json");
    assertTrue(checker("0.1.0").check().isEmpty());
  }
}
