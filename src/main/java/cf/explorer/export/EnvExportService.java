package cf.explorer.export;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.config.EnvProcessor;
import cf.explorer.io.ClipboardSupport;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
      boolean clipboardCopied) {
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

  public ExportResult export(ApplicationCatalog.App app) throws IOException, InterruptedException {
    return export(app, EnvKeyNormalizer.Mode.RAW);
  }

  public ExportResult export(ApplicationCatalog.App app, EnvKeyNormalizer.Mode mode)
      throws IOException, InterruptedException {
    Objects.requireNonNull(app);
    Objects.requireNonNull(mode);
    Map<String, String> vars = fetcher.fetchEnvironmentVariables(app.guid());
    EnvFileWriter.WriteResult written =
        EnvFileWriter.write(app, vars, excludeKeys, postProcessors, envsDir, mode);
    boolean copied = copyToClipboard && clipboard.copy(written.path().toAbsolutePath().toString());
    LOG.info(
        "Exported environment for app {} ({}) to {}: mode={} written={} renamed={} collisions={} excluded={} postProcessed={} clipboardCopied={}",
        app.name(), app.guid(), written.path(), mode, written.writtenCount(),
        written.renamedKeys().size(), written.collisions().size(),
        written.excludedKeys().size(), written.postProcessedKeys().size(), copied);
    return new ExportResult(app.name(), written.path(), mode, written.writtenCount(),
        written.excludedKeys(), written.postProcessedKeys(), written.renamedKeys(),
        written.collisions(), copyToClipboard, copied);
  }
}
