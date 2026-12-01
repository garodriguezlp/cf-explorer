package cf.explorer.ui;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.text;

import cf.explorer.model.ShellPage;
import cf.explorer.truststore.TruststoreConverter;
import cf.explorer.truststore.TruststoreService;
import dev.tamboui.style.Color;
import dev.tamboui.toolkit.element.Element;
import dev.tamboui.toolkit.event.EventResult;
import dev.tamboui.tui.event.KeyEvent;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Displays a downloaded and SHA-256 verified CA truststore bundle and its X.509 certificates. */
public final class TruststoreViewPage implements ShellPage {
  private final TruststoreService.PullResult result;
  private final TruststoreConverter.Conversion conversion;
  private final String conversionError;
  private final Clock clock;
  private final CertificateListView listView;

  public TruststoreViewPage(TruststoreService.PullResult result) {
    this(result, null, null, Clock.systemDefaultZone());
  }

  public TruststoreViewPage(TruststoreService.PullResult result, Clock clock) {
    this(result, null, null, clock);
  }

  public TruststoreViewPage(
      TruststoreService.PullResult result, TruststoreConverter.Conversion conversion) {
    this(result, conversion, null, Clock.systemDefaultZone());
  }

  public TruststoreViewPage(
      TruststoreService.PullResult result, TruststoreConverter.Conversion conversion, Clock clock) {
    this(result, conversion, null, clock);
  }

  public TruststoreViewPage(
      TruststoreService.PullResult result,
      TruststoreConverter.Conversion conversion,
      String conversionError,
      Clock clock) {
    this.result = Objects.requireNonNull(result);
    this.conversion = conversion;
    this.conversionError = conversionError != null && !conversionError.isBlank()
        ? conversionError : null;
    this.clock = Objects.requireNonNull(clock);
    this.listView = new CertificateListView(result.entries(), 8, true);
  }

  public TruststoreService.PullResult result() {
    return result;
  }

  public TruststoreConverter.Conversion conversion() {
    return conversion;
  }

  public String conversionError() {
    return conversionError;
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
    Instant now = clock.instant();
    List<Element> header = new ArrayList<>();
    header.add(text(" Application:  " + result.appName()).fg(Color.BRIGHT_WHITE).bold());
    header.add(text(" Saved to:     " + result.savedPath().toAbsolutePath()).fg(Color.LIGHT_GREEN));
    header.add(text(" Remote path:  " + result.remotePath()).fg(Color.WHITE));
    header.add(text(" Integrity:    SHA-256 verified (" + result.sha256() + ")")
        .fg(Color.LIGHT_GREEN));
    header.add(clipboardLine(result));
    if (conversion != null) {
      header.add(text(" JKS:          " + conversion.jksPath().toAbsolutePath())
          .fg(Color.LIGHT_GREEN));
      header.add(text(" JKS password: " + conversion.passwordPath().toAbsolutePath())
          .fg(Color.LIGHT_GREEN));
    } else if (conversionError != null) {
      header.add(text(" JKS warning:  " + conversionError).fg(Color.LIGHT_YELLOW));
    }

    if (result.inspectionFailed() || listView.isEmpty()) {
      header.add(text(""));
      header.add(text(" Warning:      Truststore file was saved, but PEM certificate inspection "
          + "failed or found no X.509 certificates.").fg(Color.LIGHT_YELLOW).bold());
      header.add(text("               The downloaded file is preserved at the path above.").dim());
      header.add(text(""));
      header.add(text(" Press Esc or /back to return to the app catalog.").dim());
      return panel(column(header.toArray(Element[]::new)))
          .title(" Truststore Saved (Inspection Failed) ")
          .rounded()
          .borderColor(Color.YELLOW)
          .fill();
    }

    int total = result.entries().size();
    long expired = CertificateListView.expiredCount(result.entries(), now);
    String certSummary = expired > 0
        ? total + " certificate(s) (" + expired + " expired)"
        : total + " certificate(s) (0 expired)";
    header.add(text(" Certificates: " + certSummary)
        .fg(expired > 0 ? Color.LIGHT_YELLOW : Color.WHITE));

    List<Element> body = new ArrayList<>();
    body.add(panel(column(header.toArray(Element[]::new)))
        .title(" Truststore ")
        .rounded()
        .borderColor(Color.CYAN)
        .length(header.size() + 2));
    body.add(listView.renderList(now));
    body.add(listView.renderDetails(now));
    body.add(text(" Up/Down/PgUp/PgDn/Home/End browse  |  Esc or /back to return").dim());
    return column(body.toArray(Element[]::new)).fill();
  }

  private static Element clipboardLine(TruststoreService.PullResult result) {
    if (result.clipboardRequested()) {
      if (result.clipboardCopied()) {
        return text(" Clipboard:    File path copied to clipboard.").fg(Color.LIGHT_GREEN);
      }
      return text(" Clipboard:    File saved, but copying path to clipboard failed.")
          .fg(Color.LIGHT_YELLOW);
    }
    return text(" Clipboard:    Copy disabled (--no-copy-to-clipboard).").dim();
  }
}
