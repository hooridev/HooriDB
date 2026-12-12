package dev.hoori.db.core.data;

import static dev.hoori.db.core.data.InputValues.refused;

import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.query.QueryException;
import dev.hoori.db.core.sql.Clauses;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.StringJoiner;

/** Renders a condition tree in the server dialect, preserving the grouping of user filters. */
final class SqlConditions {
  private static final String AND = " AND ";
  private final Provider provider;
  private final RowsDialect dialect;
  private final ZoneId zone;

  SqlConditions(Provider provider, ZoneId zone) {
    this.provider = Objects.requireNonNull(provider, "provider");
    this.zone = Objects.requireNonNull(zone, "zone");
    this.dialect = provider.dialect().rows();
  }

  static void check(Provider provider, Rows.Filter filter, boolean readOnly) throws QueryException {
    checkWhere(filter.where(), provider, readOnly);
    refuse("ORDER BY", Clauses.orderProblem(filter.order(), provider, readOnly));
  }

  static void checkWhere(String clause, Provider provider, boolean readOnly) throws QueryException {
    refuse("WHERE", Clauses.problem(clause, provider, readOnly));
  }

  private static void refuse(String name, Optional<Clauses.Problem> problem) throws QueryException {
    if (problem.isPresent()) {
      var detail = switch (problem.get()) {
        case MULTIPLE -> "The " + name + " clause holds more than one statement";
        case UNCLOSED -> "The " + name + " clause leaves a string or comment open";
        case PARENTHESES -> "The " + name + " clause has unbalanced parentheses";
        case READ_ONLY -> "The session is read-only, and the " + name + " clause may turn that off";
        // The server would take it for a place in the page's select list.
        case POSITION -> "The " + name + " clause orders by a position: name the column instead";
        case LOCKING -> "The " + name + " clause holds a locking clause";
      };
      throw QueryException.of(QueryException.Failure.CLAUSE_REFUSED, detail);
    }
  }

  String where(String base, Condition condition) throws QueryException {
    Objects.requireNonNull(condition, "condition");
    var trimmed = base == null ? "" : base.strip();
    var rendered = render(condition);
    if (rendered.sql().isEmpty()) {
      return trimmed;
    }
    if (trimmed.isEmpty()) {
      return rendered.sql();
    }
    checkWhere(trimmed, provider, true);
    var added = rendered.form() == Form.DISJUNCTION ? rendered.wrapped() : rendered.sql();
    // A line comment at the end takes in what follows, which the check refuses; a line break ends
    // it. MySQL's bare -- at the end, which needs the break it lost to strip(), passes the check.
    var joined = "(" + trimmed + ")" + AND + added;
    if (!trimmed.endsWith("--") && Clauses.problem(joined, provider, true).isEmpty()) {
      return joined;
    }
    return "(" + trimmed + "\n)" + AND + added;
  }

  private enum Form {
    ATOM,
    RANGE,
    CONJUNCTION,
    DISJUNCTION
  }

  private record Rendered(String sql, Form form) {
    static final Rendered EMPTY = new Rendered("", Form.ATOM);

    String wrapped() {
      return "(" + sql + ")";
    }

    String inGroup(boolean any) {
      return switch (form) {
        case ATOM -> sql;
        case RANGE -> any ? wrapped() : sql;
        case CONJUNCTION, DISJUNCTION -> wrapped();
      };
    }
  }

  private Rendered render(Condition condition) throws QueryException {
    return switch (condition) {
      case ColumnFilter filter -> {
        boolean twoBounds = filter.spec() instanceof ColumnFilter.Between(var from, var to)
            && !from.isBlank()
            && !to.isBlank();
        yield new Rendered(condition(filter), twoBounds ? Form.RANGE : Form.ATOM);
      }
      case Condition.Group(boolean any, var children) -> group(any, children);
    };
  }

  private Rendered group(boolean any, List<Condition> children) throws QueryException {
    var parts = new ArrayList<Rendered>(children.size());
    for (var child : children) {
      var part = render(child);
      if (!part.sql().isEmpty()) {
        parts.add(part);
      }
    }
    if (parts.isEmpty()) {
      return Rendered.EMPTY;
    }
    if (parts.size() == 1) {
      return parts.getFirst();
    }
    var sql = new StringJoiner(any ? " OR " : AND);
    for (var part : parts) {
      sql.add(part.inGroup(any));
    }
    return new Rendered(sql.toString(), any ? Form.DISJUNCTION : Form.CONJUNCTION);
  }

  private String condition(ColumnFilter filter) throws QueryException {
    var field = filter.field();
    var name = field.name();
    if (name == null || name.isEmpty()) {
      throw refused("Column name cannot be empty");
    }
    var quoted = provider.quote(name);
    return switch (filter.spec()) {
      case ColumnFilter.Null(boolean isNull) -> quoted + (isNull ? " IS NULL" : " IS NOT NULL");
      case ColumnFilter.Exists _ -> throw refused(name, "does not support existence checks");
      case ColumnFilter.Not(var inner) -> "NOT (" + condition(new ColumnFilter(field, inner)) + ")";
      case ColumnFilter.Spec _
      when unsupported(field.kind()) -> throw refused(name, "cannot be filtered");
      case ColumnFilter.Text(var match, var value) -> textCondition(quoted, field, match, value);
      case ColumnFilter.Regex(var expression) -> {
        if (!dialect.regularExpressions()) {
          throw refused(provider.displayName() + " has no regular expression filters.");
        }
        if (expression.isEmpty()) {
          throw refused("Regular expression for " + name + " cannot be empty");
        }
        yield dialect.matches(quoted, field, expression);
      }
      case ColumnFilter.Between(var from, var to) -> betweenCondition(quoted, field, from, to);
      case ColumnFilter.OneOf(var values) -> oneOfCondition(quoted, field, values);
    };
  }

  private static boolean unsupported(Kind kind) {
    return kind == null || kind == Kind.JSON || kind == Kind.OTHER || kind == Kind.BINARY;
  }

  private String textCondition(String quoted, Field field, ColumnFilter.Match match, String value)
      throws QueryException {
    var kind = field.kind();
    return switch (match) {
      case CONTAINS -> dialect.like(quoted, field, "%" + escapeLike(value) + "%");
      case STARTS_WITH -> dialect.like(quoted, field, escapeLike(value) + "%");
      case EQUALS, EXACTLY -> {
        if (kind == Kind.TEXT) {
          yield match == ColumnFilter.Match.EXACTLY
              ? dialect.equalsExactly(quoted, field, value)
              : dialect.equalsIgnoringCase(quoted, field, value);
        }
        yield dialect.compare(quoted, field, "=", InputValues.forFilter(field, value, zone));
      }
    };
  }

  private String betweenCondition(String quoted, Field field, String from, String to)
      throws QueryException {
    var kind = field.kind();
    if (kind == Kind.BOOLEAN) {
      throw refused(field.name(), "does not support range filters");
    }
    var lo = from.strip();
    var hi = to.strip();
    if (lo.isEmpty() && hi.isEmpty()) {
      throw refused("Range filter on " + field.name() + " needs at least one bound");
    }
    var parts = new StringJoiner(AND);
    if (!lo.isEmpty()) {
      parts.add(dialect.compare(quoted, field, ">=", InputValues.forFilter(field, lo, zone)));
    }
    if (!hi.isEmpty()) {
      parts.add(dialect.compare(quoted, field, "<=", InputValues.forFilter(field, hi, zone)));
    }
    return parts.toString();
  }

  private String oneOfCondition(String quoted, Field field, List<String> values)
      throws QueryException {
    if (values.isEmpty()) {
      return "FALSE";
    }
    var items = new StringJoiner(", ");
    for (var value : values) {
      items.add(dialect.literal(InputValues.forFilter(field, value, zone)));
    }
    return quoted + " IN (" + items + ")";
  }

  static String escapeLike(String value) {
    var out = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if (c == '!' || c == '%' || c == '_') {
        out.append('!');
      }
      out.append(c);
    }
    return out.toString();
  }
}
