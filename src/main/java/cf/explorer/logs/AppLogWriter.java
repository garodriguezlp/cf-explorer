package cf.explorer.logs;

import cf.explorer.catalog.CloudFoundryException;
import com.sun.security.auth.module.NTSystem;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Writes plain-text UTF-8 log lines (without JSON envelope wrappers) to an exclusively created
 * {@code .part} file and publishes it by renaming to the final profile-isolated path.
 *
 * <p>The writer deliberately never follows an existing app export directory symlink, never
 * overwrites a completed file, and keeps payloads out of exception messages.
 */
final class AppLogWriter {
  private static final DateTimeFormatter FILE_TIMESTAMP =
      DateTimeFormatter.ofPattern("yyyyMMddHHmmssSSS", Locale.ROOT).withZone(ZoneOffset.UTC);
  private static final Set<PosixFilePermission> PRIVATE_DIRECTORY =
      PosixFilePermissions.fromString("rwx------");
  private static final Set<PosixFilePermission> PRIVATE_FILE =
      PosixFilePermissions.fromString("rw-------");
  private static final int MAX_COLLISION_ATTEMPTS = 100;
  private static final int MAX_COMPONENT_LENGTH = 80;
  private static final String EXTENSION = ".log";

  private final Path partPath;
  private final Path finalPath;
  private final FileChannel channel;
  private final ZoneId displayZone;
  private long records;
  private long bytes;
  private boolean closed;

  private AppLogWriter(Path partPath, Path finalPath, FileChannel channel, ZoneId displayZone) {
    this.partPath = partPath;
    this.finalPath = finalPath;
    this.channel = channel;
    this.displayZone = Objects.requireNonNull(displayZone, "displayZone");
  }

  /** Creates a private app export directory and a new {@code .part} file using UTC formatting. */
  static AppLogWriter create(Path appsDir, String appName, String appGuid, boolean tail,
      Instant createdAt) throws IOException {
    return create(appsDir, appName, appGuid, tail, createdAt, ZoneOffset.UTC);
  }

  /**
   * Creates a private app export directory and a new {@code .part} file for the capture,
   * formatting log line timestamps in {@code displayZone}. A pre-existing final or partial file is
   * never reused or overwritten.
   */
  static AppLogWriter create(Path appsDir, String appName, String appGuid, boolean tail,
      Instant createdAt, ZoneId displayZone) throws IOException {
    Objects.requireNonNull(createdAt, "createdAt");
    Objects.requireNonNull(displayZone, "displayZone");
    PrivateDirectory directory = prepareDirectory(appsDir);
    String base = fileBaseName(appName, appGuid, tail, createdAt);
    for (int attempt = 0; attempt < MAX_COLLISION_ATTEMPTS; attempt++) {
      String suffix = attempt == 0 ? "" : "-" + attempt;
      Path finalPath = directory.path().resolve(base + suffix + EXTENSION);
      Path partPath = directory.path().resolve(base + suffix + EXTENSION + ".part");
      if (Files.exists(finalPath, LinkOption.NOFOLLOW_LINKS)) {
        continue;
      }
      try {
        FileChannel channel = openExclusive(partPath, directory);
        return new AppLogWriter(partPath, finalPath, channel, displayZone);
      } catch (FileAlreadyExistsException collision) {
        // Try the next timestamp-compatible suffix without touching the existing file.
      }
    }
    throw new CloudFoundryException(
        "Could not create a new app log file because too many files already exist.");
  }

  Path partPath() {
    return partPath;
  }

  Path finalPath() {
    return finalPath;
  }

  long records() {
    return records;
  }

  long bytes() {
    return bytes;
  }

  /** Writes one plain-text log entry (timestamp, source/type tag, and multi-line payload). */
  void writeEnvelope(LogCache.Envelope envelope) throws IOException {
    Objects.requireNonNull(envelope, "envelope");
    List<String> formatted = RecentLogsFilter.formatEnvelopeLines(envelope, displayZone);
    writeRawLines(formatted);
    records++;
  }

  /**
   * Replaces the partial file contents in place on the open private channel when a safety line cap
   * trims older matching lines before publication.
   */
  void replaceWithLines(List<String> cappedLines, long cappedRecordCount) throws IOException {
    Objects.requireNonNull(cappedLines, "cappedLines");
    channel.truncate(0);
    channel.position(0);
    bytes = 0;
    records = 0;
    writeRawLines(cappedLines);
    records = cappedRecordCount;
  }

  private void writeRawLines(List<String> lines) throws IOException {
    if (lines.isEmpty()) {
      return;
    }
    StringBuilder joined = new StringBuilder();
    for (String line : lines) {
      joined.append(line).append('\n');
    }
    byte[] raw = joined.toString().getBytes(StandardCharsets.UTF_8);
    ByteBuffer buffer = ByteBuffer.wrap(raw);
    while (buffer.hasRemaining()) {
      int written = channel.write(buffer);
      if (written <= 0) {
        throw new IOException("The log file accepted no more data.");
      }
      bytes += written;
    }
  }

  /** Forces committed bytes so a later cancellation keeps an inspectable partial file. */
  void flush() throws IOException {
    channel.force(false);
  }

  /** Flushes and closes the partial file. Idempotent. */
  void close() throws IOException {
    if (closed) {
      return;
    }
    closed = true;
    IOException failure = null;
    try {
      channel.force(false);
    } catch (IOException ex) {
      failure = ex;
    }
    try {
      channel.close();
    } catch (IOException ex) {
      if (failure == null) {
        failure = ex;
      } else {
        failure.addSuppressed(ex);
      }
    }
    if (failure != null) {
      throw failure;
    }
  }

  /** Closes and removes an empty partial file; used when no records were captured. */
  void discard() throws IOException {
    close();
    Files.deleteIfExists(partPath);
  }

  /**
   * Closes and renames the partial file to its final name without replacing an existing file.
   * The partial file remains when publication fails.
   */
  Path publish() throws IOException {
    close();
    if (Files.exists(finalPath, LinkOption.NOFOLLOW_LINKS)) {
      throw new CloudFoundryException(
          "A completed app log file already exists; the partial capture was kept.");
    }
    try {
      Files.move(partPath, finalPath);
    } catch (FileAlreadyExistsException collision) {
      throw new CloudFoundryException(
          "A completed app log file already exists; the partial capture was kept.", collision);
    } catch (IOException ex) {
      throw new CloudFoundryException(
          "Could not finalize the app log file; the partial capture was kept.", ex);
    }
    if (!Files.isRegularFile(finalPath, LinkOption.NOFOLLOW_LINKS)) {
      throw new CloudFoundryException(
          "Could not verify the finalized app log file; the partial capture may remain.");
    }
    return finalPath;
  }

  static String fileBaseName(String appName, String appGuid, boolean tail, Instant createdAt) {
    Objects.requireNonNull(createdAt);
    return safeComponent(appName, "app")
        + "-" + safeComponent(appGuid, "unknown")
        + "-" + FILE_TIMESTAMP.format(createdAt)
        + "-" + (tail ? "tail" : "cached");
  }

  static String safeComponent(String value, String fallback) {
    if (value == null || value.isBlank()) {
      return fallback;
    }
    String sanitized = value.trim()
        .replaceAll("[^A-Za-z0-9._-]+", "-")
        .replaceAll("-{2,}", "-")
        .replaceAll("^[-._]+|[-._]+$", "");
    if (sanitized.length() > MAX_COMPONENT_LENGTH) {
      sanitized = sanitized.substring(0, MAX_COMPONENT_LENGTH);
    }
    if (sanitized.isBlank()) {
      return fallback;
    }
    return sanitized;
  }

  private record PrivateDirectory(Path path, UserPrincipal windowsOwner,
      List<AclEntry> windowsFileAcl) {
    FileAttribute<?> filePermissions() {
      return windowsOwner == null ? PosixFilePermissions.asFileAttribute(PRIVATE_FILE)
          : aclAttribute(windowsFileAcl);
    }
  }

  private static PrivateDirectory prepareDirectory(Path appsDir) throws IOException {
    appsDir = Objects.requireNonNull(appsDir, "appsDir").toAbsolutePath().normalize();
    if (Files.isSymbolicLink(appsDir)) {
      throw new CloudFoundryException(
          "Refusing to write app logs through a symbolic link in the profile directory.");
    }
    Set<String> views = appsDir.getFileSystem().supportedFileAttributeViews();
    if (views.contains("posix")) {
      Files.createDirectories(appsDir, PosixFilePermissions.asFileAttribute(PRIVATE_DIRECTORY));
      requireDirectory(appsDir);
      Files.getFileAttributeView(appsDir, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS)
          .setPermissions(PRIVATE_DIRECTORY);
      return new PrivateDirectory(appsDir, null, List.of());
    }
    if (views.contains("acl") && System.getProperty("os.name", "").startsWith("Windows")) {
      UserPrincipal owner = windowsUser(appsDir);
      // No payload is opened until the directory's inherited ACL has been restricted and checked.
      Files.createDirectories(appsDir);
      requireDirectory(appsDir);
      AclFileAttributeView view = ownedAcl(appsDir, owner);
      List<AclEntry> existing = view.getAcl();
      List<AclEntry> tightened = privateAcl(owner, existing);
      if (!aclGrantsOnlyPrivateAccess(tightened, owner)) {
        throw new CloudFoundryException(
            "The app log directory cannot be made private without changing owner access.");
      }
      if (!tightened.equals(existing)) {
        view.setAcl(tightened);
      }
      List<AclEntry> applied = view.getAcl();
      requirePrivateAcl(applied, owner, existing);
      return new PrivateDirectory(appsDir, owner, newFileAcl(owner, applied));
    }
    throw new CloudFoundryException("This file system cannot protect app log exports.");
  }

  private static void requireDirectory(Path directory) throws CloudFoundryException {
    if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
      throw new CloudFoundryException(
          "Refusing to write app logs to a non-directory or symbolic link.");
    }
  }

  private static FileChannel openExclusive(Path path, PrivateDirectory directory)
      throws IOException {
    FileChannel channel = FileChannel.open(path,
        Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE),
        directory.filePermissions());
    try {
      UserPrincipal owner = directory.windowsOwner();
      if (owner != null) {
        // Do not write content if the volume did not apply the ACL as requested.
        requirePrivateAcl(ownedAcl(path, owner).getAcl(), owner, directory.windowsFileAcl());
      } else if (!PRIVATE_FILE.equals(Files.getPosixFilePermissions(
          path, LinkOption.NOFOLLOW_LINKS))) {
        throw new CloudFoundryException("The file system did not create a private app log file.");
      }
      return channel;
    } catch (IOException | RuntimeException failure) {
      try {
        channel.close();
      } catch (IOException ignored) {
        // The privacy failure is the actionable error.
      }
      try {
        Files.deleteIfExists(path);
      } catch (IOException ignored) {
        // Report the privacy failure, not the cleanup failure.
      }
      if (failure instanceof CloudFoundryException safe) {
        throw safe;
      }
      throw new CloudFoundryException(
          "Could not verify privacy of the app log file; refusing to write the capture.", failure);
    }
  }

  private static UserPrincipal windowsUser(Path path) throws CloudFoundryException {
    try {
      NTSystem current = new NTSystem();
      String account = current.getName();
      String domain = current.getDomain();
      if (account == null || account.isBlank() || domain == null || domain.isBlank()) {
        throw new IOException("The Windows process account could not be determined.");
      }
      return path.getFileSystem().getUserPrincipalLookupService()
          .lookupPrincipalByName(domain + "\\" + account);
    } catch (IOException | RuntimeException | LinkageError failure) {
      throw new CloudFoundryException("Could not verify the Windows account for app logs.", failure);
    }
  }

  private static AclFileAttributeView ownedAcl(Path path, UserPrincipal owner) throws IOException {
    AclFileAttributeView view = Files.getFileAttributeView(
        path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    if (view == null || !owner.equals(view.getOwner())) {
      throw new CloudFoundryException(
          "The Windows app log path is not owned by this account or has no accessible ACL.");
    }
    return view;
  }

  private static void requirePrivateAcl(List<AclEntry> acl, UserPrincipal owner,
      List<AclEntry> protections)
      throws CloudFoundryException {
    if (!aclGrantsOnlyPrivateAccess(acl, owner)) {
      throw new CloudFoundryException(
          "Unexpected ACL grants remain on the app log path; refusing to write app logs.");
    }
    if (protections.stream().anyMatch(entry -> entry.type() == AclEntryType.DENY
        && !acl.contains(entry))) {
      throw new CloudFoundryException(
          "Required ACL denials were not preserved; refusing to write app logs.");
    }
  }

  /** Drops broad grants without adding rights or dropping or reordering protective entries. */
  static List<AclEntry> privateAcl(UserPrincipal owner, List<AclEntry> existing) {
    return existing.stream()
        .filter(entry -> entry.type() != AclEntryType.ALLOW
            || isSafeAclPrincipal(entry.principal(), owner))
        .toList();
  }

  /** Explicit deny entries must precede the new file's owner grant, including inherited denials. */
  static List<AclEntry> newFileAcl(UserPrincipal owner, List<AclEntry> parent) {
    List<AclEntry> acl = new ArrayList<>();
    for (AclEntry entry : privateAcl(owner, parent)) {
      if (entry.flags().contains(AclEntryFlag.FILE_INHERIT)) {
        acl.add(AclEntry.newBuilder(entry).setFlags(Set.of()).build());
      }
    }
    acl.add(AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
        .setPermissions(EnumSet.allOf(AclEntryPermission.class)).build());
    return List.copyOf(acl);
  }

  /** Identifies only well-known owner/SYSTEM/Administrators principals by name. */
  static boolean isSafeAclPrincipal(UserPrincipal principal, UserPrincipal owner) {
    if (principal == null) {
      return false;
    }
    if (principal.equals(owner)) {
      return true;
    }
    String name = principal.getName();
    if (name == null) {
      return false;
    }
    String normalized = name.toUpperCase(Locale.ROOT);
    return normalized.equals("NT AUTHORITY\\SYSTEM") || normalized.equals("S-1-5-18")
        || normalized.equals("BUILTIN\\ADMINISTRATORS") || normalized.equals("S-1-5-32-544");
  }

  /** Requires the owner to retain access and rejects every ALLOW not on the safe allow-list. */
  static boolean aclGrantsOnlyPrivateAccess(List<AclEntry> acl, UserPrincipal owner) {
    boolean ownerAllowed = false;
    for (AclEntry entry : acl) {
      if (entry.type() == AclEntryType.ALLOW) {
        if (!isSafeAclPrincipal(entry.principal(), owner)) {
          return false;
        }
        if (entry.principal() != null && entry.principal().equals(owner)
            && !entry.flags().contains(AclEntryFlag.INHERIT_ONLY)) {
          ownerAllowed = true;
        }
      }
    }
    return ownerAllowed;
  }

  private static FileAttribute<List<AclEntry>> aclAttribute(List<AclEntry> acl) {
    List<AclEntry> value = List.copyOf(acl);
    return new FileAttribute<>() {
      @Override
      public String name() {
        return "acl:acl";
      }

      @Override
      public List<AclEntry> value() {
        return value;
      }
    };
  }
}
