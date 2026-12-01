package cf.explorer.truststore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cf.explorer.truststore.TruststoreService.SafeTruststoreException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.Base64;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TruststoreConverterTest {
  @TempDir Path temp;

  @Test
  void derivesJksPathBesideInputPem() {
    assertEquals(temp.resolve("app-ca.jks"),
        TruststoreConverter.jksPathFor(temp.resolve("app-ca.crt")));
    assertEquals(temp.resolve("bundle.jks"),
        TruststoreConverter.jksPathFor(temp.resolve("bundle")));
    assertEquals(temp.resolve(".hidden.jks"),
        TruststoreConverter.jksPathFor(temp.resolve(".hidden")));
    assertEquals(temp.resolve("app.ca.jks"),
        TruststoreConverter.jksPathFor(temp.resolve("app.ca.pem")));
  }

  @Test
  void convertsThreeCertificatePemBundleToPasswordProtectedJksWithSidecar() throws Exception {
    Path pem = temp.resolve("billing-api-20260401-ca.crt");
    Files.writeString(pem, buildPemBundle(3), StandardCharsets.UTF_8);

    String password = "custom-jks-pass!";
    TruststoreConverter.Conversion conversion = TruststoreConverter.convert(pem, password);

    Path expectedJks = temp.resolve("billing-api-20260401-ca.jks");
    Path expectedSidecar = temp.resolve("billing-api-20260401-ca.jks.password");
    assertEquals(expectedJks, conversion.jksPath());
    assertEquals(expectedSidecar, conversion.passwordPath());
    assertEquals(3, conversion.certificateCount());
    assertTrue(Files.exists(expectedJks));
    assertTrue(Files.exists(expectedSidecar));
    assertEquals(password, Files.readString(expectedSidecar, StandardCharsets.UTF_8));

    KeyStore loaded = KeyStore.getInstance("JKS");
    try (InputStream in = Files.newInputStream(expectedJks)) {
      loaded.load(in, password.toCharArray());
    }
    assertEquals(3, loaded.size());
    assertTrue(loaded.isCertificateEntry("ca-1"));
    assertTrue(loaded.isCertificateEntry("ca-2"));
    assertTrue(loaded.isCertificateEntry("ca-3"));
    assertNotNull(loaded.getCertificate("ca-1"));

    KeyStore wrongPass = KeyStore.getInstance("JKS");
    try (InputStream in = Files.newInputStream(expectedJks)) {
      assertThrows(IOException.class, () -> wrongPass.load(in, "wrong-password".toCharArray()));
    }
  }

  @Test
  void acceptsWhitespaceOnlyPasswordAndRejectsEmptyPassword() throws Exception {
    Path pem = temp.resolve("ca.pem");
    Files.writeString(pem, buildPemBundle(1), StandardCharsets.UTF_8);

    SafeTruststoreException empty = assertThrows(
        SafeTruststoreException.class, () -> TruststoreConverter.convert(pem, ""));
    assertEquals("The JKS password must not be empty.", empty.getMessage());
    assertFalse(Files.exists(temp.resolve("ca.jks")));

    TruststoreConverter.Conversion conversion = TruststoreConverter.convert(pem, "   ");
    assertEquals("   ", Files.readString(conversion.passwordPath(), StandardCharsets.UTF_8));
    assertEquals(1, conversion.certificateCount());
  }

  @Test
  void rejectsMalformedPemAndEmptyBundleWithSafeMessages() throws Exception {
    String secretPassword = "do-not-leak-password";

    Path malformed = temp.resolve("malformed.pem");
    Files.writeString(malformed, "-----BEGIN CERTIFICATE-----\nnot-valid-base64!!!\n"
        + "-----END CERTIFICATE-----\n", StandardCharsets.UTF_8);
    SafeTruststoreException parseEx = assertThrows(
        SafeTruststoreException.class, () -> TruststoreConverter.convert(malformed, secretPassword));
    assertEquals("The truststore file could not be parsed as PEM certificates.",
        parseEx.getMessage());
    assertFalse(parseEx.getMessage().contains(secretPassword));
    assertFalse(Files.exists(temp.resolve("malformed.jks")));

    Path empty = temp.resolve("empty.pem");
    Files.writeString(empty, "", StandardCharsets.UTF_8);
    SafeTruststoreException emptyEx = assertThrows(
        SafeTruststoreException.class, () -> TruststoreConverter.convert(empty, secretPassword));
    assertEquals("No X.509 certificates were found in the truststore file.", emptyEx.getMessage());
    assertFalse(emptyEx.getMessage().contains(secretPassword));
    assertFalse(Files.exists(temp.resolve("empty.jks")));
  }

  private static String buildPemBundle(int count) throws Exception {
    TrustManagerFactory tmf = TrustManagerFactory.getInstance(
        TrustManagerFactory.getDefaultAlgorithm());
    tmf.init((KeyStore) null);
    X509Certificate[] issuers = null;
    for (TrustManager tm : tmf.getTrustManagers()) {
      if (tm instanceof X509TrustManager x509) {
        issuers = x509.getAcceptedIssuers();
        break;
      }
    }
    assertNotNull(issuers);
    assertTrue(issuers.length >= count, "Expected at least " + count + " JDK CA certificates");
    StringBuilder pem = new StringBuilder();
    Base64.Encoder encoder = Base64.getMimeEncoder(64, new byte[] {'\n'});
    for (int i = 0; i < count; i++) {
      pem.append("-----BEGIN CERTIFICATE-----\n")
          .append(encoder.encodeToString(issuers[i].getEncoded()))
          .append("\n-----END CERTIFICATE-----\n");
    }
    return pem.toString();
  }
}
