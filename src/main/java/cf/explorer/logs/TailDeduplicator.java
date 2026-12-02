package cf.explorer.logs;

import cf.explorer.catalog.CloudFoundryException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * Bounded, worker-confined overlap deduplication for tail polling.
 *
 * <p>Occurrences are identified by the full envelope content (timestamp, source, instance, tags,
 * deprecated tags, type, and message). The count of occurrences already emitted for an identity
 * remains until the timestamp can no longer be returned by a future overlap. Each batch suppresses
 * only the first already-emitted occurrences; additional identical records are written and added
 * after the batch has been flushed. If the bounded state cannot guarantee deduplication, the
 * capture fails safely instead of silently miscounting.
 */
final class TailDeduplicator {
  static final int MAX_IDENTITIES = 20_000;
  private static final String CAPACITY_MESSAGE =
      "Tail deduplication state reached its bound; stopping instead of risking duplicate or "
          + "missing records.";

  private final LinkedHashMap<String, Entry> seen = new LinkedHashMap<>();
  private final MessageDigest digest;

  TailDeduplicator() {
    try {
      digest = MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 is unavailable", ex);
    }
  }

  /**
   * Drops identities whose timestamp is older than the earliest timestamp a future overlap can
   * return. Their occurrences can no longer be replayed, so their counts are no longer needed.
   */
  void pruneBefore(long timestamp) {
    seen.entrySet().removeIf(entry -> entry.getValue().timestamp() < timestamp);
  }

  /** Reserves prior occurrences without mutating committed state until {@link Plan#commit()}. */
  Plan plan(List<LogCache.Envelope> batch) {
    Objects.requireNonNull(batch);
    Map<String, Long> skipped = new HashMap<>();
    Map<String, Added> added = new HashMap<>();
    List<LogCache.Envelope> selected = new ArrayList<>(batch.size());

    for (LogCache.Envelope envelope : batch) {
      String key = identity(envelope);
      Entry emitted = seen.get(key);
      long available = emitted == null ? 0 : emitted.count();
      long alreadySkipped = skipped.getOrDefault(key, 0L);
      if (alreadySkipped < available) {
        skipped.put(key, alreadySkipped + 1);
      } else {
        selected.add(envelope);
        Added occurrence = added.get(key);
        added.put(key, occurrence == null
            ? new Added(envelope.timestamp(), 1)
            : new Added(occurrence.timestamp(), occurrence.count() + 1));
      }
    }
    return new Plan(selected, added);
  }

  final class Plan {
    private final List<LogCache.Envelope> toWrite;
    private final Map<String, Added> added;

    private Plan(List<LogCache.Envelope> toWrite, Map<String, Added> added) {
      this.toWrite = List.copyOf(toWrite);
      this.added = Map.copyOf(added);
    }

    List<LogCache.Envelope> toWrite() {
      return toWrite;
    }

    /**
     * Adds the occurrences that were actually written after the batch was flushed. Replayed
     * occurrences are not subtracted: their emitted counts remain until pruning ages them out.
     */
    void commit() throws IOException {
      for (Map.Entry<String, Added> entry : added.entrySet()) {
        String key = entry.getKey();
        Added occurrence = entry.getValue();
        Entry previous = seen.get(key);
        long count = previous == null
            ? occurrence.count()
            : saturatingAdd(previous.count(), occurrence.count());
        seen.remove(key);
        seen.put(key, new Entry(occurrence.timestamp(), count));
      }
      if (seen.size() > MAX_IDENTITIES) {
        throw new CloudFoundryException(CAPACITY_MESSAGE);
      }
    }
  }

  private record Entry(long timestamp, long count) {}

  private record Added(long timestamp, long count) {}

  private String identity(LogCache.Envelope envelope) {
    digest.reset();
    updateLong(envelope.timestamp());
    updateString(envelope.sourceId());
    updateString(envelope.instanceId());
    Map<String, String> tags = envelope.tags();
    if (tags == null) {
      updateInt(-1);
    } else {
      Map<String, String> sorted = new TreeMap<>(tags);
      updateInt(sorted.size());
      for (Map.Entry<String, String> entry : sorted.entrySet()) {
        updateString(entry.getKey());
        updateString(entry.getValue());
      }
    }
    JsonNode deprecated = envelope.deprecatedTags();
    updateString(deprecated == null || deprecated.isNull() ? null : canonicalJson(deprecated));
    updateString(envelope.type());
    updateString(envelope.message());
    return Base64.getEncoder().withoutPadding().encodeToString(digest.digest());
  }

  /** Sorts object members recursively so equal JSON content produces equal dedup identities. */
  private static String canonicalJson(JsonNode node) {
    StringBuilder out = new StringBuilder();
    appendCanonicalJson(node, out);
    return out.toString();
  }

  private static void appendCanonicalJson(JsonNode node, StringBuilder out) {
    if (node == null || node.isNull()) {
      out.append("null");
      return;
    }
    if (node.isObject()) {
      List<String> names = new ArrayList<>();
      node.fieldNames().forEachRemaining(names::add);
      Collections.sort(names);
      out.append('{');
      for (int i = 0; i < names.size(); i++) {
        if (i > 0) {
          out.append(',');
        }
        String name = names.get(i);
        out.append(TextNode.valueOf(name).toString()).append(':');
        appendCanonicalJson(node.get(name), out);
      }
      out.append('}');
      return;
    }
    if (node.isArray()) {
      out.append('[');
      for (int i = 0; i < node.size(); i++) {
        if (i > 0) {
          out.append(',');
        }
        appendCanonicalJson(node.get(i), out);
      }
      out.append(']');
      return;
    }
    out.append(node.toString());
  }

  private void updateInt(int value) {
    digest.update((byte) (value >>> 24));
    digest.update((byte) (value >>> 16));
    digest.update((byte) (value >>> 8));
    digest.update((byte) value);
  }

  private void updateLong(long value) {
    for (int shift = 56; shift >= 0; shift -= 8) {
      digest.update((byte) (value >>> shift));
    }
  }

  private void updateString(String value) {
    if (value == null) {
      updateInt(-1);
      return;
    }
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    updateInt(bytes.length);
    digest.update(bytes);
  }

  private static long saturatingAdd(long left, long right) {
    return left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
  }
}
