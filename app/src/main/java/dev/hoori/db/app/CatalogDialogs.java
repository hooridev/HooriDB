package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.El;
import com.rethinkj.ui.kit.Checkbox;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Prop;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.connection.SshConfig;
import java.util.List;

/**
 * The dialogs the catalog asks with, which {@link CatalogTree#dialog} picks one of: the driver a
 * connection needs, the question before an edit or a delete of a connected connection, and the
 * password of one that has none.
 */
final class CatalogDialogs {

  private static final String CANCEL = "Cancel";

  private CatalogDialogs() {}

  /** The driver that connections of a kind wait for: its download, which stop ends. */
  static El driver(State s, Fetch fetch, CatalogTree.Want want) {
    Runnable stop = () -> s.catalog.stopFetch(s, want);
    List<El> buttons =
        fetch.step instanceof Fetch.Failed ? List.of(button(SECONDARY, CANCEL, stop)) : List.of();
    // As wide as the connection dialog, so that the question wraps.
    El content = col().w(ConnectionDialog.width()).child(fetch.view(s, stop));
    return Dialog.dialog("Driver needed", content, buttons, stop);
  }

  /** Whether to disconnect before the edit or the delete. */
  static El disconnect(State s, CatalogTree.Disconnecting d) {
    String name = State.name(d.profile());
    String what = switch (d.then()) {
      case EDIT ->
        "To edit it, HooriDB disconnects it first. If its server or database changes, the"
            + " tabs of its tables close.";
      case DELETE -> "To delete it, HooriDB disconnects it first.";
    };
    return Dialog.confirm(
        "Disconnect " + name + "?",
        name + " is connected. " + what,
        "Disconnect",
        () -> s.catalog.disconnectAndGo(s),
        () -> s.catalog.disconnecting = null);
  }

  /** The password (and optional SSH/TLS secrets) of the connection, which the user types. */
  static El password(State s, Live live) {
    Theme t = Theme.CURRENT.get();
    var p = live.profile;
    String who = p.user().isBlank() ? p.host() : p.user() + " on " + p.host();
    boolean multi =
        (live.askDbPassword ? 1 : 0) + (live.askSshSecret ? 1 : 0) + (live.askTlsPassphrase ? 1 : 0)
            > 1;
    El connect = button(PRIMARY, "Connect", () -> s.catalog.connectWith(s, live));
    El content = col().w(t.size().field()).gap(t.space().m());
    if (live.askDbPassword) {
      content
          .child(Label.label("Enter the password of " + who + ".").wrapText())
          .child(TextField.revealable(
                  TextField.passwordField(Prop.of(() -> live.typed, v -> live.typed = v), null)
                      .key("password")
                      .label("Password")
                      .wFull(),
                  live.revealed,
                  () -> live.revealed = !live.revealed)
              .wFull());
    }
    if (live.askSshSecret) {
      String sshLabel =
          p.ssh().auth() == SshConfig.Auth.KEY ? "SSH key passphrase" : "SSH password";
      String sshWho = p.ssh().user() + "@" + p.ssh().host();
      content
          .child(Label.label("Enter the " + sshLabel.toLowerCase(java.util.Locale.ROOT) + " for "
                  + sshWho + ".")
              .wrapText())
          .child(TextField.revealable(
                  TextField.passwordField(
                          Prop.of(() -> live.typedSsh, v -> live.typedSsh = v),
                          p.ssh().auth() == SshConfig.Auth.KEY ? "Optional" : null)
                      .key("ssh-secret")
                      .label(sshLabel)
                      .wFull(),
                  live.sshRevealed,
                  () -> live.sshRevealed = !live.sshRevealed)
              .wFull());
    }
    if (live.askTlsPassphrase) {
      content
          .child(Label.label("Enter the client TLS key passphrase.").wrapText())
          .child(TextField.revealable(
                  TextField.passwordField(
                          Prop.of(() -> live.typedTls, v -> live.typedTls = v), "Optional")
                      .key("tls-passphrase")
                      .label("TLS key passphrase")
                      .wFull(),
                  live.tlsRevealed,
                  () -> live.tlsRevealed = !live.tlsRevealed)
              .wFull());
    }
    content
        .child(Checkbox.checkbox(
            Prop.of(() -> live.keep, v -> live.keep = v),
            multi ? "Keep them until HooriDB closes" : "Keep it until HooriDB closes"))
        .child(Label.label(
                Label.Variant.MUTED,
                live.phase instanceof Live.ForPassword(var silent) && silent
                    ? "The system keyring did not answer, so the password typed here is used for"
                        + " this session only."
                    : "It is not saved in the system keyring.")
            .wrapText());
    return Dialog.dialog(
        "Password for " + State.name(p),
        content,
        List.of(button(SECONDARY, CANCEL, () -> s.catalog.drop(s, live.id())), connect),
        connect,
        () -> s.catalog.drop(s, live.id()));
  }
}
