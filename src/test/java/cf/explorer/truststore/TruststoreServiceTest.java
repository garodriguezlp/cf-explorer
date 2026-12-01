package cf.explorer.truststore;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.catalog.CloudFoundryCatalogClient;
import cf.explorer.io.LogSetup;
import cf.explorer.truststore.TruststoreService.CommandOutput;
import cf.explorer.truststore.TruststoreService.Preflight;
import cf.explorer.truststore.TruststoreService.PullResult;
import cf.explorer.truststore.TruststoreService.SafeTruststoreException;
import cf.explorer.truststore.TruststoreService.SshExecutor;
import cf.explorer.truststore.TruststoreService.Target;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TruststoreServiceTest {
  private static final ApplicationCatalog.App STARTED_APP = new ApplicationCatalog.App(
      "app-1", "billing api/v1", "STARTED", "space-1", "production", "org-1", "finance",
      "2024-01-01", "2024-01-02");
  private static final ApplicationCatalog.App STOPPED_APP = new ApplicationCatalog.App(
      "app-2", "worker-app", "STOPPED", "space-1", "production", "org-1", "finance",
      "2024-01-01", "2024-01-02");
  private static final String DEFAULT_PATH = "/etc/ssl/certs/ca-certificates.crt";

  private static byte[] jdkCacertsPem;
  private static String jdkCacertsSha256;

  @TempDir Path temp;

  @BeforeAll
  static void loadJdkBundle() throws Exception {
    Path cacerts = Path.of(System.getProperty("java.home"), "lib", "security", "cacerts");
    KeyStore ks = KeyStore.getInstance(KeyStore.getDefaultType());
    try (InputStream in = Files.newInputStream(cacerts)) {
      ks.load(in, "changeit".toCharArray());
    }
    StringBuilder pem = new StringBuilder();
    Base64.Encoder mime = Base64.getMimeEncoder(64, new byte[] {'\n'});
    for (String alias : Collections.list(ks.aliases())) {
      Certificate cert = ks.getCertificate(alias);
      if (cert instanceof X509Certificate x509) {
        pem.append("-----BEGIN CERTIFICATE-----\n")
            .append(mime.encodeToString(x509.getEncoded()))
            .append("\n-----END CERTIFICATE-----\n");
      }
    }
    jdkCacertsPem = pem.toString().getBytes(StandardCharsets.UTF_8);
    jdkCacertsSha256 = sha256Hex(jdkCacertsPem);
  }

  @Test
  void happyPathDownloadsVerifiesSavesCopiesAndParsesPemCertificatesOverRealSsh() throws Exception {
    try (FakeContainerSshServer ssh = FakeContainerSshServer.start(
        "cf:proc-web-1/0", "one-time-code-42", Map.of(DEFAULT_PATH, jdkCacertsPem))) {
      AtomicReference<String> copied = new AtomicReference<>();
      TruststoreService service = new TruststoreService(
          stubApi(true, null, ssh.sshInfo("ssh-proxy", ssh.fingerprint()), "proc-web-1",
              "one-time-code-42", Map.of("TRUSTSTORE", DEFAULT_PATH)),
          new AppSshClient(false),
          temp.resolve("jks"),
          true,
          text -> {
            copied.set(text);
            return true;
          });

      Preflight preflight = service.preflight(STARTED_APP);
      assertEquals(DEFAULT_PATH, preflight.detectedRemotePath());
      LocalDateTime ts = LocalDateTime.of(2026, 6, 1, 14, 30, 45);
      PullResult result = service.pull(preflight, DEFAULT_PATH, ts);

      assertEquals("billing api/v1", result.appName());
      assertEquals(DEFAULT_PATH, result.remotePath());
      assertEquals(
          temp.resolve("jks").resolve("billing-api-v1-20260601-143045-ca-certificates.crt"),
          result.savedPath());
      assertArrayEquals(jdkCacertsPem, Files.readAllBytes(result.savedPath()));
      assertEquals(jdkCacertsSha256, result.sha256());
      assertTrue(result.inspected());
      assertFalse(result.entries().isEmpty());
      assertTrue(result.clipboardRequested());
      assertTrue(result.clipboardCopied());
      assertEquals(result.savedPath().toAbsolutePath().toString(), copied.get());
      assertEquals(1, ssh.authCount());
      assertEquals(List.of("cat '" + DEFAULT_PATH + "'", "sha256sum '" + DEFAULT_PATH + "'"),
          ssh.executedCommands());
    }
  }

  @Test
  void rejectsHostKeyMismatch() throws Exception {
    KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
    gen.initialize(2048);
    String wrongFp = HostKeyFingerprint.sha256Base64(gen.generateKeyPair().getPublic());

    try (FakeContainerSshServer ssh = FakeContainerSshServer.start(
        "cf:proc-1/0", "code-1", Map.of(DEFAULT_PATH, jdkCacertsPem))) {
      TruststoreService service = new TruststoreService(
          stubApi(true, null, ssh.sshInfo("ssh-proxy", wrongFp), "proc-1", "code-1"),
          new AppSshClient(false),
          temp.resolve("jks"),
          false,
          text -> true);

      Preflight preflight = service.preflight(STARTED_APP);
      SafeTruststoreException ex = assertThrows(SafeTruststoreException.class,
          () -> service.pull(preflight, DEFAULT_PATH));
      assertTrue(ex.getMessage().contains("does not match the fingerprint"), ex.getMessage());
      assertFalse(Files.exists(temp.resolve("jks")));
    }
  }

  @Test
  void unpublishedFingerprintIsRefusedByDefaultAndAllowedWithSkipSslValidation() throws Exception {
    try (FakeContainerSshServer ssh = FakeContainerSshServer.start(
        "cf:proc-1/0", "code-1", Map.of(DEFAULT_PATH, jdkCacertsPem))) {
      TruststoreService strict = new TruststoreService(
          stubApi(true, null, ssh.sshInfo("ssh-proxy", null), "proc-1", "code-1"),
          new AppSshClient(false),
          temp.resolve("jks-strict"),
          false,
          text -> true);
      Preflight strictPre = strict.preflight(STARTED_APP);
      SafeTruststoreException ex = assertThrows(SafeTruststoreException.class,
          () -> strict.pull(strictPre, DEFAULT_PATH));
      assertTrue(ex.getMessage().contains("--skip-ssl-validation"), ex.getMessage());

      TruststoreService relaxed = new TruststoreService(
          stubApi(true, null, ssh.sshInfo("ssh-proxy", null), "proc-1", "code-1"),
          new AppSshClient(true),
          temp.resolve("jks-relaxed"),
          false,
          text -> true);
      Preflight relaxedPre = relaxed.preflight(STARTED_APP);
      PullResult pulled = relaxed.pull(relaxedPre, DEFAULT_PATH);
      assertTrue(Files.exists(pulled.savedPath()));
      assertTrue(pulled.inspected());
    }
  }

  @Test
  void refusesSaveOnChecksumMismatchMissingFileRejectedCodeAndUnreachablePort() throws Exception {
    // 1. Checksum mismatch
    try (FakeContainerSshServer ssh = FakeContainerSshServer.start(
        "cf:proc-1/0", "code-1", Map.of(DEFAULT_PATH, jdkCacertsPem), "0".repeat(64))) {
      TruststoreService service = new TruststoreService(
          stubApi(true, null, ssh.sshInfo("ssh-proxy", ssh.fingerprint()), "proc-1", "code-1"),
          new AppSshClient(false),
          temp.resolve("jks-bad-sha"),
          false,
          text -> true);
      SafeTruststoreException ex = assertThrows(SafeTruststoreException.class,
          () -> service.pull(service.preflight(STARTED_APP), DEFAULT_PATH));
      assertTrue(ex.getMessage().contains("Checksum mismatch"), ex.getMessage());
      assertFalse(Files.exists(temp.resolve("jks-bad-sha")));
    }

    // 2. Missing file
    try (FakeContainerSshServer ssh = FakeContainerSshServer.start(
        "cf:proc-1/0", "code-1", Map.of())) {
      TruststoreService service = new TruststoreService(
          stubApi(true, null, ssh.sshInfo("ssh-proxy", ssh.fingerprint()), "proc-1", "code-1"),
          new AppSshClient(false),
          temp.resolve("jks-missing"),
          false,
          text -> true);
      SafeTruststoreException ex = assertThrows(SafeTruststoreException.class,
          () -> service.pull(service.preflight(STARTED_APP), "/etc/ssl/missing.crt"));
      assertTrue(ex.getMessage().contains("Could not read /etc/ssl/missing.crt"), ex.getMessage());
      assertFalse(Files.exists(temp.resolve("jks-missing")));
    }

    // 3. Rejected one-time code
    try (FakeContainerSshServer ssh = FakeContainerSshServer.start(
        "cf:proc-1/0", "expected-code", Map.of(DEFAULT_PATH, jdkCacertsPem))) {
      TruststoreService service = new TruststoreService(
          stubApi(true, null, ssh.sshInfo("ssh-proxy", ssh.fingerprint()), "proc-1", "wrong-code"),
          new AppSshClient(false),
          temp.resolve("jks-auth"),
          false,
          text -> true);
      SafeTruststoreException ex = assertThrows(SafeTruststoreException.class,
          () -> service.pull(service.preflight(STARTED_APP), DEFAULT_PATH));
      assertTrue(ex.getMessage().contains("SSH authentication failed"), ex.getMessage());
      assertFalse(ex.getMessage().contains("wrong-code"));
    }

    // 4. Unreachable port
    int unusedPort;
    try (ServerSocket ss = new ServerSocket(0)) {
      unusedPort = ss.getLocalPort();
    }
    CloudFoundryCatalogClient.SshInfo deadInfo =
        new CloudFoundryCatalogClient.SshInfo("127.0.0.1", unusedPort, "fp", "ssh-proxy");
    TruststoreService deadService = new TruststoreService(
        stubApi(true, null, deadInfo, "proc-1", "code-1"),
        new AppSshClient(false),
        temp.resolve("jks-dead"),
        false,
        text -> true);
    SafeTruststoreException connEx = assertThrows(SafeTruststoreException.class,
        () -> deadService.pull(deadService.preflight(STARTED_APP), DEFAULT_PATH));
    assertTrue(connEx.getMessage().contains("Could not connect to the SSH endpoint 127.0.0.1:"
        + unusedPort), connEx.getMessage());
  }

  @Test
  void preflightChecksAppStateAndSshEnabledWithoutUnnecessaryApiCalls() throws Exception {
    AtomicBoolean apiCalled = new AtomicBoolean();
    TruststoreService.Api failingApi = new TruststoreService.Api() {
      @Override
      public CloudFoundryCatalogClient.SshEnabled fetchSshEnabled(String appGuid) {
        apiCalled.set(true);
        throw new AssertionError("Should not call API for stopped app");
      }

      @Override
      public CloudFoundryCatalogClient.SshInfo fetchSshInfo() {
        throw new AssertionError();
      }

      @Override
      public String fetchWebProcessGuid(String appGuid) {
        throw new AssertionError();
      }

      @Override
      public String requestSshCode(String oauthClient) {
        throw new AssertionError();
      }

      @Override
      public Map<String, String> fetchEnvironmentVariables(String appGuid) {
        throw new AssertionError();
      }
    };
    TruststoreService stoppedSvc = new TruststoreService(
        failingApi, (t, c, m) -> List.of(), temp, false, s -> true);
    SafeTruststoreException stoppedEx = assertThrows(SafeTruststoreException.class,
        () -> stoppedSvc.preflight(STOPPED_APP));
    assertFalse(apiCalled.get());
    assertTrue(stoppedEx.getMessage().contains("not running"), stoppedEx.getMessage());

    String dirtyReason = "Disabled\nat\tthe space level " + "x".repeat(250);
    TruststoreService disabledSvc = new TruststoreService(
        stubApi(false, dirtyReason, null, null, null),
        (t, c, m) -> List.of(), temp, false, s -> true);
    SafeTruststoreException disabledEx = assertThrows(SafeTruststoreException.class,
        () -> disabledSvc.preflight(STARTED_APP));
    assertTrue(disabledEx.getMessage().startsWith("SSH is disabled for app 'billing api/v1': Disabled at the space level"));
    assertFalse(disabledEx.getMessage().contains("\n"));
    assertTrue(disabledEx.getMessage().length() <= "SSH is disabled for app 'billing api/v1': ".length() + 200);

    TruststoreService disabledNoReason = new TruststoreService(
        stubApi(false, null, null, null, null),
        (t, c, m) -> List.of(), temp, false, s -> true);
    SafeTruststoreException noReasonEx = assertThrows(SafeTruststoreException.class,
        () -> disabledNoReason.preflight(STARTED_APP));
    assertEquals("SSH is disabled for app 'billing api/v1'.", noReasonEx.getMessage());

    // Preflight detects valid TRUSTSTORE env var, returns null when absent or invalid
    CloudFoundryCatalogClient.SshInfo info =
        new CloudFoundryCatalogClient.SshInfo("ssh.example", 2222, "fp", "ssh-proxy");
    TruststoreService withEnv = new TruststoreService(
        stubApi(true, null, info, "proc-1", "code", Map.of("truststore", "/custom/ca.pem")),
        (t, c, m) -> List.of(), temp, false, s -> true);
    assertEquals("/custom/ca.pem", withEnv.preflight(STARTED_APP).detectedRemotePath());

    TruststoreService withoutEnv = new TruststoreService(
        stubApi(true, null, info, "proc-1", "code", Map.of("APP_ENV", "prod")),
        (t, c, m) -> List.of(), temp, false, s -> true);
    assertFalse(withoutEnv.preflight(STARTED_APP).hasDetectedRemotePath());

    TruststoreService invalidEnv = new TruststoreService(
        stubApi(true, null, info, "proc-1", "code", Map.of("TRUSTSTORE", "not-a-path;bad")),
        (t, c, m) -> List.of(), temp, false, s -> true);
    assertFalse(invalidEnv.preflight(STARTED_APP).hasDetectedRemotePath());
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "",
      "   ",
      "etc/ssl/certs/ca.crt",
      "/etc/ssl/certs/",
      "/etc//ssl/ca.crt",
      "/etc/./ca.crt",
      "/etc/../etc/passwd",
      "/.",
      "/..",
      "/etc/ca.crt;rm -rf /",
      "/etc/ca.crt' || true",
      "/etc/ca.crt$(id)",
      "/etc/ca.crt`id`",
      "/etc/my certs/ca.crt",
      "/etc/ca.crt\nwhoami"
  })
  void validateRemotePathRejectsInjectionAndInvalidPaths(String badPath) {
    assertThrows(SafeTruststoreException.class, () -> TruststoreService.validateRemotePath(badPath));
  }

  @Test
  void validateRemotePathAcceptsCleanAbsolutePathsAndStripsWhitespace() {
    assertEquals("/etc/ssl/certs/ca-certificates.crt",
        TruststoreService.validateRemotePath("  /etc/ssl/certs/ca-certificates.crt  "));
    assertEquals("/var/vcap/jobs/a_b+c.1-2/bundle.pem",
        TruststoreService.validateRemotePath("/var/vcap/jobs/a_b+c.1-2/bundle.pem"));
  }

  @Test
  void handlesUnparsableFileOversizeEmptyAndFailedSha256sum() throws Exception {
    CloudFoundryCatalogClient.SshInfo info =
        new CloudFoundryCatalogClient.SshInfo("ssh.example", 2222, "fp", "ssh-proxy");
    TruststoreService.Api api = stubApi(true, null, info, "proc-1", "secret-code");
    Preflight preflight = new Preflight(STARTED_APP, info, "proc-1");

    // Unparsable PEM: file is saved, inspectionFailed = true
    byte[] garbage = "not a pem certificate".getBytes(StandardCharsets.UTF_8);
    String garbageSha = sha256Hex(garbage);
    SshExecutor garbageSsh = (t, cmds, max) -> List.of(
        new CommandOutput(0, garbage, false, ""),
        new CommandOutput(0, (garbageSha + "  " + DEFAULT_PATH + "\n").getBytes(StandardCharsets.UTF_8),
            false, ""));
    TruststoreService unparsableSvc = new TruststoreService(
        api, garbageSsh, temp.resolve("jks-unparsable"), false, s -> true);
    PullResult unparsableResult = unparsableSvc.pull(preflight, DEFAULT_PATH);
    assertTrue(Files.exists(unparsableResult.savedPath()));
    assertTrue(unparsableResult.inspectionFailed());
    assertTrue(unparsableResult.entries().isEmpty());

    // Oversize (truncated)
    SshExecutor oversizeSsh = (t, cmds, max) -> List.of(
        new CommandOutput(0, new byte[] {1, 2, 3}, true, ""),
        new CommandOutput(0, (garbageSha + "\n").getBytes(StandardCharsets.UTF_8), false, ""));
    TruststoreService oversizeSvc = new TruststoreService(
        api, oversizeSsh, temp.resolve("jks-oversize"), false, s -> true);
    SafeTruststoreException oversizeEx = assertThrows(SafeTruststoreException.class,
        () -> oversizeSvc.pull(preflight, DEFAULT_PATH));
    assertTrue(oversizeEx.getMessage().contains("10 MB limit"), oversizeEx.getMessage());
    assertFalse(Files.exists(temp.resolve("jks-oversize")));

    // Empty file
    SshExecutor emptySsh = (t, cmds, max) -> List.of(
        new CommandOutput(0, new byte[0], false, ""),
        new CommandOutput(0, (sha256Hex(new byte[0]) + "\n").getBytes(StandardCharsets.UTF_8),
            false, ""));
    TruststoreService emptySvc = new TruststoreService(
        api, emptySsh, temp.resolve("jks-empty"), false, s -> true);
    SafeTruststoreException emptyEx = assertThrows(SafeTruststoreException.class,
        () -> emptySvc.pull(preflight, DEFAULT_PATH));
    assertTrue(emptyEx.getMessage().contains("is empty"), emptyEx.getMessage());

    // Failed sha256sum
    SshExecutor badShaExec = (t, cmds, max) -> List.of(
        new CommandOutput(0, garbage, false, ""),
        new CommandOutput(127, new byte[0], false, "sha256sum: not found"));
    TruststoreService badShaSvc = new TruststoreService(
        api, badShaExec, temp.resolve("jks-nosh"), false, s -> true);
    SafeTruststoreException badShaEx = assertThrows(SafeTruststoreException.class,
        () -> badShaSvc.pull(preflight, DEFAULT_PATH));
    assertTrue(badShaEx.getMessage().contains("sha256sum failed"), badShaEx.getMessage());
    assertFalse(Files.exists(temp.resolve("jks-nosh")));

    // Target.toString() never leaks password
    Target target = new Target("ssh.example", 2222, "cf:proc-1/0", "super-secret-code", "fp");
    assertEquals("cf:proc-1/0@ssh.example:2222", target.toString());
    assertFalse(target.toString().contains("super-secret-code"));
  }

  @Test
  void logsRichSshDiagnosticsWithoutLeakingOneTimeCodeOrStderrUnlessDebugEnabled()
      throws Exception {
    String secretCode = "one-time-secret-ssh-code-999";
    try (FakeContainerSshServer ssh = FakeContainerSshServer.start(
        "cf:proc-log-1/0", secretCode, Map.of(DEFAULT_PATH, jdkCacertsPem))) {
      // 1. Default (--no-debug) logs: rich structured diagnostics, no code or raw stderr
      Path normalLogDir = temp.resolve("normal-ssh-logs");
      LogSetup.toFile(normalLogDir, false);
      try {
        TruststoreService service = new TruststoreService(
            stubApi(true, null, ssh.sshInfo("ssh-proxy", ssh.fingerprint()), "proc-log-1",
                secretCode),
            new AppSshClient(false),
            temp.resolve("jks-log-1"),
            false,
            s -> true);
        Preflight preflight = service.preflight(STARTED_APP);
        service.pull(preflight, DEFAULT_PATH);
        // Also trigger a missing-file failure to check stderr redaction in non-debug
        assertThrows(SafeTruststoreException.class,
            () -> service.pull(preflight, "/etc/ssl/missing-secret-hint.crt"));
      } finally {
        LogSetup.close();
      }

      String normalLog = Files.readString(normalLogDir.resolve(LogSetup.LOG_FILE));
      assertTrue(normalLog.contains("SSH preflight succeeded"), normalLog);
      assertTrue(normalLog.contains("SSH connected to cf:proc-log-1/0@127.0.0.1:"), normalLog);
      assertTrue(normalLog.contains("SSH host key verified"), normalLog);
      assertTrue(normalLog.contains("SSH authentication succeeded"), normalLog);
      assertTrue(normalLog.contains("SSH exec completed"), normalLog);
      assertTrue(normalLog.contains("exitStatus=0"), normalLog);
      assertTrue(normalLog.contains("SSH session closed; stopping SSH client"), normalLog);
      assertTrue(normalLog.contains("SSH client stopped in"), normalLog);
      assertTrue(normalLog.contains("Remote cat failed"), normalLog);
      assertFalse(normalLog.contains(secretCode), "SSH one-time code must never be logged");
      assertFalse(normalLog.contains("No such file"), "Raw container stderr should be debug-only");

      // 2. Debug (--debug) logs include raw stderr for troubleshooting
      Path debugLogDir = temp.resolve("debug-ssh-logs");
      LogSetup.toFile(debugLogDir, true);
      try {
        TruststoreService service = new TruststoreService(
            stubApi(true, null, ssh.sshInfo("ssh-proxy", ssh.fingerprint()), "proc-log-1",
                secretCode),
            new AppSshClient(false),
            temp.resolve("jks-log-2"),
            false,
            s -> true);
        Preflight preflight = service.preflight(STARTED_APP);
        assertThrows(SafeTruststoreException.class,
            () -> service.pull(preflight, "/etc/ssl/missing-debug.crt"));
      } finally {
        LogSetup.close();
      }

      String debugLog = Files.readString(debugLogDir.resolve(LogSetup.LOG_FILE));
      assertTrue(debugLog.contains("No such file"), debugLog);
      assertFalse(debugLog.contains(secretCode), "SSH password must never be logged by AppSshClient");
    }
  }

  private static TruststoreService.Api stubApi(
      boolean sshEnabled,
      String disabledReason,
      CloudFoundryCatalogClient.SshInfo sshInfo,
      String processGuid,
      String sshCode) {
    return stubApi(sshEnabled, disabledReason, sshInfo, processGuid, sshCode, Map.of());
  }

  private static TruststoreService.Api stubApi(
      boolean sshEnabled,
      String disabledReason,
      CloudFoundryCatalogClient.SshInfo sshInfo,
      String processGuid,
      String sshCode,
      Map<String, String> envVars) {
    return new TruststoreService.Api() {
      @Override
      public CloudFoundryCatalogClient.SshEnabled fetchSshEnabled(String appGuid) {
        return new CloudFoundryCatalogClient.SshEnabled(sshEnabled, disabledReason);
      }

      @Override
      public CloudFoundryCatalogClient.SshInfo fetchSshInfo() {
        return sshInfo;
      }

      @Override
      public String fetchWebProcessGuid(String appGuid) {
        return processGuid;
      }

      @Override
      public String requestSshCode(String oauthClient) {
        return sshCode;
      }

      @Override
      public Map<String, String> fetchEnvironmentVariables(String appGuid) {
        return envVars;
      }
    };
  }

  private static String sha256Hex(byte[] data) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
      StringBuilder sb = new StringBuilder(digest.length * 2);
      for (byte b : digest) {
        sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
        sb.append(Character.forDigit(b & 0xF, 16));
      }
      return sb.toString();
    } catch (Exception ex) {
      throw new IllegalStateException(ex);
    }
  }

  private static final class FakeContainerSshServer implements AutoCloseable {
    private final SshServer server;
    private final String fingerprint;
    private final AtomicInteger authCount = new AtomicInteger();
    private final List<String> commands = Collections.synchronizedList(new java.util.ArrayList<>());

    private FakeContainerSshServer(SshServer server, String fingerprint) {
      this.server = server;
      this.fingerprint = fingerprint;
    }

    static FakeContainerSshServer start(
        String expectedUser, String expectedCode, Map<String, byte[]> files) throws Exception {
      return start(expectedUser, expectedCode, files, null);
    }

    static FakeContainerSshServer start(
        String expectedUser, String expectedCode, Map<String, byte[]> files, String overrideSha256)
        throws Exception {
      KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
      gen.initialize(2048);
      KeyPair hostKey = gen.generateKeyPair();
      String fp = HostKeyFingerprint.sha256Base64(hostKey.getPublic());

      SshServer server = SshServer.setUpDefaultServer();
      server.setHost("127.0.0.1");
      server.setPort(0);
      server.setKeyPairProvider(session -> List.of(hostKey));
      FakeContainerSshServer wrapper = new FakeContainerSshServer(server, fp);

      server.setPasswordAuthenticator((username, password, session) -> {
        wrapper.authCount.incrementAndGet();
        return expectedUser.equals(username) && expectedCode.equals(password);
      });
      server.setCommandFactory((channel, cmd) -> new Command() {
        private OutputStream out;
        private OutputStream err;
        private ExitCallback cb;

        @Override public void setInputStream(InputStream in) {}
        @Override public void setOutputStream(OutputStream out) { this.out = out; }
        @Override public void setErrorStream(OutputStream err) { this.err = err; }
        @Override public void setExitCallback(ExitCallback cb) { this.cb = cb; }

        @Override
        public void start(ChannelSession session, Environment env) {
          wrapper.commands.add(cmd);
          Thread t = new Thread(() -> {
            int exit = 1;
            try {
              if (cmd.startsWith("cat '") && cmd.endsWith("'")) {
                String path = cmd.substring(5, cmd.length() - 1);
                byte[] content = files.get(path);
                if (content != null) {
                  out.write(content);
                  out.flush();
                  exit = 0;
                } else {
                  err.write(("cat: " + path + ": No such file\n").getBytes(StandardCharsets.UTF_8));
                  err.flush();
                }
              } else if (cmd.startsWith("sha256sum '") && cmd.endsWith("'")) {
                String path = cmd.substring(11, cmd.length() - 1);
                byte[] content = files.get(path);
                if (content != null) {
                  String sha = overrideSha256 != null ? overrideSha256 : sha256Hex(content);
                  out.write((sha + "  " + path + "\n").getBytes(StandardCharsets.UTF_8));
                  out.flush();
                  exit = 0;
                } else {
                  err.write(("sha256sum: " + path + ": No such file\n")
                      .getBytes(StandardCharsets.UTF_8));
                  err.flush();
                }
              }
            } catch (Exception ignored) {
              exit = 1;
            } finally {
              cb.onExit(exit);
            }
          }, "fake-ssh-cmd");
          t.setDaemon(true);
          t.start();
        }

        @Override public void destroy(ChannelSession session) {}
      });
      server.start();
      return wrapper;
    }

    CloudFoundryCatalogClient.SshInfo sshInfo(String oauthClient, String advertisedFp) {
      return new CloudFoundryCatalogClient.SshInfo(
          "127.0.0.1", server.getPort(), advertisedFp, oauthClient);
    }

    String fingerprint() {
      return fingerprint;
    }

    int authCount() {
      return authCount.get();
    }

    List<String> executedCommands() {
      return List.copyOf(commands);
    }

    @Override
    public void close() throws IOException {
      server.stop(true);
    }
  }
}
