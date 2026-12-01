package cf.explorer.ui;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.list;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.text;

import cf.explorer.keystore.KeystoreEntry;
import dev.tamboui.style.Color;
import dev.tamboui.style.Style;
import dev.tamboui.toolkit.element.Element;
import dev.tamboui.toolkit.event.EventResult;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Shared scrollable X.509 certificate list and details view used by {@link KeystoreViewPage} and
 * {@link TruststoreViewPage}.
 */
final class CertificateListView {
  static final Duration EXPIRING_SOON = Duration.ofDays(30);

  private final List<KeystoreEntry> entries;
  private final int maxVisibleRows;
  private final boolean pagingEnabled;
  private int selectedIndex;

  CertificateListView(List<KeystoreEntry> entries, int maxVisibleRows, boolean pagingEnabled) {
    this.entries = List.copyOf(Objects.requireNonNull(entries));
    if (maxVisibleRows < 1) {
      throw new IllegalArgumentException("maxVisibleRows must be >= 1");
    }
    this.maxVisibleRows = maxVisibleRows;
    this.pagingEnabled = pagingEnabled;
  }

  boolean isEmpty() {
    return entries.isEmpty();
  }

  KeystoreEntry selected() {
    return entries.isEmpty() ? null : entries.get(selectedIndex);
  }

  int selectedIndex() {
    return selectedIndex;
  }

  EventResult handleKey(KeyEvent event) {
    if (entries.isEmpty()) {
      return EventResult.UNHANDLED;
    }
    int last = entries.size() - 1;
    if (event.isKey(KeyCode.UP)) {
      selectedIndex = Math.max(0, selectedIndex - 1);
      return EventResult.HANDLED;
    }
    if (event.isKey(KeyCode.DOWN)) {
      selectedIndex = Math.min(last, selectedIndex + 1);
      return EventResult.HANDLED;
    }
    if (pagingEnabled) {
      if (event.isKey(KeyCode.PAGE_UP)) {
        selectedIndex = Math.max(0, selectedIndex - maxVisibleRows);
        return EventResult.HANDLED;
      }
      if (event.isKey(KeyCode.PAGE_DOWN)) {
        selectedIndex = Math.min(last, selectedIndex + maxVisibleRows);
        return EventResult.HANDLED;
      }
      if (event.isKey(KeyCode.HOME)) {
        selectedIndex = 0;
        return EventResult.HANDLED;
      }
      if (event.isKey(KeyCode.END)) {
        selectedIndex = last;
        return EventResult.HANDLED;
      }
    }
    return EventResult.UNHANDLED;
  }

  Element renderList(Instant now) {
    List<String> rows = entries.stream()
        .map(entry -> entry.alias() + "  [" + expiryLabel(entry, now) + "]")
        .toList();
    return list(rows)
        .title(" Certificates (" + entries.size() + ") ")
        .rounded()
        .borderColor(Color.CYAN)
        .highlightSymbol("> ")
        .highlightStyle(Style.create().bg(Color.indexed(236)).bold())
        .selected(selectedIndex)
        .autoScroll()
        .focusable(false)
        .length(Math.min(maxVisibleRows + 2, entries.size() + 2));
  }

  Element renderDetails(Instant now) {
    KeystoreEntry current = entries.get(selectedIndex);
    return panel(column(
        text(" Alias:        " + current.alias()).fg(Color.BRIGHT_WHITE).bold(),
        text(" Subject:      " + current.subject()).fg(Color.WHITE),
        text(" Issuer:       " + current.issuer()).fg(Color.WHITE),
        text(" Valid from:   " + current.formattedNotBefore()).fg(Color.WHITE),
        text(" Valid until:  " + current.formattedNotAfter()
            + " (" + expiryLabel(current, now) + ")").fg(expiryColor(current, now)).bold()))
        .title(" Certificate Details ")
        .rounded()
        .borderColor(Color.CYAN)
        .fill();
  }

  static long expiredCount(List<KeystoreEntry> entries, Instant now) {
    return entries.stream().filter(entry -> entry.notAfter().isBefore(now)).count();
  }

  static String expiryLabel(KeystoreEntry entry, Instant now) {
    if (entry.notAfter().isBefore(now)) {
      return "EXPIRED";
    }
    if (entry.notAfter().isBefore(now.plus(EXPIRING_SOON))) {
      return "EXPIRING SOON";
    }
    return "VALID";
  }

  static Color expiryColor(KeystoreEntry entry, Instant now) {
    if (entry.notAfter().isBefore(now)) {
      return Color.LIGHT_RED;
    }
    if (entry.notAfter().isBefore(now.plus(EXPIRING_SOON))) {
      return Color.LIGHT_YELLOW;
    }
    return Color.LIGHT_GREEN;
  }
}
