package cf.explorer.ui;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.text;

import cf.explorer.keystore.KeystoreService;
import cf.explorer.model.ShellPage;
import dev.tamboui.style.Color;
import dev.tamboui.toolkit.element.Element;
import dev.tamboui.toolkit.event.EventResult;
import dev.tamboui.tui.event.KeyEvent;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Displays saved JKS path and certificate metadata without exposing secret values. */
public final class KeystoreViewPage implements ShellPage {
  private final KeystoreService.InspectResult result;
  private final Clock clock;
  private final CertificateListView listView;

  public KeystoreViewPage(KeystoreService.InspectResult result) {
    this(result, Clock.systemDefaultZone());
  }

  public KeystoreViewPage(KeystoreService.InspectResult result, Clock clock) {
    this.result = Objects.requireNonNull(result);
    this.clock = Objects.requireNonNull(clock);
    this.listView = new CertificateListView(result.entries(), 4, false);
  }

  @Override
  public Object selected() {
    return listView.selected();
  }

  @Override
  public EventResult handleKey(KeyEvent event) {
    return listView.handleKey(event);
  }

  @Override
  public Element render() {
    List<Element> header = new ArrayList<>();
    header.add(text(" Application:  " + result.appName()).fg(Color.BRIGHT_WHITE).bold());
    header.add(text(" Saved to:     " + result.jksPath().toAbsolutePath()).fg(Color.LIGHT_GREEN));
    header.add(text(" Password in:  " + result.passwordPath().toAbsolutePath())
        .fg(Color.LIGHT_GREEN));
    if (result.clipboardRequested()) {
      if (result.clipboardCopied()) {
        header.add(text(" Clipboard:    File path copied to clipboard.").fg(Color.LIGHT_GREEN));
      } else {
        header.add(text(" Clipboard:    File saved, but copying path to clipboard failed.")
            .fg(Color.LIGHT_YELLOW));
      }
    } else {
      header.add(text(" Clipboard:    Copy disabled (--no-copy-to-clipboard).").dim());
    }

    if (result.inspectionFailed()) {
      header.add(text(""));
      header.add(text(" Warning:      Keystore file was saved, but certificate inspection failed.")
          .fg(Color.LIGHT_YELLOW).bold());
      header.add(text("               Verify the keystore format and configured password variable.")
          .dim());
      header.add(text(""));
      header.add(text(" Press Esc or /back to return to the app catalog.").dim());
      return panel(column(header.toArray(Element[]::new)))
          .title(" Keystore Saved (Inspection Failed) ").rounded().borderColor(Color.YELLOW).fill();
    }

    if (listView.isEmpty()) {
      header.add(text(""));
      header.add(text(" Certificates: No X.509 certificates found in keystore.").dim());
      header.add(text(""));
      header.add(text(" Press Esc or /back to return to the app catalog.").dim());
      return panel(column(header.toArray(Element[]::new)))
          .title(" Keystore Certificates ").rounded().borderColor(Color.CYAN).fill();
    }

    Instant now = clock.instant();
    List<Element> body = new ArrayList<>();
    body.add(panel(column(header.toArray(Element[]::new)))
        .title(" Keystore ").rounded().borderColor(Color.CYAN).length(header.size() + 2));
    body.add(listView.renderList(now));
    body.add(listView.renderDetails(now));
    return column(body.toArray(Element[]::new)).fill();
  }
}
