package cf.explorer.logs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cf.explorer.catalog.CloudFoundryException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AppLogWriterTest {
  private static final ObjectMapper JSON = new ObjectMapper();

  @TempDir Path temp;

  @Test
  void writesStrictNdjsonWithExactBytesAndPrivatePermissions() throws Exception {
    Instant created = Instant.parse("2026-03-04T05:06:07.890Z");
    Path appsDir = temp.resolve("profile").resolve("logs").resolve("apps");
    AppLogWriter writer = AppLogWriter.create(appsDir, "my app/v1", "guid-1", false, created);

    assertEquals("my-app-v1-guid-1-20260304050607890-cached.log.part",
        writer.partPath().getFileName().toString());
    JsonNode deprecated = JSON.readTree("{\"number\":1,\"enabled\":true}");
    String message = "first\nsecond \"quoted\" \\ slash \u0001 unicode \u2713";
    LogCache.Envelope envelope = new LogCache.Envelope(1_700_000_000_000_000_123L,
        "source", "instance", Map.of("z", "last", "a", "first"), deprecated, "ERR", message);
    writer.writeEnvelope(envelope);
    writer.flush();
    assertEquals(1, writer.records());
    assertEquals(Files.size(writer.partPath()), writer.bytes());

    Path finalPath = writer.publish();
    assertEquals("my-app-v1-guid-1-20260304050607890-cached.log",
        finalPath.getFileName().toString());
    assertFalse(Files.exists(writer.partPath()));
    assertEquals(Files.size(finalPath), writer.bytes());

    List<String> lines = Files.readAllLines(finalPath, StandardCharsets.UTF_8);
    assertEquals(1, lines.size());
    JsonNode line = JSON.readTree(lines.get(0));
    assertEquals(envelope.timestamp(), line.get("timestamp").longValue());
    assertEquals("source", line.get("source_id").textValue());
    assertEquals("instance", line.get("instance_id").textValue());
    assertEquals("ERR", line.get("type").textValue());
    assertEquals(message, line.get("message").textValue());
    assertEquals("first", line.get("tags").get("a").textValue());
    assertEquals("last", line.get("tags").get("z").textValue());
    assertEquals(1, line.get("deprecated_tags").get("number").intValue());
    assertTrue(line.get("deprecated_tags").get("enabled").booleanValue());
    assertFalse(lines.get(0).contains("\nsecond"));

    if (supportsPosix(appsDir)) {
      assertEquals(PosixFilePermissions.fromString("rwx------"),
          Files.getPosixFilePermissions(appsDir));
      assertEquals(PosixFilePermissions.fromString("rw-------"),
          Files.getPosixFilePermissions(finalPath));
    }
  }

  @Test
  void createsExclusivelyAndNeverOverwritesAnotherCapture() throws Exception {
    Instant created = Instant.parse("2026-01-02T03:04:05.006Z");
    Path appsDir = temp.resolve("apps");
    String base = AppLogWriter.fileBaseName("app", "guid", false, created);
    Path occupiedPart = appsDir.resolve(base + ".log.part");
    Path occupiedFinal = appsDir.resolve(base + ".log");
    Files.createDirectories(appsDir);
    Files.writeString(occupiedPart, "existing part");
    Files.writeString(occupiedFinal, "existing final");

    AppLogWriter writer = AppLogWriter.create(appsDir, "app", "guid", false, created);
    assertNotEquals(occupiedPart, writer.partPath());
    assertEquals("existing part", Files.readString(occupiedPart));
    assertEquals("existing final", Files.readString(occupiedFinal));

    writer.writeEnvelope(LogCaptureTestSupport.envelope(1, "one"));
    Path finalPath = writer.publish();
    assertNotEquals(occupiedFinal, finalPath);
    assertEquals("existing part", Files.readString(occupiedPart));
    assertEquals("existing final", Files.readString(occupiedFinal));
    assertTrue(Files.exists(finalPath));
  }

  @Test
  void publicationCollisionKeepsThePartialFileAndOriginal() throws Exception {
    Instant created = Instant.parse("2026-01-02T03:04:05.006Z");
    Path appsDir = temp.resolve("apps");
    AppLogWriter writer = AppLogWriter.create(appsDir, "app", "guid", true, created);
    writer.writeEnvelope(LogCaptureTestSupport.envelope(1, "one"));
    Path finalPath = writer.finalPath();
    Files.writeString(finalPath, "sentinel");

    assertThrows(CloudFoundryException.class, writer::publish);
    assertEquals("sentinel", Files.readString(finalPath));
    assertTrue(Files.exists(writer.partPath()));
    assertEquals(1, writer.records());
    assertTrue(writer.bytes() > 0);
  }

  @Test
  void discardRemovesAnEmptyPartialFile() throws Exception {
    Path appsDir = temp.resolve("apps");
    AppLogWriter writer = AppLogWriter.create(appsDir, "app", "guid", false,
        Instant.parse("2026-01-02T03:04:05.006Z"));
    writer.discard();
    assertFalse(Files.exists(writer.partPath()));
    try (var files = Files.list(appsDir)) {
      assertEquals(List.of(), files.toList());
    }
  }

  @Test
  void refusesAnExistingSymbolicLinkAppExportDirectory() throws Exception {
    Path target = temp.resolve("target");
    Files.createDirectories(target);
    Path appsDir = temp.resolve("apps");
    try {
      Files.createSymbolicLink(appsDir, target);
    } catch (UnsupportedOperationException ex) {
      return;
    }
    assertThrows(CloudFoundryException.class, () -> AppLogWriter.create(appsDir, "app", "guid",
        false, Instant.parse("2026-01-02T03:04:05.006Z")));
    try (var files = Files.list(target)) {
      assertEquals(new ArrayList<>(), files.toList());
    }
  }

  @Test
  void aclPolicyDropsBroadGrantsWithoutRemovingDenialsOrAddingDirectoryRights() {
    UserPrincipal owner = new TestPrincipal("DOMAIN\\alice");
    UserPrincipal everyone = new TestPrincipal("Everyone");
    UserPrincipal system = new TestPrincipal("NT AUTHORITY\\SYSTEM");
    UserPrincipal administrators = new TestPrincipal("BUILTIN\\Administrators");
    UserPrincipal otherUser = new TestPrincipal("DOMAIN\\bob");
    AclEntry ownerAllow = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
        .setPermissions(AclEntryPermission.READ_DATA, AclEntryPermission.WRITE_DATA)
        .setFlags(AclEntryFlag.FILE_INHERIT).build();
    AclEntry everyoneDeny = AclEntry.newBuilder().setType(AclEntryType.DENY)
        .setPrincipal(everyone).setPermissions(AclEntryPermission.EXECUTE)
        .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.INHERIT_ONLY).build();
    AclEntry ownerDeny = acl(AclEntryType.DENY, owner, EnumSet.of(AclEntryPermission.WRITE_OWNER));
    List<AclEntry> existing = List.of(everyoneDeny, ownerDeny, ownerAllow,
        acl(AclEntryType.ALLOW, everyone, EnumSet.allOf(AclEntryPermission.class)),
        acl(AclEntryType.ALLOW, otherUser, EnumSet.of(AclEntryPermission.READ_DATA)),
        acl(AclEntryType.ALLOW, system, EnumSet.of(AclEntryPermission.READ_DATA,
            AclEntryPermission.WRITE_DATA)),
        acl(AclEntryType.DENY, system, EnumSet.of(AclEntryPermission.WRITE_DATA)),
        acl(AclEntryType.ALLOW, administrators, EnumSet.allOf(AclEntryPermission.class)));

    List<AclEntry> directoryAcl = AppLogWriter.privateAcl(owner, existing);
    assertTrue(AppLogWriter.aclGrantsOnlyPrivateAccess(directoryAcl, owner));
    assertEquals(List.of(everyoneDeny, ownerDeny, ownerAllow, existing.get(5), existing.get(6),
        existing.get(7)), directoryAcl);
    assertTrue(AppLogWriter.isSafeAclPrincipal(system, owner));
    assertTrue(AppLogWriter.isSafeAclPrincipal(administrators, owner));
    assertFalse(AppLogWriter.isSafeAclPrincipal(everyone, owner));
    assertFalse(AppLogWriter.isSafeAclPrincipal(new TestPrincipal("SYSTEM"), owner));

    List<AclEntry> fileAcl = AppLogWriter.newFileAcl(owner, directoryAcl);
    assertTrue(AppLogWriter.aclGrantsOnlyPrivateAccess(fileAcl, owner));
    assertTrue(fileAcl.stream().noneMatch(entry -> !entry.flags().isEmpty()));
    assertEquals(acl(AclEntryType.DENY, everyone, EnumSet.of(AclEntryPermission.EXECUTE)),
        fileAcl.get(0), "applicable inherited denials precede the new owner grant");
    List<AclEntry> exposed = new ArrayList<>(fileAcl);
    exposed.add(acl(AclEntryType.ALLOW, everyone, EnumSet.of(AclEntryPermission.READ_DATA)));
    assertFalse(AppLogWriter.aclGrantsOnlyPrivateAccess(exposed, owner));
  }

  @Test
  void windowsAclRegressionCreatesPrivateDirectoryAndPublishedFile() throws Exception {
    Assumptions.assumeTrue(isWindowsAclCapable(temp),
        "Windows ACL runtime is unavailable on this platform");
    Instant created = Instant.parse("2026-01-02T03:04:05.006Z");
    Path appsDir = temp.resolve("acl-apps");
    AppLogWriter writer = AppLogWriter.create(appsDir, "app", "guid", false, created);
    writer.writeEnvelope(LogCaptureTestSupport.envelope(1, "one"));
    Path finalPath = writer.publish();

    assertPrivateAcl(appsDir);
    assertPrivateAcl(finalPath);
  }

  @Test
  void windowsAclRegressionTightensAnExistingBroadDirectoryBeforeWriting() throws Exception {
    Assumptions.assumeTrue(isWindowsAclCapable(temp),
        "Windows ACL runtime is unavailable on this platform");
    Path appsDir = Files.createDirectories(temp.resolve("broad-acl-apps"));
    AclFileAttributeView view = Files.getFileAttributeView(
        appsDir, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    Assumptions.assumeTrue(view != null, "Windows ACL view is unavailable");
    UserPrincipal broad = lookupBroadPrincipal(appsDir);
    Assumptions.assumeTrue(broad != null, "A broad Windows principal is unavailable");
    List<AclEntry> permissive = new ArrayList<>(view.getAcl());
    permissive.add(0, AclEntry.newBuilder()
        .setType(AclEntryType.ALLOW)
        .setPrincipal(broad)
        .setPermissions(EnumSet.of(AclEntryPermission.READ_DATA,
            AclEntryPermission.WRITE_DATA, AclEntryPermission.APPEND_DATA))
        .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
        .build());
    view.setAcl(permissive);

    Instant created = Instant.parse("2026-01-02T03:04:05.006Z");
    AppLogWriter writer = AppLogWriter.create(appsDir, "app", "guid", false, created);
    writer.writeEnvelope(LogCaptureTestSupport.envelope(1, "one"));
    Path finalPath = writer.publish();

    assertPrivateAcl(appsDir);
    assertPrivateAcl(finalPath);
  }

  @Test
  void sanitizesAppAndGuidComponents() {
    Instant created = Instant.parse("2026-01-02T03:04:05.006Z");
    assertEquals("my-app-v1-guid-1-20260102030405006-tail",
        AppLogWriter.fileBaseName(" my app/v1 ", "guid-1", true, created));
    assertEquals("app-unknown-20260102030405006-cached",
        AppLogWriter.fileBaseName("---", "..", false, created));
  }

  private static boolean supportsPosix(Path path) {
    return Files.getFileAttributeView(path, PosixFileAttributeView.class) != null;
  }

  private static AclEntry acl(AclEntryType type, UserPrincipal principal,
      EnumSet<AclEntryPermission> permissions) {
    return AclEntry.newBuilder()
        .setType(type)
        .setPrincipal(principal)
        .setPermissions(permissions)
        .build();
  }

  private static boolean isWindowsAclCapable(Path path) {
    String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
    if (!os.contains("windows")) {
      return false;
    }
    AclFileAttributeView view = Files.getFileAttributeView(
        path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    if (view == null) {
      return false;
    }
    try {
      view.getOwner();
      view.getAcl();
      return true;
    } catch (IOException | RuntimeException unavailable) {
      return false;
    }
  }

  private static UserPrincipal lookupBroadPrincipal(Path path) {
    for (String name : List.of("Everyone", "Users")) {
      try {
        return path.getFileSystem().getUserPrincipalLookupService()
            .lookupPrincipalByName(name);
      } catch (IOException | RuntimeException ignored) {
        // Try the next well-known name; a localized Windows install may not resolve either.
      }
    }
    return null;
  }

  private static void assertPrivateAcl(Path path) throws Exception {
    AclFileAttributeView view = Files.getFileAttributeView(
        path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
    UserPrincipal owner = view.getOwner();
    boolean ownerAllowed = false;
    for (AclEntry entry : view.getAcl()) {
      if (entry.type() == AclEntryType.ALLOW) {
        assertTrue(AppLogWriter.isSafeAclPrincipal(entry.principal(), owner),
            "unexpected allow for " + entry.principal().getName());
        if (owner.equals(entry.principal())
            && !entry.flags().contains(AclEntryFlag.INHERIT_ONLY)) {
          ownerAllowed = true;
        }
      }
    }
    assertTrue(ownerAllowed, "owner must retain access");
  }

  private record TestPrincipal(String name) implements UserPrincipal {
    @Override
    public String getName() {
      return name;
    }
  }
}
