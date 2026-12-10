package cf.explorer.ui;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.richText;

import cf.explorer.catalog.AppStatus;
import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.catalog.CloudFoundryCatalogClient.InstanceInfo;
import cf.explorer.catalog.CloudFoundryCatalogClient.RouteInfo;
import cf.explorer.info.AppInfoService;
import cf.explorer.model.Activity;
import cf.explorer.model.ShellPage;
import cf.explorer.truststore.TruststoreService.SafeTruststoreException;
import dev.tamboui.layout.Rect;
import dev.tamboui.style.Color;
import dev.tamboui.style.Style;
import dev.tamboui.terminal.Frame;
import dev.tamboui.text.Line;
import dev.tamboui.text.Span;
import dev.tamboui.text.Text;
import dev.tamboui.toolkit.element.Element;
import dev.tamboui.toolkit.element.RenderContext;
import dev.tamboui.toolkit.element.Size;
import dev.tamboui.toolkit.element.StyledElement;
import dev.tamboui.toolkit.event.EventResult;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/**
 * Detailed view of one app. Catalog fields show immediately; instances, routes and the SSH-read
 * pom.properties and manifest load independently on the worker, and a failure in one never affects the others.
 */
public final class InfoPage implements ShellPage {
  private static final Logger LOG = LoggerFactory.getLogger(InfoPage.class);
  private static final Style LABEL = Style.create().fg(Color.GRAY);
  private static final Style VALUE = Style.create().fg(Color.BRIGHT_WHITE);
  private static final Style HEADING = Style.create().fg(Color.LIGHT_CYAN).bold();
  private static final Style WARN = Style.create().fg(Color.LIGHT_YELLOW);
  private static final Style GOOD = Style.create().fg(Color.LIGHT_GREEN);
  private static final Style DIM = Style.create().fg(Color.GRAY);

  @FunctionalInterface
  private interface Loader<T> {
    T load() throws Exception;
  }

  private enum Phase { LOADING, READY, FAILED }

  /** Mutated only on the render thread. */
  private static final class Section<T> {
    Phase phase = Phase.LOADING;
    T value;
    String error;
  }

  private final ApplicationCatalog.App app;
  private final AppInfoService service;
  private final Executor worker;
  private final Consumer<Runnable> dispatch;
  private final Section<List<InstanceInfo>> instances = new Section<>();
  private final Section<List<RouteInfo>> routes = new Section<>();
  private final Section<AppInfoService.BuildFiles> files = new Section<>();
  private final Activity activity = Activity.start("Loading app info");
  private int scroll;
  private int pageSize = 10;

  public InfoPage(ApplicationCatalog.App app, AppInfoService service, Executor worker,
      Consumer<Runnable> dispatch) {
    this.app = Objects.requireNonNull(app);
    this.service = Objects.requireNonNull(service);
    this.worker = Objects.requireNonNull(worker);
    this.dispatch = Objects.requireNonNull(dispatch);
  }

  /** Starts the three independent loads; call once on the render thread after opening the page. */
  public void start() {
    load(instances, () -> service.instances(app));
    load(routes, () -> service.routes(app));
    load(files, () -> service.buildFiles(app));
  }

  private <T> void load(Section<T> section, Loader<T> loader) {
    try {
      worker.execute(() -> {
        try (var opMdc = MDC.putCloseable("op", "info");
             var appMdc = MDC.putCloseable("app", app.name())) {
          T value = loader.load();
          finish(section, value, null);
        } catch (InterruptedException ex) {
          Thread.currentThread().interrupt();
        } catch (Exception ex) {
          LOG.warn("Info section failed for {} ({})", app.name(), app.guid(), ex);
          finish(section, null, message(ex));
        }
      });
    } catch (RejectedExecutionException ex) {
      finish(section, null, "The background worker is unavailable.");
    }
  }

  private <T> void finish(Section<T> section, T value, String error) {
    try {
      dispatch.accept(() -> {
        section.value = value;
        section.error = error;
        section.phase = error == null ? Phase.READY : Phase.FAILED;
      });
    } catch (RuntimeException ex) {
      LOG.warn("Render dispatch failed", ex);
    }
  }

  private static String message(Exception ex) {
    return ex instanceof SafeTruststoreException ? ex.getMessage() : ErrorMessages.describe(ex);
  }

  @Override
  public Activity activity() {
    boolean pending = instances.phase == Phase.LOADING || routes.phase == Phase.LOADING
        || files.phase == Phase.LOADING;
    return pending ? activity : null;
  }

  @Override
  public EventResult handleKey(KeyEvent event) {
    if (event.isKey(KeyCode.UP)) {
      scroll = Math.max(0, scroll - 1);
    } else if (event.isKey(KeyCode.DOWN)) {
      scroll++;
    } else if (event.isKey(KeyCode.PAGE_UP)) {
      scroll = Math.max(0, scroll - pageSize);
    } else if (event.isKey(KeyCode.PAGE_DOWN)) {
      scroll += pageSize;
    } else if (event.isKey(KeyCode.HOME)) {
      scroll = 0;
    } else if (event.isKey(KeyCode.END)) {
      scroll = Integer.MAX_VALUE / 2;
    } else {
      return EventResult.UNHANDLED;
    }
    return EventResult.HANDLED;
  }

  @Override
  public Element render() {
    return new InfoLayout().fill();
  }

  private final class InfoLayout extends StyledElement<InfoLayout> {
    @Override
    public Size preferredSize(int width, int height, RenderContext context) {
      return Size.UNKNOWN;
    }

    @Override
    protected void renderContent(Frame frame, Rect area, RenderContext context) {
      context.renderChild(renderInfo(area.width(), area.height()), frame, area);
    }
  }

  private Element renderInfo(int width, int height) {
    List<Line> lines = lines(Math.max(20, width - 4));
    pageSize = Math.max(1, height - 2);
    scroll = Math.max(0, Math.min(scroll, Math.max(0, lines.size() - pageSize)));
    int end = Math.min(lines.size(), scroll + pageSize);
    List<Element> rows = new ArrayList<>();
    for (Line line : lines.subList(scroll, end)) {
      rows.add(richText(Text.from(line)));
    }
    String title = " Info: " + app.name() + (lines.size() > pageSize
        ? "  lines " + (scroll + 1) + "-" + end + "/" + lines.size() + "  (Up/Down to scroll) "
        : " ");
    return panel(column(rows.toArray(Element[]::new)))
        .title(title).rounded().borderColor(Color.CYAN).fill();
  }

  List<Line> lines(int width) {
    List<Line> out = new ArrayList<>();
    out.add(heading("Application", null));
    String state = app.state() != null ? app.state() : "-";
    if (instances.phase == Phase.READY && AppStatus.needsInstanceStates(app)) {
      state += "  (" + AppStatus.fromInstanceStates(
          instances.value.stream().map(InstanceInfo::state).toList()).label() + ")";
    }
    kv(out, "App", app.name() + "   " + state, width);
    kv(out, "Org", app.orgName() + "   " + app.orgGuid(), width);
    kv(out, "Space", app.spaceName() + "   " + app.spaceGuid(), width);
    kv(out, "GUID", app.guid(), width);
    kv(out, "Dates", "created " + date(app.createdAt()) + "   updated " + date(app.updatedAt()),
        width);

    out.add(heading("Instances", instances));
    section(out, instances, "instances", width, value -> {
      if (value.isEmpty()) {
        out.add(note("  No instances reported.", DIM));
      }
      for (InstanceInfo instance : value) {
        out.add(plain("  " + instanceLine(instance), width, VALUE));
      }
    });

    out.add(heading("Routes", routes));
    section(out, routes, "routes", width, value -> {
      if (value.isEmpty()) {
        out.add(note("  No routes mapped.", DIM));
      }
      for (RouteInfo route : value) {
        out.add(plain("  " + route.url()
            + (route.protocol() != null ? "  (" + route.protocol() + ")" : ""), width, VALUE));
      }
    });

    out.add(heading("Build files", files));
    section(out, files, "build files", width, value -> buildFileLines(out, value, width));
    return out;
  }

  private static String date(String value) {
    return value != null && value.length() >= 10 ? value.substring(0, 10) : "-";
  }

  private <T> void section(List<Line> out, Section<T> section, String what, int width,
      Consumer<T> body) {
    switch (section.phase) {
      case LOADING -> out.add(note("  Loading " + what + "...", DIM));
      case FAILED -> out.add(plain("  " + section.error, width, WARN));
      case READY -> body.accept(section.value);
    }
  }

  private void buildFileLines(List<Line> out, AppInfoService.BuildFiles value, int width) {
    fileLines(out, "pom.properties", value.pomProperties(), false, width);
    fileLines(out, "MANIFEST.MF", value.manifest(), true, width);
    boolean missing = value.pomProperties() == null || value.manifest() == null;
    if (missing && !value.archives().isEmpty()) {
      out.add(plain("  The app is packaged as " + String.join(", ", value.archives())
          + "; files inside an archive cannot be read with basic shell tools.", width, DIM));
    }
  }

  private void fileLines(List<Line> out, String name, AppInfoService.BuildFile file,
      boolean manifest, int width) {
    if (file == null) {
      out.add(note("  " + name + ": not found", DIM));
      return;
    }
    out.add(Line.from(Span.styled("  " + name, GOOD),
        Span.styled("  " + fit(file.path(), Math.max(10, width - name.length() - 4)), DIM)));
    List<AppInfoService.Attribute> entries = manifest
        ? AppInfoService.parseManifest(file.content())
        : AppInfoService.parseProperties(file.content());
    if (entries.isEmpty()) {
      rawLines(out, file.content(), width);
    }
    int nameWidth = Math.min(32, entries.stream().mapToInt(e -> e.name().length()).max().orElse(0));
    for (AppInfoService.Attribute entry : entries) {
      String key = fit(entry.name(), nameWidth);
      String value = fit(entry.value(), Math.max(10, width - nameWidth - 6));
      out.add(Line.from(Span.styled(String.format("    %-" + nameWidth + "s  ", key), LABEL),
          Span.styled(value, VALUE)));
    }
    if (file.truncated()) {
      out.add(note("    (output truncated)", WARN));
    }
  }

  private static void rawLines(List<Line> out, String content, int width) {
    for (String line : content.stripTrailing().split("\n", -1)) {
      for (String part : wrap(line, Math.max(10, width - 4))) {
        out.add(Line.from(Span.styled("    " + part, VALUE)));
      }
    }
  }

  private static List<String> wrap(String line, int width) {
    List<String> parts = new ArrayList<>();
    if (line.isEmpty()) {
      parts.add("");
    }
    for (int i = 0; i < line.length(); i += width) {
      parts.add(line.substring(i, Math.min(line.length(), i + width)));
    }
    return parts;
  }

  private Line heading(String title, Section<?> section) {
    String suffix = section != null && section.phase == Phase.LOADING
        ? "  " + LoadingView.glyph(activity) : "";
    return Line.from(Span.styled(" " + title + suffix, HEADING));
  }

  private static Line note(String text, Style style) {
    return Line.from(Span.styled(text, style));
  }

  private static Line plain(String text, int width, Style style) {
    return Line.from(Span.styled(fit(text, width), style));
  }

  private static void kv(List<Line> out, String label, String value, int width) {
    out.add(Line.from(Span.styled(String.format("  %-6s ", label), LABEL),
        Span.styled(fit(value != null && !value.isBlank() ? value : "-", width - 9), VALUE)));
  }

  private static String fit(String text, int width) {
    return text.length() <= width ? text : text.substring(0, Math.max(1, width - 1)) + "\u2026";
  }

  static String instanceLine(InstanceInfo instance) {
    StringBuilder sb = new StringBuilder("#").append(instance.index()).append("  ")
        .append(instance.state() != null ? instance.state() : "UNKNOWN");
    if (instance.uptimeSeconds() >= 0) {
      sb.append("  up ").append(duration(instance.uptimeSeconds()));
    }
    if (instance.cpuFraction() >= 0) {
      sb.append(String.format(Locale.ROOT, "  cpu %.1f%%", instance.cpuFraction() * 100));
    }
    if (instance.memUsedBytes() >= 0) {
      sb.append("  mem ").append(bytes(instance.memUsedBytes()));
      if (instance.memQuotaBytes() > 0) {
        sb.append(" / ").append(bytes(instance.memQuotaBytes()));
      }
    }
    if (instance.diskUsedBytes() >= 0) {
      sb.append("  disk ").append(bytes(instance.diskUsedBytes()));
      if (instance.diskQuotaBytes() > 0) {
        sb.append(" / ").append(bytes(instance.diskQuotaBytes()));
      }
    }
    return sb.toString();
  }

  static String bytes(long value) {
    if (value < 1024) {
      return value + " B";
    }
    String[] units = {"KB", "MB", "GB", "TB"};
    double scaled = value;
    int unit = -1;
    while (scaled >= 1024 && unit < units.length - 1) {
      scaled /= 1024;
      unit++;
    }
    return String.format(Locale.ROOT, "%.1f %s", scaled, units[unit]);
  }

  static String duration(long seconds) {
    long days = seconds / 86_400;
    long hours = seconds % 86_400 / 3_600;
    long minutes = seconds % 3_600 / 60;
    if (days > 0) {
      return days + "d " + hours + "h";
    }
    if (hours > 0) {
      return hours + "h " + minutes + "m";
    }
    return minutes > 0 ? minutes + "m " + seconds % 60 + "s" : seconds + "s";
  }
}
