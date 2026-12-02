package cf.explorer.logs;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/** Bounded time-window presets for quick inspection of recent application logs. */
public enum LogWindow {
  LAST_5_MINUTES(
      "Last 5 minutes",
      "Last 5 minutes (default)",
      Duration.ofMinutes(5),
      "No log entries in the last 5 minutes."),
  LAST_15_MINUTES(
      "Last 15 minutes",
      "Last 15 minutes",
      Duration.ofMinutes(15),
      "No log entries in the last 15 minutes."),
  LAST_30_MINUTES(
      "Last 30 minutes",
      "Last 30 minutes",
      Duration.ofMinutes(30),
      "No log entries in the last 30 minutes."),
  FULL_BUFFER(
      "Full buffer",
      "Full buffer (warning: may be large)",
      null,
      "No log entries in the recent buffer.");

  private final String label;
  private final String selectorLabel;
  private final Duration duration;
  private final String emptyMessage;

  LogWindow(String label, String selectorLabel, Duration duration, String emptyMessage) {
    this.label = Objects.requireNonNull(label);
    this.selectorLabel = Objects.requireNonNull(selectorLabel);
    this.duration = duration;
    this.emptyMessage = Objects.requireNonNull(emptyMessage);
  }

  public String label() {
    return label;
  }

  public String selectorLabel() {
    return selectorLabel;
  }

  public Optional<Duration> duration() {
    return Optional.ofNullable(duration);
  }

  public boolean isFullBuffer() {
    return duration == null;
  }

  public String emptyMessage() {
    return emptyMessage;
  }

  /** Computes the inclusive UTC cutoff instant ({@code nowUtc - duration}), if bounded. */
  public Optional<Instant> cutoff(Instant nowUtc) {
    Objects.requireNonNull(nowUtc, "nowUtc");
    return duration == null ? Optional.empty() : Optional.of(nowUtc.minus(duration));
  }
}
