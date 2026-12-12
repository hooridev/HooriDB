package dev.hoori.db.app;

import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.types.CollectionSample;
import dev.hoori.db.core.types.TableType;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * One run through a list of collections. Only the session lane touches the cursor and the
 * mutable declarations. The tab receives an immutable snapshot after each batch.
 */
final class TypeSamples implements Lane.Call<TypeSamples.Batch, QueryException> {
  record Progress(String collection, int position, int total, long read, OptionalLong of) {}

  record Batch(List<TableType> types, Optional<Progress> next) {}

  private final List<Table> collections;
  private final OptionalLong size;
  private final List<TableType> declarations = new ArrayList<>();
  private int completed;
  private Servers.Sampling cursor;

  TypeSamples(List<Table> collections, OptionalLong size) {
    this.collections = List.copyOf(collections);
    this.size = size;
  }

  Batch start() {
    return new Batch(List.of(), progress(0, size));
  }

  @Override
  public Batch call(Servers.Link link) throws QueryException {
    if (cursor == null) {
      cursor = link.sample(collections.get(completed), size);
    }
    var step = cursor.next(CollectionSample.BATCH);
    if (declarations.size() == completed) {
      declarations.add(step.type());
    } else {
      declarations.set(completed, step.type());
    }
    if (step.done()) {
      // Finishing a sample releases its cursor.
      cursor = null;
      completed++;
    }
    var next = step.done() ? progress(0, size) : progress(step.read(), step.of());
    return new Batch(List.copyOf(declarations), next);
  }

  private Optional<Progress> progress(long read, OptionalLong of) {
    if (completed == collections.size()) {
      return Optional.empty();
    }
    return Optional.of(new Progress(
        collections.get(completed).name(), completed + 1, collections.size(), read, of));
  }

  // Queued behind a cancelled call on the same lane, even if it is still opening the cursor.
  void close() throws QueryException {
    if (cursor != null) {
      cursor.close();
      cursor = null;
    }
  }
}
