package cf.explorer.truststore;

import cf.explorer.truststore.TruststoreService.CommandOutput;
import cf.explorer.truststore.TruststoreService.SafeTruststoreException;
import cf.explorer.truststore.TruststoreService.SshExecutor;
import cf.explorer.truststore.TruststoreService.Target;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.auth.password.PasswordIdentityProvider;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.future.AuthFuture;
import org.apache.sshd.client.future.ConnectFuture;
import org.apache.sshd.client.future.OpenFuture;
import org.apache.sshd.client.keyverifier.ServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.future.CloseFuture;
import org.apache.sshd.common.kex.KexProposalOption;
import org.apache.sshd.common.keyprovider.KeyIdentityProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Executes non-interactive commands over the Cloud Foundry SSH proxy using Apache MINA SSHD.
 *
 * <p>Never reads {@code ~/.ssh}, verifies the proxy host key against the fingerprint published by
 * Cloud Foundry (fail-closed unless {@code --skip-ssl-validation} is set when no fingerprint is
 * published), bounds command output, and closes the session gracefully before stopping the client.
 */
public final class AppSshClient implements SshExecutor {
  private static final Logger LOG = LoggerFactory.getLogger(AppSshClient.class);
  private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);
  private static final Duration GRACEFUL_CLOSE_TIMEOUT = Duration.ofSeconds(5);
  private static final int MAX_STDERR_BYTES = 4 * 1024;

  private final boolean skipSslValidation;
  private final Duration timeout;

  public AppSshClient(boolean skipSslValidation) {
    this(skipSslValidation, DEFAULT_TIMEOUT);
  }

  public AppSshClient(boolean skipSslValidation, Duration timeout) {
    this.skipSslValidation = skipSslValidation;
    this.timeout = Objects.requireNonNull(timeout);
  }

  @Override
  public List<CommandOutput> run(Target target, List<String> commands, int maxStdoutBytes)
      throws IOException, InterruptedException {
    Objects.requireNonNull(target);
    Objects.requireNonNull(commands);
    if (maxStdoutBytes < 1) {
      throw new IllegalArgumentException("maxStdoutBytes must be >= 1");
    }

    AtomicReference<String> hostKeyRejection = new AtomicReference<>();
    SshClient client = SshClient.setUpDefaultClient();
    client.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
    client.setKeyIdentityProvider(KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
    client.setPasswordIdentityProvider(PasswordIdentityProvider.EMPTY_PASSWORDS_PROVIDER);
    client.setServerKeyVerifier(serverKeyVerifier(target, hostKeyRejection));

    LOG.info("Starting SSH session for {} (commands={}, maxStdoutBytes={}, timeout={}s, "
        + "fingerprintPresent={}, skipSslValidation={})",
        target, commands.size(), maxStdoutBytes, timeout.toSeconds(),
        target.hostKeyFingerprint() != null && !target.hostKeyFingerprint().isBlank(),
        skipSslValidation);

    client.start();
    try {
      ClientSession session = connect(client, target, hostKeyRejection);
      try {
        authenticate(session, target, hostKeyRejection);
        List<CommandOutput> results = new ArrayList<>(commands.size());
        for (String command : commands) {
          results.add(execCommand(session, target, command, maxStdoutBytes));
        }
        return List.copyOf(results);
      } finally {
        closeGracefully(session, target);
      }
    } finally {
      LOG.info("SSH session closed; stopping SSH client for {}", target);
      long stopStart = System.nanoTime();
      client.stop();
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStart);
      LOG.info("SSH client stopped in {} ms", elapsedMs);
    }
  }

  private ServerKeyVerifier serverKeyVerifier(
      Target target, AtomicReference<String> hostKeyRejection) {
    return (ClientSession session, SocketAddress remoteAddress, PublicKey serverKey) -> {
      String keyType = KeyUtils.getKeyType(serverKey);
      String serverSha256 = HostKeyFingerprint.sha256Base64(serverKey);
      String published = target.hostKeyFingerprint();
      if (published != null && !published.isBlank()) {
        if (HostKeyFingerprint.matches(serverKey, published)) {
          LOG.info("SSH host key verified for {} (remote={}, keyType={}, sha256={})",
              target, remoteAddress, keyType, serverSha256);
          return true;
        }
        String message = "The SSH proxy host key does not match the fingerprint published by "
            + "Cloud Foundry. Connection refused.";
        hostKeyRejection.compareAndSet(null, message);
        LOG.warn("SSH host key fingerprint mismatch for {} (remote={}, keyType={}, "
            + "serverSha256={}, serverSha1={}, serverMd5={}, publishedFormat={})",
            target, remoteAddress, keyType, serverSha256,
            HostKeyFingerprint.sha1ColonHex(serverKey),
            HostKeyFingerprint.md5ColonHex(serverKey),
            HostKeyFingerprint.describeFormat(published));
        LOG.debug("Published SSH host key fingerprint for {} was '{}'", target, published);
        return false;
      }
      if (skipSslValidation) {
        LOG.warn(
            "Foundation does not publish an SSH host key fingerprint; accepting host key for {} "
                + "(remote={}, keyType={}, sha256={}) because --skip-ssl-validation is set",
            target, remoteAddress, keyType, serverSha256);
        return true;
      }
      String message = "The foundation does not publish an SSH host key fingerprint, so the "
          + "server identity cannot be verified. Run with --skip-ssl-validation to connect anyway.";
      hostKeyRejection.compareAndSet(null, message);
      LOG.warn("Refusing SSH connection to {} (remote={}, keyType={}, sha256={}): "
          + "no published host key fingerprint", target, remoteAddress, keyType, serverSha256);
      return false;
    };
  }

  private ClientSession connect(
      SshClient client, Target target, AtomicReference<String> hostKeyRejection)
      throws InterruptedException {
    long startNanos = System.nanoTime();
    try {
      ConnectFuture future = client.connect(target.username(), target.host(), target.port());
      if (!future.await(timeout)) {
        LOG.warn("SSH connect timed out after {}s for {}", timeout.toSeconds(), target);
        throw timeoutException();
      }
      if (!future.isConnected()) {
        throwIfHostKeyRejected(hostKeyRejection);
        Throwable cause = future.getException();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        LOG.warn("SSH connect failed for {} after {} ms", target, elapsedMs, cause);
        throw new SafeTruststoreException(
            "Could not connect to the SSH endpoint " + target.host() + ":" + target.port()
                + ". Check that it is reachable from your network.",
            cause);
      }
      ClientSession session = future.getSession();
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
      LOG.info("SSH connected to {} in {} ms (remote={}, serverVersion={})",
          target, elapsedMs, session.getConnectAddress(),
          Objects.toString(session.getServerVersion(), "<pending>"));
      return session;
    } catch (SafeTruststoreException ex) {
      throw ex;
    } catch (InterruptedIOException ex) {
      Thread.currentThread().interrupt();
      throw new InterruptedException("Interrupted while connecting over SSH");
    } catch (IOException | RuntimeException ex) {
      throwIfHostKeyRejected(hostKeyRejection);
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
      LOG.warn("SSH connect failed for {} after {} ms", target, elapsedMs, ex);
      throw new SafeTruststoreException(
          "Could not connect to the SSH endpoint " + target.host() + ":" + target.port()
              + ". Check that it is reachable from your network.",
          ex);
    }
  }

  private void authenticate(
      ClientSession session, Target target, AtomicReference<String> hostKeyRejection)
      throws InterruptedException {
    long startNanos = System.nanoTime();
    session.addPasswordIdentity(target.password());
    try {
      AuthFuture future = session.auth();
      if (!future.await(timeout)) {
        throwIfHostKeyRejected(hostKeyRejection);
        LOG.warn("SSH authentication timed out after {}s for {} (serverVersion={})",
            timeout.toSeconds(), target, Objects.toString(session.getServerVersion(), "<unknown>"));
        throw timeoutException();
      }
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
      if (!future.isSuccess()) {
        throwIfHostKeyRejected(hostKeyRejection);
        Throwable cause = future.getException();
        LOG.warn("SSH authentication failed for {} after {} ms (serverVersion={}, kex={}, "
            + "serverKeyAlg={})",
            target, elapsedMs,
            Objects.toString(session.getServerVersion(), "<unknown>"),
            Objects.toString(session.getNegotiatedKexParameter(KexProposalOption.ALGORITHMS), "-"),
            Objects.toString(session.getNegotiatedKexParameter(KexProposalOption.SERVERKEYS), "-"),
            cause);
        throw new SafeTruststoreException(
            "SSH authentication failed: the one-time code was rejected. "
                + "Check that SSH is allowed for this app and space.",
            cause);
      }
      LOG.info("SSH authentication succeeded for {} in {} ms (serverVersion={}, kex={}, "
          + "serverKeyAlg={})",
          target, elapsedMs,
          Objects.toString(session.getServerVersion(), "<unknown>"),
          Objects.toString(session.getNegotiatedKexParameter(KexProposalOption.ALGORITHMS), "-"),
          Objects.toString(session.getNegotiatedKexParameter(KexProposalOption.SERVERKEYS), "-"));
    } catch (SafeTruststoreException ex) {
      throw ex;
    } catch (InterruptedIOException ex) {
      Thread.currentThread().interrupt();
      throw new InterruptedException("Interrupted during SSH authentication");
    } catch (IOException | RuntimeException ex) {
      throwIfHostKeyRejected(hostKeyRejection);
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
      LOG.warn("SSH authentication failed for {} after {} ms (serverVersion={})",
          target, elapsedMs, Objects.toString(session.getServerVersion(), "<unknown>"), ex);
      throw new SafeTruststoreException(
          "SSH authentication failed: the one-time code was rejected. "
              + "Check that SSH is allowed for this app and space.",
          ex);
    }
  }

  private CommandOutput execCommand(
      ClientSession session, Target target, String command, int maxStdoutBytes)
      throws InterruptedException {
    long startNanos = System.nanoTime();
    BoundedOutputStream stdout = new BoundedOutputStream(maxStdoutBytes);
    BoundedOutputStream stderr = new BoundedOutputStream(MAX_STDERR_BYTES);
    try (ChannelExec channel = session.createExecChannel(command)) {
      channel.setOut(stdout);
      channel.setErr(stderr);
      OpenFuture openFuture = channel.open();
      if (!openFuture.await(timeout)) {
        LOG.warn("Opening SSH exec channel timed out after {}s for {} (cmd={})",
            timeout.toSeconds(), target, command);
        throw timeoutException();
      }
      if (!openFuture.isOpened()) {
        Throwable cause = openFuture.getException();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        LOG.warn("Could not open SSH exec channel for {} after {} ms (cmd={})",
            target, elapsedMs, command, cause);
        throw new SafeTruststoreException(
            "Could not run command in the app container over SSH.", cause);
      }
      Set<ClientChannelEvent> events =
          channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED), timeout);
      if (events.contains(ClientChannelEvent.TIMEOUT)) {
        LOG.warn("SSH exec command timed out after {}s for {} (cmd={}, stdoutBytes={}, "
            + "stderrBytes={})",
            timeout.toSeconds(), target, command, stdout.size(), stderr.size());
        throw timeoutException();
      }
      Integer exitStatus = channel.getExitStatus();
      int code = exitStatus != null ? exitStatus : -1;
      byte[] outBytes = stdout.toByteArray();
      byte[] errBytes = stderr.toByteArray();
      String errText = new String(errBytes, StandardCharsets.UTF_8);
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
      LOG.info("SSH exec completed for {} in {} ms: cmd={} exitStatus={} stdoutBytes={} "
          + "truncated={} stderrBytes={}",
          target, elapsedMs, command, code, outBytes.length, stdout.truncated(), errBytes.length);
      if (!errText.isBlank()) {
        LOG.debug("SSH exec stderr for {} ({}): {}", target, command, errText.strip());
      }
      return new CommandOutput(code, outBytes, stdout.truncated(), errText);
    } catch (SafeTruststoreException ex) {
      throw ex;
    } catch (InterruptedIOException ex) {
      Thread.currentThread().interrupt();
      throw new InterruptedException("Interrupted while running SSH command");
    } catch (IOException | RuntimeException ex) {
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
      LOG.warn("SSH command execution failed for {} after {} ms (cmd={})",
          target, elapsedMs, command, ex);
      throw new SafeTruststoreException(
          "Could not run command in the app container over SSH.", ex);
    }
  }

  private static void closeGracefully(ClientSession session, Target target) {
    long startNanos = System.nanoTime();
    try {
      CloseFuture closeFuture = session.close(false);
      if (!closeFuture.await(GRACEFUL_CLOSE_TIMEOUT)) {
        LOG.warn("Timed out waiting for SSH session to close for {}", target);
      } else {
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        LOG.debug("SSH session closed gracefully for {} in {} ms", target, elapsedMs);
      }
    } catch (InterruptedIOException ex) {
      Thread.currentThread().interrupt();
      LOG.warn("Interrupted while closing SSH session for {}", target);
    } catch (IOException | RuntimeException ex) {
      LOG.warn("Error closing SSH session for {}", target, ex);
    }
  }

  private static void throwIfHostKeyRejected(AtomicReference<String> hostKeyRejection) {
    String rejection = hostKeyRejection.get();
    if (rejection != null) {
      throw new SafeTruststoreException(rejection);
    }
  }

  private SafeTruststoreException timeoutException() {
    long seconds = Math.max(1L, timeout.toSeconds());
    return new SafeTruststoreException("The SSH command timed out after " + seconds + "s.");
  }

  private static final class BoundedOutputStream extends OutputStream {
    private final int maxBytes;
    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private boolean truncated;

    private BoundedOutputStream(int maxBytes) {
      this.maxBytes = maxBytes;
    }

    @Override
    public void write(int b) {
      if (buffer.size() < maxBytes) {
        buffer.write(b);
      } else {
        truncated = true;
      }
    }

    @Override
    public void write(byte[] b, int off, int len) {
      if (len <= 0) {
        return;
      }
      int remaining = maxBytes - buffer.size();
      if (remaining <= 0) {
        truncated = true;
        return;
      }
      if (len > remaining) {
        buffer.write(b, off, remaining);
        truncated = true;
      } else {
        buffer.write(b, off, len);
      }
    }

    byte[] toByteArray() {
      return buffer.toByteArray();
    }

    int size() {
      return buffer.size();
    }

    boolean truncated() {
      return truncated;
    }
  }
}
