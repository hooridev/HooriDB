package dev.hoori.db.app;

import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.query.QueryException;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * A tab with its own read-only session. Disconnect leaves its results in place and allows a
 * later read to open another session. Closing the tab ends that lifetime permanently.
 */
abstract sealed class BrowsingTab implements Tab
    permits DiagramTab, FindTab, NullabilityTab, TypesTab {
  final State state;
  final UUID id;
  private final String databaseName;
  private final String description;
  private CatalogTree.Session session;
  private boolean closed;
  private Lane.Asked asked;

  BrowsingTab(State state, UUID id, String databaseName, String description) {
    this.state = state;
    this.id = id;
    this.databaseName = databaseName;
    this.description = description;
  }

  @Override
  public final UUID connectionId() {
    return id;
  }

  @Override
  public final UUID managedConnection() {
    return connectionId();
  }

  final boolean busy() {
    return asked != null;
  }

  /** Clear the request before handing off its result so a handler can start the next read. */
  final <T> void request(
      Lane lane,
      String name,
      Lane.Call<T, ?> read,
      Consumer<? super T> success,
      Consumer<Exception> failure) {
    asked = lane.ask(
        state.app,
        name,
        Lane.Priority.VIEW,
        read,
        value -> {
          asked = null;
          success.accept(value);
        },
        error -> {
          asked = null;
          failure.accept(error);
        });
  }

  final boolean cancelRequest() {
    if (!busy()) {
      return false;
    }
    asked.cancel();
    asked = null;
    return true;
  }

  final boolean closed() {
    return closed;
  }

  /** The current lane, without opening a new session for cleanup. */
  final Optional<Lane> currentLane() {
    return Optional.ofNullable(session).map(CatalogTree.Session::lane);
  }

  /** Reuse a healthy session, or open one once Workspace has connected. */
  final Optional<Lane> lane() {
    discardBroken();
    if (session == null && !closed) {
      session = state.catalog.browsingSession(state, id, databaseName);
    }
    return currentLane();
  }

  final String detail(Exception error) {
    var message = switch (error) {
      case CatalogException c -> c.detail().isEmpty() ? c.failure().toString() : c.detail();
      case QueryException q -> q.detail().isEmpty() ? q.failure().toString() : q.detail();
      case ConnectionException c -> c.detail().isEmpty() ? c.failure().toString() : c.detail();
      default -> error.getMessage() == null ? error.toString() : error.getMessage();
    };
    return ConsoleTab.words(session == null ? null : session.password(), message);
  }

  final void discardBroken() {
    if (session != null && session.lane().broken()) {
      release();
    }
  }

  private void release() {
    if (session != null) {
      var password = session.password();
      state.close(session.lane(), id, password, description);
      Arrays.fill(password, '\0');
      session = null;
    }
  }

  /** Record partial results and clear tab-specific progress before the request is cancelled. */
  abstract void disconnecting();

  @Override
  public final void endManaged() {
    disconnecting();
    cancelRequest();
    release();
  }

  @Override
  public void close() {
    closed = true;
    endManaged();
  }
}
