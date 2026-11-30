package cf.explorer.export;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Validates POSIX/bash shell variable names and plans collision-safe Spring-style normalization for
 * {@code .env} exports.
 *
 * <p>Valid shell identifiers ({@code [A-Za-z_][A-Za-z0-9_]*}) are left untouched. Invalid names are
 * converted to Spring Boot environment variable style (for example, {@code my.app-url} to
 * {@code MY_APPURL}). Whenever a normalized name would collide with an existing valid key or with
 * another normalized key, conflicting keys are kept unchanged and reported in {@link Plan#collisions()}.
 */
public final class EnvKeyNormalizer {
  private EnvKeyNormalizer() {}

  /** Export naming strategy chosen by the user. */
  public enum Mode {
    /** Preserve Cloud Foundry variable names exactly as stored. */
    RAW,
    /** Keep valid shell identifiers; normalize invalid keys to Spring-style environment names. */
    NORMALIZED
  }

  /** An environment key renamed during normalized export. */
  public record Rename(String originalKey, String normalizedKey) {
    public Rename {
      Objects.requireNonNull(originalKey);
      Objects.requireNonNull(normalizedKey);
    }
  }

  /** An invalid environment key left unchanged because its normalized candidate collided. */
  public record Collision(String originalKey, String candidateKey) {
    public Collision {
      Objects.requireNonNull(originalKey);
      Objects.requireNonNull(candidateKey);
    }
  }

  /**
   * Collision-safe naming decisions for a set of original keys.
   *
   * <p>{@code outputKeys} maps every input key to the key name written to the {@code .env} file.
   * {@code renames} lists every key whose output name changed, and {@code collisions} lists every
   * key left unchanged because its normalized candidate collided with another key.
   */
  public record Plan(
      Map<String, String> outputKeys,
      List<Rename> renames,
      List<Collision> collisions) {
    public Plan {
      outputKeys = Collections.unmodifiableMap(
          new LinkedHashMap<>(Objects.requireNonNull(outputKeys)));
      renames = List.copyOf(Objects.requireNonNull(renames));
      collisions = List.copyOf(Objects.requireNonNull(collisions));
    }

    public String outputKeyFor(String originalKey) {
      Objects.requireNonNull(originalKey);
      return outputKeys.getOrDefault(originalKey, originalKey);
    }

    public boolean hasRenames() {
      return !renames.isEmpty();
    }

    public boolean hasCollisions() {
      return !collisions.isEmpty();
    }
  }

  /** Returns {@code true} when {@code key} is a valid POSIX/bash shell variable identifier. */
  public static boolean isValidShellIdentifier(String key) {
    if (key == null || key.isEmpty()) {
      return false;
    }
    char first = key.charAt(0);
    if (!isAsciiLetter(first) && first != '_') {
      return false;
    }
    for (int i = 1; i < key.length(); i++) {
      char c = key.charAt(i);
      if (!isAsciiLetter(c) && !isAsciiDigit(c) && c != '_') {
        return false;
      }
    }
    return true;
  }

  /**
   * Returns {@code key} unchanged when it is already a valid shell identifier; otherwise converts
   * it to a Spring-style uppercase shell identifier (removing hyphens, mapping dots and other
   * non-alphanumeric separators to underscores, uppercasing ASCII letters, and prefixing an
   * underscore if the result would start with a digit). Returns {@code key} unchanged if no valid
   * shell identifier can be derived.
   */
  public static String normalize(String key) {
    Objects.requireNonNull(key);
    if (isValidShellIdentifier(key)) {
      return key;
    }
    StringBuilder sb = new StringBuilder(key.length() + 1);
    for (int i = 0; i < key.length(); i++) {
      char c = key.charAt(i);
      if (c == '-') {
        continue;
      }
      if (isAsciiLetter(c)) {
        sb.append(toAsciiUpper(c));
      } else if (isAsciiDigit(c)) {
        sb.append(c);
      } else if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '_') {
        sb.append('_');
      } else if (c == '_' && sb.isEmpty()) {
        sb.append('_');
      }
    }
    if (sb.length() > 1 && sb.charAt(sb.length() - 1) == '_' && !key.endsWith("_")) {
      sb.setLength(sb.length() - 1);
    }
    if (sb.isEmpty()) {
      return key;
    }
    if (isAsciiDigit(sb.charAt(0))) {
      sb.insert(0, '_');
    }
    String candidate = sb.toString();
    return isValidShellIdentifier(candidate) ? candidate : key;
  }

  /** Builds a normalized, collision-safe plan for {@code keys}. */
  public static Plan plan(Collection<String> keys) {
    return plan(keys, Mode.NORMALIZED);
  }

  /** Builds a naming plan for {@code keys} under the selected {@code mode}. */
  public static Plan plan(Collection<String> keys, Mode mode) {
    Objects.requireNonNull(keys);
    Objects.requireNonNull(mode);
    List<String> sortedKeys = keys.stream()
        .map(Objects::requireNonNull)
        .distinct()
        .sorted()
        .toList();

    Map<String, String> outputKeys = new LinkedHashMap<>();
    if (mode == Mode.RAW) {
      for (String key : sortedKeys) {
        outputKeys.put(key, key);
      }
      return new Plan(outputKeys, List.of(), List.of());
    }

    Map<String, String> candidates = new LinkedHashMap<>();
    Map<String, Integer> targetCounts = new LinkedHashMap<>();
    for (String key : sortedKeys) {
      String candidate = isValidShellIdentifier(key) ? key : normalize(key);
      candidates.put(key, candidate);
      targetCounts.merge(candidate, 1, Integer::sum);
    }

    List<Rename> renames = new ArrayList<>();
    List<Collision> collisions = new ArrayList<>();
    for (String key : sortedKeys) {
      String candidate = candidates.get(key);
      if (isValidShellIdentifier(key) || candidate.equals(key)) {
        outputKeys.put(key, key);
      } else if (targetCounts.getOrDefault(candidate, 0) > 1) {
        outputKeys.put(key, key);
        collisions.add(new Collision(key, candidate));
      } else {
        outputKeys.put(key, candidate);
        renames.add(new Rename(key, candidate));
      }
    }
    return new Plan(outputKeys, renames, collisions);
  }

  private static boolean isAsciiLetter(char c) {
    return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
  }

  private static boolean isAsciiDigit(char c) {
    return c >= '0' && c <= '9';
  }

  private static char toAsciiUpper(char c) {
    return (c >= 'a' && c <= 'z') ? (char) (c - 'a' + 'A') : c;
  }
}
