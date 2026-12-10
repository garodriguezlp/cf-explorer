package cf.explorer.info;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.catalog.CloudFoundryCatalogClient;
import cf.explorer.catalog.CloudFoundryCatalogClient.InstanceInfo;
import cf.explorer.catalog.CloudFoundryCatalogClient.RouteInfo;
import cf.explorer.truststore.TruststoreService;
import cf.explorer.truststore.TruststoreService.CommandOutput;
import cf.explorer.truststore.TruststoreService.SafeTruststoreException;
import cf.explorer.truststore.TruststoreService.SshExecutor;
import cf.explorer.truststore.TruststoreService.Target;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Loads the independent sections of the {@code /info} page: instances and routes over the CF API,
 * and the app's {@code pom.properties} and {@code META-INF/MANIFEST.MF} over SSH instance 0 using only
 * {@code find}, {@code head} and {@code cat}.
 */
public final class AppInfoService {
  private static final Logger LOG = LoggerFactory.getLogger(AppInfoService.class);
  static final int MAX_FILE_BYTES = 64 * 1024;
  private static final int MAX_ARCHIVES = 5;
  private static final int MAX_VALUE_LENGTH = 400;
  private static final int MAX_REASON_LENGTH = 200;

  // Constant commands only: nothing from the user or the container is interpolated into a shell.
  static final String FIND_POM_PROPERTIES =
      "f=$(find /home/vcap/app -maxdepth 8 -type f -name pom.properties "
          + "-path '*/META-INF/maven/*' ! -path '/home/vcap/app/.*' 2>/dev/null | head -n 1); "
          + "if [ -n \"$f\" ]; then echo \"$f\"; cat \"$f\"; fi";
  static final String FIND_MANIFEST =
      "f=/home/vcap/app/META-INF/MANIFEST.MF; "
          + "[ -f \"$f\" ] || f=$(find /home/vcap/app -maxdepth 4 -type f "
          + "-path '*/META-INF/MANIFEST.MF' ! -path '/home/vcap/app/.*' 2>/dev/null | head -n 1); "
          + "if [ -n \"$f\" ]; then echo \"$f\"; cat \"$f\"; fi";
  static final String FIND_ARCHIVES =
      "find /home/vcap/app -maxdepth 2 -type f \\( -name '*.jar' -o -name '*.war' \\) "
          + "2>/dev/null | head -n " + MAX_ARCHIVES;

  /** Cloud Foundry API reads behind the instances and routes sections. */
  public interface Api {
    List<InstanceInfo> fetchInstances(String appGuid) throws IOException, InterruptedException;

    List<RouteInfo> fetchRoutes(String appGuid) throws IOException, InterruptedException;

    static Api fromClient(CloudFoundryCatalogClient client) {
      Objects.requireNonNull(client);
      return new Api() {
        @Override
        public List<InstanceInfo> fetchInstances(String appGuid)
            throws IOException, InterruptedException {
          return client.fetchWebInstances(appGuid);
        }

        @Override
        public List<RouteInfo> fetchRoutes(String appGuid)
            throws IOException, InterruptedException {
          return client.fetchRoutes(appGuid);
        }
      };
    }
  }

  public record Attribute(String name, String value) {}

  /** A file found in the app container; {@code content} is raw apart from control characters. */
  public record BuildFile(String path, String content, boolean truncated) {
    public BuildFile {
      Objects.requireNonNull(path);
      Objects.requireNonNull(content);
    }
  }

  /**
   * Best-effort search result: either file may be absent. {@code archives} lists JAR/WAR files seen
   * at the top of the app directory, which explains why the files cannot be read when packed.
   */
  public record BuildFiles(BuildFile pomProperties, BuildFile manifest, List<String> archives) {
    public BuildFiles {
      archives = List.copyOf(archives);
    }
  }

  private final Api api;
  private final TruststoreService.Api sshApi;
  private final SshExecutor ssh;

  public AppInfoService(Api api, TruststoreService.Api sshApi, SshExecutor ssh) {
    this.api = Objects.requireNonNull(api);
    this.sshApi = Objects.requireNonNull(sshApi);
    this.ssh = Objects.requireNonNull(ssh);
  }

  public List<InstanceInfo> instances(ApplicationCatalog.App app)
      throws IOException, InterruptedException {
    return api.fetchInstances(app.guid());
  }

  public List<RouteInfo> routes(ApplicationCatalog.App app)
      throws IOException, InterruptedException {
    return api.fetchRoutes(app.guid());
  }

  /**
   * Searches the app container of instance 0 for {@code pom.properties} and {@code MANIFEST.MF}
   * over one SSH session.
   */
  public BuildFiles buildFiles(ApplicationCatalog.App app)
      throws IOException, InterruptedException {
    if (!"STARTED".equalsIgnoreCase(app.state())) {
      throw new SafeTruststoreException(
          "App is not running (state: " + app.state() + "); build files are read over SSH.");
    }
    CloudFoundryCatalogClient.SshEnabled enabled = sshApi.fetchSshEnabled(app.guid());
    if (!enabled.enabled()) {
      String reason = sanitizeLine(enabled.reason(), MAX_REASON_LENGTH);
      throw new SafeTruststoreException(
          reason.isEmpty() ? "SSH is disabled for this app." : "SSH is disabled: " + reason);
    }
    CloudFoundryCatalogClient.SshInfo sshInfo = sshApi.fetchSshInfo();
    String processGuid = sshApi.fetchWebProcessGuid(app.guid());
    String code = sshApi.requestSshCode(sshInfo.oauthClient());
    Target target = new Target(sshInfo.host(), sshInfo.port(), "cf:" + processGuid + "/0", code,
        sshInfo.hostKeyFingerprint());

    List<CommandOutput> outputs = ssh.run(target,
        List.of(FIND_POM_PROPERTIES, FIND_MANIFEST, FIND_ARCHIVES), MAX_FILE_BYTES);
    if (outputs.size() < 3) {
      throw new SafeTruststoreException("SSH session did not complete the file search.");
    }
    CommandOutput pom = outputs.get(0);
    CommandOutput manifest = outputs.get(1);
    if (pom.exitStatus() != 0 && manifest.exitStatus() != 0) {
      LOG.warn("Build file search failed (pom={}, manifest={}) for app {}",
          pom.exitStatus(), manifest.exitStatus(), app.guid());
      throw new SafeTruststoreException("Could not search the app container for build files.");
    }
    return interpret(pom, manifest, outputs.get(2));
  }

  static BuildFiles interpret(CommandOutput pom, CommandOutput manifest, CommandOutput archives) {
    List<String> archiveNames = new ArrayList<>();
    if (archives.exitStatus() == 0) {
      for (String line : new String(archives.stdout(), StandardCharsets.UTF_8).split("\n")) {
        String cleaned = sanitizeLine(line, MAX_VALUE_LENGTH);
        if (!cleaned.isEmpty() && archiveNames.size() < MAX_ARCHIVES) {
          archiveNames.add(cleaned);
        }
      }
    }
    return new BuildFiles(file(pom), file(manifest), archiveNames);
  }

  /** The first output line is the path; everything after it is the file, kept as found. */
  private static BuildFile file(CommandOutput output) {
    if (output.exitStatus() != 0) {
      return null;
    }
    String text = new String(output.stdout(), StandardCharsets.UTF_8).replace("\r\n", "\n");
    if (text.isBlank()) {
      return null;
    }
    int newline = text.indexOf('\n');
    String path = sanitizeLine(newline < 0 ? text : text.substring(0, newline), MAX_VALUE_LENGTH);
    String body = newline < 0 ? "" : text.substring(newline + 1);
    return new BuildFile(path, stripControls(body), output.stdoutTruncated());
  }

  /**
   * Parses {@code pom.properties} as {@code key=value} rows, skipping comments. The Maven
   * coordinates {@code groupId}, {@code artifactId} and {@code version} come first.
   */
  public static List<Attribute> parseProperties(String content) {
    List<Attribute> entries = new ArrayList<>();
    for (String line : content.split("\n")) {
      String trimmed = line.strip();
      if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) {
        continue;
      }
      int split = trimmed.indexOf('=');
      if (split <= 0) {
        continue;
      }
      entries.add(new Attribute(trimmed.substring(0, split).strip(),
          unescape(trimmed.substring(split + 1).strip())));
    }
    List<Attribute> ordered = new ArrayList<>();
    for (String key : List.of("groupId", "artifactId", "version")) {
      entries.stream().filter(e -> e.name().equals(key)).findFirst().ifPresent(ordered::add);
    }
    entries.stream().filter(e -> !ordered.contains(e)).forEach(ordered::add);
    return ordered;
  }

  /** Parses the main section of a manifest, joining continuation lines that start with a space. */
  public static List<Attribute> parseManifest(String content) {
    List<String> logical = new ArrayList<>();
    for (String line : content.split("\n", -1)) {
      if (line.isEmpty()) {
        if (!logical.isEmpty()) {
          break;
        }
        continue;
      }
      if (line.charAt(0) == ' ' && !logical.isEmpty()) {
        int last = logical.size() - 1;
        logical.set(last, logical.get(last) + line.substring(1));
      } else {
        logical.add(line);
      }
    }
    List<Attribute> attributes = new ArrayList<>();
    for (String entry : logical) {
      int colon = entry.indexOf(": ");
      if (colon > 0) {
        attributes.add(new Attribute(entry.substring(0, colon), entry.substring(colon + 2)));
      }
    }
    return attributes;
  }

  private static String unescape(String value) {
    return value.replaceAll("\\\\(.)", "$1");
  }

  /** Keeps newlines, turns tabs into spaces, and drops other control characters (terminal safety). */
  private static String stripControls(String text) {
    return text.replace("\t", "    ").replaceAll("[\\p{Cntrl}&&[^\\n]]", "");
  }

  private static String sanitizeLine(String value, int maxLength) {
    if (value == null) {
      return "";
    }
    String cleaned = value.replaceAll("\\p{Cntrl}", " ").strip();
    return cleaned.length() > maxLength ? cleaned.substring(0, maxLength) : cleaned;
  }
}
