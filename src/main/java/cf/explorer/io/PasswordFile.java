package cf.explorer.io;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Objects;
import java.util.Set;

/**
 * Writes a plaintext password sidecar alongside a saved keystore or truststore artifact.
 *
 * <p>Callers are responsible for ensuring the parent directory exists and for keeping password
 * values out of file names, result summaries, clipboard contents, and logs.
 */
public final class PasswordFile {
  private static final Set<PosixFilePermission> OWNER_READ_WRITE =
      PosixFilePermissions.fromString("rw-------");

  private PasswordFile() {}

  /** Returns the sibling sidecar path {@code <artifact filename>.password}. */
  public static Path pathFor(Path artifact) {
    Objects.requireNonNull(artifact, "artifact");
    Path fileName = Objects.requireNonNull(artifact.getFileName(), "artifact file name");
    return artifact.resolveSibling(fileName.toString() + ".password");
  }

  /**
   * Writes {@code password} in UTF-8 with no trailing newline to {@link #pathFor(Path)} and
   * restricts POSIX permissions to owner read/write ({@code rw-------}) when supported.
   */
  public static Path write(Path artifact, String password) throws IOException {
    Objects.requireNonNull(password, "password");
    Path sidecar = pathFor(artifact);
    Files.writeString(sidecar, password, StandardCharsets.UTF_8);
    try {
      Files.setPosixFilePermissions(sidecar, OWNER_READ_WRITE);
    } catch (UnsupportedOperationException ignored) {
      // Non-POSIX filesystems rely on the enclosing profile directory's ACLs.
    }
    return sidecar;
  }
}
