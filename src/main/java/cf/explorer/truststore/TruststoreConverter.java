package cf.explorer.truststore;

import cf.explorer.io.PasswordFile;
import cf.explorer.truststore.TruststoreService.SafeTruststoreException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.util.Arrays;
import java.util.Collection;
import java.util.Objects;

/**
 * Converts a downloaded X.509 PEM certificate bundle into a password-protected JKS truststore and
 * writes the password to a sibling {@code .password} sidecar via {@link PasswordFile}.
 */
public final class TruststoreConverter {
  public static final String DEFAULT_PASSWORD = "start123";

  public record Conversion(Path jksPath, int certificateCount, Path passwordPath) {
    public Conversion {
      Objects.requireNonNull(jksPath, "jksPath");
      Objects.requireNonNull(passwordPath, "passwordPath");
    }
  }

  private TruststoreConverter() {}

  /**
   * Computes the JKS output path next to {@code pem}: strips the last extension when its dot has
   * index greater than zero, then appends {@code .jks}.
   */
  public static Path jksPathFor(Path pem) {
    Objects.requireNonNull(pem, "pem");
    Path fileName = Objects.requireNonNull(pem.getFileName(), "pem file name");
    String name = fileName.toString();
    int dot = name.lastIndexOf('.');
    String base = dot > 0 ? name.substring(0, dot) : name;
    return pem.resolveSibling(base + ".jks");
  }

  /**
   * Parses all X.509 certificates from {@code pem}, writes them into a JKS truststore at
   * {@link #jksPathFor(Path)} protected with {@code password}, and writes the password sidecar.
   */
  public static Conversion convert(Path pem, String password) throws IOException {
    Objects.requireNonNull(pem, "pem");
    Objects.requireNonNull(password, "password");
    if (password.isEmpty()) {
      throw new SafeTruststoreException("The JKS password must not be empty.");
    }
    char[] chars = password.toCharArray();
    try {
      CertificateFactory factory = CertificateFactory.getInstance("X.509");
      KeyStore store = KeyStore.getInstance("JKS");
      store.load(null, chars);

      Collection<? extends Certificate> certificates;
      try (InputStream in = Files.newInputStream(pem)) {
        certificates = factory.generateCertificates(in);
      }
      if (certificates.isEmpty()) {
        throw new SafeTruststoreException(
            "No X.509 certificates were found in the truststore file.");
      }

      int index = 0;
      for (Certificate certificate : certificates) {
        index++;
        store.setCertificateEntry("ca-" + index, certificate);
      }

      Path jksPath = jksPathFor(pem);
      try (OutputStream out = Files.newOutputStream(jksPath)) {
        store.store(out, chars);
      }
      Path passwordPath = PasswordFile.write(jksPath, password);
      return new Conversion(jksPath, index, passwordPath);
    } catch (CertificateException ex) {
      throw new SafeTruststoreException(
          "The truststore file could not be parsed as PEM certificates.", ex);
    } catch (GeneralSecurityException ex) {
      throw new SafeTruststoreException("Could not build the JKS truststore.", ex);
    } finally {
      Arrays.fill(chars, '\0');
    }
  }
}
