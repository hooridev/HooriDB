package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Icon.icon;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import dev.hoori.db.core.data.Page;
import dev.hoori.db.core.file.Encoding;
import dev.hoori.db.core.file.Export;
import dev.hoori.db.core.file.FileProblem;
import dev.hoori.db.core.file.Format;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** One page of the active table. Changing the format or picked columns needs no further read. */
final class ExportPreview {
  static final int ROWS = 9;
  private final Page page;
  private List<Integer> shown;
  private Format written;
  private String text;
  private String problem;
  private CodeEditor.State editor;
  private DataGrid.Selection selection;

  ExportPreview(Page page) {
    this.page = page;
  }

  El view(State s, List<Integer> picked, Format format, boolean asText, float width) {
    if (!picked.equals(shown)) {
      shown = picked;
      written = null;
      selection = new DataGrid.Selection(DataGrid.Mode.CELLS);
    }
    El content = asText ? file(s, format) : table(s, width);
    var encoding = format instanceof Format.Delimited d ? d.encoding() : Encoding.UTF_8;
    var count = page.rows().size();
    var info = row()
        .align(Style.Align.CENTER)
        .gap(8)
        .padding(0, 12)
        .h(30)
        .fill(Theme.CURRENT.get().surface().band())
        .child(icon(Symbol.EYE, Icon.Variant.MUTED, 16))
        .child(label(Label.Variant.SMALL, count + (count == 1 ? " sample row" : " sample rows")))
        .child(el().grow(1))
        .child(label(Label.Variant.SMALL, encoding.label() + " · " + format.lineEnd()));
    return Card.flush(content, Divider.divider(), info).grow(1).minSize(0, 0);
  }

  private El table(State s, float width) {
    var moments = Cells.Moments.of(s);
    var columns = new ArrayList<DataGrid.Column>();
    // Leave room for one digit of row numbers, the card edges and the scrollbar strip.
    float room = width - 22 - Theme.CURRENT.get().scrollbars().strip();
    float size = Math.max(140, room / shown.size());
    for (int i : shown) {
      var field = page.fields().get(i);
      columns.add(new DataGrid.Column(
              field.name(),
              size,
              Cells.type(field.kind()),
              r -> Cells.cell(page.rows().get(r).get(i), moments))
          .cellIcon(r -> Cells.icon(page.rows().get(r).get(i)))
          .sortable(false));
    }
    return DataGrid.dataGrid(
            columns,
            page.rows().size(),
            DataGrid.options().select(selection).rowNumbers().columnLines(true))
        .label("Sample rows")
        .key("preview-grid")
        .minSize(0, 0)
        .grow(1);
  }

  private El file(State s, Format format) {
    if (!format.equals(written)) {
      written = format;
      var fields = shown.stream().map(page.fields()::get).toList();
      var rows = page.rows().stream()
          .map(values -> shown.stream().map(values::get).toList())
          .toList();
      editor = new CodeEditor.State().readOnly(true);
      try {
        text = Export.preview(format, new Page(fields, rows));
        problem = null;
      } catch (IllegalArgumentException _) {
        problem =
            "Some values are shortened in the sample. Use Table to inspect them. Export reads the full values.";
      } catch (IOException e) {
        problem = FileProblem.of(e);
      }
    }
    if (problem != null) {
      return col().grow(1).padding(16).child(label(Label.Variant.MUTED, problem).wrapText());
    }
    var syntax = format instanceof Format.Json ? ShellSyntax.document() : null;
    return CodeEditor.embedded(CodeEditor.codeEditor(s.app, text, editor, syntax, null))
        .key("preview-text")
        .label("File preview")
        .minSize(0, 0)
        .basis(0)
        .grow(1);
  }
}
