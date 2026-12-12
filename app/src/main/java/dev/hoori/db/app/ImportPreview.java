package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Checkbox.checkbox;
import static com.rethinkj.ui.kit.Icon.icon;
import static com.rethinkj.ui.kit.Label.label;
import static dev.hoori.db.app.ImportDialog.NONE;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Segmented;
import com.rethinkj.ui.kit.Select;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.file.Import;
import dev.hoori.db.core.types.TypesDialect;
import dev.hoori.db.core.types.ValueType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

/** Two views of the same sample: one row beside its mapping, or all the file's first rows. */
final class ImportPreview {
  private static final int VISIBLE = 7;

  final Import.Preview file;
  final boolean header;
  private final List<String> choices = new ArrayList<>();
  private final Map<Integer, Menu.State> menus = new HashMap<>();
  private final DataGrid.Selection selection = new DataGrid.Selection(DataGrid.Mode.CELLS);
  private boolean mappedOnly;
  private int sample;

  ImportPreview(Import.Preview file, boolean header) {
    this.header = header;
    this.file = file;
    // The first choice represents NONE. Each file index is offset by one in the picker.
    choices.add("Use default");
    for (var name : file.names()) {
      choices.add(name.isEmpty() ? "Column " + choices.size() : name);
    }
  }

  private static El line() {
    return row().align(Style.Align.CENTER).gap(8);
  }

  private static El muted(String text) {
    return label(Label.Variant.MUTED, text).fontSize(13);
  }

  private static El cell(El text, String value) {
    return Tooltip.whenShortened(text.ellipsis().minSize(0, 0), value);
  }

  El view(ImportDialog dialog, float width, float room) {
    var bar = line()
        .child(Segmented.segmented(
                List.of("Column mapping", "File preview"),
                dialog.showFile ? 1 : 0,
                i -> dialog.showFile = i == 1,
                Segmented.Size.LARGE)
            .label("Preview"))
        .child(el().grow(1));
    var body = col().gap(15).child(bar);
    if (dialog.showFile) {
      int n = file.names().size();
      bar.child(muted(n + (n == 1 ? " column" : " columns")))
          .child(muted("·"))
          .child(muted(rowCount()));
      return body.child(fileGrid(width)
          .h(Math.min(room, 15 * Theme.CURRENT.get().grid().rowHeight() + 3)));
    }
    int[] visible = IntStream.range(0, dialog.mapping.length)
        .filter(i -> !mappedOnly || dialog.mapping[i] != NONE)
        .toArray();
    bar.child(Badge.badge(dialog.mapped() + " of " + dialog.columns.size() + " mapped"));
    if (dialog.columns.size() > VISIBLE) {
      bar.child(
          checkbox(mappedOnly, "Mapped only", () -> mappedOnly = !mappedOnly).key("mapped-only"));
    }
    String match = header ? "Match by name" : "Match by position";
    Runnable reset = dialog.running() ? null : dialog::map;
    bar.child((width < 700
            ? Button.icon(GHOST, Symbol.ARROW_SYNC, match, reset)
            : button(GHOST, Symbol.ARROW_SYNC, match, reset))
        .key("rematch"));
    return body.child(mapping(dialog, visible, width, room));
  }

  private String rowCount() {
    int n = file.rows().size();
    return n == ImportDialog.PREVIEW_ROWS ? "First " + ConsoleTab.rows(n) : ConsoleTab.rows(n);
  }

  private El mapping(ImportDialog dialog, int[] visible, float width, float room) {
    if (visible.length == 0) {
      return muted(mappedOnly ? "Clear Mapped only to assign a column." : "No table columns.");
    }
    var t = Theme.CURRENT.get();
    float step = t.size().control() + 19;
    var heading = fields(
            width,
            muted("File column"),
            sampleControls(width),
            false,
            muted("Table column"),
            muted("Data type"))
        .h(40)
        .fill(t.surface().band());
    var list = col()
        .key("import-columns")
        .scrollbars(t.scrollbars())
        .rows(visible.length, step, i -> {
          int target = visible[i];
          return col().children(mappingRow(dialog, target, width).h(step - 1), Divider.divider());
        })
        .grow(1)
        .minSize(0, 0);
    return Card.flush(heading, Divider.divider(), list)
        .h(Math.min(room, 43 + Math.min(VISIBLE, visible.length) * step));
  }

  private El sampleControls(float width) {
    if (file.rows().isEmpty()) {
      return muted("No sample rows");
    }
    return line()
        .gap(4)
        .child(muted((width < 700 ? "Row " : "Sample row ") + (sample + 1)))
        .child(Button.icon(
                GHOST, Symbol.CHEVRON_LEFT, "Previous row", sample == 0 ? null : () -> sample--)
            .key("sample-previous"))
        .child(Button.icon(
                GHOST,
                Symbol.CHEVRON_RIGHT,
                "Next row",
                sample + 1 == file.rows().size() ? null : () -> sample++)
            .key("sample-next"));
  }

  // The target stays at its original index even when only mapped columns are shown.
  private El mappingRow(ImportDialog dialog, int target, float width) {
    var column = dialog.columns.get(target);
    int source = dialog.mapping[target];
    var picker = Select.select(
            choices,
            source + 1,
            menus.computeIfAbsent(target, _ -> new Menu.State()),
            dialog.running() ? null : i -> dialog.mapping[target] = i - 1)
        .key("map-" + target)
        .label(column.name());
    var name = source == NONE ? muted(column.name()) : label(Label.Variant.STRONG, column.name());
    var destination = line()
        .child(icon(symbol(dialog.types, column), Icon.Variant.MUTED, 16))
        .child(cell(name, column.name()).grow(1));
    return fields(
        width,
        picker,
        example(source),
        source != NONE,
        destination,
        cell(muted(column.type()), column.type()));
  }

  private static El fields(
      float width, El picker, El sample, boolean assigned, El target, El type) {
    boolean narrow = width < 720;
    var line = line()
        .gap(12)
        .padding(0, 16)
        .child(picker.w(Math.min(162, width * .23f)))
        .child(line().w(width * .265f).child(sample))
        .child(line()
            .w(22)
            .child(assigned ? icon(Symbol.ARROW_RIGHT, Icon.Variant.ACCENT, 18) : null));
    if (narrow) {
      return line.child(col().gap(2).minSize(0, 0).grow(1).children(target, type));
    }
    return line.child(target.w(160)).child(type.grow(1));
  }

  private static Symbol symbol(TypesDialect types, Column column) {
    if (column.keyPosition() > 0) return Symbol.KEY;
    if (types == null) return Symbol.COLUMN_SINGLE;
    return switch (types.type(column.type())) {
      case ValueType.Basic.INTEGER,
          ValueType.Basic.BIG_INTEGER,
          ValueType.Basic.DECIMAL,
          ValueType.Basic.FLOAT -> Symbol.NUMBER_SYMBOL;
      case ValueType.Basic.DATE, ValueType.Basic.TIME, ValueType.Basic.TIMESTAMP ->
        Symbol.CALENDAR_CLOCK;
      case ValueType.Basic.TEXT -> Symbol.TEXT_CASE_TITLE;
      case ValueType.Basic.BOOLEAN -> Symbol.CHECKBOX_CHECKED;
      default -> Symbol.COLUMN_SINGLE;
    };
  }

  private El example(int source) {
    if (source == NONE || file.rows().isEmpty()) return muted("—");
    var values = file.rows().get(sample);
    if (source >= values.size()) return muted("Missing");
    var value = values.get(source);
    if (value == null) return muted("NULL");
    if (value.isEmpty()) return muted("Empty text");
    return cell(label(value.replace('\n', ' ').replace('\r', ' ')), value).grow(1);
  }

  private float columnWidth(int index) {
    int length = file.rows().stream()
        .filter(row -> index < row.size() && row.get(index) != null)
        .mapToInt(row -> row.get(index).length())
        .max()
        .orElse(0);
    float heading = 42 + 8f * choices.get(index + 1).length();
    return Math.clamp(Math.max(heading, 24 + 8f * length), 100, 300);
  }

  private El fileGrid(float width) {
    if (file.names().isEmpty()) return muted("The file is empty.");
    var columns = new ArrayList<DataGrid.Column>();
    var rows = file.rows();
    float[] sizes = new float[file.names().size()];
    float total = 0;
    for (int i = 0; i < sizes.length; i++) {
      sizes[i] = columnWidth(i);
      total += sizes[i];
    }
    float extra =
        Math.max(0, width - 30 - Theme.CURRENT.get().scrollbars().strip() - total) / sizes.length;
    for (int i = 0; i < sizes.length; i++) {
      int column = i;
      columns.add(new DataGrid.Column(
              choices.get(i + 1), sizes[i] + extra, DataGrid.DataType.TEXT, r -> {
                var values = rows.get(r);
                if (column >= values.size()) return "";
                return values.get(column) == null ? "NULL" : values.get(column);
              })
          .sortable(false));
    }
    return Card.flush(DataGrid.dataGrid(
            columns,
            rows.size(),
            DataGrid.options().select(selection).rowNumbers().columnLines(true))
        .key("preview")
        .label("Preview of the file")
        .grow(1)
        .minSize(0, 0));
  }
}
