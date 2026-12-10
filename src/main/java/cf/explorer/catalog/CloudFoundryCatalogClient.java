package cf.explorer.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Minimal Cloud Foundry v3 and UAA client built on {@link HttpClient}.
 *
 * <p>Authenticates with the password grant, caches the bearer token until shortly before it
 * expires, retries once on HTTP 401, and loads organizations, spaces, and apps in parallel.
 * Failures are reported as {@link CloudFoundryException} with messages that never include
 * credentials or response bodies.
 */
public final class CloudFoundryCatalogClient {
  private static final Logger LOG = LoggerFactory.getLogger(CloudFoundryCatalogClient.class);
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final long DEFAULT_TOKEN_TTL_SECONDS = 300L;
  private static final long TOKEN_REFRESH_BUFFER_SECONDS = 30L;
  private static final int LOG_CACHE_ENVELOPE_LIMIT = 1000;
  private static final String LOG_CACHE_ENVELOPE_TYPE = "LOG";

  private static final String DISABLE_HOSTNAME_VERIFICATION =
      "jdk.internal.httpclient.disableHostnameVerification";

  private final HttpExchangeLogger http;
  private final String uaaUrl;
  private final String apiUrl;
  private final String username;
  private final String password;
  private final Object tokenLock = new Object();
  private volatile String cachedToken;
  private volatile long tokenExpiresAtMillis;

  public record CatalogSnapshot(List<JsonNode> organizations, List<JsonNode> spaces,
      List<JsonNode> apps) {
    public CatalogSnapshot {
      organizations = List.copyOf(organizations);
      spaces = List.copyOf(spaces);
      apps = List.copyOf(apps);
    }

    public ApplicationCatalog toCatalog() throws IOException {
      return join(organizations, spaces, apps);
    }
  }

  /** Updated application state returned by a Cloud Foundry v3 lifecycle action. */
  public record AppStateResult(String guid, String state, String updatedAt, JsonNode rawApp) {
    public AppStateResult {
      Objects.requireNonNull(guid);
      Objects.requireNonNull(state);
    }
  }

  /** Cloud Foundry v3 build status returned while staging a package. */
  public record BuildResult(String guid, String state, String dropletGuid) {
    public BuildResult {
      Objects.requireNonNull(guid);
      Objects.requireNonNull(state);
    }
  }

  /**
   * Cloud Foundry v3 asynchronous job status ({@code PROCESSING}, {@code POLLING},
   * {@code COMPLETE}, or {@code FAILED}) with the first error title, if any.
   */
  public record JobResult(String guid, String state, String errorTitle) {
    public JobResult {
      Objects.requireNonNull(guid);
      Objects.requireNonNull(state);
    }
  }

  /** App SSH proxy endpoint advertised by Cloud Foundry root ({@code GET /}) or {@code /v2/info}. */
  public record SshInfo(String host, int port, String hostKeyFingerprint, String oauthClient) {
    public SshInfo {
      Objects.requireNonNull(host);
      if (host.isBlank()) {
        throw new IllegalArgumentException("SSH host must not be blank");
      }
      if (port < 1 || port > 65535) {
        throw new IllegalArgumentException("SSH port out of range: " + port);
      }
      hostKeyFingerprint = hostKeyFingerprint != null && !hostKeyFingerprint.isBlank()
          ? hostKeyFingerprint.strip() : null;
      Objects.requireNonNull(oauthClient);
      if (oauthClient.isBlank()) {
        throw new IllegalArgumentException("SSH OAuth client must not be blank");
      }
    }
  }

  /** Response from {@code GET /v3/apps/:guid/ssh_enabled}. */
  public record SshEnabled(boolean enabled, String reason) {}

  /** One web process instance from {@code /processes/web/stats}; unknown numbers are -1. */
  public record InstanceInfo(int index, String state, long uptimeSeconds, double cpuFraction,
      long memUsedBytes, long memQuotaBytes, long diskUsedBytes, long diskQuotaBytes) {}

  /** One route mapped to an app, as the full URL and its protocol. */
  public record RouteInfo(String url, String protocol) {}

  /**
   * Opaque handle to the Log Cache service advertised by the Cloud Controller root.
   *
   * <p>Instances are created by {@link #discoverLogCacheEndpoint()} and stay bound to the client
   * that created them, so Log Cache traffic can never be redirected to a caller-supplied
   * destination. The advertised URL itself never leaves this class.
   */
  public static final class LogCacheEndpoint {
    private final CloudFoundryCatalogClient owner;
    private final URI base;

    private LogCacheEndpoint(CloudFoundryCatalogClient owner, URI base) {
      this.owner = owner;
      this.base = base;
    }
  }

  /**
   * A transient answer from the Cloud Controller root that may succeed on a later attempt.
   *
   * <p>Only HTTP 429 and 5xx answers are transient. Authentication and authorization failures
   * stay terminal and are reported as {@link CloudFoundryException} instead.
   */
  public static final class TransientResponseException extends IOException {
    private final String retryAfter;

    TransientResponseException(int status, String retryAfter, String operation) {
      super(operation + " failed (HTTP " + status + ").");
      this.retryAfter = retryAfter;
    }

    /** The raw {@code Retry-After} header value, or {@code null}. Never shown to users. */
    public String retryAfter() {
      return retryAfter;
    }
  }

  /**
   * The kind of authorized request, which decides the answer format the client asks for and how a
   * transient UAA answer is reported.
   */
  private enum RequestKind {
    /** A Cloud Controller request: unchanged request and error behavior. */
    CLOUD_CONTROLLER,
    /** A Log Cache request: asks for JSON and may retry a transient UAA answer. */
    LOG_CACHE
  }

  public CloudFoundryCatalogClient(String uaaUrl, String apiUrl, String username, String password) {
    this(uaaUrl, apiUrl, username, password, false);
  }

  /**
   * Creates a client. When {@code skipSslValidation} is {@code true}, TLS certificates and host
   * names are not verified, which is only appropriate for foundations with self-signed
   * certificates.
   */
  public CloudFoundryCatalogClient(String uaaUrl, String apiUrl, String username, String password,
      boolean skipSslValidation) {
    this.uaaUrl = Objects.requireNonNull(uaaUrl);
    this.apiUrl = Objects.requireNonNull(apiUrl);
    this.username = Objects.requireNonNull(username);
    this.password = Objects.requireNonNull(password);
    HttpClient.Builder builder = HttpClient.newBuilder()
        .version(HttpClient.Version.HTTP_1_1)
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(15));
    if (skipSslValidation) {
      // The JDK client reads this flag once, when its first instance is created.
      System.setProperty(DISABLE_HOSTNAME_VERIFICATION, "true");
      builder.sslContext(trustAllContext());
    }
    this.http = new HttpExchangeLogger(builder.build());
  }

  public ApplicationCatalog load() throws IOException, InterruptedException {
    return loadSnapshot().toCatalog();
  }

  public CatalogSnapshot loadSnapshot() throws IOException, InterruptedException {
    return loadSnapshot(CatalogProgress.NONE);
  }

  /** Loads organizations, spaces, and apps in parallel, reporting each page to {@code progress}. */
  public CatalogSnapshot loadSnapshot(CatalogProgress progress)
      throws IOException, InterruptedException {
    Objects.requireNonNull(progress);
    long startNanos = System.nanoTime();
    String token = accessToken(false);
    progress.authenticated();
    ExecutorService pool = Executors.newFixedThreadPool(3, runnable -> {
      Thread thread = new Thread(runnable, "cf-catalog-fetch");
      thread.setDaemon(true);
      return thread;
    });
    try {
      CompletableFuture<List<JsonNode>> orgs = fetchAsync("/v3/organizations",
          CatalogProgress.Resource.ORGANIZATIONS, token, pool, progress);
      CompletableFuture<List<JsonNode>> spaces = fetchAsync("/v3/spaces",
          CatalogProgress.Resource.SPACES, token, pool, progress);
      CompletableFuture<List<JsonNode>> apps = fetchAsync("/v3/apps",
          CatalogProgress.Resource.APPS, token, pool, progress);
      CatalogSnapshot snapshot = new CatalogSnapshot(await(orgs), await(spaces), await(apps));
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
      LOG.info("Fetched catalog snapshot from Cloud Foundry: orgs={} spaces={} apps={} ({} ms)",
          snapshot.organizations().size(), snapshot.spaces().size(), snapshot.apps().size(),
          elapsedMs);
      return snapshot;
    } finally {
      pool.shutdownNow();
    }
  }

  private CompletableFuture<List<JsonNode>> fetchAsync(String path,
      CatalogProgress.Resource resource, String token, ExecutorService pool,
      CatalogProgress progress) {
    return CompletableFuture.supplyAsync(() -> {
      try {
        List<JsonNode> all = fetch(path, token, (fetched, total) ->
            progress.fetched(resource, fetched, total));
        progress.completed(resource, all.size());
        return all;
      } catch (IOException | InterruptedException ex) {
        throw new CompletionException(ex);
      }
    }, pool);
  }

  private static List<JsonNode> await(CompletableFuture<List<JsonNode>> future)
      throws IOException, InterruptedException {
    try {
      return future.join();
    } catch (CompletionException ex) {
      Throwable cause = ex.getCause();
      if (cause instanceof IOException io) {
        throw io;
      }
      if (cause instanceof InterruptedException interrupted) {
        throw interrupted;
      }
      if (cause instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw ex;
    }
  }

  public Map<String, String> fetchEnvironmentVariables(String appGuid)
      throws IOException, InterruptedException {
    String encodedGuid = encodeRequiredGuid(appGuid, "App GUID");
    JsonNode response = sendAuthorizedJson(
        "GET", "/v3/apps/" + encodedGuid + "/environment_variables", null,
        "Cloud Foundry API request");
    return parseEnvVarMap(response);
  }

  /**
   * Atomically adds, updates, and deletes application environment variables via Cloud Foundry v3.
   * Entries mapped to {@code null} delete that variable; non-null entries set or update it.
   */
  public Map<String, String> patchEnvironmentVariables(String appGuid, Map<String, String> changes)
      throws IOException, InterruptedException {
    String encodedGuid = encodeRequiredGuid(appGuid, "App GUID");
    Objects.requireNonNull(changes);
    ObjectNode root = JSON.createObjectNode();
    ObjectNode varNode = root.putObject("var");
    for (Map.Entry<String, String> entry : changes.entrySet()) {
      String key = entry.getKey();
      if (key == null || key.isBlank()) {
        throw new IllegalArgumentException("Environment variable key must not be blank");
      }
      if (entry.getValue() == null) {
        varNode.putNull(key);
      } else {
        varNode.put(key, entry.getValue());
      }
    }
    String body = JSON.writeValueAsString(root);
    JsonNode response = sendAuthorizedJson(
        "PATCH", "/v3/apps/" + encodedGuid + "/environment_variables", body,
        "Update environment variables");
    return parseEnvVarMap(response);
  }

  private static Map<String, String> parseEnvVarMap(JsonNode response) throws IOException {
    JsonNode varNode = response.get("var");
    if (varNode == null || varNode.isNull()) {
      return Map.of();
    }
    if (!varNode.isObject()) {
      throw new CloudFoundryException("Invalid environment variables response");
    }
    Map<String, String> result = new LinkedHashMap<>();
    for (Map.Entry<String, JsonNode> entry : varNode.properties()) {
      JsonNode value = entry.getValue();
      result.put(entry.getKey(), value == null || value.isNull() ? "" : value.asText());
    }
    return Map.copyOf(result);
  }

  public AppStateResult startApp(String appGuid) throws IOException, InterruptedException {
    return performAppAction(appGuid, "start", "Start app");
  }

  public AppStateResult stopApp(String appGuid) throws IOException, InterruptedException {
    return performAppAction(appGuid, "stop", "Stop app");
  }

  public AppStateResult restartApp(String appGuid) throws IOException, InterruptedException {
    return performAppAction(appGuid, "restart", "Restart app");
  }

  private AppStateResult performAppAction(String appGuid, String action, String operation)
      throws IOException, InterruptedException {
    String encodedGuid = encodeRequiredGuid(appGuid, "App GUID");
    JsonNode response = sendAuthorizedJson(
        "POST", "/v3/apps/" + encodedGuid + "/actions/" + action, "", operation);
    return new AppStateResult(
        required(response, "guid"),
        required(response, "state"),
        optional(response, "updated_at"),
        response);
  }

  public String findLatestReadyPackageGuid(String appGuid)
      throws IOException, InterruptedException {
    String encodedGuid = encodeRequiredGuid(appGuid, "App GUID");
    JsonNode response = sendAuthorizedJson(
        "GET",
        "/v3/apps/" + encodedGuid + "/packages?states=READY&order_by=-created_at&per_page=1",
        null,
        "Fetch app packages");
    JsonNode resources = response.get("resources");
    if (resources == null || !resources.isArray()) {
      throw new CloudFoundryException("Invalid packages response");
    }
    if (resources.isEmpty()) {
      throw new CloudFoundryException("No READY package found to restage.");
    }
    return required(resources.get(0), "guid");
  }

  public BuildResult createBuild(String packageGuid) throws IOException, InterruptedException {
    Objects.requireNonNull(packageGuid);
    if (packageGuid.isBlank()) {
      throw new IllegalArgumentException("Package GUID must not be blank");
    }
    String body = JSON.writeValueAsString(Map.of("package", Map.of("guid", packageGuid)));
    JsonNode response = sendAuthorizedJson("POST", "/v3/builds", body, "Create build");
    return parseBuild(response);
  }

  public BuildResult getBuild(String buildGuid) throws IOException, InterruptedException {
    String encodedGuid = encodeRequiredGuid(buildGuid, "Build GUID");
    JsonNode response = sendAuthorizedJson("GET", "/v3/builds/" + encodedGuid, null, "Poll build");
    return parseBuild(response);
  }

  public void setCurrentDroplet(String appGuid, String dropletGuid)
      throws IOException, InterruptedException {
    String encodedApp = encodeRequiredGuid(appGuid, "App GUID");
    Objects.requireNonNull(dropletGuid);
    if (dropletGuid.isBlank()) {
      throw new IllegalArgumentException("Droplet GUID must not be blank");
    }
    String body = JSON.writeValueAsString(Map.of("data", Map.of("guid", dropletGuid)));
    sendAuthorizedJson(
        "PATCH", "/v3/apps/" + encodedApp + "/relationships/current_droplet", body,
        "Assign current droplet");
  }

  /**
   * Deletes an application via Cloud Foundry v3. Cloud Foundry answers {@code 202 Accepted} and
   * deletes asynchronously; this returns the job GUID from the {@code Location} header, or
   * {@code null} when no job was reported.
   */
  public String deleteApp(String appGuid) throws IOException, InterruptedException {
    String encodedGuid = encodeRequiredGuid(appGuid, "App GUID");
    HttpResponse<String> response =
        sendAuthorized("DELETE", "/v3/apps/" + encodedGuid, null, "Delete app");
    if (response.statusCode() == 422) {
      throw new CloudFoundryException("Delete app was rejected by Cloud Foundry (HTTP 422).");
    }
    checkStatus(response, "Delete app");
    return response.headers().firstValue("Location")
        .map(CloudFoundryCatalogClient::jobGuid).orElse(null);
  }

  /** Polls a Cloud Foundry v3 asynchronous job. */
  public JobResult getJob(String jobGuid) throws IOException, InterruptedException {
    String encodedGuid = encodeRequiredGuid(jobGuid, "Job GUID");
    JsonNode response = sendAuthorizedJson("GET", "/v3/jobs/" + encodedGuid, null, "Poll job");
    JsonNode errors = response.path("errors");
    String errorTitle = errors.isArray() && !errors.isEmpty()
        ? optional(errors.get(0), "title") : null;
    return new JobResult(required(response, "guid"), required(response, "state"), errorTitle);
  }

  /**
   * Discovers the foundation's app SSH proxy endpoint from the CF API root ({@code GET /}),
   * falling back to {@code GET /v2/info} when {@code links.app_ssh} is absent.
   */
  public SshInfo fetchSshInfo() throws IOException, InterruptedException {
    HttpResponse<String> rootResp =
        sendAuthorized("GET", "/", null, "Fetch app SSH info");
    int rootStatus = rootResp.statusCode();
    boolean rootHrefPresent = false;
    boolean rootClientPresent = false;
    if (rootStatus >= 200 && rootStatus < 300) {
      JsonNode root = parseJsonResponse(rootResp, "Fetch app SSH info");
      JsonNode appSsh = root.path("links").path("app_ssh");
      String href = optionalNonBlank(appSsh, "href");
      JsonNode meta = appSsh.path("meta");
      String oauthClient = optionalNonBlank(meta, "oauth_client");
      rootHrefPresent = href != null;
      rootClientPresent = oauthClient != null;
      if (href != null && oauthClient != null) {
        String fingerprint = optionalNonBlank(meta, "host_key_fingerprint");
        SshInfo info = parseSshEndpoint(href, fingerprint, oauthClient);
        LOG.info("Discovered app SSH proxy from GET /: endpoint={}:{} oauthClient={} "
            + "fingerprintPresent={}",
            info.host(), info.port(), info.oauthClient(), info.hostKeyFingerprint() != null);
        LOG.debug("App SSH proxy metadata from GET /: rawHref='{}' fingerprint='{}'",
            href, fingerprint);
        return info;
      }
    } else if (rootStatus != 404) {
      checkStatus(rootResp, "Fetch app SSH info");
    }

    LOG.info("GET / did not advertise usable links.app_ssh (status={}, hrefPresent={}, "
        + "oauthClientPresent={}); falling back to GET /v2/info",
        rootStatus, rootHrefPresent, rootClientPresent);

    HttpResponse<String> infoResp =
        sendAuthorized("GET", "/v2/info", null, "Fetch app SSH info");
    if (infoResp.statusCode() == 404) {
      LOG.warn("App SSH discovery failed: GET / lacked links.app_ssh and GET /v2/info returned 404");
      throw new CloudFoundryException(
          "SSH is not available: the foundation does not advertise an app SSH endpoint.");
    }
    JsonNode info = parseJsonResponse(infoResp, "Fetch app SSH info");
    String href = optionalNonBlank(info, "app_ssh_endpoint");
    String oauthClient = optionalNonBlank(info, "app_ssh_oauth_client");
    if (href == null || oauthClient == null) {
      LOG.warn("App SSH discovery failed on GET /v2/info: app_ssh_endpointPresent={} "
          + "app_ssh_oauth_clientPresent={}", href != null, oauthClient != null);
      throw new CloudFoundryException(
          "SSH is not available: the foundation does not advertise an app SSH endpoint.");
    }
    String fingerprint = optionalNonBlank(info, "app_ssh_host_key_fingerprint");
    SshInfo parsed = parseSshEndpoint(href, fingerprint, oauthClient);
    LOG.info("Discovered app SSH proxy from GET /v2/info: endpoint={}:{} oauthClient={} "
        + "fingerprintPresent={}",
        parsed.host(), parsed.port(), parsed.oauthClient(), parsed.hostKeyFingerprint() != null);
    LOG.debug("App SSH proxy metadata from GET /v2/info: rawHref='{}' fingerprint='{}'",
        href, fingerprint);
    return parsed;
  }

  /** Queries {@code GET /v3/apps/:guid/ssh_enabled}. */
  public SshEnabled fetchSshEnabled(String appGuid) throws IOException, InterruptedException {
    String encodedGuid = encodeRequiredGuid(appGuid, "App GUID");
    JsonNode response = sendAuthorizedJson(
        "GET", "/v3/apps/" + encodedGuid + "/ssh_enabled", null, "Check app SSH status");
    JsonNode enabledNode = response.get("enabled");
    if (enabledNode == null || !enabledNode.isBoolean()) {
      LOG.warn("Invalid /v3/apps/{}/ssh_enabled response: 'enabled' is not a boolean", appGuid);
      throw new CloudFoundryException("Invalid API response field: enabled");
    }
    boolean enabled = enabledNode.asBoolean();
    String reason = optional(response, "reason");
    LOG.info("Checked app SSH status for {}: enabled={} reasonPresent={}",
        appGuid, enabled, reason != null && !reason.isBlank());
    if (reason != null && !reason.isBlank()) {
      LOG.debug("App SSH status reason for {}: {}", appGuid, reason);
    }
    return new SshEnabled(enabled, reason);
  }

  /** Queries {@code GET /v3/apps/:guid/processes/web} and returns the process GUID. */
  public String fetchWebProcessGuid(String appGuid) throws IOException, InterruptedException {
    String encodedGuid = encodeRequiredGuid(appGuid, "App GUID");
    JsonNode response = sendAuthorizedJson(
        "GET", "/v3/apps/" + encodedGuid + "/processes/web", null, "Fetch app web process");
    String processGuid = required(response, "guid");
    LOG.info("Resolved web process for app {}: processGuid={}", appGuid, processGuid);
    return processGuid;
  }

  /**
   * Queries {@code GET /v3/apps/:guid/processes/web/stats} and returns each instance's state
   * (RUNNING, STARTING, CRASHED, DOWN). The listing covers every desired instance, so no separate
   * process call is needed to know how many instances are expected.
   */
  public List<String> fetchWebInstanceStates(String appGuid)
      throws IOException, InterruptedException {
    String encodedGuid = encodeRequiredGuid(appGuid, "App GUID");
    JsonNode response = sendAuthorizedJson("GET",
        "/v3/apps/" + encodedGuid + "/processes/web/stats", null, "Fetch app instance status");
    JsonNode resources = response.get("resources");
    if (resources == null || !resources.isArray()) {
      throw new CloudFoundryException("Invalid instance status response.");
    }
    List<String> states = new ArrayList<>();
    resources.forEach(item -> states.add(optional(item, "state")));
    return states;
  }

  /** Queries {@code GET /v3/apps/:guid/processes/web/stats} for per-instance runtime details. */
  public List<InstanceInfo> fetchWebInstances(String appGuid)
      throws IOException, InterruptedException {
    String encodedGuid = encodeRequiredGuid(appGuid, "App GUID");
    JsonNode response = sendAuthorizedJson("GET",
        "/v3/apps/" + encodedGuid + "/processes/web/stats", null, "Fetch app instances");
    JsonNode resources = response.get("resources");
    if (resources == null || !resources.isArray()) {
      throw new CloudFoundryException("Invalid instance status response.");
    }
    List<InstanceInfo> instances = new ArrayList<>();
    for (JsonNode item : resources) {
      JsonNode usage = item.path("usage");
      instances.add(new InstanceInfo(
          item.path("index").asInt(instances.size()),
          optional(item, "state"),
          item.path("uptime").asLong(-1),
          usage.path("cpu").asDouble(-1),
          usage.path("mem").asLong(-1),
          item.path("mem_quota").asLong(-1),
          usage.path("disk").asLong(-1),
          item.path("disk_quota").asLong(-1)));
    }
    instances.sort(Comparator.comparingInt(InstanceInfo::index));
    return instances;
  }

  /** Queries {@code GET /v3/apps/:guid/routes} and returns every mapped route. */
  public List<RouteInfo> fetchRoutes(String appGuid) throws IOException, InterruptedException {
    String encodedGuid = encodeRequiredGuid(appGuid, "App GUID");
    List<RouteInfo> routes = new ArrayList<>();
    for (JsonNode item : fetch("/v3/apps/" + encodedGuid + "/routes", accessToken(false),
        (fetched, total) -> { })) {
      String url = optionalNonBlank(item, "url");
      if (url != null) {
        routes.add(new RouteInfo(url, optional(item, "protocol")));
      }
    }
    return routes;
  }

  /**
   * Discovers the Log Cache service advertised by the Cloud Controller root ({@code GET /}).
   *
   * <p>The advertised link must be an absolute HTTP(S) URI with a host and without embedded user
   * information, query, or fragment; a path prefix is preserved. No hostname is guessed, no
   * redirect is followed, and no other service is contacted. The returned handle stays bound to
   * this client instance and to the configured UAA.
   */
  public LogCacheEndpoint discoverLogCacheEndpoint() throws IOException, InterruptedException {
    HttpResponse<String> response = sendAuthorizedTo(apiUrl, "GET", "/", null,
        "Fetch Log Cache endpoint", RequestKind.LOG_CACHE);
    int status = response.statusCode();
    if (status == 429 || status >= 500) {
      throw new TransientResponseException(status,
          response.headers().firstValue("Retry-After").orElse(null), "Log Cache discovery");
    }
    if (status == 401 || status == 403) {
      throw new CloudFoundryException("The Cloud Controller root request was rejected (HTTP "
          + status + "). Check the username, password, and URLs.");
    }
    if (status < 200 || status >= 300) {
      throw new CloudFoundryException("Log Cache is unavailable: the Cloud Controller root request "
          + "failed (HTTP " + status + ").");
    }
    JsonNode root = parseJsonResponse(response, "Fetch Log Cache endpoint");
    String href = optionalNonBlank(root.path("links").path("log_cache"), "href");
    if (href == null) {
      throw new CloudFoundryException("Log Cache is unavailable: the foundation does not advertise "
          + "a Log Cache endpoint.");
    }
    URI base = logCacheBaseUri(href);
    LOG.info("Discovered Log Cache endpoint from GET /: host={} pathPrefixPresent={}",
        base.getHost(), !base.getPath().isEmpty());
    return new LogCacheEndpoint(this, base);
  }

  /** Sends an authenticated {@code GET} to {@code <log-cache>/api/v1/meta}. */
  public HttpResponse<String> getLogCacheMeta(LogCacheEndpoint endpoint)
      throws IOException, InterruptedException {
    return sendLogCacheGet(endpoint, "/api/v1/meta");
  }

  /**
   * Sends an authenticated {@code GET} to {@code <log-cache>/api/v1/read/<sourceId>} for log
   * envelopes in {@code [start, end)}.
   *
   * <p>The request asks for {@code LOG} envelopes only and for the documented maximum of 1,000
   * envelopes; the caller cannot widen the filter or the limit.
   *
   * @param endpoint endpoint handle created by {@link #discoverLogCacheEndpoint()}
   * @param sourceId Log Cache source ID, typically the app GUID
   * @param start inclusive start timestamp in Unix nanoseconds
   * @param end exclusive end timestamp in Unix nanoseconds
   */
  public HttpResponse<String> getLogCacheRead(LogCacheEndpoint endpoint, String sourceId,
      long start, long end) throws IOException, InterruptedException {
    Objects.requireNonNull(sourceId);
    if (sourceId.isBlank()) {
      throw new IllegalArgumentException("Source ID must not be blank");
    }
    String encoded = URLEncoder.encode(sourceId, StandardCharsets.UTF_8).replace("+", "%20");
    String path = "/api/v1/read/" + encoded
        + "?envelope_types=" + LOG_CACHE_ENVELOPE_TYPE
        + "&limit=" + LOG_CACHE_ENVELOPE_LIMIT
        + "&start_time=" + start
        + "&end_time=" + end;
    return sendLogCacheGet(endpoint, path);
  }

  private HttpResponse<String> sendLogCacheGet(LogCacheEndpoint endpoint, String path)
      throws IOException, InterruptedException {
    if (endpoint == null || endpoint.owner != this) {
      throw new IllegalArgumentException("Log Cache endpoint was not created by this client");
    }
    return sendAuthorizedTo(endpoint.base.toString(), "GET", path, null, "Log Cache request",
        RequestKind.LOG_CACHE);
  }

  private static URI logCacheBaseUri(String href) throws CloudFoundryException {
    URI parsed;
    try {
      parsed = new URI(href);
    } catch (URISyntaxException ex) {
      throw new CloudFoundryException("Invalid Log Cache endpoint advertised by the foundation.");
    }
    String scheme = parsed.getScheme();
    if (parsed.isOpaque() || scheme == null
        || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
      throw new CloudFoundryException("Invalid Log Cache endpoint advertised by the foundation.");
    }
    String authority = parsed.getRawAuthority();
    if (authority == null || authority.isBlank() || authority.indexOf('@') >= 0
        || parsed.getRawUserInfo() != null) {
      throw new CloudFoundryException("Invalid Log Cache endpoint advertised by the foundation.");
    }
    String host = parsed.getHost();
    if (host == null || host.isBlank() || parsed.getPort() == 0 || parsed.getPort() > 65535) {
      throw new CloudFoundryException("Invalid Log Cache endpoint advertised by the foundation.");
    }
    if (parsed.getRawQuery() != null || parsed.getRawFragment() != null) {
      throw new CloudFoundryException("Invalid Log Cache endpoint advertised by the foundation.");
    }
    String path = parsed.getRawPath() == null ? "" : parsed.getRawPath();
    while (path.endsWith("/")) {
      path = path.substring(0, path.length() - 1);
    }
    StringBuilder base = new StringBuilder(scheme.toLowerCase(Locale.ROOT))
        .append("://").append(authority);
    if (!path.isEmpty()) {
      base.append(path);
    }
    return URI.create(base.toString());
  }

  /**
   * Requests a single-use SSH authorization code from UAA via
   * {@code GET /oauth/authorize?response_type=code&client_id=<oauthClient>}.
   */
  public String requestSshCode(String oauthClient) throws IOException, InterruptedException {
    Objects.requireNonNull(oauthClient);
    if (oauthClient.isBlank()) {
      throw new IllegalArgumentException("SSH OAuth client must not be blank");
    }
    String path = "/oauth/authorize?response_type=code&client_id=" + encode(oauthClient);
    HttpResponse<String> response = sendAuthorizedTo(
        uaaUrl, "GET", path, null, "Request SSH one-time code");
    int status = response.statusCode();
    if (status == 302) {
      String location = response.headers().firstValue("Location").orElse(null);
      String code = extractCodeFromLocation(location);
      if (code == null || code.isBlank()) {
        LOG.warn("UAA returned HTTP 302 without an SSH code for client={}: {}",
            oauthClient, summarizeLocationForLog(location));
        throw new CloudFoundryException("UAA did not issue an SSH one-time code.");
      }
      LOG.info("UAA issued SSH one-time code for client={} (HTTP 302, codeLength={})",
          oauthClient, code.length());
      return code;
    }
    if (status >= 200 && status < 300) {
      String contentType = response.headers().firstValue("Content-Type").orElse("-");
      LOG.warn("UAA returned HTTP {} (contentType={}) instead of 302 redirect when requesting "
          + "SSH one-time code for client={}", status, contentType, oauthClient);
      throw new CloudFoundryException(
          "UAA did not issue an SSH one-time code (HTTP " + status + ").");
    }
    checkStatus(response, "Request SSH one-time code");
    LOG.warn("UAA returned unexpected HTTP {} when requesting SSH one-time code for client={}",
        status, oauthClient);
    throw new CloudFoundryException(
        "UAA did not issue an SSH one-time code (HTTP " + status + ").");
  }

  static SshInfo parseSshEndpoint(String rawEndpoint, String fingerprint, String oauthClient)
      throws CloudFoundryException {
    if (rawEndpoint == null) {
      throw new CloudFoundryException("Invalid app SSH endpoint advertised by the foundation.");
    }
    String trimmed = rawEndpoint.strip();
    if (trimmed.regionMatches(true, 0, "ssh://", 0, "ssh://".length())) {
      trimmed = trimmed.substring("ssh://".length());
    }
    String host;
    int port = 2222;
    if (trimmed.startsWith("[")) {
      int close = trimmed.indexOf(']');
      if (close <= 1) {
        throw new CloudFoundryException("Invalid app SSH endpoint advertised by the foundation.");
      }
      host = trimmed.substring(1, close);
      String rest = trimmed.substring(close + 1);
      if (!rest.isEmpty()) {
        if (!rest.startsWith(":")) {
          throw new CloudFoundryException("Invalid app SSH endpoint advertised by the foundation.");
        }
        port = parseSshPort(rest.substring(1));
      }
    } else {
      int lastColon = trimmed.lastIndexOf(':');
      if (lastColon >= 0) {
        host = trimmed.substring(0, lastColon);
        port = parseSshPort(trimmed.substring(lastColon + 1));
      } else {
        host = trimmed;
      }
    }
    if (host.isBlank() || host.indexOf('/') >= 0 || host.chars().anyMatch(Character::isWhitespace)) {
      LOG.warn("Rejected invalid app SSH endpoint advertised by foundation: '{}'", rawEndpoint);
      throw new CloudFoundryException("Invalid app SSH endpoint advertised by the foundation.");
    }
    return new SshInfo(host, port, fingerprint, oauthClient);
  }

  private static String summarizeLocationForLog(String location) {
    if (location == null || location.isBlank()) {
      return "locationPresent=false";
    }
    try {
      URI parsed = URI.create(location);
      List<String> keys = new ArrayList<>();
      String oauthError = null;
      String rawQuery = parsed.getRawQuery();
      if (rawQuery != null && !rawQuery.isEmpty()) {
        for (String pair : rawQuery.split("&")) {
          int eq = pair.indexOf('=');
          String key = eq >= 0 ? pair.substring(0, eq) : pair;
          if (!key.isEmpty()) {
            keys.add(key);
          }
          if ("error".equals(key) && eq > 0) {
            oauthError = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
          }
        }
      }
      return "locationPresent=true host=" + Objects.toString(parsed.getHost(), "-")
          + " path=" + Objects.toString(parsed.getPath(), "-")
          + " queryKeys=" + keys
          + (oauthError != null ? " oauthError=" + oauthError : "");
    } catch (IllegalArgumentException ex) {
      return "locationPresent=true (unparsable URI, len=" + location.length() + ")";
    }
  }

  private static int parseSshPort(String portText) throws CloudFoundryException {
    if (portText.isEmpty()) {
      throw new CloudFoundryException("Invalid app SSH endpoint advertised by the foundation.");
    }
    int port;
    try {
      port = Integer.parseInt(portText);
    } catch (NumberFormatException ex) {
      throw new CloudFoundryException("Invalid app SSH endpoint advertised by the foundation.", ex);
    }
    if (port < 1 || port > 65535) {
      throw new CloudFoundryException("Invalid app SSH endpoint advertised by the foundation.");
    }
    return port;
  }

  static String extractCodeFromLocation(String location) {
    if (location == null || location.isBlank()) {
      return null;
    }
    String query;
    try {
      query = URI.create(location).getRawQuery();
    } catch (IllegalArgumentException ex) {
      int q = location.indexOf('?');
      if (q < 0) {
        return null;
      }
      int hash = location.indexOf('#', q + 1);
      query = hash >= 0 ? location.substring(q + 1, hash) : location.substring(q + 1);
    }
    if (query == null || query.isEmpty()) {
      return null;
    }
    for (String pair : query.split("&")) {
      int eq = pair.indexOf('=');
      if (eq > 0 && "code".equals(pair.substring(0, eq))) {
        try {
          String decoded = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
          return decoded.isBlank() ? null : decoded;
        } catch (IllegalArgumentException ex) {
          return null;
        }
      }
    }
    return null;
  }

  static String jobGuid(String location) {
    if (location == null) {
      return null;
    }
    int index = location.lastIndexOf("/jobs/");
    if (index < 0) {
      return null;
    }
    String guid = location.substring(index + "/jobs/".length());
    int query = guid.indexOf('?');
    if (query >= 0) {
      guid = guid.substring(0, query);
    }
    guid = guid.replaceAll("/+$", "");
    return guid.isBlank() ? null : guid;
  }

  private static BuildResult parseBuild(JsonNode response) throws IOException {
    String guid = required(response, "guid");
    String state = required(response, "state");
    JsonNode droplet = response.path("droplet").path("guid");
    String dropletGuid = droplet.isTextual() && !droplet.asText().isBlank()
        ? droplet.asText() : null;
    return new BuildResult(guid, state, dropletGuid);
  }

  private static String encodeRequiredGuid(String guid, String label) {
    Objects.requireNonNull(guid);
    if (guid.isBlank()) {
      throw new IllegalArgumentException(label + " must not be blank");
    }
    return URLEncoder.encode(guid, StandardCharsets.UTF_8);
  }

  public static ApplicationCatalog join(List<JsonNode> orgs, List<JsonNode> spaces,
      List<JsonNode> apps) throws IOException {
    Map<String, String> orgNames = new HashMap<>();
    for (JsonNode org : orgs) {
      orgNames.put(required(org, "guid"), required(org, "name"));
    }
    Map<String, JsonNode> spacesById = new HashMap<>();
    for (JsonNode space : spaces) {
      spacesById.put(required(space, "guid"), space);
    }
    List<ApplicationCatalog.App> joined = new ArrayList<>();
    for (JsonNode app : apps) {
      String spaceId = relationship(app, "space");
      JsonNode space = spacesById.get(spaceId);
      String orgId = space == null ? "" : relationship(space, "organization");
      joined.add(new ApplicationCatalog.App(required(app, "guid"), required(app, "name"),
          required(app, "state"), spaceId, space == null ? "unknown" : required(space, "name"),
          orgId, orgNames.getOrDefault(orgId, "unknown"),
          optional(app, "created_at"), optional(app, "updated_at")));
    }
    return new ApplicationCatalog(orgs.size(), spaces.size(), joined);
  }

  private String accessToken(boolean forceRefresh) throws IOException, InterruptedException {
    return accessToken(forceRefresh, RequestKind.CLOUD_CONTROLLER);
  }

  /**
   * Returns a bearer token, reusing the synchronized token cache and the refresh-once behavior.
   *
   * @param kind {@link RequestKind#LOG_CACHE} reports a transient UAA answer as
   *     {@link TransientResponseException} so the caller may retry it; every other kind keeps the
   *     existing terminal behavior
   */
  private String accessToken(boolean forceRefresh, RequestKind kind)
      throws IOException, InterruptedException {
    if (!forceRefresh && cachedToken != null && System.currentTimeMillis() < tokenExpiresAtMillis) {
      return cachedToken;
    }
    synchronized (tokenLock) {
      if (!forceRefresh && cachedToken != null
          && System.currentTimeMillis() < tokenExpiresAtMillis) {
        return cachedToken;
      }
      String form = "grant_type=password&client_id=cf&client_secret=&username="
          + encode(username) + "&password=" + encode(password);
      HttpRequest tokenRequest = HttpRequest.newBuilder(uri(uaaUrl, "/oauth/token"))
          .timeout(Duration.ofSeconds(30))
          .header("Content-Type", "application/x-www-form-urlencoded")
          .POST(HttpRequest.BodyPublishers.ofString(form)).build();
      HttpResponse<String> tokenResponse = http.send(tokenRequest, form, "UAA token request");
      if (kind == RequestKind.LOG_CACHE
          && (tokenResponse.statusCode() == 429 || tokenResponse.statusCode() >= 500)) {
        throw new TransientResponseException(tokenResponse.statusCode(),
            tokenResponse.headers().firstValue("Retry-After").orElse(null), "UAA token request");
      }
      JsonNode response = parseJsonResponse(tokenResponse, "UAA token request");
      String token = required(response, "access_token");
      long expiresIn = response.path("expires_in").isIntegralNumber()
          ? response.path("expires_in").asLong() : DEFAULT_TOKEN_TTL_SECONDS;
      long effectiveSeconds = Math.max(0L, expiresIn - TOKEN_REFRESH_BUFFER_SECONDS);
      cachedToken = token;
      tokenExpiresAtMillis = System.currentTimeMillis() + effectiveSeconds * 1000L;
      LOG.info("Authenticated with UAA (token expires_in={}s)", expiresIn);
      return token;
    }
  }

  private JsonNode sendAuthorizedJson(String method, String path, String jsonBody,
      String operation) throws IOException, InterruptedException {
    return parseJsonResponse(sendAuthorized(method, path, jsonBody, operation), operation);
  }

  private HttpResponse<String> sendAuthorized(String method, String path, String jsonBody,
      String operation) throws IOException, InterruptedException {
    return sendAuthorizedTo(apiUrl, method, path, jsonBody, operation);
  }

  private HttpResponse<String> sendAuthorizedTo(String baseUrl, String method, String path,
      String jsonBody, String operation) throws IOException, InterruptedException {
    return sendAuthorizedTo(baseUrl, method, path, jsonBody, operation,
        RequestKind.CLOUD_CONTROLLER);
  }

  /**
   * Sends an authorized request and refreshes the UAA token once when the service answers 401.
   *
   * @param kind the kind of request, which decides the answer format the client asks for and how a
   *     transient UAA answer is reported
   */
  private HttpResponse<String> sendAuthorizedTo(String baseUrl, String method, String path,
      String jsonBody, String operation, RequestKind kind) throws IOException, InterruptedException {
    String token = accessToken(false, kind);
    HttpResponse<String> response = http.send(
        authorizedRequest(baseUrl, method, path, jsonBody, token, kind), jsonBody, operation);
    if (response.statusCode() == 401) {
      LOG.info("Received HTTP 401 on {} {}; refreshing UAA token and retrying", method, path);
      String refreshed = accessToken(true, kind);
      response = http.send(
          authorizedRequest(baseUrl, method, path, jsonBody, refreshed, kind), jsonBody,
          operation);
    }
    return response;
  }

  private interface PageListener {
    void fetched(int fetched, int total);
  }

  private List<JsonNode> fetch(String path, String initialToken, PageListener listener)
      throws IOException, InterruptedException {
    List<JsonNode> all = new ArrayList<>();
    String token = initialToken;
    int page = 1;
    while (true) {
      String pagePath = path + "?per_page=100&page=" + page;
      HttpResponse<String> raw = http.send(
          authorizedRequest("GET", pagePath, null, token), null, "Catalog fetch " + path);
      if (raw.statusCode() == 401) {
        LOG.info("Received HTTP 401 on GET {}; refreshing UAA token and retrying", pagePath);
        token = accessToken(true);
        raw = http.send(
            authorizedRequest("GET", pagePath, null, token), null, "Catalog fetch " + path);
      }
      JsonNode response = parseJsonResponse(raw, "Cloud Foundry API request");
      JsonNode resources = response.get("resources");
      JsonNode pagination = response.get("pagination");
      if (resources == null || !resources.isArray() || pagination == null
          || !pagination.isObject() || !pagination.has("next")) {
        throw new CloudFoundryException("Invalid catalog response from " + path);
      }
      resources.forEach(all::add);
      JsonNode total = pagination.get("total_results");
      listener.fetched(all.size(), total != null && total.canConvertToInt() ? total.asInt() : -1);
      if (pagination.get("next").isNull()) {
        return all;
      }
      page++;
    }
  }

  private HttpRequest authorizedRequest(String method, String path, String jsonBody, String token) {
    return authorizedRequest(apiUrl, method, path, jsonBody, token);
  }

  private HttpRequest authorizedRequest(String baseUrl, String method, String path, String jsonBody,
      String token) {
    return authorizedRequest(baseUrl, method, path, jsonBody, token, RequestKind.CLOUD_CONTROLLER);
  }

  /**
   * Builds an authorized request.
   *
   * @param kind the kind of request; only {@link RequestKind#LOG_CACHE} asks for a JSON answer
   */
  private HttpRequest authorizedRequest(String baseUrl, String method, String path, String jsonBody,
      String token, RequestKind kind) {
    HttpRequest.Builder builder = HttpRequest.newBuilder(uri(baseUrl, path))
        .timeout(Duration.ofSeconds(30))
        .header("Authorization", "Bearer " + token);
    if (kind == RequestKind.LOG_CACHE) {
      builder.header("Accept", "application/json");
    }
    if ("GET".equals(method)) {
      builder.GET();
    } else if (jsonBody == null || jsonBody.isEmpty()) {
      builder.method(method, HttpRequest.BodyPublishers.noBody());
    } else {
      builder.header("Content-Type", "application/json")
          .method(method, HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
    }
    return builder.build();
  }

  private static JsonNode parseJsonResponse(HttpResponse<String> response, String operation)
      throws IOException {
    checkStatus(response, operation);
    JsonNode json;
    try {
      json = JSON.readTree(response.body());
    } catch (IOException ex) {
      throw new CloudFoundryException(operation + " returned a non-JSON response.", ex);
    }
    if (json == null || !json.isObject()) {
      throw new CloudFoundryException(operation + " returned an unexpected response.");
    }
    return json;
  }

  private static void checkStatus(HttpResponse<String> response, String operation)
      throws IOException {
    int status = response.statusCode();
    if (status == 401 || status == 403) {
      throw new CloudFoundryException(operation + " was rejected (HTTP " + status
          + "). Check the username, password, and URLs.");
    }
    if (status == 404) {
      throw new CloudFoundryException(operation + " failed (HTTP 404): resource not found.");
    }
    if (status == 422) {
      throw new CloudFoundryException(operation
          + " was rejected by Cloud Foundry (HTTP 422). The app may not have a staged droplet.");
    }
    if (status < 200 || status >= 300) {
      throw new CloudFoundryException(operation + " failed (HTTP " + status + ").");
    }
  }

  private static String relationship(JsonNode item, String name) throws IOException {
    JsonNode value = item.path("relationships").path(name).path("data");
    return required(value, "guid");
  }

  private static String required(JsonNode node, String field) throws IOException {
    JsonNode value = node.get(field);
    if (value == null || !value.isTextual() || value.asText().isBlank()) {
      throw new CloudFoundryException("Invalid API response field: " + field);
    }
    return value.asText();
  }

  private static String optional(JsonNode node, String field) {
    return node.path(field).isTextual() ? node.path(field).asText() : null;
  }

  private static String optionalNonBlank(JsonNode node, String field) {
    String value = optional(node, field);
    return value != null && !value.isBlank() ? value.strip() : null;
  }

  private static URI uri(String base, String path) {
    return URI.create(base.replaceAll("/+$", "") + path);
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static SSLContext trustAllContext() {
    TrustManager trustAll = new X509TrustManager() {
      @Override
      public void checkClientTrusted(X509Certificate[] chain, String authType) {}

      @Override
      public void checkServerTrusted(X509Certificate[] chain, String authType) {}

      @Override
      public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
      }
    };
    try {
      SSLContext context = SSLContext.getInstance("TLS");
      context.init(null, new TrustManager[] {trustAll}, new SecureRandom());
      return context;
    } catch (GeneralSecurityException ex) {
      throw new IllegalStateException("Could not initialize TLS context", ex);
    }
  }
}
