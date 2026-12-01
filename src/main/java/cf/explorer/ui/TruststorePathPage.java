package cf.explorer.ui;

import static dev.tamboui.toolkit.Toolkit.column;
import static dev.tamboui.toolkit.Toolkit.panel;
import static dev.tamboui.toolkit.Toolkit.richText;
import static dev.tamboui.toolkit.Toolkit.text;

import cf.explorer.catalog.ApplicationCatalog;
import cf.explorer.model.ShellPage;
import cf.explorer.model.ShellState;
import cf.explorer.truststore.TruststoreService;
import dev.tamboui.style.Color;
import dev.tamboui.style.Style;
import dev.tamboui.text.Line;
import dev.tamboui.text.Span;
import dev.tamboui.text.Text;
import dev.tamboui.toolkit.element.Element;
import dev.tamboui.toolkit.event.EventResult;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Prompts the user to confirm or enter the remote CA truststore path before downloading it over
 * Cloud Foundry SSH.
 *
 * <p>When the app's {@code TRUSTSTORE} environment variable holds a valid absolute path, the page
 * displays it ready for immediate download (with {@code e} or {@code /} to edit). When no valid
 * {@code TRUSTSTORE} variable is present, the page opens directly in input mode so the user must
 * supply a path or press {@code Esc} to stop the flow.
 */
public final class TruststorePathPage implements ShellPage {
  private final TruststoreService.Preflight preflight;
  private final String envProfile;
  private final Path saveDir;
  private final ShellState shell;
  private final Consumer<String> onDownload;
  private String remotePath;
  private boolean editing;
  private String editInput = "";
  private int cursor;

  public TruststorePathPage(
      TruststoreService.Preflight preflight,
      String envProfile,
      String initialRemotePath,
      Path saveDir,
      ShellState shell,
      Consumer<String> onDownload) {
    this.preflight = Objects.requireNonNull(preflight);
    this.envProfile = envProfile != null && !envProfile.isBlank() ? envProfile : null;
    this.saveDir = Objects.requireNonNull(saveDir);
    this.shell = Objects.requireNonNull(shell);
    this.onDownload = Objects.requireNonNull(onDownload);
    if (initialRemotePath != null && !initialRemotePath.isBlank()) {
      this.remotePath = initialRemotePath;
      this.editing = false;
    } else {
      this.remotePath = null;
      this.editing = true;
      this.editInput = "";
      this.cursor = 0;
    }
  }

  public TruststoreService.Preflight preflight() {
    return preflight;
  }

  public String remotePath() {
    return remotePath;
  }

  public boolean isEditing() {
    return editing;
  }

  @Override
  public Object selected() {
    return null;
  }

  @Override
  public String inputValue() {
    return editing ? editInput : null;
  }

  @Override
  public int inputCursor() {
    return editing ? cursor : 0;
  }

  @Override
  public String inputTitle() {
    return "Remote Truststore Path";
  }

  @Override
  public boolean capturesSlash() {
    return true;
  }

  @Override
  public boolean onEscape(ShellState state) {
    if (editing && remotePath != null) {
      editing = false;
      editInput = "";
      cursor = 0;
      state.showStatus("Path edit discarded.");
      return true;
    }
    state.backNow();
    state.showStatus("Truststore download cancelled.");
    return true;
  }

  @Override
  public EventResult handleKey(KeyEvent event) {
    if (editing) {
      return handleEditKey(event);
    }
    if (event.isKey(KeyCode.ENTER)) {
      if (remotePath == null) {
        beginEdit("");
        shell.showError("Enter the remote truststore path or press Esc to cancel.");
        return EventResult.HANDLED;
      }
      try {
        String validated = TruststoreService.validateRemotePath(remotePath);
        remotePath = validated;
        onDownload.accept(validated);
      } catch (TruststoreService.SafeTruststoreException ex) {
        beginEdit(remotePath);
        shell.showError(ex.getMessage());
      }
      return EventResult.HANDLED;
    }
    if (event.isTyping() && !event.hasNonShiftModifier()) {
      int codePoint = event.codePoint();
      if (codePoint == 'e' || codePoint == 'E') {
        beginEdit(remotePath);
        return EventResult.HANDLED;
      }
      if (codePoint == '/') {
        beginEdit("/");
        return EventResult.HANDLED;
      }
    }
    return EventResult.UNHANDLED;
  }

  private void beginEdit(String initial) {
    editing = true;
    editInput = initial != null ? initial : "";
    cursor = editInput.length();
    shell.showStatus("Edit remote path and press Enter to download, or Esc to discard.");
  }

  private EventResult handleEditKey(KeyEvent event) {
    if (event.isKey(KeyCode.ENTER)) {
      try {
        String validated = TruststoreService.validateRemotePath(editInput);
        remotePath = validated;
        editing = false;
        editInput = "";
        cursor = 0;
        onDownload.accept(validated);
      } catch (TruststoreService.SafeTruststoreException ex) {
        shell.showError(ex.getMessage());
      }
    } else if (event.isKey(KeyCode.LEFT) && cursor > 0) {
      cursor = editInput.offsetByCodePoints(cursor, -1);
    } else if (event.isKey(KeyCode.RIGHT) && cursor < editInput.length()) {
      cursor = editInput.offsetByCodePoints(cursor, 1);
    } else if (event.isKey(KeyCode.HOME)) {
      cursor = 0;
    } else if (event.isKey(KeyCode.END)) {
      cursor = editInput.length();
    } else if (event.isKey(KeyCode.BACKSPACE) && cursor > 0) {
      int start = editInput.offsetByCodePoints(cursor, -1);
      editInput = editInput.substring(0, start) + editInput.substring(cursor);
      cursor = start;
    } else if (event.isKey(KeyCode.DELETE) && cursor < editInput.length()) {
      int end = editInput.offsetByCodePoints(cursor, 1);
      editInput = editInput.substring(0, cursor) + editInput.substring(end);
    } else if (event.isTyping() && !event.hasNonShiftModifier()) {
      String ch = new String(Character.toChars(event.codePoint()));
      editInput = editInput.substring(0, cursor) + ch + editInput.substring(cursor);
      cursor += ch.length();
    }
    return EventResult.HANDLED;
  }

  @Override
  public Element render() {
    ApplicationCatalog.App app = preflight.app();
    List<Element> lines = new ArrayList<>();
    lines.add(text(""));
    lines.add(field("App", app.name(), Style.create().fg(Color.BRIGHT_WHITE).bold()));
    lines.add(field("Location", app.orgName() + " \u203a " + app.spaceName(),
        Style.create().fg(Color.WHITE)));
    if (envProfile != null) {
      lines.add(field("Profile", envProfile, Style.create().fg(Color.LIGHT_YELLOW).bold()));
    }
    lines.add(field("SSH Proxy",
        preflight.sshInfo().host() + ":" + preflight.sshInfo().port(),
        Style.create().fg(Color.LIGHT_CYAN)));
    if (remotePath != null) {
      lines.add(field("Remote Path", remotePath, Style.create().fg(Color.LIGHT_GREEN).bold()));
    } else {
      lines.add(field("Remote Path", "(not set in TRUSTSTORE env variable)",
          Style.create().fg(Color.LIGHT_YELLOW)));
    }
    lines.add(field("Save Dir", saveDir.toAbsolutePath().toString(),
        Style.create().fg(Color.GRAY)));
    lines.add(text(""));
    if (remotePath == null) {
      lines.add(text("  No valid TRUSTSTORE env variable was found for this app.")
          .fg(Color.LIGHT_YELLOW).bold());
      lines.add(text("  Enter the absolute remote path below and press Enter to download, "
          + "or Esc to cancel.").fg(Color.WHITE));
    } else if (editing) {
      lines.add(text("  Editing remote path below. Press Enter to download, or Esc to discard.")
          .fg(Color.LIGHT_YELLOW));
    } else {
      lines.add(text("  Enter download  |  e or / edit remote path  |  Esc cancel").dim());
    }
    return panel(column(lines.toArray(Element[]::new)))
        .title(" Download App Truststore ")
        .rounded()
        .borderColor(Color.CYAN)
        .fill();
  }

  private static Element field(String label, String value, Style valueStyle) {
    return richText(Text.from(Line.from(
        Span.styled(String.format("  %-14s", label + ":"), Style.create().fg(Color.GRAY)),
        Span.styled(value != null ? value : "-", valueStyle))));
  }
}
