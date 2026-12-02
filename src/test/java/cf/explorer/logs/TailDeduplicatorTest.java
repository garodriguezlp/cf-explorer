package cf.explorer.logs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cf.explorer.catalog.CloudFoundryException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TailDeduplicatorTest {
  private static final ObjectMapper JSON = new ObjectMapper();

  @Test
  void keepsPriorOccurrencesSoRepeatedOverlapWindowsDoNotExportRepeats() throws Exception {
    TailDeduplicator deduplicator = new TailDeduplicator();
    LogCache.Envelope a = LogCaptureTestSupport.envelope(10, "A");
    LogCache.Envelope b = LogCaptureTestSupport.envelope(20, "B");
    List<LogCache.Envelope> batch = List.of(a, a, b);

    TailDeduplicator.Plan first = deduplicator.plan(batch);
    assertEquals(batch, first.toWrite());
    first.commit();

    for (int poll = 0; poll < 3; poll++) {
      TailDeduplicator.Plan replay = deduplicator.plan(batch);
      assertTrue(replay.toWrite().isEmpty(),
          "the same overlap must stay suppressed on poll " + poll);
      replay.commit();
    }

    // Only after the identity is older than any future overlap may a new occurrence be written.
    deduplicator.pruneBefore(11);
    TailDeduplicator.Plan afterPrune = deduplicator.plan(List.of(a));
    assertEquals(List.of(a), afterPrune.toWrite());
  }

  @Test
  void writesOccurrencesBeyondTheAlreadyEmittedCount() throws Exception {
    TailDeduplicator deduplicator = new TailDeduplicator();
    LogCache.Envelope a = LogCaptureTestSupport.envelope(10, "A");
    deduplicator.plan(List.of(a)).commit();

    TailDeduplicator.Plan second = deduplicator.plan(List.of(a, a));
    assertEquals(List.of(a), second.toWrite());
    second.commit();

    TailDeduplicator.Plan third = deduplicator.plan(List.of(a, a, a));
    assertEquals(List.of(a), third.toWrite());
    third.commit();
    assertTrue(deduplicator.plan(List.of(a, a, a)).toWrite().isEmpty());
  }

  @Test
  void reorderedTypedDeprecatedTagMembersCompareAsEqualContent() throws Exception {
    TailDeduplicator deduplicator = new TailDeduplicator();
    LogCache.Envelope first = new LogCache.Envelope(10, "source", "instance",
        Map.of("tag", "value"), JSON.readTree("{\"a\":1,\"nested\":{\"x\":true,\"y\":[1,2]}}"),
        "OUT", "message");
    LogCache.Envelope reordered = new LogCache.Envelope(10, "source", "instance",
        Map.of("tag", "value"),
        JSON.readTree("{\"nested\":{\"y\":[1,2],\"x\":true},\"a\":1}"),
        "OUT", "message");
    deduplicator.plan(List.of(first)).commit();

    assertTrue(deduplicator.plan(List.of(reordered)).toWrite().isEmpty());
  }

  @Test
  void differentContentAtTheSameTimestampIsNotDeduplicated() throws Exception {
    TailDeduplicator deduplicator = new TailDeduplicator();
    LogCache.Envelope first = LogCaptureTestSupport.envelope(10, "same");
    LogCache.Envelope second = new LogCache.Envelope(10, "app-guid", "instance-1",
        Map.of("source", "other"), null, "OUT", "same");
    deduplicator.plan(List.of(first, second)).commit();

    TailDeduplicator.Plan next = deduplicator.plan(List.of(first, second));
    assertTrue(next.toWrite().isEmpty());
    TailDeduplicator.Plan third = deduplicator.plan(List.of(
        new LogCache.Envelope(10, "app-guid", "instance-1", Map.of("source", "test"),
            null, "ERR", "same")));
    assertEquals(1, third.toWrite().size());
  }

  @Test
  void exceedingTheBoundedStateFailsInsteadOfSilentlyForgettingOccurrences() throws Exception {
    TailDeduplicator deduplicator = new TailDeduplicator();
    for (int i = 0; i < TailDeduplicator.MAX_IDENTITIES; i++) {
      deduplicator.plan(List.of(LogCaptureTestSupport.envelope(i, "message-" + i))).commit();
    }
    TailDeduplicator.Plan overflow = deduplicator.plan(
        List.of(LogCaptureTestSupport.envelope(TailDeduplicator.MAX_IDENTITIES, "overflow")));

    assertThrows(CloudFoundryException.class, overflow::commit);
  }
}
