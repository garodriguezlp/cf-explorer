package cf.explorer.logs;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.absent;
import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlMatching;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cf.explorer.catalog.CloudFoundryCatalogClient;
import cf.explorer.catalog.CloudFoundryException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;

class LogCacheTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String APP_GUID = "app-guid-0001";
  private static final String HELLO_BASE64 = "aGVsbG8gd29ybGQ=";
  private static final long LARGE_TIMESTAMP = 1524071322998223702L;

  @Test
  void discoversAdvertisedEndpointAndReadsMetadataAndEnvelopes() throws Exception {
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    WireMockServer cache = new WireMockServer(wireMockConfig().dynamicPort());
    cf.start();
    cache.start();
    try {
      assertNotEquals(cf.port(), cache.port(), "the cache must live on another host and port");
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      // The root also advertises a UAA link that must never be used.
      cf.stubFor(get(urlEqualTo("/"))
          .willReturn(okJson("{\"links\":{\"uaa\":{\"href\":\"http://uaa.invalid\"},"
              + "\"log_cache\":{\"href\":\"" + cache.baseUrl() + "/log-cache\"}}}")));
      cache.stubFor(get(urlPathEqualTo("/log-cache/api/v1/meta"))
          .withHeader("Authorization", equalTo("Bearer token-1"))
          .withHeader("Accept", equalTo("application/json"))
          .willReturn(okJson("{\"meta\":{\"" + APP_GUID + "\":{\"count\":\"3\",\"expired\":\"1\","
              + "\"oldestTimestamp\":\"1000\",\"newestTimestamp\":\"3000\"},"
              + "\"other-source\":{\"count\":\"not-a-number\"}}}")));
      cache.stubFor(get(urlPathEqualTo("/log-cache/api/v1/read/" + APP_GUID))
          .withHeader("Authorization", equalTo("Bearer token-1"))
          .withHeader("Accept", equalTo("application/json"))
          .withQueryParam("envelope_types", equalTo("LOG"))
          .withQueryParam("limit", equalTo("1000"))
          .withQueryParam("start_time", equalTo("1000"))
          .withQueryParam("end_time", equalTo(Long.toString(LARGE_TIMESTAMP + 1)))
          .willReturn(okJson("{\"envelopes\":{\"batch\":["
              + envelope("\"1000\"", "OUT", HELLO_BASE64)
              + "," + envelope("2000", "ERR", HELLO_BASE64)
              + "," + envelope("\"2000\"", "OUT", HELLO_BASE64)
              + "," + envelope(Long.toString(LARGE_TIMESTAMP), "OUT", HELLO_BASE64)
              + "," + envelope("\"" + LARGE_TIMESTAMP + "\"", "OUT", HELLO_BASE64)
              + "]}}")));

      LogCache logCache = LogCache.forApp(client(cf), APP_GUID);
      Optional<LogCache.Metadata> metadata = logCache.metadata();
      assertTrue(metadata.isPresent());
      assertEquals(new LogCache.Metadata(3, 1000, 3000, 1L), metadata.get());

      List<LogCache.Envelope> envelopes = logCache.read(1000, LARGE_TIMESTAMP + 1);
      assertEquals(5, envelopes.size());
      LogCache.Envelope first = envelopes.get(0);
      assertEquals(1000L, first.timestamp());
      assertEquals(APP_GUID, first.sourceId());
      assertEquals("instance-1", first.instanceId());
      assertEquals(Map.of("app", "demo"), first.tags());
      assertEquals("OUT", first.type());
      assertEquals("hello world", first.message());
      assertEquals(JSON.readTree("{\"level\":{\"text\":\"info\"},\"count\":{\"integer\":\"2\"}}"),
          first.deprecatedTags());
      assertEquals(2000L, envelopes.get(1).timestamp());
      assertEquals("ERR", envelopes.get(1).type());
      assertEquals("hello world", envelopes.get(1).message());
      assertEquals(2000L, envelopes.get(2).timestamp(), "ties must be preserved");
      assertEquals(LARGE_TIMESTAMP, envelopes.get(3).timestamp(),
          "timestamps above 2^53 must stay exact");
      assertEquals(LARGE_TIMESTAMP, envelopes.get(4).timestamp(),
          "text timestamps above 2^53 must stay exact");

      cf.verify(1, postRequestedFor(urlPathEqualTo("/oauth/token")));
      cf.verify(0, getRequestedFor(urlPathMatching("/api/v1/.*")));
      // The discovery and the Log Cache requests ask for JSON; the UAA token request does not.
      cf.verify(getRequestedFor(urlEqualTo("/"))
          .withHeader("Accept", equalTo("application/json")));
      cf.verify(postRequestedFor(urlPathEqualTo("/oauth/token"))
          .withHeader("Accept", absent()));
      cache.verify(0, postRequestedFor(urlPathEqualTo("/oauth/token")));
      cache.verify(1, getRequestedFor(urlPathEqualTo("/log-cache/api/v1/meta"))
          .withHeader("Accept", equalTo("application/json")));
      cache.verify(1, getRequestedFor(urlPathEqualTo("/log-cache/api/v1/read/" + APP_GUID))
          .withHeader("Accept", equalTo("application/json"))
          .withQueryParam("envelope_types", equalTo("LOG"))
          .withQueryParam("limit", equalTo("1000"))
          .withQueryParam("start_time", equalTo("1000"))
          .withQueryParam("end_time", equalTo(Long.toString(LARGE_TIMESTAMP + 1))));
    } finally {
      cf.stop();
      cache.stop();
    }
  }

  @Test
  void readsMetadataWithEitherTimestampSpelling() throws Exception {
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    WireMockServer cache = new WireMockServer(wireMockConfig().dynamicPort());
    cf.start();
    cache.start();
    try {
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      cf.stubFor(get(urlEqualTo("/"))
          .willReturn(okJson("{\"links\":{\"log_cache\":{\"href\":\"" + cache.baseUrl()
              + "\"}}}")));
      LogCache logCache = LogCache.forApp(client(cf), APP_GUID);

      // Snake case freshness, as emitted by the current gateway.
      cache.stubFor(get(urlPathEqualTo("/api/v1/meta"))
          .willReturn(okJson("{\"meta\":{\"" + APP_GUID + "\":{\"count\":\"7\",\"expired\":\"2\","
              + "\"oldest_timestamp\":\"100\",\"newest_timestamp\":\"900\"}}}")));
      Optional<LogCache.Metadata> snakeCase = logCache.metadata();
      assertTrue(snakeCase.isPresent());
      assertEquals(new LogCache.Metadata(7, 100, 900, 2L), snakeCase.get());

      // Both spellings with the same value are accepted.
      cache.resetAll();
      cache.stubFor(get(urlPathEqualTo("/api/v1/meta"))
          .willReturn(okJson("{\"meta\":{\"" + APP_GUID + "\":{\"count\":\"7\","
              + "\"oldestTimestamp\":\"100\",\"oldest_timestamp\":\"100\","
              + "\"newestTimestamp\":\"900\",\"newest_timestamp\":\"900\"}}}")));
      Optional<LogCache.Metadata> both = logCache.metadata();
      assertTrue(both.isPresent());
      assertEquals(new LogCache.Metadata(7, 100, 900, null), both.get());

      // Conflicting spellings are a malformed response, not a silent choice.
      cache.resetAll();
      cache.stubFor(get(urlPathEqualTo("/api/v1/meta"))
          .willReturn(okJson("{\"meta\":{\"" + APP_GUID + "\":{\"count\":\"7\","
              + "\"oldestTimestamp\":\"100\",\"oldest_timestamp\":\"101\","
              + "\"newestTimestamp\":\"900\",\"newest_timestamp\":\"900\"}}}")));
      IOException failure = assertThrows(IOException.class, logCache::metadata);
      assertTrue(failure instanceof CloudFoundryException, failure.toString());
      assertFalse(failure instanceof LogCache.RetryableFailure);
      assertFalse(failure.getMessage().contains("100"), failure.getMessage());
    } finally {
      cf.stop();
      cache.stop();
    }
  }

  @Test
  void rejectsUnusableAdvertisedEndpoints() throws Exception {
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    WireMockServer cache = new WireMockServer(wireMockConfig().dynamicPort());
    cf.start();
    cache.start();
    try {
      String[] invalid = {
        "/relative/log-cache",
        "ftp://cache.example.com",
        "https://cache.example.com:65536",
        "https://user:secret@cache.example.com",
        "https://cache.example.com/log-cache?token=secret",
        "https://cache.example.com/log-cache#fragment",
        "not a url",
      };
      for (String href : invalid) {
        cf.resetAll();
        cf.stubFor(post(urlPathEqualTo("/oauth/token"))
            .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
        cf.stubFor(get(urlEqualTo("/"))
            .willReturn(okJson("{\"links\":{\"log_cache\":{\"href\":\"" + href + "\"}}}")));
        LogCache logCache = LogCache.forApp(client(cf), APP_GUID);
        CloudFoundryException failure =
            assertThrows(CloudFoundryException.class, logCache::metadata);
        assertTrue(failure.getMessage().contains("Log Cache"),
            failure.getMessage());
        assertFalse(failure.getMessage().contains(href), failure.getMessage());
        assertFalse(failure.getMessage().contains("secret"), failure.getMessage());
        assertFalse(failure.getMessage().contains("cache.example.com"), failure.getMessage());
      }
      cache.verify(0, getRequestedFor(urlMatching(".*")));
    } finally {
      cf.stop();
      cache.stop();
    }
  }

  @Test
  void reportsAMissingLogCacheLinkAsUnavailable() throws Exception {
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    WireMockServer cache = new WireMockServer(wireMockConfig().dynamicPort());
    cf.start();
    cache.start();
    try {
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      cf.stubFor(get(urlEqualTo("/")).willReturn(okJson("{\"links\":{}}")));
      LogCache logCache = LogCache.forApp(client(cf), APP_GUID);
      IOException failure =
          assertThrows(CloudFoundryException.class, logCache::metadata);
      assertTrue(failure.getMessage().contains("does not advertise"), failure.getMessage());
      assertFalse(failure instanceof LogCache.RetryableFailure);
      cache.verify(0, getRequestedFor(urlMatching(".*")));

      // The failed discovery is not cached: the same configured root is asked again.
      cf.stubFor(get(urlEqualTo("/")).willReturn(okJson("{\"links\":{\"log_cache\":{\"href\":\""
          + cache.baseUrl() + "\"}}}")));
      cache.stubFor(get(urlPathEqualTo("/api/v1/meta"))
          .willReturn(okJson("{\"meta\":{}}")));
      assertEquals(Optional.empty(), logCache.metadata());
      cf.verify(2, getRequestedFor(urlEqualTo("/")));
    } finally {
      cf.stop();
      cache.stop();
    }
  }

  @Test
  void refreshesTheTokenOnceOnUnauthorizedAndNeverForNotFoundOrForbidden() throws Exception {
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    WireMockServer cache = new WireMockServer(wireMockConfig().dynamicPort());
    cf.start();
    cache.start();
    try {
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .inScenario("token").whenScenarioStateIs("Started")
          .willSetStateTo("Refreshed")
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .inScenario("token").whenScenarioStateIs("Refreshed")
          .willReturn(okJson("{\"access_token\":\"token-2\",\"expires_in\":600}")));
      cf.stubFor(get(urlEqualTo("/"))
          .willReturn(okJson("{\"links\":{\"log_cache\":{\"href\":\"" + cache.baseUrl() + "\"}}}")));
      cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
          .withHeader("Authorization", equalTo("Bearer token-1"))
          .willReturn(aResponse().withStatus(401)));
      cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
          .withHeader("Authorization", equalTo("Bearer token-2"))
          .willReturn(okJson("{\"envelopes\":{\"batch\":[]}}")));

      LogCache logCache = LogCache.forApp(client(cf), APP_GUID);
      assertEquals(List.of(), logCache.read(0, 100));
      cf.verify(2, postRequestedFor(urlPathEqualTo("/oauth/token")));
      cache.verify(2, getRequestedFor(urlPathEqualTo("/api/v1/read/" + APP_GUID)));

      // 404 and 403 never refresh the token and are not empty history.
      cache.resetAll();
      cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
          .willReturn(aResponse().withStatus(404)));
      CloudFoundryException missing =
          assertThrows(CloudFoundryException.class, () -> logCache.read(0, 100));
      assertTrue(missing.getMessage().contains("HTTP 404"), missing.getMessage());
      cf.verify(2, postRequestedFor(urlPathEqualTo("/oauth/token")));

      cache.resetAll();
      cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
          .willReturn(aResponse().withStatus(403)));
      CloudFoundryException forbidden =
          assertThrows(CloudFoundryException.class, () -> logCache.read(0, 100));
      assertTrue(forbidden.getMessage().contains("HTTP 403"), forbidden.getMessage());
      cf.verify(2, postRequestedFor(urlPathEqualTo("/oauth/token")));

      // A second unauthorized answer is an authentication failure, not a retry.
      cache.resetAll();
      cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
          .willReturn(aResponse().withStatus(401)));
      CloudFoundryException unauthorized =
          assertThrows(CloudFoundryException.class, () -> logCache.read(0, 100));
      assertTrue(unauthorized.getMessage().contains("HTTP 401"), unauthorized.getMessage());
      cf.verify(3, postRequestedFor(urlPathEqualTo("/oauth/token")));
    } finally {
      cf.stop();
      cache.stop();
    }
  }

  @Test
  void classifiesTransientAnswersAsRetryable() throws Exception {
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    WireMockServer cache = new WireMockServer(wireMockConfig().dynamicPort());
    cf.start();
    cache.start();
    try {
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      cf.stubFor(get(urlEqualTo("/"))
          .willReturn(okJson("{\"links\":{\"log_cache\":{\"href\":\"" + cache.baseUrl() + "\"}}}")));

      cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
          .willReturn(aResponse().withStatus(429).withHeader("Retry-After", "7")));
      LogCache logCache = LogCache.forApp(client(cf), APP_GUID);
      LogCache.RetryableFailure throttled =
          assertThrows(LogCache.RetryableFailure.class, () -> logCache.read(0, 100));
      assertEquals("7", throttled.retryAfter());
      assertTrue(throttled.getCause() instanceof CloudFoundryException);
      assertTrue(throttled.getCause().getMessage().contains("HTTP 429"));
      assertFalse(throttled.getMessage().contains("7"));

      cache.resetAll();
      cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
          .willReturn(aResponse().withStatus(503)));
      LogCache.RetryableFailure unavailable =
          assertThrows(LogCache.RetryableFailure.class, () -> logCache.read(0, 100));
      assertNull(unavailable.retryAfter());
      assertTrue(unavailable.getCause().getMessage().contains("HTTP 503"));

      // Protocol failures are not retryable.
      cache.resetAll();
      cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
          .willReturn(aResponse().withStatus(200).withBody("{not-json")));
      IOException protocol =
          assertThrows(IOException.class, () -> logCache.read(0, 100));
      assertFalse(protocol instanceof LogCache.RetryableFailure);
    } finally {
      cf.stop();
      cache.stop();
    }
  }

  @Test
  void classifiesTransientRootAnswersAsRetryable() throws Exception {
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    WireMockServer cache = new WireMockServer(wireMockConfig().dynamicPort());
    cf.start();
    cache.start();
    try {
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      cf.stubFor(get(urlEqualTo("/"))
          .willReturn(aResponse().withStatus(429).withHeader("Retry-After", "5")));
      LogCache logCache = LogCache.forApp(client(cf), APP_GUID);
      LogCache.RetryableFailure throttled =
          assertThrows(LogCache.RetryableFailure.class, logCache::metadata);
      assertEquals("5", throttled.retryAfter());
      assertTrue(throttled.getCause() instanceof CloudFoundryException);
      assertTrue(throttled.getCause().getMessage().contains("HTTP 429"));

      cf.resetAll();
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      cf.stubFor(get(urlEqualTo("/")).willReturn(aResponse().withStatus(503)));
      LogCache.RetryableFailure unavailable =
          assertThrows(LogCache.RetryableFailure.class, () -> logCache.read(0, 100));
      assertNull(unavailable.retryAfter());
      assertTrue(unavailable.getCause().getMessage().contains("HTTP 503"));

      // An authorization failure of the root stays terminal.
      cf.resetAll();
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      cf.stubFor(get(urlEqualTo("/")).willReturn(aResponse().withStatus(403)));
      IOException forbidden = assertThrows(IOException.class, logCache::metadata);
      assertFalse(forbidden instanceof LogCache.RetryableFailure);
      assertTrue(forbidden.getMessage().contains("HTTP 403"), forbidden.getMessage());
      cache.verify(0, getRequestedFor(urlMatching(".*")));
    } finally {
      cf.stop();
      cache.stop();
    }
  }

  @Test
  void doesNotFollowRedirects() throws Exception {
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    WireMockServer cache = new WireMockServer(wireMockConfig().dynamicPort());
    WireMockServer target = new WireMockServer(wireMockConfig().dynamicPort());
    cf.start();
    cache.start();
    target.start();
    try {
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      cf.stubFor(get(urlEqualTo("/"))
          .willReturn(okJson("{\"links\":{\"log_cache\":{\"href\":\"" + cache.baseUrl()
              + "\"}}}")));
      cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
          .willReturn(aResponse().withStatus(302)
              .withHeader("Location", target.baseUrl() + "/api/v1/read/" + APP_GUID)));
      LogCache logCache = LogCache.forApp(client(cf), APP_GUID);
      IOException failure = assertThrows(IOException.class, () -> logCache.read(0, 100));
      assertFalse(failure instanceof LogCache.RetryableFailure);
      assertTrue(failure.getMessage().contains("HTTP 302"), failure.getMessage());
      assertFalse(failure.getMessage().contains(target.baseUrl()), failure.getMessage());
      target.verify(0, getRequestedFor(urlMatching(".*")));
    } finally {
      cf.stop();
      cache.stop();
      target.stop();
    }
  }

  @Test
  void rejectsMalformedEnvelopes() throws Exception {
    String[][] malformed = {
        {"{\"envelopes\":{\"batch\":[{\"source_id\":\"" + APP_GUID + "\",\"log\":{\"payload\":\""
            + HELLO_BASE64 + "\"}}]}}", "timestamp"},
        {"{\"envelopes\":{\"batch\":[{\"timestamp\":\"1.5\",\"source_id\":\"" + APP_GUID
            + "\",\"log\":{\"payload\":\"" + HELLO_BASE64 + "\"}}]}}", "timestamp"},
        {"{\"envelopes\":{\"batch\":[{\"timestamp\":\"1\",\"source_id\":\"other-guid\","
            + "\"log\":{\"payload\":\"" + HELLO_BASE64 + "\"}}]}}", "another source"},
        {"{\"envelopes\":{\"batch\":[{\"timestamp\":\"1\",\"source_id\":\"" + APP_GUID
            + "\",\"log\":{\"payload\":\"not base64!!\"}}]}}", "Base64"},
        {"{\"envelopes\":{\"batch\":[{\"timestamp\":\"1\",\"source_id\":\"" + APP_GUID
            + "\",\"log\":{\"payload\":\"aGk\"}}]}}", "Base64"},
        {"{\"envelopes\":{\"batch\":[{\"timestamp\":\"1\",\"source_id\":\"" + APP_GUID
            + "\",\"log\":{\"payload\":\"///4=\"}}]}}", "Base64"},
        {"{\"envelopes\":{\"batch\":[{\"timestamp\":\"1\",\"source_id\":\"" + APP_GUID
            + "\",\"log\":{\"payload\":\"/w==\"}}]}}", "UTF-8"},
        {"{\"envelopes\":{\"batch\":[{\"timestamp\":\"1\",\"source_id\":\"" + APP_GUID
            + "\",\"instance_id\":7,\"log\":{\"payload\":\"" + HELLO_BASE64 + "\"}}]}}",
            "instance_id"},
        {"{\"envelopes\":{\"batch\":[{\"timestamp\":\"1\",\"source_id\":\"" + APP_GUID
            + "\",\"tags\":{\"app\":7},\"log\":{\"payload\":\"" + HELLO_BASE64 + "\"}}]}}", "tags"},
        {"{\"envelopes\":{\"batch\":[{\"timestamp\":\"1\",\"source_id\":\"" + APP_GUID
            + "\",\"deprecated_tags\":\"nope\",\"log\":{\"payload\":\"" + HELLO_BASE64
            + "\"}}]}}", "deprecated_tags"},
        {"{\"envelopes\":{\"batch\":[{\"timestamp\":\"1\",\"source_id\":\"" + APP_GUID
            + "\",\"deprecated_tags\":{\"level\":\"info\"},\"log\":{\"payload\":\"" + HELLO_BASE64
            + "\"}}]}}", "deprecated_tags"},
        {"{\"envelopes\":{\"batch\":[{\"timestamp\":\"1\",\"source_id\":\"" + APP_GUID
            + "\"}]}}", "log payload"},
        {"{\"envelopes\":{\"batch\":[{\"timestamp\":\"1\",\"source_id\":\"" + APP_GUID
            + "\",\"log\":{\"payload\":\"" + HELLO_BASE64 + "\",\"type\":\"TRACE\"}}]}}", "log type"},
        {"{\"envelopes\":{\"batch\":[{\"timestamp\":\"5000\",\"source_id\":\"" + APP_GUID
            + "\",\"log\":{\"payload\":\"" + HELLO_BASE64 + "\"}}]}}", "outside the requested"},
        {"{\"envelopes\":{\"batch\":[{\"timestamp\":\"300\",\"source_id\":\"" + APP_GUID
            + "\",\"log\":{\"payload\":\"" + HELLO_BASE64 + "\"}},{\"timestamp\":\"200\","
            + "\"source_id\":\"" + APP_GUID + "\",\"log\":{\"payload\":\"" + HELLO_BASE64
            + "\"}}]}}", "out of order"},
        {"{\"envelopes\":{\"batch\":\"nope\"}}", "read response"},
        {"{\"envelopes\":{\"batch\":[]}} {}", "non-JSON response"},
        {oversizedBatch(), "limit"},
    };
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    WireMockServer cache = new WireMockServer(wireMockConfig().dynamicPort());
    cf.start();
    cache.start();
    try {
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      cf.stubFor(get(urlEqualTo("/"))
          .willReturn(okJson("{\"links\":{\"log_cache\":{\"href\":\"" + cache.baseUrl()
              + "\"}}}")));
      LogCache logCache = LogCache.forApp(client(cf), APP_GUID);
      for (String[] malformedResponse : malformed) {
        String body = malformedResponse[0];
        cache.resetAll();
        cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
            .willReturn(okJson(body)));
        IOException failure = assertThrows(IOException.class, () -> logCache.read(0, 1000), body);
        assertFalse(failure instanceof LogCache.RetryableFailure, body);
        assertTrue(failure instanceof CloudFoundryException, body);
        assertTrue(failure.getMessage().contains(malformedResponse[1]),
            failure.getMessage() + " for " + body);
        assertFalse(failure.getMessage().contains(body), failure.getMessage());
      }
    } finally {
      cf.stop();
      cache.stop();
    }
  }

  @Test
  void rejectsImpossibleMetadata() throws Exception {
    String[][] malformed = {
        {"{\"meta\":{\"" + APP_GUID + "\":{\"count\":\"-1\",\"oldestTimestamp\":\"1\","
            + "\"newestTimestamp\":\"2\"}}}", "count is negative"},
        {"{\"meta\":{\"" + APP_GUID + "\":{\"count\":\"1\",\"expired\":\"-2\","
            + "\"oldestTimestamp\":\"1\",\"newestTimestamp\":\"2\"}}}", "expired is negative"},
        {"{\"meta\":{\"" + APP_GUID + "\":{\"count\":\"1\",\"oldestTimestamp\":\"9\","
            + "\"newestTimestamp\":\"2\"}}}", "range is inverted"},
        {"{\"meta\":{\"" + APP_GUID + "\":{\"oldestTimestamp\":\"1\","
            + "\"newestTimestamp\":\"2\"}}}", "missing count"},
    };
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    WireMockServer cache = new WireMockServer(wireMockConfig().dynamicPort());
    cf.start();
    cache.start();
    try {
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      cf.stubFor(get(urlEqualTo("/"))
          .willReturn(okJson("{\"links\":{\"log_cache\":{\"href\":\"" + cache.baseUrl()
              + "\"}}}")));
      LogCache logCache = LogCache.forApp(client(cf), APP_GUID);
      for (String[] malformedResponse : malformed) {
        String body = malformedResponse[0];
        cache.resetAll();
        cache.stubFor(get(urlPathEqualTo("/api/v1/meta")).willReturn(okJson(body)));
        IOException failure = assertThrows(IOException.class, logCache::metadata, body);
        assertFalse(failure instanceof LogCache.RetryableFailure, body);
        assertTrue(failure instanceof CloudFoundryException, body);
        assertTrue(failure.getMessage().contains(malformedResponse[1]),
            failure.getMessage() + " for " + body);
        assertFalse(failure.getMessage().contains(body), failure.getMessage());
      }
    } finally {
      cf.stop();
      cache.stop();
    }
  }

  @Test
  void acceptsEmptyResponsesAndCachesDiscovery() throws Exception {
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    WireMockServer cache = new WireMockServer(wireMockConfig().dynamicPort());
    cf.start();
    cache.start();
    try {
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      cf.stubFor(get(urlEqualTo("/"))
          .willReturn(okJson("{\"links\":{\"log_cache\":{\"href\":\"" + cache.baseUrl() + "\"}}}")));
      cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
          .willReturn(okJson("{}")));
      cache.stubFor(get(urlPathEqualTo("/api/v1/meta"))
          .willReturn(okJson("{\"meta\":{}}")));

      LogCache logCache = LogCache.forApp(client(cf), APP_GUID);
      assertEquals(List.of(), logCache.read(0, 1000));
      assertEquals(Optional.empty(), logCache.metadata());
      assertEquals(List.of(), logCache.read(0, 1000));
      cf.verify(1, getRequestedFor(urlEqualTo("/")));

      // The documented empty batch is empty, not an error.
      cache.resetAll();
      cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
          .willReturn(okJson("{\"envelopes\":{\"batch\":[]}}")));
      cache.stubFor(get(urlPathEqualTo("/api/v1/meta"))
          .willReturn(okJson("{\"meta\":{}}")));
      assertEquals(List.of(), logCache.read(0, 1000));

      // A second adapter discovers on its own.
      LogCache other = LogCache.forApp(client(cf), APP_GUID);
      assertEquals(Optional.empty(), other.metadata());
      cf.verify(2, getRequestedFor(urlEqualTo("/")));
    } finally {
      cf.stop();
      cache.stop();
    }
  }

  @Test
  void rejectsUnexpectedNonemptyWrappersAndAcceptsSupportedEmptyShapes() throws Exception {
    String[] unexpected = {
        "{\"status\":\"error\",\"message\":\"unavailable\"}",
        "{\"error\":\"unavailable\"}",
        "{\"result\":\"nope\"}",
        "{\"envelopes\":null}",
        "{\"envelopes\":\"nope\"}",
        "{\"envelopes\":{\"status\":\"error\",\"message\":\"unavailable\"}}",
        "{\"envelopes\":{\"batch\":\"nope\"}}",
    };
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    WireMockServer cache = new WireMockServer(wireMockConfig().dynamicPort());
    cf.start();
    cache.start();
    try {
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      cf.stubFor(get(urlEqualTo("/"))
          .willReturn(okJson("{\"links\":{\"log_cache\":{\"href\":\"" + cache.baseUrl()
              + "\"}}}")));
      LogCache logCache = LogCache.forApp(client(cf), APP_GUID);
      for (String body : unexpected) {
        cache.resetAll();
        cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
            .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                .withBody(body)));
        IOException failure = assertThrows(IOException.class, () -> logCache.read(0, 1000), body);
        assertTrue(failure instanceof CloudFoundryException, body);
        assertFalse(failure instanceof LogCache.RetryableFailure, body);
        assertFalse(failure.getMessage().contains(body), failure.getMessage());
        assertFalse(failure.getMessage().contains("unavailable"), failure.getMessage());
      }

      // The supported empty shapes stay empty, including unknown fields next to the batch.
      String[] empty = {
          "",
          "{}",
          "{\"envelopes\":{}}",
          "{\"envelopes\":{\"batch\":[]}}",
          "{\"envelopes\":{\"batch\":[]},\"status\":\"ok\"}",
          "{\"envelopes\":{\"batch\":[],\"unknown\":1}}",
      };
      for (String body : empty) {
        cache.resetAll();
        cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
            .willReturn(aResponse().withStatus(200).withHeader("Content-Type", "application/json")
                .withBody(body)));
        assertEquals(List.of(), logCache.read(0, 1000), body);
      }
    } finally {
      cf.stop();
      cache.stop();
    }
  }

  @Test
  void classifiesTransientUaaAnswersAsRetryable() throws Exception {
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    WireMockServer cache = new WireMockServer(wireMockConfig().dynamicPort());
    cf.start();
    cache.start();
    try {
      // The first token is accepted, the refresh is throttled, then degraded, then successful.
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .inScenario("token").whenScenarioStateIs("Started")
          .willSetStateTo("Throttled")
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .inScenario("token").whenScenarioStateIs("Throttled")
          .willSetStateTo("Degraded")
          .willReturn(aResponse().withStatus(429).withHeader("Retry-After", "3")));
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .inScenario("token").whenScenarioStateIs("Degraded")
          .willSetStateTo("Recovered")
          .willReturn(aResponse().withStatus(503)));
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .inScenario("token").whenScenarioStateIs("Recovered")
          .willReturn(okJson("{\"access_token\":\"token-2\",\"expires_in\":600}")));
      cf.stubFor(get(urlEqualTo("/"))
          .willReturn(okJson("{\"links\":{\"log_cache\":{\"href\":\"" + cache.baseUrl()
              + "\"}}}")));
      cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
          .withHeader("Authorization", equalTo("Bearer token-1"))
          .willReturn(aResponse().withStatus(401)));
      cache.stubFor(get(urlPathEqualTo("/api/v1/read/" + APP_GUID))
          .withHeader("Authorization", equalTo("Bearer token-2"))
          .willReturn(okJson("{\"envelopes\":{\"batch\":[]}}")));

      LogCache logCache = LogCache.forApp(client(cf), APP_GUID);
      LogCache.RetryableFailure throttled =
          assertThrows(LogCache.RetryableFailure.class, () -> logCache.read(0, 100));
      assertEquals("3", throttled.retryAfter());
      assertTrue(throttled.getCause() instanceof CloudFoundryException);
      assertTrue(throttled.getCause().getMessage().contains("HTTP 429"));

      LogCache.RetryableFailure degraded =
          assertThrows(LogCache.RetryableFailure.class, () -> logCache.read(0, 100));
      assertNull(degraded.retryAfter());
      assertTrue(degraded.getCause().getMessage().contains("HTTP 503"));

      // The same foundation and credentials succeed later.
      assertEquals(List.of(), logCache.read(0, 100));
      cf.verify(4, postRequestedFor(urlPathEqualTo("/oauth/token")));
      // One unauthorized read per attempt plus the successful retry.
      cache.verify(4, getRequestedFor(urlPathEqualTo("/api/v1/read/" + APP_GUID)));
    } finally {
      cf.stop();
      cache.stop();
    }
  }

  @Test
  void classifiesTransientUaaAnswersDuringDiscoveryAsRetryable() throws Exception {
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    cf.start();
    try {
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .willReturn(aResponse().withStatus(429).withHeader("Retry-After", "9")));
      LogCache logCache = LogCache.forApp(client(cf), APP_GUID);
      LogCache.RetryableFailure throttled =
          assertThrows(LogCache.RetryableFailure.class, logCache::metadata);
      assertEquals("9", throttled.retryAfter());
      assertTrue(throttled.getCause() instanceof CloudFoundryException);
      assertTrue(throttled.getCause().getMessage().contains("HTTP 429"));
    } finally {
      cf.stop();
    }
  }

  @Test
  void rejectsAnHttpsEndpointWithTheDefaultTlsPolicy() throws Exception {
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    WireMockServer cache = new WireMockServer(wireMockConfig().dynamicHttpsPort());
    cf.start();
    cache.start();
    try {
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      cf.stubFor(get(urlEqualTo("/"))
          .willReturn(okJson("{\"links\":{\"log_cache\":{\"href\":\"https://localhost:"
              + cache.httpsPort() + "\"}}}")));
      LogCache logCache = LogCache.forApp(client(cf), APP_GUID);
      IOException failure = assertThrows(IOException.class, () -> logCache.read(0, 100));
      assertFalse(failure instanceof LogCache.RetryableFailure, failure.toString());
      assertTrue(hasSslCause(failure), failure.toString());
    } finally {
      cf.stop();
      cache.stop();
    }
  }

  private static boolean hasSslCause(Throwable failure) {
    for (Throwable current = failure; current != null; current = current.getCause()) {
      if (current instanceof javax.net.ssl.SSLException) {
        return true;
      }
    }
    return false;
  }

  @Test
  void createsAdaptersWithoutIoAndRejectsUnusableGuids() throws Exception {
    WireMockServer cf = new WireMockServer(wireMockConfig().dynamicPort());
    cf.start();
    try {
      cf.stubFor(post(urlPathEqualTo("/oauth/token"))
          .willReturn(okJson("{\"access_token\":\"token-1\",\"expires_in\":600}")));
      LogCache logCache = LogCache.forApp(client(cf), APP_GUID);
      assertNotNull(logCache);
      cf.verify(0, anyRequestedFor(anyUrl()));
      assertThrows(IllegalArgumentException.class, () -> LogCache.forApp(client(cf), " "));
    } finally {
      cf.stop();
    }
  }

  @Test
  void treatsTlsFailuresAsPermanent() {
    assertFalse(HttpLogCache.isTransient(new SSLHandshakeException("certificate rejected")));
    assertFalse(HttpLogCache.isTransient(new CloudFoundryException("invalid response")));
    assertTrue(HttpLogCache.isTransient(new java.net.ConnectException("connection refused")));
    assertTrue(HttpLogCache.isTransient(
        new java.net.http.HttpConnectTimeoutException("connect timed out")));
    assertFalse(HttpLogCache.isTransient(new java.io.IOException("disk is full")));
  }

  private static CloudFoundryCatalogClient client(WireMockServer cf) {
    return new CloudFoundryCatalogClient(cf.baseUrl(), cf.baseUrl(), "admin", "password");
  }

  private static String envelope(String timestamp, String type, String payload) {
    return "{\"timestamp\":" + timestamp + ",\"source_id\":\"" + APP_GUID + "\","
        + "\"instance_id\":\"instance-1\",\"tags\":{\"app\":\"demo\"},"
        + "\"deprecated_tags\":{\"level\":{\"text\":\"info\"},\"count\":{\"integer\":\"2\"}},"
        + "\"log\":{\"payload\":\"" + payload + "\",\"type\":\"" + type + "\"}}";
  }

  private static String oversizedBatch() {
    StringBuilder body = new StringBuilder("{\"envelopes\":{\"batch\":[");
    for (int index = 0; index <= LogCache.LIMIT; index++) {
      if (index > 0) {
        body.append(',');
      }
      body.append(envelope("\"500\"", "OUT", HELLO_BASE64));
    }
    return body.append("]}}").toString();
  }
}
