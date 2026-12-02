package cf.explorer.logs;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.regex.Pattern;

/** Parses a Log Cache {@code Retry-After} header and supplies bounded exponential backoff. */
final class RetryAfter {
  private static final Pattern DELTA_SECONDS = Pattern.compile("\\d{1,12}");
  private static final Duration[] BACKOFF = {
      Duration.ofSeconds(2),
      Duration.ofSeconds(4),
      Duration.ofSeconds(8),
      Duration.ofSeconds(16),
      Duration.ofSeconds(30)
  };

  private RetryAfter() {}

  /** Returns the fallback backoff for a failed attempt, unless the header has a valid value. */
  static Duration delay(LogCache.RetryableFailure failure, int retryNumber, Instant now) {
    Duration fallback = BACKOFF[Math.min(Math.max(retryNumber - 1, 0), BACKOFF.length - 1)];
    return parse(failure.retryAfter(), now).orElse(fallback);
  }

  /** Parses a delta-seconds or IMF-fixdate value; invalid values are ignored. */
  static Optional<Duration> parse(String raw, Instant now) {
    if (raw == null) {
      return Optional.empty();
    }
    String value = raw.trim();
    if (value.isEmpty()) {
      return Optional.empty();
    }
    if (DELTA_SECONDS.matcher(value).matches()) {
      try {
        return Optional.of(Duration.ofSeconds(Long.parseLong(value)));
      } catch (NumberFormatException ex) {
        return Optional.empty();
      }
    }
    try {
      ZonedDateTime date = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME);
      Duration delay = Duration.between(now, date.toInstant());
      return Optional.of(delay.isNegative() ? Duration.ZERO : delay);
    } catch (DateTimeParseException ex) {
      return Optional.empty();
    }
  }

  static int maxRetries() {
    return BACKOFF.length;
  }

  static long toNanosSaturated(Duration delay) {
    if (delay == null || delay.isNegative() || delay.isZero()) {
      return 0L;
    }
    long seconds = delay.getSeconds();
    long nanos = delay.getNano();
    if (seconds > (Long.MAX_VALUE - nanos) / 1_000_000_000L) {
      return Long.MAX_VALUE;
    }
    return seconds * 1_000_000_000L + nanos;
  }
}
