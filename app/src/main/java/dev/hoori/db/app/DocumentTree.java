package dev.hoori.db.app;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tree;
import dev.hoori.db.core.document.Bson;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.Shell;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.IntFunction;

/**
 * Documents as a tree grid of Field, Value and Type: each document a root, whose fields and the
 * items of its arrays open below it, each with its value or how many it holds. Its nodes go by the
 * place of their value, so that what is open stays open while the same documents are shown. Only
 * the app's thread uses it.
 */
final class DocumentTree {

  /**
   * A value in a document: the document's place among those shown followed by the indexes of the
   * fields and items that lead to it; the document's alone for the document itself.
   */
  record Node(List<Integer> at, String name, Object value) {
    int document() {
      return at.getFirst();
    }
  }

  /** The columns' widths in controls, until the user gives them others. */
  private static final float[] DEFAULT_WIDTHS = {13, 17, 5};

  final Set<List<Integer>> open = new HashSet<>();
  final DataGrid.Selection selection = new DataGrid.Selection(DataGrid.Mode.CELLS);
  final DataGrid.Find find = new DataGrid.Find();
  private final float[] widths = {-1, -1, -1};
  // The grid's key of each node shown in the scope, so that the selection follows it as nodes
  // above open and close; numbered as they come, so two never share one.
  private final Map<List<Integer>, Long> keys = new HashMap<>();
  private String scope = ""; // the documents shown, such as a page; what is open is theirs
  private List<Document> of = List.of(); // what they are a part of
  private int from;
  private long offset; // 0-based start of these documents in the whole collection or result
  private List<Document> documents = List.of();
  private Tree.Rows<Node> rows; // as the grid last showed them
  private Menu.State shownMenu; // the context menu the grid last showed, of a row's document

  /**
   * Shows the documents from {@code from} to before {@code to} of {@code of}, which only grow, as
   * the scope, starting at {@code offset} in the whole collection or result: what was open stays
   * open where the scope is the same.
   */
  void show(String scope, List<Document> of, int from, int to, long offset) {
    boolean other = !scope.equals(this.scope);
    if (other) {
      open.clear();
      keys.clear();
      selection.reset();
    }
    if (other || of != this.of || from != this.from || to - from != documents.size()) {
      var was = selectedDocument();
      int at = was == null ? -1 : rows.node(selection.row()).document();
      documents = List.copyOf(of.subList(from, to));
      // A selection stays only on the same document, not on another read in its place.
      if (was != null && (at >= documents.size() || documents.get(at) != was)) {
        selection.clear();
      }
      find.refresh();
      closeMenu();
    }
    this.scope = scope;
    this.of = of;
    this.from = from;
    this.offset = offset;
  }

  /** The top-level document of the selected row, or null when none is selected. */
  Document selectedDocument() {
    return documentOf(selection.row());
  }

  /** Clears the displayed documents when the page is empty or loading. */
  void clear() {
    documents = List.of();
    rows = null;
    selection.clear();
    closeMenu();
  }

  // A menu opened on a row acts on its document, which the row no longer shows once they change.
  private void closeMenu() {
    if (shownMenu != null && shownMenu.isOpen()) {
      shownMenu.close();
    }
  }

  /**
   * The grid of the documents, with its dates shown as {@code moments} asks, and where a menu is given, its items for the
   * document of the row it opens on.
   */
  El view(
      App<?> app,
      Cells.Moments moments,
      String label,
      Menu.State menu,
      Function<Document, List<Menu.Item>> items) {
    Theme t = Theme.CURRENT.get();
    var shown = Tree.rows(model(), node -> open.contains(node.at()));
    rows = shown;
    var columns = List.of(
        column(t, 0, "Field", row -> field(shown.node(row)))
            .cellIcon(row ->
                DataGrid.CellIcon.before(symbol(shown.node(row).value()), Icon.Variant.MUTED)),
        column(t, 1, "Value", row -> value(shown.node(row), moments)),
        column(t, 2, "Type", row -> Bson.type(shown.node(row).value())));
    var options = DataGrid.options()
        .tree(shown, this::opened)
        .select(selection)
        .rowKey(row -> keys.computeIfAbsent(shown.node(row).at(), _ -> (long) keys.size()))
        .onResize((c, w) -> widths[c] = w)
        .columnLines(true)
        .nullShown("null")
        .nullText("null")
        .copy(app.clipboard())
        .find(app, find);
    shownMenu = menu;
    if (menu != null && items != null) {
      options.contextMenu(menu, (row, _) -> items.apply(documentOf(row)));
    }
    return DataGrid.dataGrid(columns, shown.count(), options).key("documents").label(label);
  }

  /** A column of text without a type, so its header shows no type's icon; it is not sorted. */
  private DataGrid.Column column(Theme t, int index, String title, IntFunction<String> text) {
    float width = widths[index] < 0 ? DEFAULT_WIDTHS[index] * t.size().control() : widths[index];
    return new DataGrid.Column(title, width, DataGrid.Align.LEFT, false, false, text);
  }

  private Document documentOf(int row) {
    if (rows == null || row < 0 || row >= rows.count()) {
      return null;
    }
    var node = rows.node(row);
    return node == null || node.document() >= documents.size()
        ? null
        : documents.get(node.document());
  }

  private Tree.Model<Node> model() {
    return new Tree.Model<>() {
      @Override
      public List<Node> roots() {
        var roots = new ArrayList<Node>(documents.size());
        for (int i = 0; i < documents.size(); i++) {
          roots.add(new Node(List.of(i), null, documents.get(i)));
        }
        return roots;
      }

      @Override
      public Tree.Children<Node> children(Node node) {
        var children = new ArrayList<Node>();
        switch (node.value()) {
          case Document d -> {
            var entries = d.entries();
            for (int i = 0; i < entries.size(); i++) {
              children.add(child(node, i, entries.get(i).name(), entries.get(i).value()));
            }
          }
          case List<?> list -> {
            for (int i = 0; i < list.size(); i++) {
              children.add(child(node, i, "[" + i + "]", list.get(i)));
            }
          }
          case null, default -> {
            // A value of its own has no children.
          }
        }
        return Tree.ready(children);
      }

      @Override
      public boolean isLeaf(Node node) {
        return switch (node.value()) {
          case Document d -> d.isEmpty();
          case List<?> list -> list.isEmpty();
          case null, default -> true;
        };
      }

      @Override
      public String label(Node node) {
        return field(node);
      }

      @Override
      public String key(Node node) {
        return node.at().toString();
      }
    };
  }

  /** A field's name or an item's index, or for a document its {@code _id} or place. */
  private String field(Node node) {
    if (node.name() != null) {
      return node.name();
    }
    var document = (Document) node.value();
    return document.has("_id")
        ? Shell.scalar(document.get("_id"))
        : "Document " + (offset + node.document() + 1);
  }

  private void opened(Node node, boolean opened) {
    if (opened) {
      open.add(node.at());
    } else {
      open.remove(node.at());
    }
  }

  private static Node child(Node parent, int index, String name, Object value) {
    var at = new ArrayList<>(parent.at());
    at.add(index);
    return new Node(List.copyOf(at), name, value);
  }

  private static Symbol symbol(Object value) {
    return switch (value) {
      case Document _ -> Symbol.BRACES;
      case List<?> _ -> Symbol.TEXT_BULLET_LIST_LTR;
      case null, default -> Symbol.TAG;
    };
  }

  /**
   * A value as its cell shows and copies it: a string as it is, a date as {@code moments} asks, others as the
   * shell writes them, and what a document or array holds; null for a null.
   */
  private static String value(Node node, Cells.Moments moments) {
    return switch (node.value()) {
      case Document d -> d.size() == 1 ? "1 field" : d.size() + " fields";
      case List<?> list -> list.size() == 1 ? "1 item" : list.size() + " items";
      case Instant i -> Cells.text(i.atOffset(ZoneOffset.UTC), moments);
      case String s -> s;
      case null -> null;
      default -> Shell.scalar(node.value());
    };
  }
}
