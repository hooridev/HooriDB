package dev.hoori.db.app;

import dev.hoori.db.core.catalog.Catalog;
import dev.hoori.db.core.catalog.CatalogException;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Index;
import dev.hoori.db.core.catalog.Routine;
import dev.hoori.db.core.catalog.Schema;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connect.ConnectionException;
import dev.hoori.db.core.connect.Connector;
import dev.hoori.db.core.connect.Credentials;
import dev.hoori.db.core.connect.DocumentConnector;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.data.Changes;
import dev.hoori.db.core.data.Editable;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Inserts;
import dev.hoori.db.core.data.KeyedRead;
import dev.hoori.db.core.data.Page;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.definition.SqlViews;
import dev.hoori.db.core.definition.TableChange;
import dev.hoori.db.core.definition.TableDefinition;
import dev.hoori.db.core.definition.Views;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.DocumentEdit;
import dev.hoori.db.core.document.DocumentRun;
import dev.hoori.db.core.document.DocumentSession;
import dev.hoori.db.core.document.DocumentSession.SampledPath;
import dev.hoori.db.core.document.Script;
import dev.hoori.db.core.document.Shell;
import dev.hoori.db.core.document.SyntaxException;
import dev.hoori.db.core.driver.LoadedDriver;
import dev.hoori.db.core.dump.Exporter;
import dev.hoori.db.core.dump.SqlExporter;
import dev.hoori.db.core.execution.Abandoned;
import dev.hoori.db.core.execution.Execution;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.FileRun;
import dev.hoori.db.core.execution.Plan;
import dev.hoori.db.core.execution.Portion;
import dev.hoori.db.core.execution.SessionQuoting;
import dev.hoori.db.core.execution.Status;
import dev.hoori.db.core.execution.Transaction;
import dev.hoori.db.core.find.Candidate;
import dev.hoori.db.core.find.DocumentFinder;
import dev.hoori.db.core.find.Finder;
import dev.hoori.db.core.find.Found;
import dev.hoori.db.core.find.Hits;
import dev.hoori.db.core.find.Search;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.mcp.AgentExecute;
import dev.hoori.db.core.mcp.AgentQuery;
import dev.hoori.db.core.mcp.AgentSql;
import dev.hoori.db.core.monitor.DocumentMonitor;
import dev.hoori.db.core.monitor.Monitor;
import dev.hoori.db.core.monitor.SqlMonitor;
import dev.hoori.db.core.nullability.CheckOptions;
import dev.hoori.db.core.nullability.Nullability;
import dev.hoori.db.core.nullability.TableCandidate;
import dev.hoori.db.core.nullability.TableOutcome;
import dev.hoori.db.core.query.Query;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.routine.Routines;
import dev.hoori.db.core.sql.Quoting;
import dev.hoori.db.core.sync.Generated;
import dev.hoori.db.core.transfer.Source;
import dev.hoori.db.core.transfer.SqlSource;
import dev.hoori.db.core.transfer.SqlTarget;
import dev.hoori.db.core.transfer.Target;
import dev.hoori.db.core.types.CollectionSample;
import dev.hoori.db.core.types.TableType;
import dev.hoori.db.core.types.Types;
import java.io.IOException;
import java.sql.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * Opens connections to servers, reads their catalog and the rows of their tables, and runs
 * statements. Each call blocks, off the app's thread, and an interrupt of the calling thread cancels it. The app gets it from outside, so that a test
 * can put made-up servers in its place.
 */
@FunctionalInterface
interface Servers {

  /**
   * Through the driver to the real server: with {@link Connector} and {@link Catalog} to one of
   * SQL, with {@link DocumentConnector} and a {@link DocumentSession} to one of documents.
   */
  Servers SERVER = new Servers() {
    @Override
    public Link open(
        ConnectionProfile profile, char[] password, LoadedDriver driver, Duration timeout)
        throws ConnectionException {
      return connect(profile, Credentials.of(password), driver, timeout, false);
    }

    @Override
    public Link open(
        ConnectionProfile profile, Credentials credentials, LoadedDriver driver, Duration timeout)
        throws ConnectionException {
      return connect(profile, credentials, driver, timeout, false);
    }

    @Override
    public Link openForAgent(
        ConnectionProfile profile, char[] password, LoadedDriver driver, Duration timeout)
        throws ConnectionException {
      return connect(profile, Credentials.of(password), driver, timeout, true);
    }

    @Override
    public Link openForAgent(
        ConnectionProfile profile, Credentials credentials, LoadedDriver driver, Duration timeout)
        throws ConnectionException {
      return connect(profile, credentials, driver, timeout, true);
    }

    private Link connect(
        ConnectionProfile profile,
        Credentials credentials,
        LoadedDriver driver,
        Duration timeout,
        boolean forAgent)
        throws ConnectionException {
      if (driver.documents()) {
        var opened = DocumentConnector.open(profile, credentials, driver, timeout);
        var session = new DocumentSession(
            opened.client(), profile.provider().documents(), profile.readOnly());
        return Documents.of(
            session,
            opened.server().parsed(),
            opened.database(),
            profile.provider().documents().defaultDatabase());
      }
      var opened = forAgent
          ? Connector.openForAgent(profile, credentials, driver, timeout)
          : Connector.open(profile, credentials, driver, timeout);
      return Real.of(
          opened.connection(),
          profile.provider(),
          opened.server().parsed(),
          opened.database(),
          profile.readOnly());
    }
  };

  String GONE = "The connection was lost or given up: nothing more is sent on it.";

  /** Opens a connection to the profile's server and database. */
  Link open(ConnectionProfile profile, char[] password, LoadedDriver driver, Duration timeout)
      throws ConnectionException;

  /** Opens a connection with database password, optional SSH secret, and optional TLS passphrase. */
  default Link open(
      ConnectionProfile profile, Credentials credentials, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    return open(profile, credentials.password(), driver, timeout);
  }

  /**
   * Opens a connection for an AI agent session, with the driver's loading of local files disabled
   * where the provider supports it.
   */
  default Link openForAgent(
      ConnectionProfile profile, char[] password, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    return open(profile, password, driver, timeout);
  }

  /** Opens a connection for an AI agent session with full credentials. */
  default Link openForAgent(
      ConnectionProfile profile, Credentials credentials, LoadedDriver driver, Duration timeout)
      throws ConnectionException {
    return openForAgent(profile, credentials.password(), driver, timeout);
  }

  /** An open connection. It serves one call at a time. */
  interface Link extends AgentSql.Session {

    ServerVersion version();

    /** The database the connection is on, or null where the driver names none. */
    String database();

    List<Database> databases() throws CatalogException;

    List<Schema> schemas(Database database) throws CatalogException;

    /** Of a schema, or of a database where the server has no schemas. */
    List<Table> tables(Container container) throws CatalogException;

    /** Of every schema of the database that is not the system's, in one call. */
    List<Table> allTables(Database database) throws CatalogException;

    List<Column> columns(Table table) throws CatalogException;

    /** The columns of several tables of one schema or database, keyed by table name. */
    Map<String, List<Column>> columns(Container container, List<Table> tables)
        throws CatalogException;

    /**
     * The functions and procedures of a schema, or of a database where the server has no schemas,
     * as {@link Catalog#routines}; none on a server of documents.
     */
    default List<Routine> routines(Container container) throws CatalogException {
      return List.of();
    }

    /** The routine's source, as {@link Catalog#source}. */
    default Routine.Source source(Routine routine) throws CatalogException {
      throw CatalogException.of(
          CatalogException.Failure.OTHER, "A server of documents has no routines");
    }

    /**
     * Creates, replaces or drops a routine of the container on this connection, as {@link
     * Routines#apply}, which the applying given cancels: a link of a read-only profile refuses it
     * unsent.
     */
    default Routines.Outcome define(
        Container container, Routines.Change change, Routines.Applying applying)
        throws QueryException {
      throw QueryException.of(
          QueryException.Failure.OTHER, "A server of documents has no routines");
    }

    /**
     * Filterable field paths of a collection's documents, including subdocuments, as {@link
     * DocumentSession#paths(Table)}; empty for SQL servers.
     */
    default List<SampledPath> paths(Table table) throws CatalogException {
      return List.of();
    }

    List<ForeignKey> foreignKeys(Table table) throws CatalogException;

    /** The outgoing foreign keys of several tables of one schema or database, keyed by table name. */
    Map<String, List<ForeignKey>> outgoingKeys(Container container, List<Table> tables)
        throws CatalogException;

    List<Index> indexes(Table table) throws CatalogException;

    /** The indexes of several tables of one schema or database, keyed by table name. */
    Map<String, List<Index>> indexes(Container container, List<Table> tables)
        throws CatalogException;

    /** The server's estimate of the table's rows, or empty where it has none, as {@link Rows}. */
    default OptionalLong estimate(Table table) throws QueryException {
      return estimate(table, Rows.Filter.NONE);
    }

    /** The server's estimate of the table's rows matching the filter, as {@link Rows#estimate}. */
    OptionalLong estimate(Table table, Rows.Filter filter) throws QueryException;

    /** The exact number of the table's rows. */
    default long count(Table table) throws QueryException {
      return count(table, Rows.Filter.NONE);
    }

    /** The exact number of the table's rows matching the filter, as {@link Rows#count}. */
    long count(Table table, Rows.Filter filter) throws QueryException;

    /**
     * The planner's estimate of the rows the statement gives, without running it, its names read on
     * the database, as {@link Plan#rows}: the transaction stays as it was.
     */
    OptionalLong estimate(String database, String sql) throws QueryException;

    /** The statement's plan as the server gives it, without running it, as {@link Plan#text}. */
    String plan(String database, String sql) throws QueryException;

    /**
     * Runs {@code EXPLAIN ANALYZE} in a transaction that is always rolled back, as {@link
     * Plan#analyze}.
     */
    String analyze(String database, String sql, boolean readOnly) throws QueryException;

    /** The rows from {@code from} up to {@code to}, fewer at the end, as {@link Rows#read}. */
    default Page read(Table table, List<Column> columns, long from, long to) throws QueryException {
      return read(table, columns, from, to, Rows.Filter.NONE);
    }

    /**
     * The rows matching the filter, in its order then the table's, from {@code from} up to
     * {@code to}, as {@link Rows#read}.
     */
    Page read(Table table, List<Column> columns, long from, long to, Rows.Filter filter)
        throws QueryException;

    /** The whole text of a column of the row its key names, as {@link Rows#whole}. */
    String whole(Table table, List<Column> columns, List<Object> row, int column)
        throws QueryException;

    /**
     * Whether a console result with these fields can be edited on this connection, as {@link
     * Editable#of}.
     */
    Optional<Editable> editable(String sql, List<Field> fields, boolean createdTemporaryTable)
        throws QueryException;

    /** Writes pending changes in one transaction on this connection, as {@link Changes#write}. */
    Changes.Outcome write(Changes changes) throws QueryException;

    /**
     * Reads all the table's rows with the chosen columns, whole, and hands them over as they come,
     * as {@link Rows#each}: the number of rows.
     */
    long export(Table table, List<Column> columns, List<Integer> chosen, Rows.Each each)
        throws QueryException, IOException;

    /**
     * Writes the source's rows into the table in batches, as {@link Inserts#write}; a read-only
     * connection refuses it before anything is sent.
     */
    Inserts.Report insert(
        Table table,
        List<Column> columns,
        List<Integer> targets,
        Inserts.Source source,
        Inserts.Options options,
        Inserts.Progress progress)
        throws QueryException, IOException;

    /**
     * Every row of the table for which the condition holds, whole, in the order of the key, the
     * indexes of its columns among the given ones, as {@link KeyedRead} reads them: a statement
     * that runs as {@link #run} does, its rows read a portion at a time, and nothing else runs on
     * the connection until it is over.
     *
     * @param columns all the table's columns, in their order
     * @param where the condition of a {@code WHERE} clause as the user typed it, blank for all
     *     rows, checked as a page's is on a read-only connection
     */
    Run scan(Table table, List<Column> columns, List<Integer> key, String where)
        throws QueryException;

    /**
     * The table's columns whose values the server makes itself, read from the catalog, as {@link
     * Generated#of} reads them.
     */
    Generated generated(Table table) throws QueryException;

    /**
     * Begins writing changes of the table in one transaction on this connection, a batch at a
     * time, as {@link Changes#writer}; nothing else runs on it until the writing is over.
     *
     * @throws QueryException {@link QueryException.Failure#ACCESS_DENIED} before anything is sent
     *     on a read-only connection
     */
    Writing writer(Table table) throws QueryException;

    /** Runs one single-document edit on this connection, as {@link DocumentSession#write}. */
    DocumentEdit.Outcome write(DocumentEdit edit) throws QueryException;

    /**
     * A statement to run, as {@link Execution} runs it; nothing runs before its first next.
     *
     * @throws QueryException {@link QueryException.Failure#CONNECTION_LOST} on a link that core
     *     reported lost
     */
    Run run(String sql) throws QueryException;

    /**
     * As {@link #run(String)}, logged under {@code purpose}.
     *
     * @throws QueryException {@link QueryException.Failure#CONNECTION_LOST} on a link that core
     *     reported lost
     */
    @Override
    default Run run(String sql, Purpose purpose) throws QueryException {
      return run(sql);
    }

    /**
     * Runs one plain-read SQL statement or read-only MongoDB shell statement for an AI agent, as
     * {@link AgentQuery#run} does.
     */
    default AgentQuery.Outcome agentQuery(String sql, int maxRows) throws QueryException {
      throw QueryException.of(
          QueryException.Failure.OTHER, "This server does not take agent queries");
    }

    /** Runs one read-only MongoDB shell statement, read once before, as {@link AgentQuery#run}. */
    default AgentQuery.Outcome agentQuery(Script.Parsed statement, int maxRows)
        throws QueryException {
      throw QueryException.of(
          QueryException.Failure.OTHER, "This server does not take document agent queries");
    }

    /**
     * Runs one MongoDB shell statement for an AI agent {@code execute} call on a writable document
     * session, logged under {@link Purpose#AGENT}, as {@link AgentExecute#run} does.
     */
    default AgentExecute.Outcome agentExecute(Script.Parsed statement) throws QueryException {
      throw QueryException.of(
          QueryException.Failure.OTHER, "This server does not take document agent writes");
    }

    /**
     * A statement to run with the values bound to its {@code ?} in order, null for NULL, as {@link
     * Execution} runs it. Where the console will drain the statement, the driver may fetch more
     * rows at a time after the first portion.
     *
     * @throws QueryException as {@link #run(String)} does, and where the server takes no values
     */
    default Run run(String sql, List<String> values, boolean drain) throws QueryException {
      if (!values.isEmpty()) {
        throw QueryException.of(
            QueryException.Failure.OTHER, "A server of documents takes no values to bind");
      }
      return run(sql);
    }

    /** A statement of the MongoDB shell, which runs as it was read: by its text elsewhere. */
    default Run run(Script.Parsed statement) throws QueryException {
      return run(statement.statement());
    }

    /**
     * Runs the file on the connection from its start to its end, as {@link FileRun#run} does, and
     * says how that went; {@link FileRun#cancel} stops it.
     *
     * @throws QueryException on a link that core reported lost, and on a server of documents,
     *     which runs no file of SQL
     */
    FileRun.Report runFile(FileRun file) throws QueryException;

    /** Makes the database the connection's own, where the server switches on one connection. */
    void use(String database) throws QueryException;

    /** How the session reads strings and names as it is set now, as {@link SessionQuoting#of}. */
    Quoting quoting() throws QueryException;

    /** What the server does now, read on this connection, as {@link Monitor} says. */
    Monitor monitor() throws QueryException;

    /** This connection as what a copy of tables reads, as {@link SqlSource}. */
    Source source() throws QueryException;

    /**
     * This connection as what a copy of tables writes, as {@link SqlTarget}; one of a read-only
     * profile says so, and the copy is refused.
     */
    Target target() throws QueryException;

    /**
     * The objects of the schema or database whose names or definitions match, read anew for the
     * search, as {@link Finder#objects} and {@link DocumentFinder#objects} say.
     */
    List<Found> objects(Container scope, Search search) throws QueryException;

    /** The tables and views of the schema or database with their estimated sizes, for a search. */
    List<Candidate> candidates(Container scope) throws QueryException;

    /**
     * The tables and views of the schema, or of the database where the server has no schemas, or
     * the one of them named, with their columns' types, as {@link Types#read} says.
     *
     * @throws QueryException {@link QueryException.Failure#OTHER} on a server of documents
     */
    List<TableType> types(Container container, Optional<String> table) throws QueryException;

    /**
     * Regular and partitioned tables of the schema or schemaless database (or the named table)
     * with their nullable non-generated columns and metadata, as {@link Nullability#list} says.
     *
     * @throws QueryException {@link QueryException.Failure#OTHER} on a server of documents
     */
    List<TableCandidate> nullabilityCandidates(Container container, Optional<String> table)
        throws QueryException;

    /**
     * Checks one candidate table for nullable columns holding no {@code NULL} values, as {@link
     * Nullability#check} says.
     *
     * @throws QueryException {@link QueryException.Failure#OTHER} on a server of documents
     */
    TableOutcome checkNullability(TableCandidate candidate, CheckOptions options)
        throws QueryException;

    /**
     * Opens a sample of the collection's documents for their types, of the size or of all where it
     * is empty, read a batch at a time as {@link CollectionSample} says.
     *
     * @throws QueryException {@link QueryException.Failure#OTHER} on a server of SQL
     */
    default Sampling sample(Table collection, OptionalLong size) throws QueryException {
      throw QueryException.of(QueryException.Failure.OTHER, "A table of SQL has its columns");
    }

    /** What a search finds in the table's data, as {@link Finder#search} says. */
    Hits search(Candidate table, Search search, boolean others) throws QueryException;

    /**
     * What exports the server's objects to a file of SQL on this connection, as {@link Exporter}
     * says.
     *
     * @throws QueryException {@link QueryException.Failure#OTHER} on a server of documents
     */
    Exporter exporter() throws QueryException;

    /** Reads the table's editable definition anew on this session. */
    TableDefinition definition(Table table) throws QueryException;

    /** Applies the preview, checking the table's current definition first. */
    void alter(TableChange change) throws QueryException;

    /**
     * What reads views' definitions and changes them on this connection, as {@link Views} says;
     * on a read-only connection it changes nothing.
     *
     * @throws QueryException {@link QueryException.Failure#OTHER} on a server of documents
     */
    Views views() throws QueryException;

    /**
     * Gives up the statement whose rows are not all read, if one is, as {@link Execution#abandon}:
     * what its end failed with, as a commit of what it changed, and what the server said.
     */
    Abandoned giveUp();

    /**
     * Closes it, giving up a statement whose rows are not all read first, as {@link #giveUp} says;
     * each within a limit, after which the connection is aborted. A failure to close is not
     * reported.
     */
    Abandoned close();

    /** Gives the connection up at once, from any thread, as one whose call never ends is. */
    void abort();
  }

  /**
   * Changes of a table written on a link in one transaction, as {@link Changes.Writer}: it has the
   * link until it is committed or rolled back.
   */
  interface Writing {

    /** Writes the batch: empty where it was written, else what rolled all back. */
    Optional<Changes.Outcome> write(Changes batch) throws QueryException;

    /** Commits what the batches wrote. */
    void commit() throws QueryException;

    /** Rolls back what the batches wrote, where it is not over. */
    void rollBack() throws QueryException;
  }

  /** A sample of a collection's documents, as {@link CollectionSample}: read on its link. */
  interface Sampling {

    /** Reads up to the number of documents more, as {@link CollectionSample#next} says. */
    CollectionSample.Step next(int count) throws QueryException;

    /** Frees the server's cursor, where one is left; what was read stays. */
    void close() throws QueryException;
  }

  /** A statement run on a link, as {@link Execution}: it has the link until it is over. */
  interface Run extends AgentSql.Run {

    // A loss while reading or releasing a cursor leaves the link unusable for the next call.
    private static Run track(
        AtomicBoolean gone, IntFunction<Portion> read, Supplier<Abandoned> release) {
      return new Run() {
        @Override
        public Portion next(int count) {
          var portion = read.apply(count);
          if (portion.connectionLoss() != null) {
            gone.set(true);
          }
          return portion;
        }

        @Override
        public Abandoned close() {
          return ended(gone, release.get());
        }
      };
    }

    private static Abandoned ended(AtomicBoolean gone, Abandoned abandoned) {
      if (abandoned.connectionLost()) {
        gone.set(true);
      }
      return abandoned;
    }
  }

  /**
   * A client of a server of documents. Its collections are its tables, as the tree and a table's
   * tab read them, and the fields its documents have its columns; it has no schemas, no plans and
   * no transactions. Once a call found the connection lost, it is gone for good, as {@link Real}.
   */
  record Documents(
      DocumentSession session,
      ServerVersion version,
      String database,
      AtomicReference<String> current, // the database a run is on
      AtomicReference<DocumentRun> open, // the statement whose documents are not all read
      AtomicBoolean gone)
      implements Link {

    private static final String NO_FIXED_COLUMNS = "A collection has no fixed columns";

    /**
     * @param database the database the profile names, or null for none
     * @param otherwise the database a run is on where the profile names none
     */
    static Documents of(
        DocumentSession session, ServerVersion version, String database, String otherwise) {
      return new Documents(
          session,
          version,
          database,
          new AtomicReference<>(database != null ? database : otherwise),
          new AtomicReference<>(),
          new AtomicBoolean());
    }

    private void usable() throws QueryException {
      if (gone.get()) {
        throw QueryException.of(QueryException.Failure.CONNECTION_LOST, GONE);
      }
    }

    private void readable() throws CatalogException {
      if (gone.get()) {
        throw CatalogException.of(CatalogException.Failure.CONNECTION_LOST, GONE);
      }
    }

    private CatalogException saw(CatalogException e) {
      if (e.failure() == CatalogException.Failure.CONNECTION_LOST) {
        gone.set(true);
      }
      return e;
    }

    private QueryException saw(QueryException e) {
      if (e.failure() == QueryException.Failure.CONNECTION_LOST) {
        gone.set(true);
      }
      return e;
    }

    @Override
    public List<Database> databases() throws CatalogException {
      readable();
      try {
        return session.databases();
      } catch (CatalogException e) {
        throw saw(e);
      }
    }

    @Override
    public List<Schema> schemas(Database database) {
      return List.of();
    }

    @Override
    public List<Table> tables(Container container) throws CatalogException {
      readable();
      try {
        return session.collections(container.database());
      } catch (CatalogException e) {
        throw saw(e);
      }
    }

    @Override
    public List<Table> allTables(Database database) throws CatalogException {
      return tables(database);
    }

    @Override
    public List<Column> columns(Table table) throws CatalogException {
      readable();
      try {
        return session.fields(table);
      } catch (CatalogException e) {
        throw saw(e);
      }
    }

    @Override
    public Map<String, List<Column>> columns(Container container, List<Table> tables)
        throws CatalogException {
      readable();
      var map = new LinkedHashMap<String, List<Column>>();
      for (var table : tables) {
        map.put(table.name(), columns(table));
      }
      return Collections.unmodifiableMap(map);
    }

    @Override
    public List<SampledPath> paths(Table table) throws CatalogException {
      readable();
      try {
        return session.paths(table);
      } catch (CatalogException e) {
        throw saw(e);
      }
    }

    @Override
    public List<ForeignKey> foreignKeys(Table table) {
      return List.of();
    }

    @Override
    public Map<String, List<ForeignKey>> outgoingKeys(Container container, List<Table> tables) {
      var map = new LinkedHashMap<String, List<ForeignKey>>();
      for (var table : tables) {
        map.put(table.name(), List.of());
      }
      return Collections.unmodifiableMap(map);
    }

    @Override
    public List<Index> indexes(Table table) throws CatalogException {
      readable();
      try {
        return session.indexes(table);
      } catch (CatalogException e) {
        throw saw(e);
      }
    }

    @Override
    public Map<String, List<Index>> indexes(Container container, List<Table> tables)
        throws CatalogException {
      readable();
      var map = new LinkedHashMap<String, List<Index>>();
      for (var table : tables) {
        map.put(table.name(), indexes(table));
      }
      return Collections.unmodifiableMap(map);
    }

    /** Parsed filter and sort documents of a {@link Rows.Filter}. */
    record Parsed(Document filter, Document sort) {}

    /**
     * Parses the filter and sort documents, refusing invalid syntax before anything is sent; a date
     * or an ObjectId without an argument is of the filter's now.
     */
    static Parsed parse(Rows.Filter filter) throws QueryException {
      if (filter == null || filter.empty()) {
        return new Parsed(Document.EMPTY, Document.EMPTY);
      }
      return new Parsed(
          document(filter.where(), "Filter", filter.now()),
          document(filter.order(), "Sort", filter.now()));
    }

    private static Document document(String text, String field, Instant now) throws QueryException {
      if (text == null || text.isBlank()) {
        return Document.EMPTY;
      }
      try {
        return Shell.document(text, now);
      } catch (SyntaxException e) {
        throw QueryException.of(
            QueryException.Failure.CLAUSE_REFUSED, field + ": " + e.getMessage());
      }
    }

    @Override
    public OptionalLong estimate(Table table, Rows.Filter filter) throws QueryException {
      usable();
      var parsed = parse(filter);
      try {
        return session.estimate(table, parsed.filter());
      } catch (QueryException e) {
        throw saw(e);
      }
    }

    @Override
    public long count(Table table, Rows.Filter filter) throws QueryException {
      usable();
      var parsed = parse(filter);
      try {
        return session.count(table, parsed.filter());
      } catch (QueryException e) {
        throw saw(e);
      }
    }

    /** A server of documents has no planner to ask. */
    @Override
    public OptionalLong estimate(String database, String sql) {
      return OptionalLong.empty();
    }

    /** Nor a plan to show. */
    @Override
    public String plan(String database, String sql) throws QueryException {
      throw QueryException.of(QueryException.Failure.OTHER, "No plan on a server of documents");
    }

    @Override
    public String analyze(String database, String sql, boolean readOnly) throws QueryException {
      throw QueryException.of(QueryException.Failure.OTHER, "No plan on a server of documents");
    }

    @Override
    public Page read(Table table, List<Column> columns, long from, long to, Rows.Filter filter)
        throws QueryException {
      usable();
      var parsed = parse(filter);
      try {
        return session.read(table, columns, from, to, parsed.filter(), parsed.sort());
      } catch (QueryException e) {
        throw saw(e);
      }
    }

    @Override
    public String whole(Table table, List<Column> columns, List<Object> row, int column)
        throws QueryException {
      usable();
      try {
        return session.whole(table, columns, row, column);
      } catch (QueryException e) {
        throw saw(e);
      }
    }

    @Override
    public Optional<Editable> editable(
        String sql, List<Field> fields, boolean createdTemporaryTable) {
      return Optional.empty();
    }

    @Override
    public Changes.Outcome write(Changes changes) throws QueryException {
      throw QueryException.of(
          QueryException.Failure.OTHER, "A server of documents does not take SQL row changes");
    }

    @Override
    public long export(Table table, List<Column> columns, List<Integer> chosen, Rows.Each each)
        throws QueryException {
      throw QueryException.of(
          QueryException.Failure.OTHER, "A collection is not exported to files yet");
    }

    @Override
    public Inserts.Report insert(
        Table table,
        List<Column> columns,
        List<Integer> targets,
        Inserts.Source source,
        Inserts.Options options,
        Inserts.Progress progress)
        throws QueryException {
      throw QueryException.of(
          QueryException.Failure.OTHER, "A collection does not import files yet");
    }

    @Override
    public Run scan(Table table, List<Column> columns, List<Integer> key, String where)
        throws QueryException {
      throw QueryException.of(
          QueryException.Failure.OTHER, "A server of documents is not compared row by row yet");
    }

    @Override
    public Generated generated(Table table) throws QueryException {
      throw QueryException.of(
          QueryException.Failure.OTHER, "A server of documents is not compared row by row yet");
    }

    @Override
    public Writing writer(Table table) throws QueryException {
      throw QueryException.of(
          QueryException.Failure.OTHER, "A server of documents does not take SQL row changes");
    }

    @Override
    public DocumentEdit.Outcome write(DocumentEdit edit) throws QueryException {
      usable();
      try {
        return session.write(edit);
      } catch (QueryException e) {
        throw saw(e);
      }
    }

    /** A statement of the MongoDB shell, on the database the link is on now. */
    @Override
    public Run run(String sql) throws QueryException {
      return run(Script.Parsed.of(sql), Purpose.STATEMENT);
    }

    @Override
    public Run run(String sql, Purpose purpose) throws QueryException {
      return run(Script.Parsed.of(sql), purpose);
    }

    @Override
    public Run run(Script.Parsed statement) throws QueryException {
      return run(statement, Purpose.STATEMENT);
    }

    private Run run(Script.Parsed statement, Purpose purpose) throws QueryException {
      usable();
      var running = new DocumentRun(session, current.get(), statement, current::set, purpose);
      open.set(running);
      return Run.track(gone, running::next, () -> {
        open.compareAndSet(running, null);
        return running.close();
      });
    }

    @Override
    public AgentQuery.Outcome agentQuery(Script.Parsed statement, int maxRows)
        throws QueryException {
      usable();
      var outcome = AgentQuery.run(session, current.get(), statement, maxRows);
      if (outcome.connectionLost()) {
        gone.set(true);
      }
      return outcome;
    }

    @Override
    public AgentExecute.Outcome agentExecute(Script.Parsed statement) throws QueryException {
      usable();
      var outcome = AgentExecute.run(session, current.get(), statement);
      if (outcome.connectionLost()) {
        gone.set(true);
      }
      return outcome;
    }

    @Override
    public FileRun.Report runFile(FileRun file) throws QueryException {
      throw QueryException.of(
          QueryException.Failure.OTHER, "A server of documents runs no file of SQL");
    }

    @Override
    public void use(String database) throws QueryException {
      usable();
      current.set(database);
    }

    @Override
    public void manual(boolean manual) throws QueryException {
      if (manual) {
        throw QueryException.of(
            QueryException.Failure.OTHER, "A server of documents has no transactions to end");
      }
    }

    /** Each command commits by itself, and none is ever open. */
    @Override
    public Status status() {
      return new Status(Transaction.NONE, true);
    }

    // The shell's text has neither.
    @Override
    public Quoting quoting() {
      return new Quoting(false, false);
    }

    @Override
    public Monitor monitor() throws QueryException {
      usable();
      return new DocumentMonitor(session);
    }

    // shortcut: collections are not copied yet; a copy of documents belongs here once they are.
    @Override
    public Source source() {
      throw new UnsupportedOperationException("Collections are not copied yet");
    }

    @Override
    public Target target() {
      throw new UnsupportedOperationException("Collections are not copied yet");
    }

    @Override
    public List<Found> objects(Container scope, Search search) throws QueryException {
      usable();
      try {
        return DocumentFinder.objects(session, scope.database(), search);
      } catch (QueryException e) {
        throw saw(e);
      }
    }

    @Override
    public List<Candidate> candidates(Container scope) throws QueryException {
      usable();
      try {
        return DocumentFinder.candidates(session, scope.database());
      } catch (QueryException e) {
        throw saw(e);
      }
    }

    @Override
    public List<TableType> types(Container container, Optional<String> table)
        throws QueryException {
      throw QueryException.of(QueryException.Failure.OTHER, NO_FIXED_COLUMNS);
    }

    @Override
    public List<TableCandidate> nullabilityCandidates(Container container, Optional<String> table)
        throws QueryException {
      throw QueryException.of(QueryException.Failure.OTHER, NO_FIXED_COLUMNS);
    }

    @Override
    public TableOutcome checkNullability(TableCandidate candidate, CheckOptions options)
        throws QueryException {
      throw QueryException.of(QueryException.Failure.OTHER, NO_FIXED_COLUMNS);
    }

    @Override
    public Sampling sample(Table collection, OptionalLong size) throws QueryException {
      usable();
      CollectionSample sample;
      try {
        sample = CollectionSample.open(session, collection, size, CollectionSample.BATCH);
      } catch (QueryException e) {
        throw saw(e);
      }
      return new Sampling() {
        @Override
        public CollectionSample.Step next(int count) throws QueryException {
          try {
            return sample.next(count);
          } catch (QueryException e) {
            throw saw(e);
          }
        }

        @Override
        public void close() throws QueryException {
          try {
            sample.close();
          } catch (QueryException e) {
            throw saw(e);
          }
        }
      };
    }

    @Override
    public Hits search(Candidate table, Search search, boolean others) throws QueryException {
      usable();
      try {
        return DocumentFinder.search(session, table, search);
      } catch (QueryException e) {
        throw saw(e);
      }
    }

    @Override
    public Exporter exporter() throws QueryException {
      throw QueryException.of(
          QueryException.Failure.OTHER, "A server of documents has no export to SQL");
    }

    @Override
    public TableDefinition definition(Table table) throws QueryException {
      throw QueryException.of(QueryException.Failure.OTHER, NO_FIXED_COLUMNS);
    }

    @Override
    public void alter(TableChange change) throws QueryException {
      throw QueryException.of(QueryException.Failure.OTHER, NO_FIXED_COLUMNS);
    }

    @Override
    public Views views() throws QueryException {
      throw QueryException.of(
          QueryException.Failure.OTHER, "A server of documents has no views of SQL");
    }

    @Override
    public Abandoned giveUp() {
      var left = open.getAndSet(null);
      return left == null ? Abandoned.NOTHING : Run.ended(gone, left.close());
    }

    /** Each within {@link DocumentSession#GRACE}, after which it is given up. */
    @Override
    public Abandoned close() {
      var ended = giveUp();
      gone.set(true);
      session.close();
      return ended;
    }

    @Override
    public void abort() {
      gone.set(true);
      session.close();
    }
  }

  /**
   * A connection of a driver. Once core has said that it is lost or given up, as when ending a
   * statement found the server gone or ran past its deadline, it is gone for good: every later
   * call fails as lost, before it touches the connection.
   */
  record Real(
      Connection connection,
      Provider provider,
      ServerVersion version,
      String database,
      boolean readOnly, // of a read-only profile, whose session the server keeps read-only
      AtomicReference<Execution> open, // the statement whose rows are not all read, or null
      AtomicBoolean gone)
      implements Link {

    static Real of(
        Connection connection,
        Provider provider,
        ServerVersion version,
        String database,
        boolean readOnly) {
      return new Real(
          connection,
          provider,
          version,
          database,
          readOnly,
          new AtomicReference<>(),
          new AtomicBoolean());
    }

    private void usable() throws QueryException {
      if (gone.get()) {
        throw QueryException.of(QueryException.Failure.CONNECTION_LOST, GONE);
      }
    }

    private void readable() throws CatalogException {
      if (gone.get()) {
        throw CatalogException.of(CatalogException.Failure.CONNECTION_LOST, GONE);
      }
    }

    @Override
    public List<Database> databases() throws CatalogException {
      readable();
      return Catalog.databases(connection, provider);
    }

    @Override
    public List<Schema> schemas(Database database) throws CatalogException {
      readable();
      return Catalog.schemas(connection, provider, database);
    }

    @Override
    public List<Table> tables(Container container) throws CatalogException {
      readable();
      return Catalog.tables(connection, provider, container);
    }

    @Override
    public List<Table> allTables(Database database) throws CatalogException {
      readable();
      return Catalog.allTables(connection, provider, database);
    }

    @Override
    public List<Column> columns(Table table) throws CatalogException {
      readable();
      return Catalog.columns(connection, provider, table);
    }

    @Override
    public Map<String, List<Column>> columns(Container container, List<Table> tables)
        throws CatalogException {
      readable();
      return Catalog.columns(connection, provider, container, tables);
    }

    @Override
    public List<Routine> routines(Container container) throws CatalogException {
      readable();
      return Catalog.routines(connection, provider, container);
    }

    @Override
    public Routine.Source source(Routine routine) throws CatalogException {
      readable();
      return Catalog.source(connection, provider, routine);
    }

    @Override
    public Routines.Outcome define(
        Container container, Routines.Change change, Routines.Applying applying)
        throws QueryException {
      usable();
      var outcome = Routines.apply(connection, provider, change, readOnly, applying);
      if (outcome instanceof Routines.Outcome.Failed f
          && f.failure().kind() == Failure.Kind.CONNECTION_LOST) {
        gone.set(true);
      }
      return outcome;
    }

    @Override
    public List<ForeignKey> foreignKeys(Table table) throws CatalogException {
      readable();
      return Catalog.foreignKeys(connection, provider, table);
    }

    @Override
    public Map<String, List<ForeignKey>> outgoingKeys(Container container, List<Table> tables)
        throws CatalogException {
      readable();
      return Catalog.outgoingKeys(connection, provider, container, tables);
    }

    @Override
    public List<Index> indexes(Table table) throws CatalogException {
      readable();
      return Catalog.indexes(connection, provider, table);
    }

    @Override
    public Map<String, List<Index>> indexes(Container container, List<Table> tables)
        throws CatalogException {
      readable();
      return Catalog.indexes(connection, provider, container, tables);
    }

    @Override
    public OptionalLong estimate(Table table, Rows.Filter filter) throws QueryException {
      usable();
      return Rows.estimate(connection, provider, table, filter, readOnly);
    }

    @Override
    public OptionalLong estimate(String database, String sql) throws QueryException {
      usable();
      return Plan.rows(connection, provider, database, sql);
    }

    @Override
    public String plan(String database, String sql) throws QueryException {
      usable();
      return Plan.text(connection, provider, version, database, sql, readOnly);
    }

    @Override
    public String analyze(String database, String sql, boolean readOnly) throws QueryException {
      usable();
      return Plan.analyze(connection, provider, database, sql, this.readOnly || readOnly);
    }

    @Override
    public long count(Table table, Rows.Filter filter) throws QueryException {
      usable();
      return Rows.count(connection, provider, table, filter, readOnly);
    }

    @Override
    public Page read(Table table, List<Column> columns, long from, long to, Rows.Filter filter)
        throws QueryException {
      usable();
      return Rows.read(
          connection, provider, table, columns, new Rows.Range(from, to), filter, readOnly);
    }

    @Override
    public String whole(Table table, List<Column> columns, List<Object> row, int column)
        throws QueryException {
      usable();
      return Rows.whole(connection, provider, table, columns, row, column);
    }

    @Override
    public Optional<Editable> editable(
        String sql, List<Field> fields, boolean createdTemporaryTable) throws QueryException {
      usable();
      return Editable.of(connection, provider, sql, fields, createdTemporaryTable);
    }

    @Override
    public Changes.Outcome write(Changes changes) throws QueryException {
      usable();
      return changes.write(connection, provider);
    }

    @Override
    public long export(Table table, List<Column> columns, List<Integer> chosen, Rows.Each each)
        throws QueryException, IOException {
      usable();
      return Rows.each(connection, provider, table, columns, chosen, each);
    }

    @Override
    public Inserts.Report insert(
        Table table,
        List<Column> columns,
        List<Integer> targets,
        Inserts.Source source,
        Inserts.Options options,
        Inserts.Progress progress)
        throws QueryException, IOException {
      usable();
      return Inserts.write(
          connection, provider, table, columns, targets, source, options, readOnly, progress);
    }

    @Override
    public DocumentEdit.Outcome write(DocumentEdit edit) throws QueryException {
      throw QueryException.of(
          QueryException.Failure.OTHER, "A server of SQL does not take document edits");
    }

    @Override
    public Run scan(Table table, List<Column> columns, List<Integer> key, String where)
        throws QueryException {
      usable();
      return running(new Execution(
          connection,
          provider,
          KeyedRead.of(connection, provider, table, columns, key, where, readOnly)));
    }

    @Override
    public Generated generated(Table table) throws QueryException {
      usable();
      return Generated.of(connection, provider, table);
    }

    // A read-only session would refuse the first statement that writes: nothing is sent.
    @Override
    public Writing writer(Table table) throws QueryException {
      usable();
      if (readOnly) {
        throw QueryException.of(
            QueryException.Failure.ACCESS_DENIED,
            "The connection is read-only, so nothing is written on it");
      }
      var writer = Changes.writer(connection, provider, table);
      return new Writing() {
        @Override
        public Optional<Changes.Outcome> write(Changes batch) throws QueryException {
          usable();
          return writer.write(batch);
        }

        @Override
        public void commit() throws QueryException {
          usable();
          writer.commit();
        }

        @Override
        public void rollBack() throws QueryException {
          writer.rollBack();
        }
      };
    }

    @Override
    public Run run(String sql) throws QueryException {
      return run(sql, Purpose.STATEMENT);
    }

    @Override
    public Run run(String sql, Purpose purpose) throws QueryException {
      usable();
      return running(new Execution(connection, provider, sql, List.of(), readOnly, purpose));
    }

    @Override
    public Run run(String sql, List<String> values, boolean drain) throws QueryException {
      usable();
      return running(
          drain && values.isEmpty()
              ? Execution.forDrain(connection, provider, sql, readOnly)
              : new Execution(connection, provider, sql, values, readOnly, Purpose.STATEMENT));
    }

    @Override
    public AgentQuery.Outcome agentQuery(String sql, int maxRows) throws QueryException {
      usable();
      var outcome = AgentQuery.run(connection, provider, sql, maxRows);
      if (outcome.connectionLost()) {
        gone.set(true);
      }
      return outcome;
    }

    // The execution as the statement open on the link until it is over.
    private Run running(Execution execution) {
      open.set(execution);
      return Run.track(gone, execution::next, () -> {
        open.compareAndSet(execution, null);
        return execution.abandon();
      });
    }

    @Override
    public FileRun.Report runFile(FileRun file) throws QueryException {
      usable();
      return file.run(FileRun.target(connection, provider, readOnly));
    }

    @Override
    public void use(String database) throws QueryException {
      usable();
      // Through core's worker, so that an interrupt never lands in the driver's socket I/O.
      Journal.call(
          Purpose.SESSION,
          Journal.catalog(database),
          () -> Query.run(connection, provider, () -> {
            connection.setCatalog(database);
            return null;
          }));
    }

    @Override
    public void manual(boolean manual) throws QueryException {
      usable();
      Query.run(connection, provider, () -> {
        if (connection.getAutoCommit() == manual) {
          Journal.call(Purpose.TRANSACTION, Journal.autoCommit(!manual), () -> {
            connection.setAutoCommit(!manual);
            return null;
          });
        }
        return null;
      });
    }

    @Override
    public Status status() throws QueryException {
      usable();
      return Status.of(connection, provider);
    }

    @Override
    public Quoting quoting() throws QueryException {
      usable();
      return SessionQuoting.of(connection, provider);
    }

    @Override
    public Monitor monitor() throws QueryException {
      usable();
      return new SqlMonitor(connection, provider);
    }

    @Override
    public Source source() throws QueryException {
      usable();
      return new SqlSource(connection, provider);
    }

    @Override
    public Target target() throws QueryException {
      usable();
      return new SqlTarget(connection, provider, version, readOnly);
    }

    @Override
    public List<Found> objects(Container scope, Search search) throws QueryException {
      usable();
      return Finder.objects(connection, provider, scope, search);
    }

    @Override
    public List<Candidate> candidates(Container scope) throws QueryException {
      usable();
      return Finder.candidates(connection, provider, scope);
    }

    @Override
    public List<TableType> types(Container container, Optional<String> table)
        throws QueryException {
      usable();
      return Types.read(connection, provider, container, table);
    }

    @Override
    public List<TableCandidate> nullabilityCandidates(Container container, Optional<String> table)
        throws QueryException {
      usable();
      return Nullability.list(connection, provider, container, table);
    }

    @Override
    public TableOutcome checkNullability(TableCandidate candidate, CheckOptions options)
        throws QueryException {
      usable();
      return Nullability.check(connection, provider, candidate, options);
    }

    @Override
    public Hits search(Candidate table, Search search, boolean others) throws QueryException {
      usable();
      return Finder.search(connection, provider, table, search, others);
    }

    @Override
    public Exporter exporter() throws QueryException {
      usable();
      return new SqlExporter(connection, provider);
    }

    @Override
    public TableDefinition definition(Table table) throws QueryException {
      usable();
      return TableDefinition.read(connection, provider, table);
    }

    @Override
    public void alter(TableChange change) throws QueryException {
      usable();
      change.apply(connection, provider, readOnly);
    }

    @Override
    public Views views() throws QueryException {
      usable();
      return new SqlViews(connection, provider, readOnly);
    }

    @Override
    public Abandoned giveUp() {
      // A statement that ran well keeps what it changed, though its rows were not all read.
      var left = open.getAndSet(null);
      return left == null ? Abandoned.NOTHING : Run.ended(gone, left.abandon());
    }

    @Override
    public Abandoned close() {
      var ended = giveUp();
      try {
        Query.within(connection, provider, Query.GRACE, () -> {
          Connector.close(connection);
          return null;
        });
      } catch (QueryException _) {
        // Given up: what mattered, the statement's end, is said already.
      } finally {
        Connector.release(connection); // also when the driver never finishes close()
      }
      return ended;
    }

    @Override
    public void abort() {
      var aborter =
          Thread.ofVirtual().name("abort a connection").start(() -> Connector.abort(connection));
      try {
        aborter.join(Query.GRACE);
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      } finally {
        Connector.release(connection);
      }
    }
  }
}
