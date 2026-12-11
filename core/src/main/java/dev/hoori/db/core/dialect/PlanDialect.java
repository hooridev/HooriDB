package dev.hoori.db.core.dialect;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/** How a provider's planner is asked how many rows a statement gives, without running it. */
public interface PlanDialect {

  /** Whether a plan gives a row estimate. */
  default boolean estimatesRows() {
    return true;
  }

  /** One line of the explicit plan as the driver returns it. */
  default String line(ResultSet result) throws SQLException {
    return result.getString(1);
  }

  /** The statement that begins a read-only transaction. */
  String beginReadOnly();

  /**
   * The statement that begins a read-write transaction, whatever the session's default, for
   * rolling back EXPLAIN ANALYZE.
   */
  String beginReadWrite();

  /** The statement that rolls the transaction back, and does nothing else. */
  String rollback();

  /** The statement that commits the transaction, and does nothing else. */
  String commit();

  /**
   * A query that gives a row where planning may run code of the user's that reaches beyond the
   * read-only transaction.
   */
  String callsOut();

  /**
   * Where the server refuses to plan a change in a read-only transaction, as MariaDB and MySQL do,
   * a query that gives a row where planning one in a read-write transaction may write what a
   * rollback leaves in place, through code of the user's or a sequence; empty where the server
   * plans a change in a read-only transaction.
   */
  Optional<String> writesWhilePlanning();

  /**
   * The statements that show the plan of a change in a read-write transaction, as {@link
   * #writesWhilePlanning} allows, on a server of the version: any that set the session up for it,
   * then the one whose result reads as {@link #explainJson}'s.
   */
  default List<String> explainChange(String sql, ServerVersion version) {
    return List.of(explainJson(sql));
  }

  /**
   * Whether a statement that begins with these words already shows a plan, so that it is run as it
   * is rather than explained again.
   *
   * @param first its first word in upper case
   * @param second its second word in upper case, or a character such as {@code (}; null where
   *     there is none or it is a name
   */
  default boolean plans(String first, String second) {
    return first.equals("EXPLAIN");
  }

  /** The statement that shows the plan of the given one. */
  String explain(String sql);

  /**
   * The statement that shows the plan of the given one for the plan view: as JSON where the
   * server's JSON is readable, else its tree text.
   */
  String explainJson(String sql);

  /**
   * The statement that executes the given one and returns its measured plan (JSON where supported,
   * else TREE), including buffers where supported.
   */
  String explainAnalyze(String sql);

  /**
   * Whether rolling back undoes every write an analyzed statement made. MariaDB's and MySQL's
   * ROLLBACK leaves a write to a table of a non-transactional engine, as MyISAM, in place and only
   * warns, so a write is not analyzed there.
   */
  boolean rollsBackWrites();

  /** The rows the plan, the result of {@link #explain}, estimates the statement to give. */
  OptionalLong rows(ResultSet plan, String sql, Provider provider) throws SQLException;
}
