package cf.explorer.export;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.config.EnvProcessor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Formats and writes Cloud Foundry application environment variables to a shell-sourceable
 * {@code .env} file.
 */
public final class EnvFileWriter {
  private static final DateTimeFormatter TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

  private EnvFileWriter() {}

  public record WriteResult(
      Path path,
      EnvKeyNormalizer.Mode mode,
      int writtenCount,
      List<String> excludedKeys,
      List<String> postProcessedKeys,
      List<EnvKeyNormalizer.Rename> renamedKeys,
      List<EnvKeyNormalizer.Collision> collisions) {
    public WriteResult {
      Objects.requireNonNull(path);
      Objects.requireNonNull(mode);
      excludedKeys = List.copyOf(Objects.requireNonNull(excludedKeys));
      postProcessedKeys = List.copyOf(Objects.requireNonNull(postProcessedKeys));
      renamedKeys = List.copyOf(Objects.requireNonNull(renamedKeys));
      collisions = List.copyOf(Objects.requireNonNull(collisions));
    }
  }

  public static WriteResult write(ApplicationCatalog.App app, Map<String, String> vars,
      List<String> excludeKeys, Map<String, EnvProcessor> postProcessors, Path envsDir)
      throws IOException {
    return write(app, vars, excludeKeys, postProcessors, envsDir, EnvKeyNormalizer.Mode.RAW,
        LocalDateTime.now());
  }

  public static WriteResult write(ApplicationCatalog.App app, Map<String, String> vars,
      List<String> excludeKeys, Map<String, EnvProcessor> postProcessors, Path envsDir,
      LocalDateTime timestamp) throws IOException {
    return write(app, vars, excludeKeys, postProcessors, envsDir, EnvKeyNormalizer.Mode.RAW,
        timestamp);
  }

  public static WriteResult write(ApplicationCatalog.App app, Map<String, String> vars,
      List<String> excludeKeys, Map<String, EnvProcessor> postProcessors, Path envsDir,
      EnvKeyNormalizer.Mode mode) throws IOException {
    return write(app, vars, excludeKeys, postProcessors, envsDir, mode, LocalDateTime.now());
  }

  public static WriteResult write(ApplicationCatalog.App app, Map<String, String> vars,
      List<String> excludeKeys, Map<String, EnvProcessor> postProcessors, Path envsDir,
      EnvKeyNormalizer.Mode mode, LocalDateTime timestamp) throws IOException {
    return write(app, vars, excludeKeys, postProcessors, envsDir, mode, timestamp, Map.of());
  }

  public static WriteResult write(ApplicationCatalog.App app, Map<String, String> vars,
      List<String> excludeKeys, Map<String, EnvProcessor> postProcessors, Path envsDir,
      EnvKeyNormalizer.Mode mode, LocalDateTime timestamp, Map<String, String> overrides)
      throws IOException {
    Objects.requireNonNull(app);
    Objects.requireNonNull(excludeKeys);
    Objects.requireNonNull(postProcessors);
    Objects.requireNonNull(envsDir);
    Objects.requireNonNull(mode);
    Objects.requireNonNull(timestamp);
    Objects.requireNonNull(overrides);

    String safeName = sanitizeFilename(app.name());
    Files.createDirectories(envsDir);
    String suffix = mode == EnvKeyNormalizer.Mode.NORMALIZED ? "-normalized.env" : ".env";
    Path path = envsDir.resolve(safeName + "-" + TIMESTAMP.format(timestamp) + suffix);

    Map<String, String> entries = vars != null ? vars : Map.of();
    List<String> actualExcluded = entries.keySet().stream()
        .filter(key -> excludeKeys.contains(key) && !overrides.containsKey(key))
        .sorted().toList();
    List<Map.Entry<String, String>> retainedEntries = entries.entrySet().stream()
        .filter(entry -> overrides.containsKey(entry.getKey())
            || !excludeKeys.contains(entry.getKey()))
        .toList();

    EnvKeyNormalizer.Plan plan = EnvKeyNormalizer.plan(
        retainedEntries.stream().map(Map.Entry::getKey).toList(), mode);

    List<Map.Entry<String, String>> entriesToWrite = retainedEntries.stream()
        .sorted(Comparator
            .comparing((Map.Entry<String, String> entry) -> plan.outputKeyFor(entry.getKey()))
            .thenComparing(entry -> entry.getKey()))
        .toList();
    List<String> actualPostProcessed = entriesToWrite.stream()
        .filter(entry -> !overrides.containsKey(entry.getKey())
            && postProcessors.containsKey(entry.getKey()))
        .map(Map.Entry::getKey).sorted().toList();

    String content = entriesToWrite.stream()
        .map(entry -> {
          String originalKey = entry.getKey();
          String outputKey = plan.outputKeyFor(originalKey);
          if (overrides.containsKey(originalKey)) {
            return outputKey + "=" + wrapInSingleQuotes(overrides.get(originalKey));
          }
          return formatEntry(outputKey, originalKey, entry.getValue(), postProcessors);
        })
        .collect(Collectors.joining("\n"));
    Files.writeString(path, content.isEmpty() ? "" : content + "\n", StandardCharsets.UTF_8);
    return new WriteResult(path, mode, entriesToWrite.size(), actualExcluded, actualPostProcessed,
        plan.renames(), plan.collisions());
  }

  public static String sanitizeFilename(String name) {
    String sanitized = name.replaceAll("[^A-Za-z0-9._-]", "-").replaceAll("-+", "-");
    return sanitized.isBlank() ? "app" : sanitized;
  }

  static String formatEntry(String key, String value, Map<String, EnvProcessor> postProcessors) {
    return formatEntry(key, key, value, postProcessors);
  }

  static String formatEntry(String outputKey, String originalKey, String value,
      Map<String, EnvProcessor> postProcessors) {
    EnvProcessor processor = postProcessors.get(originalKey);
    if (processor != null) {
      return outputKey + "=" + wrapInSingleQuotes(processor.process(value));
    }
    return outputKey + "=" + escapeEnvValue(value);
  }

  public static String escapeEnvValue(String value) {
    if (value == null || value.isEmpty()) {
      return "''";
    }
    String stripped = value.replaceAll("^\"+|\"+$", "");
    return wrapInSingleQuotes(stripped);
  }

  public static String wrapInSingleQuotes(String value) {
    if (value == null || value.isEmpty()) {
      return "''";
    }
    return "'" + value.replace("'", "'\\''") + "'";
  }
}
