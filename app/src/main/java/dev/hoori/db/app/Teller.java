package dev.hoori.db.app;

import dev.hoori.db.core.execution.Abandoned;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * The session's {@link Delivery.Tell}: the server's words checked against its own copy of the
 * password, which it wipes once the session has closed and said so. A call given up may still
 * answer after that: a wiped Teller then posts no word of the server's, only that the outcome came
 * too late to be shown. The check and the wipe hold the same lock, so no text ever goes unchecked.
 */
final class Teller implements Delivery.Tell {
  private final State state;
  private final String connection;
  private final char[] password; // null where the session has none
  private final ConsoleTab of;
  private final UUID on; // the connection of the session it tells of
  private boolean wiped;

  /** Takes ownership of this session's password copy until closing completes. */
  Teller(State state, UUID on, char[] password, ConsoleTab of) {
    this.on = on;
    this.state = state;
    var profile = state.profile(on);
    connection = profile == null ? "" : State.name(profile);
    this.password = password;
    this.of = of;
  }

  /** The connection's name, as its notices say it. */
  String connection() {
    return connection;
  }

  State state() {
    return state;
  }

  @Override
  public void tell(String sql, String what, boolean failure) {
    String said;
    synchronized (this) {
      said = wiped ? TOO_LATE : ConsoleTab.words(password, what);
    }
    var statement = ConsoleTab.brief(sql == null ? "" : sql);
    // A query tab that has moved to another connection since does not show it in its Messages.
    state.app.post(() -> state.notice(
        connection,
        statement,
        said,
        failure,
        of != null && of.id != null && of.id.equals(on) ? of : null));
  }

  /**
   * Closes the lane of a session that is no console's, as its end, its connection's and Exit do:
   * what giving up its statement and closing it said goes to the notices, its words checked
   * against a copy of the password, which goes once it has; Exit waits for it.
   *
   * @param what the session, as the notice names it
   * @param plain whether what the session ran only read, so that nothing it changed is at stake
   */
  static void close(State s, Lane lane, UUID id, char[] password, String what, boolean plain) {
    var tell = new Teller(s, id, password == null ? null : password.clone(), null);
    tell.close(
        lane,
        what,
        ended -> Session.told(ended, null, plain, "Closing " + what + " failed: ", tell));
  }

  /** Exit waits for the last notice, the password wipe and release of the driver. */
  void close(Lane lane, String what, Consumer<Abandoned> report) {
    state.closing();
    var closing = lane.close(ended -> {
      try {
        report.accept(ended);
      } finally {
        wipe();
      }
    });
    state.app.background(
        "close " + what,
        () -> {
          closing.join();
          return null;
        },
        _ -> state.closed(),
        _ -> state.closed());
  }

  /** The session has closed and said all it had to: the password goes. */
  synchronized void wipe() {
    wiped = true;
    if (password != null) {
      Arrays.fill(password, '\0');
    }
  }

  static final String TOO_LATE =
      "Its outcome arrived after its session had closed, too late to be shown; check what it did.";
}
