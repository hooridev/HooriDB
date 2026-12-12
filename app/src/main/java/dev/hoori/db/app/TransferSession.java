package dev.hoori.db.app;

import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.definition.Definition;
import dev.hoori.db.core.definition.Placement;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.transfer.Batch;
import dev.hoori.db.core.transfer.Selection;
import dev.hoori.db.core.transfer.Source;
import dev.hoori.db.core.transfer.Target;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;

/** Adapts the copier's blocking source and target protocols to a single desktop connection. */
record TransferSession(Lane lane, Provider provider) {
  private <T> T on(Lane.Request<T> request)
      throws QueryException, CatalogException, InterruptedException {
    try {
      return lane.call(request);
    } catch (ConnectionException e) {
      throw QueryException.of(QueryException.Failure.CONNECTION_LOST, e.getMessage());
    }
  }

  @FunctionalInterface
  private interface Ending {
    void run(Target target) throws QueryException, CatalogException, InterruptedException;
  }

  private void finish(Ending ending) throws QueryException, CatalogException, InterruptedException {
    try {
      lane.finish(link -> {
        ending.run(link.target());
        return null;
      });
    } catch (ConnectionException e) {
      throw QueryException.of(QueryException.Failure.CONNECTION_LOST, e.getMessage());
    }
  }

  // The source's calls, each on its lane, waited for: an interrupt cancels the one that runs.
  Source source() {
    return new Source() {
      @Override
      public Provider provider() {
        return provider;
      }

      @Override
      public void prepare() throws QueryException, CatalogException, InterruptedException {
        on(link -> {
          link.source().prepare();
          return null;
        });
      }

      @Override
      public List<Column> columns(Table table)
          throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.source().columns(table));
      }

      @Override
      public long count(Table table) throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.source().count(table));
      }

      @Override
      public Definition definition(Table table, Placement placement)
          throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.source().definition(table, placement));
      }

      @Override
      public String identity() throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.source().identity());
      }

      @Override
      public Reading read(Selection selection)
          throws QueryException, CatalogException, InterruptedException {
        var reading = on(link -> link.source().read(selection));
        return new Reading() {
          @Override
          public Batch next(int count, long budget)
              throws QueryException, CatalogException, InterruptedException {
            return on(_ -> reading.next(count, budget));
          }

          @Override
          public void close() throws QueryException, CatalogException, InterruptedException {
            on(_ -> {
              reading.close();
              return null;
            });
          }
        };
      }
    };
  }

  // The target's calls, each on its lane, as the source's.
  Target target() {
    return new Target() {
      @Override
      public Provider provider() {
        return provider;
      }

      @Override
      public boolean readOnly() {
        try {
          return on(link -> link.target().readOnly());
        } catch (InterruptedException _) {
          Thread.currentThread().interrupt();
          return false;
        } catch (QueryException | CatalogException | RuntimeException _) {
          return false; // The next request reports why opening the target failed.
        }
      }

      @Override
      public void prepare() throws QueryException, CatalogException, InterruptedException {
        on(link -> {
          link.target().prepare();
          return null;
        });
      }

      @Override
      public String identity() throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.target().identity());
      }

      @Override
      public OptionalLong statementLimit()
          throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.target().statementLimit());
      }

      @Override
      public Shape shape(Table table)
          throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.target().shape(table));
      }

      @Override
      public List<ForeignKey> foreignKeys(Table table)
          throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.target().foreignKeys(table));
      }

      @Override
      public boolean hasRows(Table table)
          throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.target().hasRows(table));
      }

      @Override
      public boolean keyChecks(boolean on)
          throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.target().keyChecks(on));
      }

      @Override
      public long unmatched(ForeignKey key)
          throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.target().unmatched(key));
      }

      @Override
      public Set<String> taken(Table table)
          throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.target().taken(table));
      }

      @Override
      public boolean transactional(Table table)
          throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.target().transactional(table));
      }

      @Override
      public void begin() throws QueryException, CatalogException, InterruptedException {
        on(link -> {
          link.target().begin();
          return null;
        });
      }

      @Override
      public long empty(Table table) throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.target().empty(table));
      }

      @Override
      public long write(Table table, List<String> columns, List<List<Object>> rows)
          throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.target().write(table, columns, rows));
      }

      @Override
      public Written writeEach(
          Table table, List<String> columns, List<List<Object>> rows, boolean transactional)
          throws QueryException, CatalogException, InterruptedException {
        return on(link -> link.target().writeEach(table, columns, rows, transactional));
      }

      @Override
      public void execute(Table table, List<String> statements)
          throws QueryException, CatalogException, InterruptedException {
        on(link -> {
          link.target().execute(table, statements);
          return null;
        });
      }

      @Override
      public void written(Table table, List<String> columns)
          throws QueryException, CatalogException, InterruptedException {
        on(link -> {
          link.target().written(table, columns);
          return null;
        });
      }

      @Override
      public void commit() throws QueryException, CatalogException, InterruptedException {
        finish(Target::commit);
      }

      @Override
      public void rollback() throws QueryException, CatalogException, InterruptedException {
        finish(Target::rollback);
      }

      @Override
      public void end() throws QueryException, CatalogException, InterruptedException {
        finish(Target::end);
      }
    };
  }
}
