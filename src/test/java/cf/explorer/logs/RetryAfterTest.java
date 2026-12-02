package cf.explorer.logs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RetryAfterTest {
  private static final Instant NOW = Instant.parse("2015-10-21T07:27:55Z");

  @Test
  void parsesDeltaSeconds() {
    assertEquals(Optional.of(Duration.ofSeconds(7)), RetryAfter.parse("7", NOW));
    assertEquals(Optional.of(Duration.ZERO), RetryAfter.parse("0", NOW));
    assertEquals(Optional.of(Duration.ofSeconds(12)), RetryAfter.parse(" 12 ", NOW));
  }

  @Test
  void parsesHttpDateRelativeToTheClockAndSaturatesPastDates() {
    assertEquals(Optional.of(Duration.ofSeconds(5)),
        RetryAfter.parse("Wed, 21 Oct 2015 07:28:00 GMT", NOW));
    assertEquals(Optional.of(Duration.ZERO),
        RetryAfter.parse("Wed, 21 Oct 2015 07:27:00 GMT", NOW));
  }

  @Test
  void ignoresInvalidHeaders() {
    assertTrue(RetryAfter.parse(null, NOW).isEmpty());
    assertTrue(RetryAfter.parse("", NOW).isEmpty());
    assertTrue(RetryAfter.parse("-3", NOW).isEmpty());
    assertTrue(RetryAfter.parse("later", NOW).isEmpty());
    assertTrue(RetryAfter.parse("1.5", NOW).isEmpty());
  }

  @Test
  void usesTheSpecifiedBackoffSequenceOnlyWithoutAValidHeader() {
    LogCache.RetryableFailure noHeader =
        new LogCache.RetryableFailure(null, new IOException("temporary"));
    long[] expected = {2, 4, 8, 16, 30, 30};
    for (int attempt = 1; attempt <= expected.length; attempt++) {
      assertEquals(Duration.ofSeconds(expected[attempt - 1]),
          RetryAfter.delay(noHeader, attempt, NOW));
    }
  }

  @Test
  void aValidRetryAfterOverridesTheBackoff() {
    LogCache.RetryableFailure header =
        new LogCache.RetryableFailure("11", new IOException("temporary"));
    assertEquals(Duration.ofSeconds(11), RetryAfter.delay(header, 1, NOW));
  }

  @Test
  void delayNanosAreSaturated() {
    assertEquals(0, RetryAfter.toNanosSaturated(Duration.ofSeconds(-1)));
    assertEquals(5_000_000_000L, RetryAfter.toNanosSaturated(Duration.ofSeconds(5)));
    assertEquals(Long.MAX_VALUE,
        RetryAfter.toNanosSaturated(Duration.ofSeconds(Long.MAX_VALUE)));
  }
}
