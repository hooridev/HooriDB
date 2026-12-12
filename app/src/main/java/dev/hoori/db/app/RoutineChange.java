package dev.hoori.db.app;

import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Routine;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.routine.Routines;
import java.util.List;
import java.util.Optional;

/** A routine edit as submitted, independent of further changes to the tab. */
record RoutineChange(
    Provider provider,
    Container container,
    Routine replaced,
    String sent,
    Routines.Change change,
    boolean drop) {

  record Saved(Routine routine, Routine.Source source) {}

  record Result(Routines.Outcome outcome, Optional<Saved> saved) {}

  Result run(Servers.Link link, Routines.Applying applying)
      throws QueryException, CatalogException {
    if (drop) {
      return new Result(link.define(container, change, applying), Optional.empty());
    }
    var before = link.routines(container);
    var outcome = link.define(container, change, applying);
    return new Result(
        outcome,
        outcome instanceof Routines.Outcome.Done ? readSaved(link, before) : Optional.empty());
  }

  // Match by the submitted name and kind. Another routine may have appeared during the save.
  private Optional<Saved> readSaved(Servers.Link link, List<Routine> before) {
    try {
      var found = Routines.saved(provider, replaced, sent, before, link.routines(container));
      if (found.isPresent()) {
        var routine = found.get();
        return Optional.of(new Saved(routine, link.source(routine)));
      }
    } catch (CatalogException _) {
      // The write succeeded even when the subsequent catalog lookup failed.
    }
    return Optional.empty();
  }
}
