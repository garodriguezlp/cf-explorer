package cf.explorer.truststore;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.util.Base64;
import java.util.Locale;
import org.apache.sshd.common.util.buffer.ByteArrayBuffer;

/**
 * Verifies an SSH server host key against the fingerprint advertised by Cloud Foundry.
 *
 * <p>Accepts MD5 (16 bytes) and SHA-1 (20 bytes) as plain or colon-separated hex, and SHA-256
 * (32 bytes) as padded or unpadded Base64. Optional {@code MD5:}, {@code SHA1:}, and
 * {@code SHA256:} prefixes must agree with the decoded digest length.
 */
public final class HostKeyFingerprint {
  private HostKeyFingerprint() {}

  /** Returns {@code true} if {@code key} matches {@code expectedFingerprint}. */
  public static boolean matches(PublicKey key, String expectedFingerprint) {
    if (key == null || expectedFingerprint == null) {
      return false;
    }
    String trimmed = expectedFingerprint.strip();
    if (trimmed.isEmpty()) {
      return false;
    }

    String algorithm = null;
    String body = trimmed;
    int colon = trimmed.indexOf(':');
    if (colon > 0) {
      String prefix = trimmed.substring(0, colon).toUpperCase(Locale.ROOT);
      if ("MD5".equals(prefix)) {
        algorithm = "MD5";
        body = trimmed.substring(colon + 1);
      } else if ("SHA1".equals(prefix) || "SHA-1".equals(prefix)) {
        algorithm = "SHA-1";
        body = trimmed.substring(colon + 1);
      } else if ("SHA256".equals(prefix) || "SHA-256".equals(prefix)) {
        algorithm = "SHA-256";
        body = trimmed.substring(colon + 1);
      }
    }

    if (body.isEmpty()) {
      return false;
    }

    byte[] expectedBytes;
    if ("MD5".equals(algorithm)) {
      expectedBytes = decodeHex(body);
      if (expectedBytes == null || expectedBytes.length != 16) {
        return false;
      }
    } else if ("SHA-1".equals(algorithm)) {
      expectedBytes = decodeHex(body);
      if (expectedBytes == null || expectedBytes.length != 20) {
        return false;
      }
    } else if ("SHA-256".equals(algorithm)) {
      expectedBytes = decodeBase64(body);
      if (expectedBytes == null || expectedBytes.length != 32) {
        return false;
      }
    } else {
      byte[] hex = decodeHex(body);
      if (hex != null && hex.length == 16) {
        algorithm = "MD5";
        expectedBytes = hex;
      } else if (hex != null && hex.length == 20) {
        algorithm = "SHA-1";
        expectedBytes = hex;
      } else {
        byte[] b64 = decodeBase64(body);
        if (b64 != null && b64.length == 32) {
          algorithm = "SHA-256";
          expectedBytes = b64;
        } else {
          return false;
        }
      }
    }

    byte[] actual = digest(rawKeyBytes(key), algorithm);
    return MessageDigest.isEqual(actual, expectedBytes);
  }

  /** Computes the unpadded Base64 SHA-256 fingerprint of {@code key} (Cloud Foundry v3 format). */
  public static String sha256Base64(PublicKey key) {
    return Base64.getEncoder().withoutPadding().encodeToString(
        digest(rawKeyBytes(key), "SHA-256"));
  }

  /** Computes the colon-separated lowercase hex MD5 fingerprint of {@code key} for diagnostics. */
  public static String md5ColonHex(PublicKey key) {
    return toColonHex(digest(rawKeyBytes(key), "MD5"));
  }

  /** Computes the colon-separated lowercase hex SHA-1 fingerprint of {@code key} for diagnostics. */
  public static String sha1ColonHex(PublicKey key) {
    return toColonHex(digest(rawKeyBytes(key), "SHA-1"));
  }

  /**
   * Summarizes the prefix and character length of a published fingerprint string for diagnostics.
   */
  public static String describeFormat(String expectedFingerprint) {
    if (expectedFingerprint == null) {
      return "<null>";
    }
    String trimmed = expectedFingerprint.strip();
    if (trimmed.isEmpty()) {
      return "<blank>";
    }
    int colon = trimmed.indexOf(':');
    String prefix = colon > 0 && colon <= 8 ? trimmed.substring(0, colon) : "none";
    return "prefix=" + prefix + ",len=" + trimmed.length();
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

  private static byte[] rawKeyBytes(PublicKey key) {
    ByteArrayBuffer buffer = new ByteArrayBuffer();
    buffer.putRawPublicKey(key);
    return buffer.getCompactData();
  }

  private static byte[] digest(byte[] data, String algorithm) {
    try {
      return MessageDigest.getInstance(algorithm).digest(data);
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("Missing MessageDigest algorithm: " + algorithm, ex);
    }
  }

  private static byte[] decodeHex(String text) {
    String normalized;
    if (text.indexOf(':') >= 0) {
      String[] parts = text.split(":", -1);
      StringBuilder sb = new StringBuilder(parts.length * 2);
      for (String part : parts) {
        if (part.length() != 2) {
          return null;
        }
        sb.append(part);
      }
      normalized = sb.toString();
    } else {
      normalized = text;
    }
    if (normalized.isEmpty() || (normalized.length() & 1) != 0) {
      return null;
    }
    byte[] out = new byte[normalized.length() / 2];
    for (int i = 0; i < out.length; i++) {
      int hi = Character.digit(normalized.charAt(i * 2), 16);
      int lo = Character.digit(normalized.charAt(i * 2 + 1), 16);
      if (hi < 0 || lo < 0) {
        return null;
      }
      out[i] = (byte) ((hi << 4) | lo);
    }
    return out;
  }

  private static byte[] decodeBase64(String text) {
    if (text.indexOf(':') >= 0 || text.chars().anyMatch(Character::isWhitespace)) {
      return null;
    }
    int mod = text.length() % 4;
    if (mod == 1) {
      return null;
    }
    String padded = mod == 0 ? text : text + "=".repeat(4 - mod);
    try {
      return Base64.getDecoder().decode(padded);
    } catch (IllegalArgumentException ex) {
      return null;
    }
  }
}
