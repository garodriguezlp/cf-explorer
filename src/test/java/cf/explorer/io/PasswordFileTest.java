package cf.explorer.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PasswordFileTest {
  @TempDir Path temp;

  @Test
  void writesExactUtf8PasswordWithoutTrailingNewlineAndSetsPosixPermissionsWhenSupported()
      throws Exception {
    Path jks = temp.resolve("example.jks");
    assertEquals(temp.resolve("example.jks.password"), PasswordFile.pathFor(jks));

    Path sidecar = PasswordFile.write(jks, "secret-1");
    assertEquals(temp.resolve("example.jks.password"), sidecar);
    assertEquals("secret-1", Files.readString(sidecar, StandardCharsets.UTF_8));

    // Replaces existing file without appending a newline
    PasswordFile.write(jks, "secret-2");
    assertEquals("secret-2", Files.readString(sidecar, StandardCharsets.UTF_8));

    if (sidecar.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      assertEquals("rw-------",
          PosixFilePermissions.toString(Files.getPosixFilePermissions(sidecar)));
    }

    assertThrows(NullPointerException.class, () -> PasswordFile.write(jks, null));
  }
}
