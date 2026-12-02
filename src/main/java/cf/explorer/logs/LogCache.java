package cf.explorer.logs;

import cf.explorer.catalog.CloudFoundryCatalogClient;
import cf.explorer.catalog.CloudFoundryException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import javax.net.ssl.SSLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Read-only access to the foundation's Log Cache for one application.
 *
 * <p>The transport reuses {@link CloudFoundryCatalogClient}: the configured UAA token, the
 * authorized-request handling, the HTTP client, the TLS policy, and the safe error conventions.
 * The Log Cache service is only the one advertised by the Cloud Controller root
 * ({@code links.log_cache.href}); no hostname is guessed, no redirect is followed, and no other
 * service is contacted.
 *
 * <p>Timestamps are Unix nanoseconds, as documented by the Log Cache API. Reads are ascending,
 * {@code start} is inclusive, and {@code end} is exclusive.
 */
public interface LogCache {
  /** Maximum number of envelopes Log Cache returns for a single read. */
  int LIMIT = 1000;

  /**
   * Reads the advisory cache metadata of the selected application.
   *
   * <p>Metadata is not an authorization verdict and not a completeness guarantee. An empty result
   * means the cache did not advertise this source; it does not mean the cache holds no logs.
   *
   * @return the advertised metadata, or empty when the cache does not list this source
   * @throws CloudFoundryException when the cache is unavailable or the response is malformed
   * @throws RetryableFailure when the cache answered with a transient failure
   */
  Optional<Metadata> metadata() throws IOException, InterruptedException;

  /**
   * Reads the log envelopes of the selected application in {@code [start, end)}.
   *
   * @param start inclusive start timestamp in Unix nanoseconds
   * @param end exclusive end timestamp in Unix nanoseconds
   * @return the envelopes in ascending timestamp order, possibly empty
   * @throws CloudFoundryException when the cache is unavailable or a response is malformed
   * @throws RetryableFailure when the cache answered with a transient failure
   */
  List<Envelope> read(long start, long end) throws IOException, InterruptedException;

  /**
   * Creates an adapter bound to one application GUID.
   *
   * <p>No I/O happens here. The Log Cache endpoint is discovered from the configured Cloud
   * Controller root on first use and then reused by this adapter; a failed discovery is not
   * cached, so a later action may discover the same configured root again.
   *
   * @param client the Cloud Foundry client holding the configured UAA and TLS policy
   * @param appGuid the application GUID to read
   */
  static LogCache forApp(CloudFoundryCatalogClient client, String appGuid) {
    return new HttpLogCache(client, appGuid);
  }

  /**
   * Advisory cache metadata of one source.
   *
   * @param count number of cached envelopes, covering all envelope types
   * @param oldestTimestamp oldest cached timestamp in Unix nanoseconds
   * @param newestTimestamp newest cached timestamp in Unix nanoseconds
   * @param expired number of pruned envelopes, or {@code null} when the cache did not report it
   */
  record Metadata(long count, long oldestTimestamp, long newestTimestamp, Long expired) {}

  /**
   * One log envelope.
   *
   * @param timestamp envelope timestamp in Unix nanoseconds
   * @param sourceId Log Cache source ID of the envelope
   * @param instanceId application instance that produced the record
   * @param tags current tags, a map of names to string values
   * @param deprecatedTags legacy typed tags, preserved verbatim, or {@code null} when absent
   * @param type log type, {@code OUT} or {@code ERR}
   * @param message decoded UTF-8 log payload
   */
  record Envelope(long timestamp, String sourceId, String instanceId, Map<String, String> tags,
      JsonNode deprecatedTags, String type, String message) {
    public Envelope {
      Objects.requireNonNull(sourceId);
      Objects.requireNonNull(type);
      Objects.requireNonNull(message);
      tags = tags == null ? Map.of()
          : Collections.unmodifiableMap(new LinkedHashMap<>(tags));
    }
  }

  /**
   * A failure that may succeed on a later attempt, such as a connection failure or an HTTP
   * 429/5xx answer.
   *
   * <p>Only failures of this kind may be retried. Protocol, authentication, and local disk
   * failures are reported as other {@link IOException}s.
   */
  class RetryableFailure extends IOException {
    private final String retryAfter;

    /**
     * @param retryAfter the raw {@code Retry-After} header value, or {@code null}; it is never
     *     shown to users and never logged
     * @param cause the underlying failure
     */
    public RetryableFailure(String retryAfter, Throwable cause) {
      super("The Log Cache request failed and may be retried.", cause);
      this.retryAfter = retryAfter;
    }

    /** The raw {@code Retry-After} header value, or {@code null} when the cache did not send one. */
    public String retryAfter() {
      return retryAfter;
    }
  }
}

/**
 * Log Cache transport and decoder.
 *
 * <p>The endpoint is discovered through the owning {@link CloudFoundryCatalogClient}, so the
 * bearer token never leaves that client and the destination cannot be supplied by a caller.
 */
final class HttpLogCache implements LogCache {
  private static final Logger LOG = LoggerFactory.getLogger(HttpLogCache.class);
  private static final ObjectMapper JSON = new ObjectMapper()
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  private final CloudFoundryCatalogClient client;
  private final String appGuid;
  private final Object discoveryLock = new Object();
  private volatile CloudFoundryCatalogClient.LogCacheEndpoint endpoint;

  HttpLogCache(CloudFoundryCatalogClient client, String appGuid) {
    this.client = Objects.requireNonNull(client);
    Objects.requireNonNull(appGuid);
    if (appGuid.isBlank() || appGuid.chars().anyMatch(Character::isWhitespace)) {
      throw new IllegalArgumentException("App GUID must not be blank");
    }
    this.appGuid = appGuid;
  }

  @Override
  public Optional<Metadata> metadata() throws IOException, InterruptedException {
    HttpResponse<String> response = send(() -> client.getLogCacheMeta(endpoint()));
    checkStatus(response, "Log Cache metadata request");
    JsonNode root = parseObject(response.body(), "Log Cache metadata request");
    JsonNode meta = root.get("meta");
    if (meta == null || !meta.isObject()) {
      throw new CloudFoundryException("Invalid Log Cache metadata response.");
    }
    JsonNode entry = meta.get(appGuid);
    if (entry == null || entry.isNull()) {
      LOG.info("Log Cache metadata does not list the selected source");
      return Optional.empty();
    }
    if (!entry.isObject()) {
      throw new CloudFoundryException("Invalid Log Cache metadata response.");
    }
    return Optional.of(parseMetadata(entry));
  }

  @Override
  public List<Envelope> read(long start, long end) throws IOException, InterruptedException {
    if (end <= start) {
      LOG.warn("Ignoring an empty Log Cache read range: start={} end={}", start, end);
      return List.of();
    }
    HttpResponse<String> response =
        send(() -> client.getLogCacheRead(endpoint(), appGuid, start, end));
    checkStatus(response, "Log Cache read request");
    List<Envelope> envelopes = decodeBatch(response.body(), start, end);
    LOG.info("Read {} Log Cache envelopes in [{}, {})", envelopes.size(), start, end);
    return envelopes;
  }

  private CloudFoundryCatalogClient.LogCacheEndpoint endpoint()
      throws IOException, InterruptedException {
    CloudFoundryCatalogClient.LogCacheEndpoint cached = endpoint;
    if (cached != null) {
      return cached;
    }
    synchronized (discoveryLock) {
      if (endpoint == null) {
        endpoint = client.discoverLogCacheEndpoint();
      }
      return endpoint;
    }
  }

  @FunctionalInterface
  private interface Call {
    HttpResponse<String> run() throws IOException, InterruptedException;
  }

  private HttpResponse<String> send(Call call) throws IOException, InterruptedException {
    if (Thread.currentThread().isInterrupted()) {
      throw new InterruptedException();
    }
    try {
      return call.run();
    } catch (CloudFoundryCatalogClient.TransientResponseException transientFailure) {
      // UAA or the Cloud Controller root returned a transient HTTP answer.
      throw new RetryableFailure(transientFailure.retryAfter(),
          new CloudFoundryException(transientFailure.getMessage(), transientFailure));
    } catch (IOException ex) {
      if (isTransient(ex)) {
        throw new RetryableFailure(null, ex);
      }
      throw ex;
    }
  }

  private static void checkStatus(HttpResponse<String> response, String operation)
      throws IOException {
    int status = response.statusCode();
    if (status == 401) {
      throw new CloudFoundryException(operation + " was rejected (HTTP 401). Check the username "
          + "and password.");
    }
    if (status == 403 || status == 404) {
      throw new CloudFoundryException(operation + " is unavailable (HTTP " + status + "). The "
          + "cache may hold nothing for this application, or the account may lack access.");
    }
    if (status == 429 || status >= 500) {
      throw new RetryableFailure(response.headers().firstValue("Retry-After").orElse(null),
          new CloudFoundryException(operation + " failed (HTTP " + status + ")."));
    }
    if (status < 200 || status >= 300) {
      throw new CloudFoundryException(operation + " failed (HTTP " + status + ").");
    }
  }

  /**
   * Reports whether a transport failure may succeed on a later attempt.
   *
   * <p>TLS failures are never transient: a rejected certificate stays rejected until the TLS
   * policy changes.
   */
  static boolean isTransient(IOException failure) {
    for (Throwable current = failure; current != null; current = current.getCause()) {
      if (current instanceof CloudFoundryException || current instanceof SSLException) {
        return false;
      }
    }
    for (Throwable current = failure; current != null; current = current.getCause()) {
      if (current instanceof ConnectException
          || current instanceof HttpConnectTimeoutException
          || current instanceof HttpTimeoutException
          || current instanceof SocketTimeoutException
          || current instanceof SocketException
          || current instanceof EOFException) {
        return true;
      }
    }
    return false;
  }

  private static Metadata parseMetadata(JsonNode entry) throws CloudFoundryException {
    long count = requireLong(entry, "count");
    if (count < 0) {
      throw new CloudFoundryException("Invalid Log Cache metadata response: count is negative.");
    }
    Long expired = optionalLong(entry, "expired");
    if (expired != null && expired < 0) {
      throw new CloudFoundryException("Invalid Log Cache metadata response: expired is negative.");
    }
    long oldest = requireTimestampField(entry, "oldestTimestamp", "oldest_timestamp");
    long newest = requireTimestampField(entry, "newestTimestamp", "newest_timestamp");
    if (oldest > newest) {
      throw new CloudFoundryException("Invalid Log Cache metadata response: the timestamp range "
          + "is inverted.");
    }
    return new Metadata(count, oldest, newest, expired);
  }

  /**
   * Reads a metadata timestamp that the API spells either as documented camel case or with the
   * protobuf field names used by the current gateway.
   *
   * <p>When both spellings are present they must agree; a conflicting pair is a malformed
   * response instead of a silent choice.
   */
  private static long requireTimestampField(JsonNode entry, String documented, String protobuf)
      throws CloudFoundryException {
    Long documentedValue = optionalLong(entry, documented);
    Long protobufValue = optionalLong(entry, protobuf);
    if (documentedValue != null && protobufValue != null
        && !documentedValue.equals(protobufValue)) {
      throw new CloudFoundryException("Invalid Log Cache metadata response: " + documented
          + " and " + protobuf + " disagree.");
    }
    if (documentedValue != null) {
      return documentedValue;
    }
    if (protobufValue != null) {
      return protobufValue;
    }
    throw new CloudFoundryException("Invalid Log Cache metadata response: missing " + documented
        + ".");
  }

  private List<Envelope> decodeBatch(String body, long start, long end) throws IOException {
    if (body == null || body.isBlank()) {
      return List.of();
    }
    JsonNode root = parseObject(body, "Log Cache read request");
    if (root.isEmpty()) {
      // The empty answer without any envelope batch.
      return List.of();
    }
    JsonNode envelopes = root.get("envelopes");
    if (envelopes == null) {
      throw new CloudFoundryException("Invalid Log Cache read response: the answer holds no "
          + "envelope batch.");
    }
    if (!envelopes.isObject()) {
      throw new CloudFoundryException("Invalid Log Cache read response.");
    }
    if (envelopes.isEmpty()) {
      // The expected empty envelope structure.
      return List.of();
    }
    JsonNode batch = envelopes.get("batch");
    if (batch == null || !batch.isArray()) {
      throw new CloudFoundryException("Invalid Log Cache read response.");
    }
    if (batch.size() > LIMIT) {
      throw new CloudFoundryException("Log Cache returned more envelopes than the requested "
          + "limit.");
    }
    List<Envelope> decoded = new ArrayList<>(batch.size());
    long previous = Long.MIN_VALUE;
    for (JsonNode node : batch) {
      if (!node.isObject()) {
        throw new CloudFoundryException("Invalid Log Cache envelope.");
      }
      Envelope envelope = decodeEnvelope(node);
      if (envelope.timestamp() < start || envelope.timestamp() >= end) {
        throw new CloudFoundryException("Log Cache returned an envelope outside the requested "
            + "time range.");
      }
      if (envelope.timestamp() < previous) {
        throw new CloudFoundryException("Log Cache returned envelopes out of order.");
      }
      previous = envelope.timestamp();
      decoded.add(envelope);
    }
    return List.copyOf(decoded);
  }

  private Envelope decodeEnvelope(JsonNode node) throws IOException {
    long timestamp = requireTimestamp(node.get("timestamp"));
    JsonNode sourceNode = node.get("source_id");
    if (sourceNode == null || !sourceNode.isTextual() || sourceNode.asText().isBlank()) {
      throw new CloudFoundryException("Invalid Log Cache envelope: source_id is missing.");
    }
    String sourceId = sourceNode.asText();
    if (!sourceId.equals(appGuid)) {
      throw new CloudFoundryException("Log Cache returned an envelope for another source.");
    }
    String instanceId = optionalText(node, "instance_id");
    Map<String, String> tags = decodeTags(node.get("tags"));
    JsonNode deprecatedTags = node.get("deprecated_tags");
    if (deprecatedTags != null && deprecatedTags.isNull()) {
      deprecatedTags = null;
    }
    if (deprecatedTags != null) {
      if (!deprecatedTags.isObject()) {
        throw new CloudFoundryException("Invalid Log Cache envelope: deprecated_tags is not an "
            + "object.");
      }
      for (Map.Entry<String, JsonNode> entry : deprecatedTags.properties()) {
        JsonNode value = entry.getValue();
        if (value == null || !value.isObject()) {
          throw new CloudFoundryException("Invalid Log Cache envelope: deprecated_tags values "
              + "must be objects.");
        }
      }
    }
    JsonNode log = node.get("log");
    if (log == null || !log.isObject()) {
      throw new CloudFoundryException("Invalid Log Cache envelope: log payload is missing.");
    }
    JsonNode payload = log.get("payload");
    if (payload == null || !payload.isTextual()) {
      throw new CloudFoundryException("Invalid Log Cache envelope: log payload is missing.");
    }
    return new Envelope(timestamp, sourceId, instanceId, tags, deprecatedTags,
        decodeType(log.get("type")), decodeMessage(payload.asText()));
  }

  private static Map<String, String> decodeTags(JsonNode tags) throws CloudFoundryException {
    if (tags == null || tags.isNull()) {
      return Map.of();
    }
    if (!tags.isObject()) {
      throw new CloudFoundryException("Invalid Log Cache envelope: tags is not an object.");
    }
    Map<String, String> decoded = new LinkedHashMap<>();
    for (Map.Entry<String, JsonNode> entry : tags.properties()) {
      JsonNode value = entry.getValue();
      if (value == null || !value.isTextual()) {
        throw new CloudFoundryException("Invalid Log Cache envelope: tags must map names to "
            + "strings.");
      }
      decoded.put(entry.getKey(), value.asText());
    }
    return decoded;
  }

  private static String decodeType(JsonNode type) throws CloudFoundryException {
    if (type == null || type.isNull()) {
      return "OUT";
    }
    if (type.isTextual()) {
      String value = type.asText();
      if ("OUT".equalsIgnoreCase(value)) {
        return "OUT";
      }
      if ("ERR".equalsIgnoreCase(value)) {
        return "ERR";
      }
    } else if (type.isIntegralNumber() && type.canConvertToInt()) {
      int value = type.asInt();
      if (value == 0) {
        return "OUT";
      }
      if (value == 1) {
        return "ERR";
      }
    }
    throw new CloudFoundryException("Invalid Log Cache envelope: unknown log type.");
  }

  private static String decodeMessage(String payload) throws CloudFoundryException {
    byte[] bytes = decodeBase64(payload);
    try {
      return StandardCharsets.UTF_8.newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException ex) {
      throw new CloudFoundryException("Invalid Log Cache envelope: log payload is not valid "
          + "UTF-8.");
    }
  }

  private static byte[] decodeBase64(String payload) throws CloudFoundryException {
    if (payload.length() % 4 != 0) {
      throw new CloudFoundryException("Invalid Log Cache envelope: log payload is not valid "
          + "Base64.");
    }
    try {
      return Base64.getDecoder().decode(payload);
    } catch (IllegalArgumentException ex) {
      throw new CloudFoundryException("Invalid Log Cache envelope: log payload is not valid "
          + "Base64.");
    }
  }

  private static long requireTimestamp(JsonNode node) throws CloudFoundryException {
    if (node == null || node.isNull()) {
      throw new CloudFoundryException("Invalid Log Cache envelope: timestamp is missing.");
    }
    if (node.isTextual()) {
      return requireDecimal(node.asText(), "timestamp");
    }
    if (node.isIntegralNumber() && node.canConvertToLong()) {
      return node.longValue();
    }
    throw new CloudFoundryException("Invalid Log Cache envelope: timestamp is not an int64.");
  }

  private static long requireLong(JsonNode entry, String name) throws CloudFoundryException {
    Long value = optionalLong(entry, name);
    if (value == null) {
      throw new CloudFoundryException("Invalid Log Cache metadata response: missing " + name
          + ".");
    }
    return value;
  }

  private static Long optionalLong(JsonNode entry, String name) throws CloudFoundryException {
    JsonNode node = entry.get(name);
    if (node == null || node.isNull()) {
      return null;
    }
    if (node.isTextual()) {
      return requireDecimal(node.asText(), name);
    }
    if (node.isIntegralNumber() && node.canConvertToLong()) {
      return node.longValue();
    }
    throw new CloudFoundryException("Invalid Log Cache metadata response: " + name + " is not "
        + "an int64.");
  }

  private static long requireDecimal(String text, String name) throws CloudFoundryException {
    String value = text.strip();
    if (value.isEmpty()) {
      throw new CloudFoundryException("Invalid Log Cache response: " + name + " is empty.");
    }
    int index = value.startsWith("-") ? 1 : 0;
    if (index == value.length()) {
      throw new CloudFoundryException("Invalid Log Cache response: " + name + " is not a number.");
    }
    for (int i = index; i < value.length(); i++) {
      if (!Character.isDigit(value.charAt(i))) {
        throw new CloudFoundryException("Invalid Log Cache response: " + name + " is not a number.");
      }
    }
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException ex) {
      throw new CloudFoundryException("Invalid Log Cache response: " + name + " is out of range.");
    }
  }

  private static String optionalText(JsonNode node, String name) throws CloudFoundryException {
    JsonNode value = node.get(name);
    if (value == null || value.isNull()) {
      return "";
    }
    if (!value.isTextual()) {
      throw new CloudFoundryException("Invalid Log Cache envelope: " + name + " is not a string.");
    }
    return value.asText();
  }

  private static JsonNode parseObject(String body, String operation) throws CloudFoundryException {
    JsonNode json;
    try {
      json = JSON.readTree(body);
    } catch (IOException ex) {
      // The parser message can quote the response, so it is not kept as a cause.
      throw new CloudFoundryException(operation + " returned a non-JSON response.");
    }
    if (json == null || !json.isObject()) {
      throw new CloudFoundryException(operation + " returned an unexpected response.");
    }
    return json;
  }
}
