package cf.explorer.export;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.config.EnvProcessor;
import cf.explorer.io.ClipboardSupport;
import java.io.IOException;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Fetches an app's environment variables, writes a {@code .env} file, and optionally copies the path. */
public final class EnvExportService {
  private static final Logger LOG = LoggerFactory.getLogger(EnvExportService.class);
  @FunctionalInterface
  public interface EnvVarFetcher {
    Map<String, String> fetchEnvironmentVariables(String appGuid)
        throws IOException, InterruptedException;
  }

  /** Fetched environment variables ready to be written once optional overrides are resolved. */
  public record Prepared(
      ApplicationCatalog.App app,
      EnvKeyNormalizer.Mode mode,
      Map<String, String> vars) {
    public Prepared {
      Objects.requireNonNull(app);
      Objects.requireNonNull(mode);
      vars = Map.copyOf(Objects.requireNonNull(vars));
    }

    /** First key matching {@code TRUSTSTORE} ignoring case in sorted order. */
    public Optional<String> truststoreKey() {
      return vars.keySet().stream()
          .filter(key -> "TRUSTSTORE".equalsIgnoreCase(key))
          .sorted()
          .findFirst();
    }

    /** Trimmed value of {@link #truststoreKey()}, or empty when absent or blank. */
    public Optional<String> truststoreRemotePath() {
      return truststoreKey()
          .map(vars::get)
          .map(String::strip)
          .filter(value -> !value.isEmpty());
    }
  }

  public record ExportResult(
      String appName,
      Path path,
      EnvKeyNormalizer.Mode mode,
      int writtenCount,
      List<String> excludedKeys,
      List<String> postProcessedKeys,
      List<EnvKeyNormalizer.Rename> renamedKeys,
      List<EnvKeyNormalizer.Collision> collisions,
      boolean clipboardRequested,
      boolean clipboardCopied,
      String truststorePath,
      String truststoreNote) {
    public ExportResult(
        String appName,
        Path path,
        EnvKeyNormalizer.Mode mode,
        int writtenCount,
        List<String> excludedKeys,
        List<String> postProcessedKeys,
        List<EnvKeyNormalizer.Rename> renamedKeys,
        List<EnvKeyNormalizer.Collision> collisions,
        boolean clipboardRequested,
        boolean clipboardCopied) {
      this(appName, path, mode, writtenCount, excludedKeys, postProcessedKeys, renamedKeys,
          collisions, clipboardRequested, clipboardCopied, null, null);
    }

    public ExportResult {
      Objects.requireNonNull(appName);
      Objects.requireNonNull(path);
      Objects.requireNonNull(mode);
      excludedKeys = List.copyOf(Objects.requireNonNull(excludedKeys));
      postProcessedKeys = List.copyOf(Objects.requireNonNull(postProcessedKeys));
      renamedKeys = List.copyOf(Objects.requireNonNull(renamedKeys));
      collisions = List.copyOf(Objects.requireNonNull(collisions));
    }
  }

  private final EnvVarFetcher fetcher;
  private final Path envsDir;
  private final List<String> excludeKeys;
  private final Map<String, EnvProcessor> postProcessors;
  private final boolean copyToClipboard;
  private final ClipboardSupport clipboard;

  public EnvExportService(EnvVarFetcher fetcher, Path envsDir, List<String> excludeKeys,
      Map<String, EnvProcessor> postProcessors, boolean copyToClipboard,
      ClipboardSupport clipboard) {
    this.fetcher = Objects.requireNonNull(fetcher);
    this.envsDir = Objects.requireNonNull(envsDir);
    this.excludeKeys = List.copyOf(Objects.requireNonNull(excludeKeys));
    this.postProcessors = Map.copyOf(Objects.requireNonNull(postProcessors));
    this.copyToClipboard = copyToClipboard;
    this.clipboard = Objects.requireNonNull(clipboard);
  }

  public Prepared prepare(ApplicationCatalog.App app, EnvKeyNormalizer.Mode mode)
      throws IOException, InterruptedException {
    Objects.requireNonNull(app);
    Objects.requireNonNull(mode);
    Map<String, String> vars = fetcher.fetchEnvironmentVariables(app.guid());
    return new Prepared(app, mode, vars != null ? vars : Map.of());
  }

  public ExportResult finish(
      Prepared prepared, Map<String, String> overrides, String truststoreNote) throws IOException {
    Objects.requireNonNull(prepared);
    Map<String, String> effectiveOverrides = overrides != null ? overrides : Map.of();
    EnvFileWriter.WriteResult written = EnvFileWriter.write(
        prepared.app(), prepared.vars(), excludeKeys, postProcessors, envsDir,
        prepared.mode(), LocalDateTime.now(), effectiveOverrides);
    boolean copied = copyToClipboard && clipboard.copy(written.path().toAbsolutePath().toString());
    String truststorePath = prepared.truststoreKey()
        .map(effectiveOverrides::get)
        .orElse(null);
    LOG.info(
        "Exported environment for app {} ({}) to {}: mode={} written={} renamed={} collisions={} excluded={} postProcessed={} clipboardCopied={}",
        prepared.app().name(), prepared.app().guid(), written.path(), prepared.mode(),
        written.writtenCount(), written.renamedKeys().size(), written.collisions().size(),
        written.excludedKeys().size(), written.postProcessedKeys().size(), copied);
    return new ExportResult(prepared.app().name(), written.path(), prepared.mode(),
        written.writtenCount(), written.excludedKeys(), written.postProcessedKeys(),
        written.renamedKeys(), written.collisions(), copyToClipboard, copied,
        truststorePath, truststoreNote);
  }

  public ExportResult export(ApplicationCatalog.App app) throws IOException, InterruptedException {
    return export(app, EnvKeyNormalizer.Mode.RAW);
  }

  public ExportResult export(ApplicationCatalog.App app, EnvKeyNormalizer.Mode mode)
      throws IOException, InterruptedException {
    return finish(prepare(app, mode), Map.of(), null);
  }
}
