package cf.explorer.catalog;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Point-in-time runtime status of an app, derived from its requested state and, for started apps,
 * the per-instance states of its web process. It is a snapshot, not a live value.
 */
public record AppStatus(Kind kind, int running, int total) {
  public enum Kind {
    STOPPED, RUNNING, STARTING, DEGRADED, CRASHED, UNKNOWN
  }

  public static final AppStatus STOPPED = new AppStatus(Kind.STOPPED, 0, 0);
  public static final AppStatus UNKNOWN = new AppStatus(Kind.UNKNOWN, 0, 0);

  public AppStatus {
    Objects.requireNonNull(kind);
  }

  /** True when the requested state is STARTED, so runtime status needs instance data. */
  public static boolean needsInstanceStates(ApplicationCatalog.App app) {
    return "STARTED".equalsIgnoreCase(app.state());
  }

  /**
   * Derives the status of a STARTED app from its instance states ({@code RUNNING}, {@code
   * STARTING}, {@code CRASHED}, {@code DOWN}, ...). No instance data means {@link #UNKNOWN}: the
   * app is never assumed to be down.
   */
  public static AppStatus fromInstanceStates(List<String> instanceStates) {
    if (instanceStates == null || instanceStates.isEmpty()) {
      return UNKNOWN;
    }
    int total = instanceStates.size();
    int running = 0;
    boolean crashed = false;
    boolean starting = false;
    for (String state : instanceStates) {
      String normalized = state == null ? "" : state.toUpperCase(Locale.ROOT);
      switch (normalized) {
        case "RUNNING" -> running++;
        case "CRASHED" -> crashed = true;
        case "STARTING" -> starting = true;
        default -> { }
      }
    }
    Kind kind = crashed ? Kind.CRASHED
        : running == total ? Kind.RUNNING
        : starting ? Kind.STARTING
        : Kind.DEGRADED;
    return new AppStatus(kind, running, total);
  }

  /** Short text label; the running/desired ratio is shown whenever it is not fully healthy. */
  public String label() {
    String name = kind.name();
    return switch (kind) {
      case CRASHED, STARTING, DEGRADED -> name + " " + running + "/" + total;
      default -> name;
    };
  }
}
