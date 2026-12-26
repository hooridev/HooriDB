package dev.hoori.db.app;

import dev.hoori.db.core.Texts;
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
import dev.hoori.db.core.connect.Credentials;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.connection.ServerVersion;
import dev.hoori.db.core.data.Changes;
import dev.hoori.db.core.data.Editable;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Inserts;
import dev.hoori.db.core.data.Page;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.definition.Definition;
import dev.hoori.db.core.definition.Listed;
import dev.hoori.db.core.definition.Placement;
import dev.hoori.db.core.definition.TableChange;
import dev.hoori.db.core.definition.TableDefinition;
import dev.hoori.db.core.definition.ViewChange;
import dev.hoori.db.core.definition.ViewDefinition;
import dev.hoori.db.core.definition.Views;
import dev.hoori.db.core.document.DocumentEdit;
import dev.hoori.db.core.document.DocumentSession.SampledPath;
import dev.hoori.db.core.document.Script;
import dev.hoori.db.core.driver.LoadedDriver;
import dev.hoori.db.core.dump.Dump;
import dev.hoori.db.core.dump.Exporter;
import dev.hoori.db.core.execution.Abandoned;
import dev.hoori.db.core.execution.FileRun;
import dev.hoori.db.core.execution.Portion;
import dev.hoori.db.core.execution.Status;
import dev.hoori.db.core.find.Candidate;
import dev.hoori.db.core.find.Found;
import dev.hoori.db.core.find.Hits;
import dev.hoori.db.core.find.Search;
import dev.hoori.db.core.log.Journal;
import dev.hoori.db.core.log.Logged;
import dev.hoori.db.core.log.Outcome;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.log.Recorder;
import dev.hoori.db.core.log.Sent;
import dev.hoori.db.core.mcp.AgentExecute;
import dev.hoori.db.core.mcp.AgentQuery;
import dev.hoori.db.core.monitor.Block;
import dev.hoori.db.core.monitor.Counter;
import dev.hoori.db.core.monitor.Monitor;
import dev.hoori.db.core.monitor.ServerSession;
import dev.hoori.db.core.monitor.ServerVariable;
import dev.hoori.db.core.nullability.CheckOptions;
import dev.hoori.db.core.nullability.TableCandidate;
import dev.hoori.db.core.nullability.TableOutcome;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.routine.Routines;
import dev.hoori.db.core.sql.Quoting;
import dev.hoori.db.core.sync.Generated;
import dev.hoori.db.core.transfer.Batch;
import dev.hoori.db.core.transfer.Selection;
import dev.hoori.db.core.transfer.Source;
import dev.hoori.db.core.transfer.Target;
import dev.hoori.db.core.types.CollectionSample;
import dev.hoori.db.core.types.TableType;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;

/**
 * Servers whose connections log what they send: each call on a link binds core's {@link Journal}
 * to the statement log, with the connection and the database the call is about, while logging is
 * on. What holds the connection's password, a statement or a server's words, is withheld, as a
 * console withholds it. Of a statement of a file that runs, the log keeps the start alone, as a
 * dump's may run to megabytes.
 */
record Recorded(Servers servers, StatementLog log) implements Servers {

  /** What a statement that holds the connection's password is logged as. */
  static final String WITHHELD = "/* Not shown, as it holds the connection's password. */";

  /** How many chars of a statement of a file the log keeps, before a comment with its length. */
  static final int SHOWN = 4_096;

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
    // What opening sends, as a read-only profile's statement, is logged as the link's calls are.
    var id = profile.id();
    var secret = new Secret(credentials.copy());
    try {
      Journal.Call<Link, ConnectionException> call = () -> forAgent
          ? servers.openForAgent(profile, credentials, driver, timeout)
          : servers.open(profile, credentials, driver, timeout);
      var link =
          log.on() ? Journal.recording(sent -> secret.log(log, id, sent, null), call) : call.call();
      return new RecordedLink(link, id, secret, log);
    } catch (ConnectionException | RuntimeException e) {
      secret.wipe();
      throw e;
    }
  }

  /**
   * The connection's secrets, as long as what its link sends is logged: work that outlives the
   * link, as a give-up whose worker the server keeps waiting, logs nothing once they are wiped, as
   * secrets could no longer be found in what it sent.
   */
  static final class Secret {

    private final Credentials credentials;
    private boolean wiped;

    Secret(char[] password) {
      this(Credentials.of(password));
    }

    Secret(Credentials credentials) {
      this.credentials = credentials;
    }

    // Logs the entry without any secret, unless the secrets went.
    void log(StatementLog log, UUID connection, Sent sent, String database) {
      Sent checked;
      synchronized (this) {
        if (wiped) {
          return;
        }
        checked = checked(sent, database);
      }
      log.add(new Logged(connection, checked));
    }

    // The entry as it is logged: on the database it was sent to, and without what holds any
    // secret, in its text, its database or its failure's message; a file's statement cut short
    // once the whole of it was looked at for secrets.
    private Sent checked(Sent sent, String database) {
      var on = sent.database() != null ? sent.database() : database;
      if (on != null && credentials.appearsIn(on)) {
        on = null;
      }
      var text = credentials.appearsIn(sent.text()) ? WITHHELD : sent.text();
      if (sent.purpose() == Purpose.FILE) {
        text = shortened(text);
      }
      var outcome =
          sent.outcome() instanceof Outcome.Failed(String message) && credentials.appearsIn(message)
              ? new Outcome.Failed(ConnectionException.WITHHELD)
              : sent.outcome();
      return new Sent(sent.at(), sent.purpose(), on, text, sent.took(), outcome);
    }

    synchronized void wipe() {
      wiped = true;
      credentials.wipe();
    }
  }

  // The first SHOWN chars of the text, as Texts.start cuts it, and its length.
  static String shortened(String text) {
    if (text.length() <= SHOWN) {
      return text;
    }
    return Texts.start(text, SHOWN) + "\n/* … " + text.length() + " characters in all. */";
  }

  /** A link that logs each of its calls; its copy of the password goes when it closes or aborts. */
  static final class RecordedLink implements Link {

    private final Link link;
    private final UUID connection;
    private final Secret secret;
    private final StatementLog log;
    private volatile String current; // the database the session is on, as far as is known

    RecordedLink(Link link, UUID connection, Secret secret, StatementLog log) {
      this.link = link;
      this.connection = connection;
      this.secret = secret;
      this.log = log;
      this.current = link.database();
    }

    // The call, with what it sends logged about the database; the session's where null.
    private <T, E extends Exception> T recorded(String database, Journal.Call<T, E> call) throws E {
      if (!log.on()) {
        return call.call();
      }
      return Journal.recording(
          sent -> secret.log(log, connection, sent, database != null ? database : current), call);
    }

    private static String of(Container container) {
      return container.database().name();
    }

    private static String of(Table table) {
      return of(table.container());
    }

    @Override
    public ServerVersion version() {
      return link.version();
    }

    @Override
    public String database() {
      return link.database();
    }

    @Override
    public List<Database> databases() throws CatalogException {
      return recorded(null, link::databases);
    }

    @Override
    public List<Schema> schemas(Database database) throws CatalogException {
      return recorded(database.name(), () -> link.schemas(database));
    }

    @Override
    public List<Table> tables(Container container) throws CatalogException {
      return recorded(of(container), () -> link.tables(container));
    }

    @Override
    public List<Table> allTables(Database database) throws CatalogException {
      return recorded(database.name(), () -> link.allTables(database));
    }

    @Override
    public List<Column> columns(Table table) throws CatalogException {
      return recorded(of(table), () -> link.columns(table));
    }

    @Override
    public Map<String, List<Column>> columns(Container container, List<Table> tables)
        throws CatalogException {
      return recorded(of(container), () -> link.columns(container, tables));
    }

    @Override
    public List<SampledPath> paths(Table table) throws CatalogException {
      return recorded(of(table), () -> link.paths(table));
    }

    @Override
    public List<Routine> routines(Container container) throws CatalogException {
      return recorded(of(container), () -> link.routines(container));
    }

    @Override
    public Routine.Source source(Routine routine) throws CatalogException {
      return recorded(of(routine.container()), () -> link.source(routine));
    }

    @Override
    public Routines.Outcome define(
        Container container, Routines.Change change, Routines.Applying applying)
        throws QueryException {
      return recorded(of(container), () -> link.define(container, change, applying));
    }

    @Override
    public List<ForeignKey> foreignKeys(Table table) throws CatalogException {
      return recorded(of(table), () -> link.foreignKeys(table));
    }

    @Override
    public Map<String, List<ForeignKey>> outgoingKeys(Container container, List<Table> tables)
        throws CatalogException {
      return recorded(of(container), () -> link.outgoingKeys(container, tables));
    }

    @Override
    public List<Index> indexes(Table table) throws CatalogException {
      return recorded(of(table), () -> link.indexes(table));
    }

    @Override
    public Map<String, List<Index>> indexes(Container container, List<Table> tables)
        throws CatalogException {
      return recorded(of(container), () -> link.indexes(container, tables));
    }

    @Override
    public OptionalLong estimate(Table table, Rows.Filter filter) throws QueryException {
      return recorded(of(table), () -> link.estimate(table, filter));
    }

    @Override
    public long count(Table table, Rows.Filter filter) throws QueryException {
      return recorded(of(table), () -> link.count(table, filter));
    }

    @Override
    public OptionalLong estimate(String database, String sql) throws QueryException {
      var on = database == null || database.isEmpty() ? null : database;
      return recorded(on, () -> link.estimate(database, sql));
    }

    @Override
    public String plan(String database, String sql) throws QueryException {
      var on = database == null || database.isEmpty() ? null : database;
      return recorded(on, () -> link.plan(database, sql));
    }

    @Override
    public String analyze(String database, String sql, boolean readOnly) throws QueryException {
      var on = database == null || database.isEmpty() ? null : database;
      return recorded(on, () -> link.analyze(database, sql, readOnly));
    }

    @Override
    public Page read(Table table, List<Column> columns, long from, long to, Rows.Filter filter)
        throws QueryException {
      return recorded(of(table), () -> link.read(table, columns, from, to, filter));
    }

    @Override
    public String whole(Table table, List<Column> columns, List<Object> row, int column)
        throws QueryException {
      return recorded(of(table), () -> link.whole(table, columns, row, column));
    }

    @Override
    public Optional<Editable> editable(
        String sql, List<Field> fields, boolean createdTemporaryTable) throws QueryException {
      return recorded(null, () -> link.editable(sql, fields, createdTemporaryTable));
    }

    @Override
    public Changes.Outcome write(Changes changes) throws QueryException {
      return recorded(of(changes.table()), () -> link.write(changes));
    }

    @Override
    public DocumentEdit.Outcome write(DocumentEdit edit) throws QueryException {
      return recorded(of(edit.collection()), () -> link.write(edit));
    }

    @Override
    public long export(Table table, List<Column> columns, List<Integer> chosen, Rows.Each each)
        throws QueryException, IOException {
      return withFiles(of(table), () -> link.export(table, columns, chosen, each));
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
      return withFiles(
          of(table), () -> link.insert(table, columns, targets, source, options, progress));
    }

    /** A call that reads or writes a file besides the server, as {@link #recorded} logs it. */
    private interface FileCall<T> {
      T call() throws QueryException, IOException;
    }

    private <T> T withFiles(String database, FileCall<T> call) throws QueryException, IOException {
      try {
        return recorded(database, call::call);
      } catch (Exception failure) {
        switch (failure) {
          case QueryException query -> throw query;
          case IOException io -> throw io;
          case RuntimeException runtime -> throw runtime;
          default -> throw new IllegalStateException(failure);
        }
      }
    }

    @Override
    public Run scan(Table table, List<Column> columns, List<Integer> key, String where)
        throws QueryException {
      return recorded(of(table), recorded(of(table), () -> link.scan(table, columns, key, where)));
    }

    @Override
    public Generated generated(Table table) throws QueryException {
      return recorded(of(table), () -> link.generated(table));
    }

    @Override
    public Writing writer(Table table) throws QueryException {
      var on = of(table);
      var writing = recorded(on, () -> link.writer(table));
      return new Writing() {
        @Override
        public Optional<Changes.Outcome> write(Changes batch) throws QueryException {
          return recorded(on, () -> writing.write(batch));
        }

        @Override
        public void commit() throws QueryException {
          recorded(on, () -> {
            writing.commit();
            return null;
          });
        }

        @Override
        public void rollBack() throws QueryException {
          recorded(on, () -> {
            writing.rollBack();
            return null;
          });
        }
      };
    }

    @Override
    public Run run(String sql) throws QueryException {
      return recorded(link.run(sql));
    }

    @Override
    public Run run(String sql, Purpose purpose) throws QueryException {
      return recorded(link.run(sql, purpose));
    }

    @Override
    public Run run(String sql, List<String> values, boolean drain) throws QueryException {
      return recorded(link.run(sql, values, drain));
    }

    @Override
    public AgentQuery.Outcome agentQuery(String sql, int maxRows) throws QueryException {
      return recorded(null, () -> link.agentQuery(sql, maxRows));
    }

    @Override
    public AgentQuery.Outcome agentQuery(Script.Parsed statement, int maxRows)
        throws QueryException {
      return recorded(null, () -> link.agentQuery(statement, maxRows));
    }

    @Override
    public AgentExecute.Outcome agentExecute(Script.Parsed statement) throws QueryException {
      return recorded(null, () -> link.agentExecute(statement));
    }

    @Override
    public Run run(Script.Parsed statement) throws QueryException {
      return recorded(link.run(statement));
    }

    // A run whose portions and end are logged as the link's calls are.
    private Run recorded(Run run) {
      return recorded(null, run);
    }

    // As recorded(Run), about the database; the session's where null.
    private Run recorded(String database, Run run) {
      return new Run() {
        @Override
        public Portion next(int count) {
          return recorded(database, () -> run.next(count));
        }

        @Override
        public Abandoned close() {
          return recorded(database, run::close);
        }
      };
    }

    @Override
    public void use(String database) throws QueryException {
      recorded(database, () -> {
        link.use(database);
        return null;
      });
      current = database;
    }

    @Override
    public void manual(boolean manual) throws QueryException {
      recorded(null, () -> {
        link.manual(manual);
        return null;
      });
    }

    // Recorded whether the log is on or not, as a file runs long and the log may be turned on
    // meanwhile; while it is off, what is sent is not made into entries.
    @Override
    public FileRun.Report runFile(FileRun file) throws QueryException {
      var recorder = new Recorder() {
        @Override
        public void sent(Sent sent) {
          secret.log(log, connection, sent, current);
        }

        @Override
        public boolean taking() {
          return log.on();
        }
      };
      return Journal.recording(recorder, () -> link.runFile(file));
    }

    // Only cancels and ends are logged: the monitor's periodic reads run unbound so that they do
    // not fill the statement log.
    @Override
    public Monitor monitor() throws QueryException {
      var monitor = link.monitor();
      return new Monitor() {
        @Override
        public List<ServerSession> sessions() throws QueryException {
          return monitor.sessions();
        }

        @Override
        public boolean cancel(ServerSession session) throws QueryException {
          return recorded(null, () -> monitor.cancel(session));
        }

        @Override
        public boolean end(ServerSession session) throws QueryException {
          return recorded(null, () -> monitor.end(session));
        }

        @Override
        public List<ServerVariable> variables() throws QueryException {
          return monitor.variables();
        }

        @Override
        public List<Counter> status() throws QueryException {
          return monitor.status();
        }

        @Override
        public Optional<List<Block>> locks() throws QueryException {
          return monitor.locks();
        }
      };
    }

    // A call of a copy's session, recorded, failing as the session's calls fail.
    private <T> T copying(String database, Journal.Call<T, Exception> call)
        throws QueryException, CatalogException, InterruptedException {
      try {
        return recorded(database, call);
      } catch (Exception failure) {
        switch (failure) {
          case QueryException query -> throw query;
          case CatalogException catalog -> throw catalog;
          case InterruptedException interrupted -> throw interrupted;
          case RuntimeException runtime -> throw runtime;
          default -> throw new IllegalStateException("Unexpected copy failure", failure);
        }
      }
    }

    // What a copy reads, logged about the database of the table it reads.
    @Override
    public Source source() throws QueryException {
      var source = link.source();
      return new Source() {
        @Override
        public Provider provider() {
          return source.provider();
        }

        @Override
        public void prepare() throws QueryException, CatalogException, InterruptedException {
          copying(null, () -> {
            source.prepare();
            return null;
          });
        }

        @Override
        public List<Column> columns(Table table)
            throws QueryException, CatalogException, InterruptedException {
          return copying(of(table), () -> source.columns(table));
        }

        @Override
        public long count(Table table)
            throws QueryException, CatalogException, InterruptedException {
          return copying(of(table), () -> source.count(table));
        }

        @Override
        public Definition definition(Table table, Placement placement)
            throws QueryException, CatalogException, InterruptedException {
          return copying(of(table), () -> source.definition(table, placement));
        }

        @Override
        public String identity() throws QueryException, CatalogException, InterruptedException {
          return copying(null, source::identity);
        }

        @Override
        public Reading read(Selection selection)
            throws QueryException, CatalogException, InterruptedException {
          var database = of(selection.table());
          var reading = copying(database, () -> source.read(selection));
          return new Reading() {
            @Override
            public Batch next(int count, long budget)
                throws QueryException, CatalogException, InterruptedException {
              return copying(database, () -> reading.next(count, budget));
            }

            @Override
            public void close() throws QueryException, CatalogException, InterruptedException {
              copying(database, () -> {
                reading.close();
                return null;
              });
            }
          };
        }
      };
    }

    // What a copy writes, logged about the database of the table it writes.
    @Override
    public Target target() throws QueryException {
      var target = link.target();
      return new Target() {
        @Override
        public Provider provider() {
          return target.provider();
        }

        @Override
        public boolean readOnly() {
          return target.readOnly();
        }

        @Override
        public void prepare() throws QueryException, CatalogException, InterruptedException {
          copying(null, () -> {
            target.prepare();
            return null;
          });
        }

        @Override
        public String identity() throws QueryException, CatalogException, InterruptedException {
          return copying(null, target::identity);
        }

        @Override
        public OptionalLong statementLimit()
            throws QueryException, CatalogException, InterruptedException {
          return copying(null, target::statementLimit);
        }

        @Override
        public Shape shape(Table table)
            throws QueryException, CatalogException, InterruptedException {
          return copying(of(table), () -> target.shape(table));
        }

        @Override
        public List<ForeignKey> foreignKeys(Table table)
            throws QueryException, CatalogException, InterruptedException {
          return copying(of(table), () -> target.foreignKeys(table));
        }

        @Override
        public boolean hasRows(Table table)
            throws QueryException, CatalogException, InterruptedException {
          return copying(of(table), () -> target.hasRows(table));
        }

        @Override
        public boolean keyChecks(boolean on)
            throws QueryException, CatalogException, InterruptedException {
          return copying(null, () -> target.keyChecks(on));
        }

        @Override
        public long unmatched(ForeignKey key)
            throws QueryException, CatalogException, InterruptedException {
          return copying(of(key.table()), () -> target.unmatched(key));
        }

        @Override
        public Set<String> taken(Table table)
            throws QueryException, CatalogException, InterruptedException {
          return copying(of(table), () -> target.taken(table));
        }

        @Override
        public boolean transactional(Table table)
            throws QueryException, CatalogException, InterruptedException {
          return copying(of(table), () -> target.transactional(table));
        }

        @Override
        public void begin() throws QueryException, CatalogException, InterruptedException {
          copying(null, () -> {
            target.begin();
            return null;
          });
        }

        @Override
        public long empty(Table table)
            throws QueryException, CatalogException, InterruptedException {
          return copying(of(table), () -> target.empty(table));
        }

        @Override
        public long write(Table table, List<String> columns, List<List<Object>> rows)
            throws QueryException, CatalogException, InterruptedException {
          return copying(of(table), () -> target.write(table, columns, rows));
        }

        @Override
        public Written writeEach(
            Table table, List<String> columns, List<List<Object>> rows, boolean transactional)
            throws QueryException, CatalogException, InterruptedException {
          return copying(of(table), () -> target.writeEach(table, columns, rows, transactional));
        }

        @Override
        public void execute(Table table, List<String> statements)
            throws QueryException, CatalogException, InterruptedException {
          copying(of(table), () -> {
            target.execute(table, statements);
            return null;
          });
        }

        @Override
        public void written(Table table, List<String> columns)
            throws QueryException, CatalogException, InterruptedException {
          copying(of(table), () -> {
            target.written(table, columns);
            return null;
          });
        }

        @Override
        public void commit() throws QueryException, CatalogException, InterruptedException {
          copying(null, () -> {
            target.commit();
            return null;
          });
        }

        @Override
        public void rollback() throws QueryException, CatalogException, InterruptedException {
          copying(null, () -> {
            target.rollback();
            return null;
          });
        }

        @Override
        public void end() throws QueryException, CatalogException, InterruptedException {
          copying(null, () -> {
            target.end();
            return null;
          });
        }
      };
    }

    // What the export sends, logged about the database it exports.
    @Override
    public Exporter exporter() throws QueryException {
      var exporter = link.exporter();
      return new Exporter() {
        @Override
        public List<Listed> list(Container container) throws QueryException {
          return recorded(of(container), () -> exporter.list(container));
        }

        @Override
        public Dump.Written write(Dump.Choice choice, Path file, Dump.Progress progress)
            throws QueryException, IOException {
          return withFiles(choice.database().name(), () -> exporter.write(choice, file, progress));
        }
      };
    }

    @Override
    public TableDefinition definition(Table table) throws QueryException {
      return recorded(of(table), () -> link.definition(table));
    }

    @Override
    public void alter(TableChange change) throws QueryException {
      recorded(of(change.table()), () -> {
        link.alter(change);
        return null;
      });
    }

    // What reads and changes a view, logged about the view's database.
    @Override
    public Views views() throws QueryException {
      var views = link.views();
      return new Views() {
        @Override
        public ViewDefinition read(Table view) throws QueryException {
          return recorded(of(view), () -> views.read(view));
        }

        @Override
        public Changed change(ViewChange change) throws QueryException {
          return recorded(of(change.view()), () -> views.change(change));
        }
      };
    }

    @Override
    public List<Found> objects(Container scope, Search search) throws QueryException {
      return recorded(of(scope), () -> link.objects(scope, search));
    }

    @Override
    public List<Candidate> candidates(Container scope) throws QueryException {
      return recorded(of(scope), () -> link.candidates(scope));
    }

    @Override
    public List<TableType> types(Container container, Optional<String> table)
        throws QueryException {
      return recorded(of(container), () -> link.types(container, table));
    }

    @Override
    public List<TableCandidate> nullabilityCandidates(Container container, Optional<String> table)
        throws QueryException {
      return recorded(of(container), () -> link.nullabilityCandidates(container, table));
    }

    @Override
    public TableOutcome checkNullability(TableCandidate candidate, CheckOptions options)
        throws QueryException {
      return recorded(of(candidate.table()), () -> link.checkNullability(candidate, options));
    }

    @Override
    public Sampling sample(Table collection, OptionalLong size) throws QueryException {
      var database = of(collection);
      var sampling = recorded(database, () -> link.sample(collection, size));
      return new Sampling() {
        @Override
        public CollectionSample.Step next(int count) throws QueryException {
          return recorded(database, () -> sampling.next(count));
        }

        @Override
        public void close() throws QueryException {
          recorded(database, () -> {
            sampling.close();
            return null;
          });
        }
      };
    }

    @Override
    public Hits search(Candidate table, Search search, boolean others) throws QueryException {
      return recorded(of(table.table()), () -> link.search(table, search, others));
    }

    @Override
    public Status status() throws QueryException {
      return recorded(null, link::status);
    }

    @Override
    public Quoting quoting() throws QueryException {
      return recorded(null, link::quoting);
    }

    @Override
    public Abandoned giveUp() {
      return recorded(null, link::giveUp);
    }

    @Override
    public Abandoned close() {
      try {
        return recorded(null, link::close);
      } finally {
        secret.wipe();
      }
    }

    @Override
    public void abort() {
      try {
        link.abort();
      } finally {
        secret.wipe();
      }
    }
  }
}
