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
 * and the app's {@code META-INF/MANIFEST.MF} over SSH instance 0 using only {@code find},
 * {@code head} and {@code cat}.
 */
public final class AppInfoService {
  private static final Logger LOG = LoggerFactory.getLogger(AppInfoService.class);
  static final int MAX_MANIFEST_BYTES = 64 * 1024;
  private static final int MAX_ATTRIBUTES = 60;
  private static final int MAX_ARCHIVES = 5;
  private static final int MAX_VALUE_LENGTH = 400;
  private static final int MAX_REASON_LENGTH = 200;

  // Constant commands only: nothing from the user or the container is interpolated into a shell.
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

  /** Where the manifest stands: readable, only inside an archive, or absent. */
  public enum Status { FOUND, ARCHIVE_ONLY, NOT_FOUND }

  public record Attribute(String name, String value) {}

  /**
   * Outcome of the manifest search. {@code path} is set for {@link Status#FOUND}; {@code archives}
   * lists JAR/WAR files seen at the top of the app directory.
   */
  public record Manifest(Status status, String path, List<Attribute> attributes,
      List<String> archives, boolean truncated) {
    public Manifest {
      Objects.requireNonNull(status);
      attributes = List.copyOf(attributes);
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

  /** Searches the app container of instance 0 for the manifest over one SSH session. */
  public Manifest manifest(ApplicationCatalog.App app) throws IOException, InterruptedException {
    if (!"STARTED".equalsIgnoreCase(app.state())) {
      throw new SafeTruststoreException(
          "App is not running (state: " + app.state() + "); the manifest is read over SSH.");
    }
    CloudFoundryCatalogClient.SshEnabled enabled = sshApi.fetchSshEnabled(app.guid());
    if (!enabled.enabled()) {
      String reason = sanitize(enabled.reason(), MAX_REASON_LENGTH);
      throw new SafeTruststoreException(
          reason.isEmpty() ? "SSH is disabled for this app." : "SSH is disabled: " + reason);
    }
    CloudFoundryCatalogClient.SshInfo sshInfo = sshApi.fetchSshInfo();
    String processGuid = sshApi.fetchWebProcessGuid(app.guid());
    String code = sshApi.requestSshCode(sshInfo.oauthClient());
    Target target = new Target(sshInfo.host(), sshInfo.port(), "cf:" + processGuid + "/0", code,
        sshInfo.hostKeyFingerprint());

    List<CommandOutput> outputs =
        ssh.run(target, List.of(FIND_MANIFEST, FIND_ARCHIVES), MAX_MANIFEST_BYTES);
    if (outputs.size() < 2) {
      throw new SafeTruststoreException("SSH session did not complete the manifest search.");
    }
    CommandOutput found = outputs.get(0);
    if (found.exitStatus() != 0) {
      LOG.warn("Manifest search exited with status {} for app {}", found.exitStatus(), app.guid());
      throw new SafeTruststoreException("Could not search the app container for the manifest.");
    }
    return interpret(found, outputs.get(1));
  }

  static Manifest interpret(CommandOutput found, CommandOutput archivesOut) {
    String text = new String(found.stdout(), StandardCharsets.UTF_8).replace("\r\n", "\n");
    if (!text.isBlank()) {
      int newline = text.indexOf('\n');
      String path = sanitize(newline < 0 ? text : text.substring(0, newline), MAX_VALUE_LENGTH);
      String body = newline < 0 ? "" : text.substring(newline + 1);
      return new Manifest(Status.FOUND, path, parseAttributes(body), List.of(),
          found.stdoutTruncated());
    }
    List<String> archives = new ArrayList<>();
    if (archivesOut.exitStatus() == 0) {
      for (String line : new String(archivesOut.stdout(), StandardCharsets.UTF_8).split("\n")) {
        String cleaned = sanitize(line, MAX_VALUE_LENGTH);
        if (!cleaned.isEmpty() && archives.size() < MAX_ARCHIVES) {
          archives.add(cleaned);
        }
      }
    }
    return new Manifest(archives.isEmpty() ? Status.NOT_FOUND : Status.ARCHIVE_ONLY, null,
        List.of(), archives, false);
  }

  /** Parses the main section of a manifest, joining continuation lines that start with a space. */
  static List<Attribute> parseAttributes(String body) {
    List<String> logical = new ArrayList<>();
    for (String line : body.split("\n", -1)) {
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
      if (colon <= 0 || attributes.size() >= MAX_ATTRIBUTES) {
        continue;
      }
      attributes.add(new Attribute(sanitize(entry.substring(0, colon), MAX_VALUE_LENGTH),
          sanitize(entry.substring(colon + 2), MAX_VALUE_LENGTH)));
    }
    return attributes;
  }

  private static String sanitize(String value, int maxLength) {
    if (value == null) {
      return "";
    }
    String cleaned = value.replaceAll("\\p{Cntrl}", " ").strip();
    return cleaned.length() > maxLength ? cleaned.substring(0, maxLength) : cleaned;
  }
}
