package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.el;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.GHOST;
import static com.rethinkj.ui.kit.Button.button;
import static com.rethinkj.ui.kit.Icon.icon;
import static com.rethinkj.ui.kit.Label.label;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Format;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.execution.FileRun.Failed;
import java.util.List;
import java.util.stream.Collectors;

/** The listed failures of a file run. Both the preview and the clipboard use the masked excerpts. */
final class FileRunFailures {
  private static final String TITLE = "Failed statements";
  private static final int ROW_HEIGHT = 32;
  private static final int HEADER_HEIGHT = 38;
  private final List<Failed> failures;
  private final StatementList list = new StatementList();
  private Failed previewed;
  private CodeEditor.State preview;
  private Button.Copied statementCopy;
  private Button.Copied messageCopy;

  FileRunFailures(List<Failed> failures) {
    this.failures = failures;
    list.selection.select(0, 0);
  }

  El view(State s, ConnectionProfile profile, float width) {
    var t = Theme.CURRENT.get();
    El detail = details(s, t, profile);
    El panes;
    if (failures.size() == 1) {
      panes = row().h(failures.getFirst().statement().isEmpty() ? 110 : 212).child(detail);
    } else {
      var window = s.app.windows().of(s.app);
      float height = window == null ? 800 : window.height();
      boolean stack = width < 670 && height >= 620;
      int rows = stack ? 4 : Math.clamp((int) (height - 240) / ROW_HEIGHT, 6, 8);
      int listHeight = HEADER_HEIGHT + 1 + rows * ROW_HEIGHT;
      var index = index(s, t, rows);
      panes = stack
          ? col().h(listHeight + 230).children(index.h(listHeight), Divider.divider(), detail)
          : row()
              .h(listHeight)
              .children(index.w(Math.min(292, width * .36f)), Divider.vertical(), detail);
    }
    return Card.flush(panes).role("group").label(TITLE);
  }

  private El index(State s, Theme t, int rows) {
    int current = list.selection.row();
    var entries = list.view(t, failures.size(), () -> copyRows(s))
        .key("failures")
        .label(TITLE)
        .rows(failures.size(), ROW_HEIGHT, i -> entry(t, i))
        .reveal(List.of(current, rows), 0, (float) current * ROW_HEIGHT, 0, ROW_HEIGHT)
        .grow(1)
        .basis(0)
        .minSize(0, 0);
    var bar = heading(t)
        .children(
            label(Label.Variant.STRONG, TITLE).ellipsis().minSize(0, 0),
            el().grow(1),
            Badge.badge(Integer.toString(failures.size())));
    return col().shrink(0).children(bar, Divider.divider(), entries);
  }

  private El entry(Theme t, int i) {
    var f = failures.get(i);
    var text = first(f);
    var where = location(f);
    var item = list.item(t, line(), i, null).key("failure-" + i).label(where + " " + text);
    var kind = list.selection.isRowSelected(i) ? Label.Variant.STRONG : Label.Variant.MUTED;
    return item.children(
        label(kind, where).fontSize(13).shrink(0).minSize(58, 0),
        Tooltip.whenShortened(
            label(Label.Variant.MONO, text).fontSize(13).minSize(0, 0).ellipsis(), text));
  }

  private El details(State s, Theme t, ConnectionProfile profile) {
    var f = list.chosen(failures);
    var pane = col().minSize(0, 0).basis(0).grow(1);
    if (f == null) {
      return pane.center().child(label(Label.Variant.MUTED, "No error selected"));
    }
    if (previewed != f) {
      previewed = f;
      statementCopy = new Button.Copied();
      messageCopy = new Button.Copied();
      preview = new CodeEditor.State().readOnly(true);
      // A server can point into a statement. Its first line still starts the editor's gutter.
      if (f.firstLine() > 0 && f.firstLine() <= Integer.MAX_VALUE) {
        preview.firstLine((int) f.firstLine());
      }
    }
    boolean sql = !f.statement().isEmpty();
    if (sql) {
      var syntax = profile == null ? null : Syntax.of(profile.provider());
      pane.children(
          heading(t)
              .children(
                  icon(Symbol.CODE, Icon.Variant.MUTED, 16),
                  label(Label.Variant.STRONG, "Statement"),
                  f.line() > 0 ? Badge.badge(Badge.Kind.ACCENT, location(f)) : null,
                  el().grow(1),
                  Button.copy(s.app.clipboard(), f.statement(), "Copy statement", statementCopy)
                      .key("copy-statement")),
          Divider.divider(),
          CodeEditor.embedded(CodeEditor.codeEditor(s.app, f.statement(), preview, syntax, null))
              .key("failed-sql")
              .label("Statement excerpt")
              .minSize(0, 0)
              .basis(0)
              .grow(1),
          Divider.divider());
    }
    var message = message(s, t, f);
    int messageHeight = failures.size() > 1 ? 128 : 110;
    return pane.child(sql ? message.h(messageHeight) : message.grow(1));
  }

  private El message(State s, Theme t, Failed f) {
    var parts = f.message().split("\n", 2);
    var heading = line()
        .shrink(0)
        .children(
            icon(Symbol.ERROR_CIRCLE, Icon.Variant.DANGER, 17),
            label(Label.Variant.STRONG, f.statement().isEmpty() ? location(f) : "Server message"),
            el().grow(1),
            Button.copy(s.app.clipboard(), f.message(), "Copy message", messageCopy)
                .key("copy-message"));
    var body = col()
        .key("failure-message")
        .gap(5)
        .minSize(0, 0)
        .grow(1)
        .scroll()
        .scrollbars(t.scrollbars())
        .reveal(f, 0, 0, 0, 1)
        .children(
            label(Label.Variant.STRONG, parts[0]).wrapText(),
            parts.length > 1 ? label(Label.Variant.MUTED, parts[1]).wrapText() : null);
    return col().padding(14, 16).gap(8).children(heading, body);
  }

  El copyButton(State s, boolean limited) {
    String text = failures.size() == 1 ? "Copy error" : "Copy all errors";
    return button(
            GHOST,
            Symbol.COPY,
            limited ? "Copy listed errors" : text,
            () -> s.app
                .clipboard()
                .write(failures.stream()
                    .map(f -> location(f) + "\n"
                        + (f.statement().isEmpty() ? "" : f.statement() + "\n") + f.message())
                    .collect(Collectors.joining("\n\n"))))
        .key("copy-errors");
  }

  // Keep the grid's three tab-separated columns for Ctrl+C on selected rows.
  private void copyRows(State s) {
    var columns = List.of(
        new DataGrid.Column(
            "Line",
            84,
            DataGrid.DataType.INTEGER,
            i -> failures.get(i).line() == 0
                ? ""
                : Format.LONG.text(failures.get(i).line())),
        new DataGrid.Column("Statement", 336, DataGrid.DataType.TEXT, i -> first(failures.get(i))),
        new DataGrid.Column(
            "Error",
            448,
            DataGrid.DataType.TEXT,
            i -> failures.get(i).message().replace('\n', ' ')));
    s.app.clipboard().write(DataGrid.copyText(columns, list.selection.ranges(), false, ""));
  }

  private static String location(Failed f) {
    if (f.line() > 0) return "Line " + Format.LONG.text(f.line());
    return f.statement().isEmpty() ? "File" : "Session";
  }

  private static String first(Failed f) {
    var text = f.statement().strip();
    int end = text.indexOf('\n');
    return end < 0 ? text : text.substring(0, end).stripTrailing() + " …";
  }

  private static El line() {
    return row().align(Style.Align.CENTER).gap(8);
  }

  private static El heading(Theme t) {
    return line().h(HEADER_HEIGHT).shrink(0).padding(0, 14).fill(t.surface().band());
  }
}
