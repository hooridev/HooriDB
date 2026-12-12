package dev.hoori.db.core.definition;

import dev.hoori.db.core.catalog.Container;
import dev.hoori.db.core.catalog.Database;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.Statements;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Predicate;

/**
 * How MariaDB's and MySQL's objects are defined: as {@code SHOW CREATE} gives them, on a session on
 * their database, which names them without it; a table's foreign keys, and the indexes that are no
 * keys, taken out of its {@code CREATE TABLE} to be added later. What a view needs is found by the
 * names its definition quotes where they name a table, view or function, which these servers do
 * not otherwise tell alike; a definer is left out, so that the user who creates it anew defines.
 *
 * <p>The snapshot reads in UTC and in the SQL mode an export's file is read back in, so that
 * {@code SHOW CREATE} quotes names in backticks whatever the session's own mode, as {@code
 * ANSI_QUOTES} would otherwise change. It keeps the rows of one moment, but not the definitions of
 * the tables, which these servers change apart from any snapshot: a statement of DDL of another
 * session waits for the snapshot to end only on a table that it has read already.
 */
public final class MySqlFamilyDefinitions extends DefinitionDialect {

  /**
   * The SQL mode definitions are read in, and that an export's file is read back in: names quoted
   * in backticks, and a 0 taken as a value of an {@code AUTO_INCREMENT} column.
   */
  public static final String MODE = "NO_AUTO_VALUE_ON_ZERO";

  private static final String NO_DEFINITION =
      "The server does not show this user the definition of ";

  // The session's zone and SQL mode are kept on the server, for end() to put back, also where
  // begin() did not get to keep them.
  private static final String SESSION_BACK =
      "SET SESSION time_zone = COALESCE(@hooridb_time_zone, @@SESSION.time_zone),"
          + " SESSION sql_mode = COALESCE(@hooridb_sql_mode, @@SESSION.sql_mode),"
          + " @hooridb_time_zone = NULL, @hooridb_sql_mode = NULL";

  private final boolean sequences;

  /** @param sequences whether its servers have sequences, as MariaDB's do */
  public MySqlFamilyDefinitions(boolean sequences) {
    this.sequences = sequences;
  }

  // Only REPEATABLE READ reads in one snapshot; SET TRANSACTION sets it for this transaction alone.
  @Override
  public void begin(Sql sql) throws QueryException {
    try {
      sql.execute(
          "SET @hooridb_time_zone = @@SESSION.time_zone, @hooridb_sql_mode = @@SESSION.sql_mode,"
              + " SESSION time_zone = '+00:00', SESSION sql_mode = '" + MODE + "'");
    } catch (QueryException e) {
      throw Sql.undone(e, () -> sql.ending(SESSION_BACK));
    }
    try {
      sql.execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ");
      sql.execute("START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY");
    } catch (QueryException e) {
      throw Sql.undone(e, () -> end(sql));
    }
  }

  // Whatever the server's completion_type: a plain ROLLBACK would chain a new transaction, or end
  // the session, where it says so.
  @Override
  public void end(Sql sql) throws QueryException {
    try {
      sql.ending("ROLLBACK AND NO CHAIN NO RELEASE");
    } finally {
      sql.ending(SESSION_BACK);
    }
  }

  @Override
  public List<Listed> list(Sql sql, Container container) throws QueryException {
    var database = container.database();
    var listed = new ArrayList<Listed>();
    var tables = sql.some(
        """
        SELECT t.TABLE_NAME, t.TABLE_TYPE, t.TABLE_ROWS, t.DATA_LENGTH, e.TRANSACTIONS
        FROM information_schema.TABLES t
        LEFT JOIN information_schema.ENGINES e ON e.ENGINE = t.ENGINE
        WHERE t.TABLE_SCHEMA = ? ORDER BY t.TABLE_NAME""",
        rows -> {
          var kind = kind(rows.getString(2));
          return kind.isPresent()
              ? Optional.of(listed(database, kind.get(), rows))
              : Optional.<Listed>empty();
        },
        database.name());
    for (var kind : List.of(Item.Kind.TABLE, Item.Kind.VIEW, Item.Kind.SEQUENCE)) {
      tables.stream().filter(l -> l.item().kind() == kind).forEach(listed::add);
    }
    var routines = sql.rows(
        """
        SELECT ROUTINE_NAME, ROUTINE_TYPE FROM information_schema.ROUTINES
        WHERE ROUTINE_SCHEMA = ? ORDER BY ROUTINE_NAME""",
        rows -> Listed.of(Item.of(
            database,
            rows.getString(2).equalsIgnoreCase("PROCEDURE")
                ? Item.Kind.PROCEDURE
                : Item.Kind.FUNCTION,
            rows.getString(1))),
        database.name());
    for (var kind : List.of(Item.Kind.FUNCTION, Item.Kind.PROCEDURE)) {
      routines.stream().filter(l -> l.item().kind() == kind).forEach(listed::add);
    }
    // In the order they run in, which creating them in it keeps.
    listed.addAll(sql.rows(
        """
        SELECT TRIGGER_NAME, EVENT_OBJECT_TABLE FROM information_schema.TRIGGERS
        WHERE TRIGGER_SCHEMA = ?
        ORDER BY EVENT_OBJECT_TABLE, ACTION_TIMING, EVENT_MANIPULATION, ACTION_ORDER""",
        rows -> Listed.of(
            new Item(database, Item.Kind.TRIGGER, rows.getString(1), "", rows.getString(2))),
        database.name()));
    return List.copyOf(listed);
  }

  // What a table's type lists as; nothing of the server's own, or of a temporary table.
  private Optional<Item.Kind> kind(String type) {
    return switch (type) {
      case "BASE TABLE", "SYSTEM VERSIONED" -> Optional.of(Item.Kind.TABLE);
      case "VIEW" -> Optional.of(Item.Kind.VIEW);
      case "SEQUENCE" -> sequences ? Optional.of(Item.Kind.SEQUENCE) : Optional.empty();
      default -> Optional.empty();
    };
  }

  private static Listed listed(Database database, Item.Kind kind, ResultSet rows)
      throws SQLException {
    var item = Item.of(database, kind, rows.getString(1));
    if (kind != Item.Kind.TABLE) {
      return Listed.of(item);
    }
    var estimate = rows.getLong(3);
    var unknown = rows.wasNull();
    var bytes = rows.getLong(4);
    return new Listed(
        item,
        unknown ? OptionalLong.empty() : OptionalLong.of(estimate),
        rows.wasNull() ? OptionalLong.empty() : OptionalLong.of(bytes),
        "YES".equalsIgnoreCase(rows.getString(5)),
        true);
  }

  @Override
  public List<Definition> define(Sql sql, List<Item> items, Mode mode) throws QueryException {
    var known = new HashSet<Item>();
    var references = new HashMap<String, Set<String>>(); // a table's, by its name
    if (mode == Mode.EXPORT) {
      readExported(sql, items, known, references);
    } else {
      for (var item : items) {
        if (exists(sql, item)) {
          known.add(item);
        }
      }
    }
    var definitions = new ArrayList<Definition>();
    for (var item : items) {
      if (!known.contains(item)) {
        throw QueryException.of(
            QueryException.Failure.NOT_FOUND, item.shown() + " no longer exists");
      }
      definitions.add(define(sql, item, mode, known, references));
    }
    return definitions;
  }

  // What an export knows of the items' databases: their objects, and the tables each table's
  // foreign keys refer to, by its name.
  private void readExported(
      Sql sql, List<Item> items, Set<Item> known, Map<String, Set<String>> references)
      throws QueryException {
    for (var database :
        items.stream().map(i -> i.container().database()).distinct().toList()) {
      for (var listed : list(sql, database)) {
        known.add(listed.item());
      }
      for (var reference : sql.rows(
          """
          SELECT TABLE_NAME, REFERENCED_TABLE_NAME
          FROM information_schema.REFERENTIAL_CONSTRAINTS
          WHERE CONSTRAINT_SCHEMA = ? AND UNIQUE_CONSTRAINT_SCHEMA = ?""",
          rows -> List.of(rows.getString(1), rows.getString(2)),
          database.name(),
          database.name())) {
        references.computeIfAbsent(reference.get(0), k -> new HashSet<>()).add(reference.get(1));
      }
    }
  }

  @Override
  public Definition copy(Sql sql, Item table, Placement placement) throws QueryException {
    if (!exists(sql, table)) {
      throw QueryException.of(
          QueryException.Failure.NOT_FOUND, table.shown() + " no longer exists");
    }
    var provider = sql.provider();
    var into = provider.quote(placement.into().container().database().name()) + "."
        + provider.quote(placement.into().name());
    var shown = shown(
        sql,
        table,
        "SHOW CREATE TABLE " + provider.quote(table.container().name()) + "."
            + provider.quote(table.name()));
    // Under another name, its constraints would clash with the source's own in the same database,
    // where MySQL keeps the names of foreign keys and checks once; under its own, with those of
    // the target's other tables.
    var renamed = !placement.into().name().equals(table.name());
    var made = Created.of(
        provider,
        placed(provider, shown, table, placement, into),
        into,
        name -> renamed || placement.taken(name));
    return new Definition(
        table,
        List.of(made.create()),
        false,
        made.indexes(),
        made.keys(),
        List.of(),
        "DROP TABLE IF EXISTS " + into,
        List.of(),
        List.of(),
        Set.of(),
        Set.of());
  }

  /**
   * The table's {@code CREATE TABLE}, as {@code SHOW CREATE TABLE} writes it, for a copy: of the
   * placement's table, named with its database, and with each foreign key to a table of its own
   * database, which these servers write without it, referring to the table of the target's that
   * the placement says; a key to another database's stays as it is.
   *
   * @param into the placement's table, quoted with its database
   * @throws QueryException where it does not begin as these servers write it
   */
  static String placed(
      Provider provider, String created, Item table, Placement placement, String into)
      throws QueryException {
    var head = "CREATE TABLE " + provider.quote(table.name());
    if (!created.startsWith(head)) {
      throw QueryException.of(
          QueryException.Failure.OTHER,
          table.name() + " is written in a way that a copy does not know.");
    }
    var text = "CREATE TABLE " + into + created.substring(head.length());
    var database = provider.quote(placement.into().container().database().name()) + ".";
    var placed = new StringBuilder();
    var pieces = Statements.pieces(text, provider);
    var from = 0;
    for (var k = 0; k < pieces.size(); k++) {
      var piece = pieces.get(k);
      if (piece.kind() == Statements.Piece.Kind.QUOTED
          && !(k + 1 < pieces.size() && code(text, pieces.get(k + 1), '.'))
          && afterReferences(text, piece.start())) {
        var name = unquoted(text.substring(piece.start(), piece.end()));
        var to = name.equals(table.name()) ? placement.into().name() : placement.name(name);
        placed.append(text, from, piece.start()).append(database).append(provider.quote(to));
        from = piece.end();
      }
    }
    return placed.append(text, from, text.length()).toString();
  }

  // Whether the code right before the offset ends in the word REFERENCES.
  private static boolean afterReferences(String text, int at) {
    var end = at;
    while (end > 0 && Character.isWhitespace(text.charAt(end - 1))) {
      end--;
    }
    var word = "REFERENCES";
    var start = end - word.length();
    return start >= 0
        && text.regionMatches(true, start, word, 0, word.length())
        && (start == 0 || Character.isWhitespace(text.charAt(start - 1)));
  }

  // Whether the object is there, as one of its kind; asked of it alone.
  private boolean exists(Sql sql, Item item) throws QueryException {
    var database = item.container().database().name();
    return switch (item.kind()) {
      case TABLE, VIEW, SEQUENCE ->
        sql.rows("""
                SELECT TABLE_TYPE FROM information_schema.TABLES
                WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?""", rows -> kind(rows.getString(1)), database, item.name())
            .contains(Optional.of(item.kind()));
      case FUNCTION, PROCEDURE ->
        !sql.rows("""
                SELECT 1 FROM information_schema.ROUTINES
                WHERE ROUTINE_SCHEMA = ? AND ROUTINE_NAME = ? AND ROUTINE_TYPE = ?""", rows -> true, database, item.name(), item.kind().name()).isEmpty();
      case TRIGGER -> !sql.rows("""
                SELECT 1 FROM information_schema.TRIGGERS
                WHERE TRIGGER_SCHEMA = ? AND TRIGGER_NAME = ?""", rows -> true, database, item.name()).isEmpty();
    };
  }

  private Definition define(
      Sql sql, Item item, Mode mode, Set<Item> known, Map<String, Set<String>> references)
      throws QueryException {
    var provider = sql.provider();
    var name = provider.quote(item.name());
    var qualified = provider.quote(item.container().name()) + "." + name;
    var export = mode == Mode.EXPORT;
    return switch (item.kind()) {
      case TABLE -> {
        var shown = shown(sql, item, "SHOW CREATE TABLE " + qualified);
        var created = export
            ? withoutDatabase(provider, shown, provider.quote(item.container().name()))
            : shown;
        var table = Created.of(provider, created, name);
        var refers = new HashSet<Item>();
        for (var to : references.getOrDefault(item.name(), Set.of())) {
          var other = Item.of(item.container(), Item.Kind.TABLE, to);
          if (known.contains(other)) {
            refers.add(other);
          }
        }
        yield new Definition(
            item,
            List.of(table.create()),
            false,
            table.indexes(),
            table.keys(),
            List.of(),
            "DROP TABLE IF EXISTS " + name,
            List.of(),
            List.of(),
            Set.of(),
            refers);
      }
      case VIEW -> {
        var shown = shown(sql, item, "SHOW CREATE VIEW " + qualified);
        var created = export ? withoutDefiner(shown) : shown;
        yield new Definition(
            item,
            List.of(created),
            false,
            List.of(),
            List.of(),
            List.of(),
            "DROP VIEW IF EXISTS " + name,
            List.of(),
            List.of(),
            export ? viewNeeds(provider, created, item, known) : Set.of(),
            Set.of());
      }
      case SEQUENCE -> {
        var created = shown(sql, item, "SHOW CREATE SEQUENCE " + qualified);
        var next = sql.one(
            item.shown(),
            "SELECT next_not_cached_value FROM " + qualified,
            rows -> rows.getString(1));
        yield new Definition(
            item,
            List.of(created),
            false,
            List.of(),
            List.of(),
            List.of(),
            "DROP SEQUENCE IF EXISTS " + name,
            List.of("DO SETVAL(" + name + ", " + next + ", 0)"),
            List.of(),
            Set.of(),
            Set.of());
      }
      case FUNCTION, PROCEDURE, TRIGGER -> routine(sql, item, mode, known);
    };
  }

  // A routine or trigger as it was created; for an export in the SQL mode of its own, which
  // reads its body.
  private static Definition routine(Sql sql, Item item, Mode mode, Set<Item> known)
      throws QueryException {
    var what = switch (item.kind()) {
      case FUNCTION -> "FUNCTION ";
      case PROCEDURE -> "PROCEDURE ";
      default -> "TRIGGER ";
    };
    var name = sql.quote(item.name());
    record Shown(String mode, String created) {}
    var shown = sql.one(
        item.shown(),
        "SHOW CREATE " + what + sql.quote(item.container().name()) + "." + name,
        rows -> new Shown(rows.getString(2), rows.getString(3)));
    if (shown.created() == null) {
      throw QueryException.of(QueryException.Failure.ACCESS_DENIED, NO_DEFINITION + item.shown());
    }
    var needs = new HashSet<Item>();
    if (item.kind() == Item.Kind.TRIGGER) {
      var table = Item.of(item.container(), Item.Kind.TABLE, item.table());
      if (known.contains(table) && mode == Mode.EXPORT) {
        needs.add(table);
      }
    }
    var create = mode == Mode.EXPORT
        ? List.of(
            "SET SESSION sql_mode = " + sql.literal(shown.mode()),
            withoutDefiner(shown.created()),
            "SET SESSION sql_mode = '" + MODE + "'")
        : List.of(shown.created());
    return new Definition(
        item,
        create,
        true,
        List.of(),
        List.of(),
        List.of(),
        "DROP " + what + "IF EXISTS " + name,
        List.of(),
        List.of(),
        needs,
        Set.of());
  }

  // The definition in the second column of what SHOW CREATE shows.
  private static String shown(Sql sql, Item item, String query) throws QueryException {
    var shown = sql.one(item.shown(), query, rows -> {
      var text = rows.getString(2);
      return text == null ? "" : text;
    });
    if (shown.isEmpty()) {
      throw QueryException.of(QueryException.Failure.ACCESS_DENIED, NO_DEFINITION + item.shown());
    }
    return shown;
  }

  /**
   * The table's definition without the name of its database where it names a sequence's next
   * value, as a column's default of MariaDB {@code nextval(`db`.`seq`)}, so that the table takes
   * that of the database it is read into; a text that holds the same stays as it is.
   */
  static String withoutDatabase(Provider provider, String created, String database) {
    var without = new StringBuilder();
    var pieces = Statements.pieces(created, provider);
    var from = 0;
    for (var k = 0; k + 1 < pieces.size(); k++) {
      var piece = pieces.get(k);
      if (piece.kind() == Statements.Piece.Kind.QUOTED
          && created.substring(piece.start(), piece.end()).equals(database)
          && code(created, pieces.get(k + 1), '.')
          && created.substring(0, piece.start()).toLowerCase(Locale.ROOT).endsWith("nextval(")) {
        without.append(created, from, piece.start());
        from = pieces.get(k + 1).end();
      }
    }
    return without.append(created, from, created.length()).toString();
  }

  // Whether the piece is the one character of code.
  private static boolean code(String text, Statements.Piece piece, char c) {
    return piece.kind() == Statements.Piece.Kind.CODE && text.charAt(piece.start()) == c;
  }

  /** The definition without its {@code DEFINER=`user`@`host` }, where it has one. */
  static String withoutDefiner(String created) {
    var at = created.indexOf("DEFINER=`");
    if (at < 0) {
      return created;
    }
    var end = quotedEnd(created, at + "DEFINER=".length());
    if (end > 0 && created.startsWith("@`", end)) {
      end = quotedEnd(created, end + 1);
    }
    return end > 0 && created.startsWith(" ", end)
        ? created.substring(0, at) + created.substring(end + 1)
        : created;
  }

  // Where the name quoted in backticks at the index ends, past its closing one; -1 for none.
  private static int quotedEnd(String text, int at) {
    if (!text.startsWith("`", at)) {
      return -1;
    }
    var from = at + 1;
    while (true) {
      var close = text.indexOf('`', from);
      if (close < 0) {
        return -1;
      }
      if (!text.startsWith("``", close)) {
        return close + 1;
      }
      from = close + 2;
    }
  }

  /**
   * What a view needs: the tables, views and functions of its database that it names, a function
   * before a parenthesis. As these servers write a view, a name it reads from stands alone or after
   * its database's: one before a period qualifies a column, one after another name or a closing
   * parenthesis is an alias of what it reads, as one after {@code AS} is of a column, and a name in
   * a text is none.
   */
  static Set<Item> viewNeeds(Provider provider, String created, Item item, Set<Item> known) {
    var database = provider.quote(item.container().name());
    var pieces = Statements.pieces(created, provider);
    var tables = new HashSet<String>();
    var functions = new HashSet<String>();
    for (var k = 0; k < pieces.size(); k++) {
      if (readFrom(created, pieces, k, database)) {
        var piece = pieces.get(k);
        var name = unquoted(created.substring(piece.start(), piece.end()));
        (followedBy(created, pieces, k, '(') ? functions : tables).add(name);
      }
    }
    var needs = new HashSet<Item>();
    for (var other : known) {
      var found = switch (other.kind()) {
        case TABLE, VIEW -> tables.contains(other.name());
        case FUNCTION -> functions.contains(other.name());
        default -> false;
      };
      if (found && !other.equals(item)) {
        needs.add(other);
      }
    }
    return needs;
  }

  // Whether the piece at the index is a quoted name the view reads from: alone, or after the
  // database's quoted name and a period.
  private static boolean readFrom(
      String created, List<Statements.Piece> pieces, int k, String database) {
    var piece = pieces.get(k);
    if (piece.kind() != Statements.Piece.Kind.QUOTED || followedBy(created, pieces, k, '.')) {
      return false;
    }
    if (k == 0) {
      return true;
    }
    var before = pieces.get(k - 1);
    if (code(created, before, '.')) {
      var qualifier = k > 1 ? pieces.get(k - 2) : null;
      return qualifier != null
          && qualifier.kind() == Statements.Piece.Kind.QUOTED
          && created.substring(qualifier.start(), qualifier.end()).equals(database);
    }
    return before.kind() != Statements.Piece.Kind.QUOTED
        && !code(created, before, ')')
        && !afterAs(created, piece.start());
  }

  // Whether the piece after the index is the code character.
  private static boolean followedBy(String created, List<Statements.Piece> pieces, int k, char c) {
    return k + 1 < pieces.size() && code(created, pieces.get(k + 1), c);
  }

  // Whether the code right before the offset ends in the word AS.
  private static boolean afterAs(String text, int at) {
    var before = text.substring(0, at).stripTrailing();
    return before.length() >= 2
        && before.regionMatches(true, before.length() - 2, "AS", 0, 2)
        && (before.length() == 2
            || !Character.isLetterOrDigit(before.charAt(before.length() - 3))
                && before.charAt(before.length() - 3) != '_');
  }

  // A name quoted in backticks, as it is.
  private static String unquoted(String quoted) {
    return quoted.substring(1, quoted.length() - 1).replace("``", "`");
  }

  /**
   * A {@code CREATE TABLE} as {@code SHOW CREATE TABLE} writes it, each column, key and constraint
   * on a line of its own: without the foreign keys and the indexes that are no keys, which follow
   * as {@code ALTER TABLE}s, but an index on the {@code AUTO_INCREMENT} column, in any of its key
   * parts as MyISAM allows, which the table cannot be created without.
   */
  record Created(String create, List<String> indexes, List<String> keys) {

    static Created of(Provider provider, String created, String name) {
      return of(provider, created, name, constraint -> false);
    }

    /**
     * As {@link #of(Provider, String, String)}, with its constraints that the server names apart
     * from the table, its foreign keys and checks, without their names where {@code unnamed} holds
     * for their names.
     */
    static Created of(Provider provider, String created, String name, Predicate<String> unnamed) {
      var outline = Outline.of(created, Statements.pieces(created, provider));
      if (outline.isEmpty()) {
        return new Created(created, List.of(), List.of());
      }
      var open = outline.get().open();
      var close = outline.get().close();
      var parts = outline.get().parts(created);
      var counted = counted(provider, parts);
      var kept = new ArrayList<String>();
      var indexes = new ArrayList<String>();
      var keys = new ArrayList<String>();
      for (var part : parts) {
        if (foreignKey(part)) {
          keys.add("ALTER TABLE " + name + " ADD " + withoutName(part, unnamed));
        } else if (index(provider, part)
            .filter(columns -> !columns.contains(counted))
            .isPresent()) {
          indexes.add("ALTER TABLE " + name + " ADD " + part);
        } else {
          kept.add(withoutName(part, unnamed));
        }
      }
      return new Created(
          created.substring(0, open + 1) + "\n  " + String.join(",\n  ", kept) + "\n"
              + created.substring(close),
          List.copyOf(indexes),
          List.copyOf(keys));
    }

    static List<String> parts(String created, List<Statements.Piece> pieces) {
      return Outline.of(created, pieces).map(o -> o.parts(created)).orElse(List.of());
    }

    /**
     * The parenthesis that holds the columns, keys and constraints, and the commas between them,
     * outside names and texts.
     */
    private record Outline(int open, int close, List<Integer> commas) {

      List<String> parts(String created) {
        var parts = new ArrayList<String>();
        var from = open + 1;
        for (var comma : commas) {
          parts.add(created.substring(from, comma).strip());
          from = comma + 1;
        }
        parts.add(created.substring(from, close).strip());
        return parts;
      }

      static Optional<Outline> of(String created, List<Statements.Piece> pieces) {
        var open = -1;
        var depth = 0;
        var commas = new ArrayList<Integer>();
        for (var piece : pieces) {
          var at = piece.start();
          var c = piece.kind() == Statements.Piece.Kind.CODE ? created.charAt(at) : ' ';
          if (c == '(' && depth == 0 && open < 0) {
            open = at;
          }
          if (c == ',' && depth == 1 && open >= 0) {
            commas.add(at);
          }
          depth += switch (c) {
            case '(' -> 1;
            case ')' -> -1;
            default -> 0;
          };
          if (c == ')' && depth == 0 && open >= 0) {
            return Optional.of(new Outline(open, at, List.copyOf(commas)));
          }
        }
        return Optional.empty();
      }
    }

    // The AUTO_INCREMENT column's quoted name, or empty: a column's part, which begins with its
    // name, says so in its code, outside its name, texts and comments.
    private static String counted(Provider provider, List<String> parts) {
      for (var part : parts) {
        var end = quotedEnd(part, 0);
        if (end > 0 && code(provider, part).contains(" AUTO_INCREMENT ")) {
          return part.substring(0, end);
        }
      }
      return "";
    }

    // The part's code, words apart by single spaces, with a space for each name, text or comment.
    private static String code(Provider provider, String part) {
      var code = new StringBuilder(" ");
      var end = 0;
      for (var piece : Statements.pieces(part, provider)) {
        var isCode = piece.kind() == Statements.Piece.Kind.CODE;
        if (!isCode || piece.start() > end) {
          code.append(' ');
        }
        if (isCode) {
          code.append(part.charAt(piece.start()));
        }
        end = piece.end();
      }
      return code.append(' ').toString();
    }

    // The part without the CONSTRAINT `name` it begins with, where it does and the name is to go.
    private static String withoutName(String part, Predicate<String> unnamed) {
      if (!part.startsWith("CONSTRAINT `")) {
        return part;
      }
      var start = "CONSTRAINT ".length();
      var end = quotedEnd(part, start);
      return end > 0
              && part.startsWith(" ", end)
              && unnamed.test(unquoted(part.substring(start, end)))
          ? part.substring(end + 1)
          : part;
    }

    private static boolean foreignKey(String part) {
      if (!part.startsWith("CONSTRAINT `")) {
        return false;
      }
      var end = quotedEnd(part, "CONSTRAINT ".length());
      return end > 0 && part.startsWith(" FOREIGN KEY ", end);
    }

    // Of an index that is no key, the quoted names of the columns its key parts are, but those
    // within an expression: the names right within the parenthesis of its key parts.
    private static Optional<List<String>> index(Provider provider, String part) {
      var rest = part;
      for (var kind : List.of("FULLTEXT ", "SPATIAL ", "VECTOR ")) {
        if (rest.startsWith(kind)) {
          rest = rest.substring(kind.length());
        }
      }
      var word = List.of("KEY ", "INDEX ").stream().filter(rest::startsWith).findFirst();
      if (word.isEmpty()) {
        return Optional.empty();
      }
      var named = quotedEnd(rest, word.get().length());
      if (named < 0) {
        return Optional.of(List.of());
      }
      var parts = rest.substring(named);
      var columns = new ArrayList<String>();
      var depth = 0;
      for (var piece : Statements.pieces(parts, provider)) {
        var c = piece.kind() == Statements.Piece.Kind.CODE ? parts.charAt(piece.start()) : ' ';
        depth += switch (c) {
          case '(' -> 1;
          case ')' -> -1;
          default -> 0;
        };
        if (depth == 1 && piece.kind() == Statements.Piece.Kind.QUOTED) {
          columns.add(parts.substring(piece.start(), piece.end()));
        }
      }
      return Optional.of(columns);
    }
  }
}
