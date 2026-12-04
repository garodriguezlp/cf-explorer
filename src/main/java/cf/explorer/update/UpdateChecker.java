package cf.explorer.update;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Looks up the latest published GitHub release and reports it when newer than this build. */
public final class UpdateChecker {
  public static final String LATEST_RELEASE_URL =
      "https://api.github.com/repos/garodriguezlp/cf-explorer/releases/latest";
  private static final String RELEASES_PAGE =
      "https://github.com/garodriguezlp/cf-explorer/releases/latest";
  private static final Pattern VERSION = Pattern.compile("^v?(\\d+)\\.(\\d+)\\.(\\d+)$");
  private static final ObjectMapper JSON = new ObjectMapper();

  /** A release newer than the running build. */
  public record Release(String version, String url) {}

  private final String currentVersion;
  private final URI endpoint;

  public UpdateChecker(String currentVersion) {
    this(currentVersion, URI.create(LATEST_RELEASE_URL));
  }

  public UpdateChecker(String currentVersion, URI endpoint) {
    this.currentVersion = Objects.requireNonNull(currentVersion);
    this.endpoint = Objects.requireNonNull(endpoint);
  }

  /**
   * Returns the newer release, or empty when this build is current, is a development build, or the
   * lookup fails for any reason. Blocking: call from the worker executor. Never throws.
   */
  public Optional<Release> check() {
    int[] current = parse(currentVersion);
    if (current == null) {
      return Optional.empty();
    }
    try {
      // Built lazily: client/TLS initialisation is costly and must stay off the startup path.
      HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
          .followRedirects(HttpClient.Redirect.NORMAL).build();
      HttpRequest request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(5))
          .header("Accept", "application/vnd.github+json")
          .header("User-Agent", "cf-explorer/" + currentVersion).GET().build();
      HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
      if (response.statusCode() != 200) {
        return Optional.empty();
      }
      JsonNode body = JSON.readTree(response.body());
      String tag = body.path("tag_name").asText("");
      int[] latest = parse(tag);
      if (latest == null || compare(latest, current) <= 0) {
        return Optional.empty();
      }
      return Optional.of(new Release(tag.startsWith("v") ? tag.substring(1) : tag, RELEASES_PAGE));
    } catch (InterruptedException ex) {
      Thread.currentThread().interrupt();
      return Optional.empty();
    } catch (IOException | RuntimeException ex) {
      return Optional.empty();
    }
  }

  /** Parses a plain release version such as {@code v1.2.3}; snapshots and others yield null. */
  static int[] parse(String version) {
    Matcher matcher = VERSION.matcher(version == null ? "" : version.trim());
    if (!matcher.matches()) {
      return null;
    }
    return new int[] {Integer.parseInt(matcher.group(1)), Integer.parseInt(matcher.group(2)),
        Integer.parseInt(matcher.group(3))};
  }

  static int compare(int[] a, int[] b) {
    for (int i = 0; i < 3; i++) {
      if (a[i] != b[i]) {
        return Integer.compare(a[i], b[i]);
      }
    }
    return 0;
  }
}
