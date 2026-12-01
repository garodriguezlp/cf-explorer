package cf.explorer.truststore;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.Base64;
import java.util.Locale;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.apache.sshd.common.util.buffer.ByteArrayBuffer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class HostKeyFingerprintTest {
  private static PublicKey keyA;
  private static PublicKey keyB;

  @BeforeAll
  static void generateKeys() throws Exception {
    KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
    gen.initialize(2048);
    KeyPair pairA = gen.generateKeyPair();
    KeyPair pairB = gen.generateKeyPair();
    keyA = pairA.getPublic();
    keyB = pairB.getPublic();
  }

  @Test
  void matchesSha256Md5AndSha1FormatsWithAndWithoutPrefixes() throws Exception {
    String minaSha256 = KeyUtils.getFingerPrint(BuiltinDigests.sha256, keyA); // "SHA256:<unpadded>"
    String sha256Unpadded = minaSha256.substring("SHA256:".length());
    byte[] raw = rawBytes(keyA);
    String sha256Padded = Base64.getEncoder().encodeToString(
        MessageDigest.getInstance("SHA-256").digest(raw));

    assertTrue(HostKeyFingerprint.matches(keyA, minaSha256));
    assertTrue(HostKeyFingerprint.matches(keyA, "sha256:" + sha256Unpadded));
    assertTrue(HostKeyFingerprint.matches(keyA, "SHA256:" + sha256Padded));
    assertTrue(HostKeyFingerprint.matches(keyA, sha256Unpadded));
    assertTrue(HostKeyFingerprint.matches(keyA, sha256Padded));
    assertTrue(HostKeyFingerprint.matches(keyA, HostKeyFingerprint.sha256Base64(keyA)));

    String minaMd5 = KeyUtils.getFingerPrint(BuiltinDigests.md5, keyA); // "MD5:aa:bb:..."
    String md5Colon = minaMd5.substring("MD5:".length());
    String md5Plain = md5Colon.replace(":", "");
    assertTrue(HostKeyFingerprint.matches(keyA, minaMd5));
    assertTrue(HostKeyFingerprint.matches(keyA, "md5:" + md5Plain));
    assertTrue(HostKeyFingerprint.matches(keyA, md5Colon));
    assertTrue(HostKeyFingerprint.matches(keyA, md5Colon.toUpperCase(Locale.ROOT)));
    assertTrue(HostKeyFingerprint.matches(keyA, md5Plain));

    byte[] sha1Digest = MessageDigest.getInstance("SHA-1").digest(raw);
    String sha1Colon = toColonHex(sha1Digest);
    String sha1Plain = sha1Colon.replace(":", "");
    assertTrue(HostKeyFingerprint.matches(keyA, "SHA1:" + sha1Colon));
    assertTrue(HostKeyFingerprint.matches(keyA, "SHA-1:" + sha1Colon));
    assertTrue(HostKeyFingerprint.matches(keyA, "sha1:" + sha1Plain));
    assertTrue(HostKeyFingerprint.matches(keyA, sha1Colon));
    assertTrue(HostKeyFingerprint.matches(keyA, sha1Plain.toUpperCase(Locale.ROOT)));
  }

  @Test
  void rejectsMismatchedKeysPrefixesAndMalformedInputs() throws Exception {
    byte[] rawA = rawBytes(keyA);
    String sha256A = KeyUtils.getFingerPrint(BuiltinDigests.sha256, keyA);
    String md5A = KeyUtils.getFingerPrint(BuiltinDigests.md5, keyA);
    String sha1A = "SHA1:" + toColonHex(MessageDigest.getInstance("SHA-1").digest(rawA));

    assertFalse(HostKeyFingerprint.matches(keyB, sha256A));
    assertFalse(HostKeyFingerprint.matches(keyB, md5A));
    assertFalse(HostKeyFingerprint.matches(keyB, sha1A));

    // Prefix / digest length disagreement
    assertFalse(HostKeyFingerprint.matches(keyA, "MD5:" + sha1A.substring("SHA1:".length())));
    assertFalse(HostKeyFingerprint.matches(keyA, "SHA1:" + md5A.substring("MD5:".length())));
    assertFalse(HostKeyFingerprint.matches(keyA, "SHA256:" + md5A.substring("MD5:".length())));

    // Null, blank, malformed
    assertFalse(HostKeyFingerprint.matches(null, sha256A));
    assertFalse(HostKeyFingerprint.matches(keyA, null));
    assertFalse(HostKeyFingerprint.matches(keyA, ""));
    assertFalse(HostKeyFingerprint.matches(keyA, "   "));
    assertFalse(HostKeyFingerprint.matches(keyA, "not-a-valid-fingerprint"));
    assertFalse(HostKeyFingerprint.matches(keyA, "MD5:zz:zz:zz:zz:zz:zz:zz:zz:zz:zz:zz:zz:zz:zz:zz:zz"));
    assertFalse(HostKeyFingerprint.matches(keyA, "MD5:ab::cd"));
  }

  private static byte[] rawBytes(PublicKey key) {
    ByteArrayBuffer buf = new ByteArrayBuffer();
    buf.putRawPublicKey(key);
    return buf.getCompactData();
  }

  private static String toColonHex(byte[] bytes) {
    StringBuilder sb = new StringBuilder(bytes.length * 3);
    for (int i = 0; i < bytes.length; i++) {
      if (i > 0) {
        sb.append(':');
      }
      sb.append(Character.forDigit((bytes[i] >>> 4) & 0xF, 16));
      sb.append(Character.forDigit(bytes[i] & 0xF, 16));
    }
    return sb.toString();
  }
}
