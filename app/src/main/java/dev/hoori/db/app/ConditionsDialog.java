package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.ConditionBuilder;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.data.ColumnFilter;
import dev.hoori.db.core.data.Condition;
import dev.hoori.db.core.data.Field;
import dev.hoori.db.core.data.Rows;
import dev.hoori.db.core.document.DocumentFilters;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Dialog hosting the kit's {@link ConditionBuilder} for a {@link TableTab}, translating between
 * core's {@link Condition} / {@link ColumnFilter.Operator}, the kit's condition tree, and the
 * grid's header filters where both can express the same flat AND filter.
 */
final class ConditionsDialog {

  static final ConditionBuilder.Clause EMPTY =
      new ConditionBuilder.Clause(ConditionBuilder.Join.AND, List.of(), true);

  boolean open;
  Rest rest = Rest.NONE;
  ConditionBuilder.Clause draft = EMPTY;
  private final ConditionBuilder.State ui = new ConditionBuilder.State();

  /**
   * The builder's applied clause beyond what the header filters express, as an OR or a nested
   * group, with its condition as applied, which the header filters join with AND.
   */
  record Rest(ConditionBuilder.Clause clause, Condition condition) {
    static final Rest NONE = new Rest(EMPTY, Condition.Group.and(List.of()));

    boolean isEmpty() {
      return clause.conditions().isEmpty();
    }
  }

  /** A builder clause split into header filters, at most one per column, and its rest. */
  record Split(List<TableTab.HeaderFilter> headers, ConditionBuilder.Clause rest) {}

  /** Opens the dialog on {@code shown}, the applied clause while the field still holds it. */
  void start(ConditionBuilder.Clause shown) {
    open = true;
    draft = shown;
  }

  void close() {
    open = false;
  }

  /** Builds the modal dialog with the condition builder, Cancel, and Apply. */
  El view(
      Provider provider,
      List<Field> availableFields,
      boolean loadingPaths,
      Runnable onApply,
      Runnable close) {
    Theme t = Theme.CURRENT.get();
    var kitFields = kitFields(provider, availableFields);
    El builder = ConditionBuilder.conditionBuilder(kitFields, draft, ui, next -> draft = next);
    El content = col().w(3.2f * t.size().field()).child(builder);
    El cancel = button(SECONDARY, "Cancel", close).key("conditions-cancel");
    El apply = button(PRIMARY, "Apply", onApply).key("conditions-apply");
    Dialog.Options options = Dialog.options().defaultButton(apply);
    if (loadingPaths) {
      options.start(row()
          .align(Style.Align.CENTER)
          .gap(t.space().s())
          .child(Progress.spinner().label("Reading nested fields"))
          .child(Label.label(Label.Variant.MUTED, "Reading nested fields…")));
    }
    return Dialog.dialog("Conditions", content, List.of(cancel, apply), close, options)
        .key("conditions-dialog");
  }

  /** Builds the kit's field definitions from core's fields and the provider's dialect operators. */
  static List<ConditionBuilder.Field> kitFields(Provider provider, List<Field> fields) {
    boolean ofDocuments = Language.of(provider).documents();
    var list = new ArrayList<ConditionBuilder.Field>(fields.size());
    for (var field : fields) {
      var ops = ofDocuments ? DocumentFilters.operators(field) : Rows.operators(provider, field);
      if (ops.isEmpty()) {
        continue;
      }
      var type = field.kind() == null ? DataGrid.DataType.OTHER : Cells.type(field.kind());
      var kitOps = ops.stream().map(ConditionsDialog::operator).toList();
      list.add(new ConditionBuilder.Field(field.name(), field.name(), type, List.of(), kitOps));
    }
    return list;
  }

  private static ConditionBuilder.Operator operator(ColumnFilter.Operator op) {
    return new ConditionBuilder.Operator(op.name(), label(op), arity(op.arity()));
  }

  private static String label(ColumnFilter.Operator op) {
    return switch (op) {
      case EQUALS -> "Equals";
      case NOT_EQUAL -> "Not equal";
      case CONTAINS -> "Contains";
      case STARTS_WITH -> "Starts with";
      case AT_LEAST -> "At least";
      case AT_MOST -> "At most";
      case BETWEEN -> "Between";
      case IS_NULL -> "Is NULL";
      case IS_NOT_NULL -> "Is not NULL";
      case EXISTS -> "Exists";
      case DOES_NOT_EXIST -> "Does not exist";
    };
  }

  private static ConditionBuilder.Arity arity(int arity) {
    return switch (arity) {
      case 0 -> ConditionBuilder.Arity.NONE;
      case 1 -> ConditionBuilder.Arity.ONE;
      case 2 -> ConditionBuilder.Arity.TWO;
      default -> throw new IllegalArgumentException("Unexpected arity: " + arity);
    };
  }

  /** Converts an applicable kit clause into core's {@link Condition} tree. */
  static Condition toCore(ConditionBuilder.Clause clause, Map<String, Field> byName) {
    var children = new ArrayList<Condition>(clause.conditions().size());
    for (var item : clause.conditions()) {
      switch (item) {
        case ConditionBuilder.Comparison c -> {
          var field = byName.get(c.field());
          if (field != null) {
            var op = ColumnFilter.Operator.valueOf(c.operator());
            children.add(new ColumnFilter(field, op.spec(c.values())));
          }
        }
        case ConditionBuilder.Clause nested -> {
          var sub = toCore(nested, byName);
          if (!(sub instanceof Condition.Group g) || !g.conditions().isEmpty()) {
            children.add(sub);
          }
        }
      }
    }
    return new Condition.Group(clause.join() == ConditionBuilder.Join.OR, children);
  }

  /**
   * The clause the builder shows: the header filters it can express joined with AND to the rest of
   * its applied clause, first, so that applying it again keeps the same header filters.
   */
  static ConditionBuilder.Clause shown(
      ConditionBuilder.Clause rest,
      List<TableTab.HeaderFilter> filters,
      Provider provider,
      Function<String, Field> fieldByName) {
    var comparisons = new ArrayList<ConditionBuilder.Condition>(filters.size());
    for (var f : filters) {
      var comparison = comparison(f, provider, fieldByName);
      if (comparison != null) {
        comparisons.add(comparison);
      }
    }
    if (comparisons.isEmpty()) {
      return rest;
    }
    var items = new ArrayList<>(comparisons);
    if (rest.join() == ConditionBuilder.Join.AND || rest.conditions().size() < 2) {
      items.addAll(rest.conditions());
    } else {
      items.add(rest);
    }
    return new ConditionBuilder.Clause(ConditionBuilder.Join.AND, items, true);
  }

  /** The builder's comparison for a header filter, or null where the builder cannot express it. */
  static ConditionBuilder.Comparison comparison(
      TableTab.HeaderFilter filter, Provider provider, Function<String, Field> fieldByName) {
    var field = fieldByName.apply(filter.column());
    var comparison = field == null ? null : comparisonOf(filter.column(), filter.spec());
    if (comparison == null) {
      return null;
    }
    var ops = Language.of(provider).documents()
        ? DocumentFilters.operators(field)
        : Rows.operators(provider, field);
    return ops.contains(ColumnFilter.Operator.valueOf(comparison.operator())) ? comparison : null;
  }

  private static ConditionBuilder.Comparison comparisonOf(
      String column, DataGrid.Filter.Spec spec) {
    return switch (spec) {
      case DataGrid.Filter.TextMatch(var kind, var value) ->
        switch (kind) {
          case CONTAINS ->
            new ConditionBuilder.Comparison(
                column, ColumnFilter.Operator.CONTAINS.name(), List.of(value), true);
          case STARTS_WITH ->
            new ConditionBuilder.Comparison(
                column, ColumnFilter.Operator.STARTS_WITH.name(), List.of(value), true);
          case EQUALS ->
            new ConditionBuilder.Comparison(
                column, ColumnFilter.Operator.EQUALS.name(), List.of(value), true);
          default -> null;
        };
      case DataGrid.Filter.Between(var from, var to) -> {
        var lo = from.strip();
        var hi = to.strip();
        if (!lo.isEmpty() && !hi.isEmpty()) {
          yield new ConditionBuilder.Comparison(
              column, ColumnFilter.Operator.BETWEEN.name(), List.of(lo, hi), true);
        }
        if (!lo.isEmpty()) {
          yield new ConditionBuilder.Comparison(
              column, ColumnFilter.Operator.AT_LEAST.name(), List.of(lo), true);
        }
        if (!hi.isEmpty()) {
          yield new ConditionBuilder.Comparison(
              column, ColumnFilter.Operator.AT_MOST.name(), List.of(hi), true);
        }
        yield null;
      }
      case DataGrid.Filter.OneOf(var values) ->
        values.size() == 1
            ? new ConditionBuilder.Comparison(
                column, ColumnFilter.Operator.EQUALS.name(), List.of(values.getFirst()), true)
            : null;
      case DataGrid.Filter.NullCheck(boolean isNull) ->
        new ConditionBuilder.Comparison(
            column,
            (isNull ? ColumnFilter.Operator.IS_NULL : ColumnFilter.Operator.IS_NOT_NULL).name(),
            List.of(),
            true);
      case DataGrid.Filter.RegexMatch _ -> null;
    };
  }

  /**
   * Splits a builder clause into header filters for its top-level comparisons that are applicable
   * and that a header of a column not yet {@code taken} can express, and the rest, which keeps the
   * switched-off and incomplete ones; an OR of several conditions stays whole.
   */
  static Split split(
      ConditionBuilder.Clause draft,
      ConditionBuilder.Clause applicable,
      Set<String> taken,
      Predicate<String> filterableColumn,
      Function<String, Field> fieldByName) {
    if (draft.join() == ConditionBuilder.Join.OR && draft.conditions().size() > 1) {
      return new Split(List.of(), draft);
    }
    var headers = new ArrayList<TableTab.HeaderFilter>();
    var rest = new ArrayList<ConditionBuilder.Condition>();
    var used = new HashSet<>(taken);
    for (var item : draft.conditions()) {
      var header = item instanceof ConditionBuilder.Comparison c
              && applicable.conditions().contains(c)
              && filterableColumn.test(c.field())
              && !used.contains(c.field())
          ? header(c, fieldByName)
          : null;
      if (header == null) {
        rest.add(item);
      } else {
        used.add(header.column());
        headers.add(header);
      }
    }
    // A group left alone is the rest itself, as it was before a header filter joined it.
    if (rest.size() == 1
        && rest.getFirst() instanceof ConditionBuilder.Clause group
        && group.enabled()) {
      return new Split(List.copyOf(headers), group);
    }
    return new Split(
        List.copyOf(headers), new ConditionBuilder.Clause(ConditionBuilder.Join.AND, rest, true));
  }

  private static TableTab.HeaderFilter header(
      ConditionBuilder.Comparison comparison, Function<String, Field> fieldByName) {
    var field = fieldByName.apply(comparison.field());
    var spec = field == null
        ? null
        : headerSpecOf(
            field, ColumnFilter.Operator.valueOf(comparison.operator()), comparison.values());
    return spec == null ? null : new TableTab.HeaderFilter(comparison.field(), spec);
  }

  private static DataGrid.Filter.Spec headerSpecOf(
      Field field, ColumnFilter.Operator op, List<String> values) {
    var type = field.kind() == null ? DataGrid.DataType.OTHER : Cells.type(field.kind());
    boolean ordered = type == DataGrid.DataType.INTEGER
        || type == DataGrid.DataType.DECIMAL
        || type == DataGrid.DataType.DATE
        || type == DataGrid.DataType.TIME
        || type == DataGrid.DataType.DATE_TIME;
    return switch (op) {
      case EQUALS ->
        type == DataGrid.DataType.BOOLEAN
            ? new DataGrid.Filter.OneOf(List.of(values.getFirst()))
            : new DataGrid.Filter.TextMatch(DataGrid.Filter.Kind.EQUALS, values.getFirst());
      case CONTAINS ->
        new DataGrid.Filter.TextMatch(DataGrid.Filter.Kind.CONTAINS, values.getFirst());
      case STARTS_WITH ->
        new DataGrid.Filter.TextMatch(DataGrid.Filter.Kind.STARTS_WITH, values.getFirst());
      case AT_LEAST -> ordered ? new DataGrid.Filter.Between(values.getFirst(), "") : null;
      case AT_MOST -> ordered ? new DataGrid.Filter.Between("", values.getFirst()) : null;
      case BETWEEN -> ordered ? new DataGrid.Filter.Between(values.get(0), values.get(1)) : null;
      case IS_NULL -> new DataGrid.Filter.NullCheck(true);
      case IS_NOT_NULL -> new DataGrid.Filter.NullCheck(false);
      case NOT_EQUAL, EXISTS, DOES_NOT_EXIST -> null;
    };
  }
}
