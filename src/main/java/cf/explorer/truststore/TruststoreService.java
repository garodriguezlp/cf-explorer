package cf.explorer.truststore;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.catalog.CloudFoundryCatalogClient;
import cf.explorer.export.EnvFileWriter;
import cf.explorer.io.ClipboardSupport;
import cf.explorer.keystore.KeystoreEntry;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.naming.InvalidNameException;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Checks Cloud Foundry SSH access, downloads an app container's CA truststore over SSH, verifies
 * its SHA-256 digest against the remote container, writes it locally, and inspects X.509 PEM
 * certificate metadata.
 */
public final class TruststoreService {
  private static final Logger LOG = LoggerFactory.getLogger(TruststoreService.class);
  public static final int MAX_FILE_BYTES = 10 * 1024 * 1024;
  private static final int MAX_REASON_LENGTH = 200;
  private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
  private static final Pattern VALID_REMOTE_PATH = Pattern.compile("(?:/[A-Za-z0-9._+-]+)+");
  private static final Pattern SHA256_HEX = Pattern.compile("^[0-9a-fA-F]{64}$");

  /** Safe domain error whose message never contains secrets, codes, or raw payloads. */
  public static final class SafeTruststoreException extends RuntimeException {
    public SafeTruststoreException(String safeMessage) {
      super(safeMessage);
    }

    public SafeTruststoreException(String safeMessage, Throwable cause) {
      super(safeMessage, cause);
    }
  }

  /** Cloud Foundry API operations required for app SSH access and env inspection. */
  public interface Api {
    CloudFoundryCatalogClient.SshEnabled fetchSshEnabled(String appGuid)
        throws IOException, InterruptedException;

    CloudFoundryCatalogClient.SshInfo fetchSshInfo() throws IOException, InterruptedException;

    String fetchWebProcessGuid(String appGuid) throws IOException, InterruptedException;

    String requestSshCode(String oauthClient) throws IOException, InterruptedException;

    Map<String, String> fetchEnvironmentVariables(String appGuid)
        throws IOException, InterruptedException;

    static Api fromClient(CloudFoundryCatalogClient client) {
      Objects.requireNonNull(client);
      return new Api() {
        @Override
        public CloudFoundryCatalogClient.SshEnabled fetchSshEnabled(String appGuid)
            throws IOException, InterruptedException {
          return client.fetchSshEnabled(appGuid);
        }

        @Override
        public CloudFoundryCatalogClient.SshInfo fetchSshInfo()
            throws IOException, InterruptedException {
          return client.fetchSshInfo();
        }

        @Override
        public String fetchWebProcessGuid(String appGuid)
            throws IOException, InterruptedException {
          return client.fetchWebProcessGuid(appGuid);
        }

        @Override
        public String requestSshCode(String oauthClient)
            throws IOException, InterruptedException {
          return client.requestSshCode(oauthClient);
        }

        @Override
        public Map<String, String> fetchEnvironmentVariables(String appGuid)
            throws IOException, InterruptedException {
          return client.fetchEnvironmentVariables(appGuid);
        }
      };
    }
  }

  /** Connection parameters for a single CF SSH session. {@link #toString()} never exposes the code. */
  public record Target(
      String host,
      int port,
      String username,
      String password,
      String hostKeyFingerprint) {
    public Target {
      Objects.requireNonNull(host);
      Objects.requireNonNull(username);
      Objects.requireNonNull(password);
    }

    @Override
    public String toString() {
      return username + "@" + host + ":" + port;
    }
  }

  /** Result of running a single non-interactive SSH exec command. */
  public record CommandOutput(
      int exitStatus,
      byte[] stdout,
      boolean stdoutTruncated,
      String stderr) {
    public CommandOutput {
      stdout = stdout != null ? stdout.clone() : new byte[0];
      stderr = stderr != null ? stderr : "";
    }

    @Override
    public byte[] stdout() {
      return stdout.clone();
    }
  }

  /** Seam for running SSH commands in production ({@link AppSshClient}) and tests. */
  @FunctionalInterface
  public interface SshExecutor {
    List<CommandOutput> run(Target target, List<String> commands, int maxStdoutBytes)
        throws IOException, InterruptedException;
  }

  /** Verified SSH metadata and optional {@code TRUSTSTORE} env path gathered during preflight. */
  public record Preflight(
      ApplicationCatalog.App app,
      CloudFoundryCatalogClient.SshInfo sshInfo,
      String processGuid,
      String detectedRemotePath) {
    public Preflight(
        ApplicationCatalog.App app,
        CloudFoundryCatalogClient.SshInfo sshInfo,
        String processGuid) {
      this(app, sshInfo, processGuid, null);
    }

    public Preflight {
      Objects.requireNonNull(app);
      Objects.requireNonNull(sshInfo);
      Objects.requireNonNull(processGuid);
    }

    public boolean hasDetectedRemotePath() {
      return detectedRemotePath != null;
    }
  }

  /** Outcome of downloading, verifying, saving, and inspecting a truststore bundle. */
  public record PullResult(
      String appName,
      String remotePath,
      Path savedPath,
      String sha256,
      List<KeystoreEntry> entries,
      boolean inspectionFailed,
      boolean clipboardRequested,
      boolean clipboardCopied) {
    public PullResult {
      Objects.requireNonNull(appName);
      Objects.requireNonNull(remotePath);
      Objects.requireNonNull(savedPath);
      Objects.requireNonNull(sha256);
      entries = List.copyOf(Objects.requireNonNull(entries));
    }

    public boolean inspected() {
      return !inspectionFailed;
    }
  }

  private final Api api;
  private final SshExecutor ssh;
  private final Path outputDir;
  private final boolean copyToClipboard;
  private final ClipboardSupport clipboard;

  public TruststoreService(
      Api api,
      SshExecutor ssh,
      Path outputDir,
      boolean copyToClipboard,
      ClipboardSupport clipboard) {
    this.api = Objects.requireNonNull(api);
    this.ssh = Objects.requireNonNull(ssh);
    this.outputDir = Objects.requireNonNull(outputDir);
    this.copyToClipboard = copyToClipboard;
    this.clipboard = Objects.requireNonNull(clipboard);
  }

  public Path outputDir() {
    return outputDir;
  }

  /**
   * Verifies that {@code app} is running and accepts SSH, discovers the proxy endpoint, looks up
   * the {@code web} process GUID, and fetches the app's environment variables to detect a valid
   * {@code TRUSTSTORE} path.
   */
  public Preflight preflight(ApplicationCatalog.App app) throws IOException, InterruptedException {
    return preflight(app, null);
  }

  /**
   * Same as {@link #preflight(ApplicationCatalog.App)}, reusing {@code knownVars} when the caller
   * has already fetched the app's environment variables.
   */
  public Preflight preflight(ApplicationCatalog.App app, Map<String, String> knownVars)
      throws IOException, InterruptedException {
    Objects.requireNonNull(app);
    LOG.info("Starting SSH preflight for app {} ({}) in {} / {} (state={})",
        app.name(), app.guid(), app.orgName(), app.spaceName(), app.state());
    if (!"STARTED".equalsIgnoreCase(app.state())) {
      LOG.warn("SSH preflight stopped: app {} ({}) is in state {}",
          app.name(), app.guid(), app.state());
      throw new SafeTruststoreException(
          "App '" + app.name() + "' is not running (state: " + app.state()
              + "). Start it with /start, then try again.");
    }
    CloudFoundryCatalogClient.SshEnabled sshEnabled = api.fetchSshEnabled(app.guid());
    if (!sshEnabled.enabled()) {
      String reason = sanitizeReason(sshEnabled.reason());
      LOG.warn("SSH preflight stopped: SSH is disabled for app {} ({}): {}",
          app.name(), app.guid(), reason.isEmpty() ? "<no reason>" : reason);
      throw new SafeTruststoreException(
          reason.isEmpty()
              ? "SSH is disabled for app '" + app.name() + "'."
              : "SSH is disabled for app '" + app.name() + "': " + reason);
    }
    CloudFoundryCatalogClient.SshInfo sshInfo = api.fetchSshInfo();
    String processGuid = api.fetchWebProcessGuid(app.guid());
    Map<String, String> envVars =
        knownVars != null ? knownVars : api.fetchEnvironmentVariables(app.guid());
    String detectedPath = detectRemotePathForApp(envVars, app);
    LOG.info("SSH preflight succeeded for app {} ({}): endpoint={}:{} oauthClient={} "
        + "fingerprintPresent={} process={} detectedTruststorePath={}",
        app.name(), app.guid(), sshInfo.host(), sshInfo.port(), sshInfo.oauthClient(),
        sshInfo.hostKeyFingerprint() != null, processGuid, detectedPath != null);
    return new Preflight(app, sshInfo, processGuid, detectedPath);
  }

  /**
   * Finds the first environment key matching {@code TRUSTSTORE} (case-insensitive, sorted order)
   * and returns its trimmed value when it passes {@link #validateRemotePath(String)}.
   */
  public static Optional<String> detectRemotePath(Map<String, String> vars) {
    if (vars == null || vars.isEmpty()) {
      return Optional.empty();
    }
    Optional<String> key = vars.keySet().stream()
        .filter(k -> "TRUSTSTORE".equalsIgnoreCase(k))
        .sorted()
        .findFirst();
    if (key.isEmpty()) {
      return Optional.empty();
    }
    try {
      return Optional.of(validateRemotePath(vars.get(key.get())));
    } catch (SafeTruststoreException ex) {
      return Optional.empty();
    }
  }

  private static String detectRemotePathForApp(
      Map<String, String> vars, ApplicationCatalog.App app) {
    if (vars == null || vars.isEmpty()) {
      LOG.info("No TRUSTSTORE env variable found for app {} ({}); user will be prompted for a path",
          app.name(), app.guid());
      return null;
    }
    Optional<String> key = vars.keySet().stream()
        .filter(k -> "TRUSTSTORE".equalsIgnoreCase(k))
        .sorted()
        .findFirst();
    if (key.isEmpty()) {
      LOG.info("No TRUSTSTORE env variable found for app {} ({}); user will be prompted for a path",
          app.name(), app.guid());
      return null;
    }
    try {
      String validated = validateRemotePath(vars.get(key.get()));
      LOG.info("Detected remote truststore path '{}' from env variable '{}' for app {} ({})",
          validated, key.get(), app.name(), app.guid());
      return validated;
    } catch (SafeTruststoreException ex) {
      LOG.info("Env variable '{}' for app {} ({}) is blank or not a valid absolute path; "
          + "user will be prompted for a path", key.get(), app.name(), app.guid());
      return null;
    }
  }

  public PullResult pull(Preflight preflight, String remotePath)
      throws IOException, InterruptedException {
    return pull(preflight, remotePath, LocalDateTime.now());
  }

  /**
   * Validates {@code remotePath}, requests a one-time SSH code, runs {@code cat} and
   * {@code sha256sum} on one SSH session, verifies the digest, saves the bundle, and parses X.509
   * certificates.
   */
  public PullResult pull(Preflight preflight, String remotePath, LocalDateTime timestamp)
      throws IOException, InterruptedException {
    Objects.requireNonNull(preflight);
    Objects.requireNonNull(timestamp);

    String validatedPath = validateRemotePath(remotePath);
    ApplicationCatalog.App app = preflight.app();
    LOG.info("Starting truststore pull for app {} ({}): remotePath={} endpoint={}:{}",
        app.name(), app.guid(), validatedPath,
        preflight.sshInfo().host(), preflight.sshInfo().port());
    String code = api.requestSshCode(preflight.sshInfo().oauthClient());
    String sshUser = "cf:" + preflight.processGuid() + "/0";
    Target target = new Target(
        preflight.sshInfo().host(),
        preflight.sshInfo().port(),
        sshUser,
        code,
        preflight.sshInfo().hostKeyFingerprint());

    List<String> commands = List.of(
        "cat '" + validatedPath + "'",
        "sha256sum '" + validatedPath + "'");
    List<CommandOutput> outputs = ssh.run(target, commands, MAX_FILE_BYTES);
    if (outputs.size() < 2) {
      LOG.warn("SSH session returned {} command output(s) instead of 2 for app {} ({})",
          outputs.size(), app.name(), app.guid());
      throw new SafeTruststoreException(
          "SSH session did not complete both read and verification commands. Nothing was saved.");
    }

    CommandOutput catOut = outputs.get(0);
    if (catOut.stdoutTruncated()) {
      LOG.warn("Remote truststore {} exceeded {} byte limit for app {} ({})",
          validatedPath, MAX_FILE_BYTES, app.name(), app.guid());
      throw new SafeTruststoreException(
          "The file " + validatedPath + " is larger than the 10 MB limit.");
    }
    if (catOut.exitStatus() != 0) {
      LOG.warn("Remote cat failed for app {} ({}) path={}: exitStatus={} stderrBytes={}",
          app.name(), app.guid(), validatedPath, catOut.exitStatus(), catOut.stderr().length());
      if (!catOut.stderr().isBlank()) {
        LOG.debug("Remote cat stderr for {} ({}): {}", app.name(), validatedPath,
            catOut.stderr().strip());
      }
      throw new SafeTruststoreException(
          "Could not read " + validatedPath
              + " in the app container. Check that the file exists and is readable.");
    }
    byte[] content = catOut.stdout();
    if (content.length == 0) {
      LOG.warn("Remote truststore {} was empty (0 bytes) for app {} ({})",
          validatedPath, app.name(), app.guid());
      throw new SafeTruststoreException(
          "The file " + validatedPath + " in the app container is empty.");
    }

    CommandOutput shaOut = outputs.get(1);
    String remoteSha = parseSha256Token(shaOut);
    if (remoteSha == null) {
      LOG.warn("Remote sha256sum failed or returned unexpected format for app {} ({}) path={}: "
          + "exitStatus={} stdoutBytes={} stderrBytes={}",
          app.name(), app.guid(), validatedPath, shaOut.exitStatus(),
          shaOut.stdout().length, shaOut.stderr().length());
      LOG.debug("Remote sha256sum raw output for {} ({}): stdout='{}' stderr='{}'",
          app.name(), validatedPath,
          new String(shaOut.stdout(), StandardCharsets.UTF_8).strip(),
          shaOut.stderr().strip());
      throw new SafeTruststoreException(
          "Could not verify the download: sha256sum failed in the app container. Nothing was saved.");
    }

    String localSha = sha256Hex(content);
    if (!MessageDigest.isEqual(
        localSha.getBytes(StandardCharsets.US_ASCII),
        remoteSha.getBytes(StandardCharsets.US_ASCII))) {
      LOG.warn("Truststore SHA-256 mismatch for {} ({}): local={} remote={} bytes={}",
          app.name(), app.guid(), localSha, remoteSha, content.length);
      throw new SafeTruststoreException(
          "Checksum mismatch: downloaded content did not match sha256sum from the app container. "
              + "Nothing was saved; try again.");
    }

    Path savedPath = writeTruststoreFile(app, validatedPath, content, timestamp);
    boolean copied = copyToClipboard && clipboard.copy(savedPath.toAbsolutePath().toString());
    if (copyToClipboard && !copied) {
      LOG.warn("Truststore saved to {}, but copying path to clipboard failed", savedPath);
    }

    try {
      List<KeystoreEntry> entries = parsePemCertificates(content);
      if (entries.isEmpty()) {
        LOG.warn("Truststore downloaded for app {} ({}) at {} ({} B, sha256={}) contained no "
            + "X.509 certificates",
            app.name(), app.guid(), savedPath, content.length, localSha);
        return new PullResult(app.name(), validatedPath, savedPath, localSha,
            List.of(), true, copyToClipboard, copied);
      }
      LOG.info("Downloaded and verified truststore for app {} ({}) from {} to {}: certs={} "
          + "bytes={} sha256={} clipboardCopied={}",
          app.name(), app.guid(), validatedPath, savedPath,
          entries.size(), content.length, localSha, copied);
      return new PullResult(app.name(), validatedPath, savedPath, localSha,
          entries, false, copyToClipboard, copied);
    } catch (Exception ex) {
      LOG.warn("Truststore PEM inspection failed for app {} ({}) at {} ({} B, sha256={})",
          app.name(), app.guid(), savedPath, content.length, localSha, ex);
      return new PullResult(app.name(), validatedPath, savedPath, localSha,
          List.of(), true, copyToClipboard, copied);
    }
  }

  /**
   * Security boundary for remote paths interpolated into single-quoted shell commands. Strips
   * surrounding whitespace and rejects relative paths, shell metacharacters, trailing/double
   * slashes, and {@code .}/{@code ..} segments.
   */
  public static String validateRemotePath(String rawPath) {
    if (rawPath == null || rawPath.strip().isEmpty()) {
      throw new SafeTruststoreException(
          "Enter the absolute path to the truststore inside the app container "
              + "(for example, /etc/ssl/certs/ca-certificates.crt).");
    }
    String path = rawPath.strip();
    if (!VALID_REMOTE_PATH.matcher(path).matches()) {
      throw new SafeTruststoreException(
          "Invalid path: use an absolute path with only letters, digits, '.', '_', '+', '-' "
              + "and '/', and no trailing '/'.");
    }
    for (String segment : path.substring(1).split("/")) {
      if (".".equals(segment) || "..".equals(segment)) {
        throw new SafeTruststoreException(
            "Invalid path: '.' and '..' segments are not allowed.");
      }
    }
    return path;
  }

  private Path writeTruststoreFile(
      ApplicationCatalog.App app, String remotePath, byte[] bytes, LocalDateTime timestamp)
      throws IOException {
    String safeApp = EnvFileWriter.sanitizeFilename(app.name());
    String basename = remotePath.substring(remotePath.lastIndexOf('/') + 1);
    String safeBase = EnvFileWriter.sanitizeFilename(basename);
    Files.createDirectories(outputDir);
    Path target = outputDir.resolve(safeApp + "-" + TIMESTAMP.format(timestamp) + "-" + safeBase);
    Files.write(target, bytes);
    return target;
  }

  private static String parseSha256Token(CommandOutput shaOut) {
    if (shaOut.exitStatus() != 0) {
      return null;
    }
    String text = new String(shaOut.stdout(), StandardCharsets.UTF_8).strip();
    if (text.isEmpty()) {
      return null;
    }
    int space = -1;
    for (int i = 0; i < text.length(); i++) {
      if (Character.isWhitespace(text.charAt(i))) {
        space = i;
        break;
      }
    }
    String token = space >= 0 ? text.substring(0, space) : text;
    return SHA256_HEX.matcher(token).matches() ? token.toLowerCase(Locale.ROOT) : null;
  }

  private static String sha256Hex(byte[] bytes) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
      StringBuilder hex = new StringBuilder(digest.length * 2);
      for (byte b : digest) {
        hex.append(Character.forDigit((b >>> 4) & 0xF, 16));
        hex.append(Character.forDigit(b & 0xF, 16));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }

  private static List<KeystoreEntry> parsePemCertificates(byte[] pemBytes) throws Exception {
    CertificateFactory factory = CertificateFactory.getInstance("X.509");
    Collection<? extends Certificate> certs =
        factory.generateCertificates(new ByteArrayInputStream(pemBytes));
    List<KeystoreEntry> entries = new ArrayList<>(certs.size());
    for (Certificate cert : certs) {
      if (cert instanceof X509Certificate x509) {
        String subject = x509.getSubjectX500Principal().getName();
        String issuer = x509.getIssuerX500Principal().getName();
        entries.add(new KeystoreEntry(
            extractAlias(subject),
            subject,
            issuer,
            x509.getNotBefore().toInstant(),
            x509.getNotAfter().toInstant()));
      }
    }
    entries.sort(Comparator.comparing(KeystoreEntry::alias, String.CASE_INSENSITIVE_ORDER)
        .thenComparing(KeystoreEntry::subject));
    return List.copyOf(entries);
  }

  private static String extractAlias(String subjectDn) {
    try {
      LdapName ldap = new LdapName(subjectDn);
      for (Rdn rdn : ldap.getRdns()) {
        if ("CN".equalsIgnoreCase(rdn.getType()) && rdn.getValue() != null) {
          String cn = rdn.getValue().toString().strip();
          if (!cn.isEmpty()) {
            return cn;
          }
        }
      }
    } catch (InvalidNameException ignored) {
      // Fall back to full subject string
    }
    return subjectDn;
  }

  private static String sanitizeReason(String reason) {
    if (reason == null) {
      return "";
    }
    String cleaned = reason.replaceAll("\\p{Cntrl}", " ").strip();
    return cleaned.length() > MAX_REASON_LENGTH
        ? cleaned.substring(0, MAX_REASON_LENGTH)
        : cleaned;
  }
}
