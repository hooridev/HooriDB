package dev.hoori.db.app;

import static dev.hoori.db.app.CatalogRig.SETTLE;
import static dev.hoori.db.app.TableRig.BIG;
import static dev.hoori.db.app.TableRig.table;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rethinkj.ui.kit.DataGrid;
import com.rethinkj.ui.kit.DataGrid.CellValue;
import dev.hoori.db.core.data.Page;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TableCellStageTest {
  @AutoClose
  private TableRig rig;

  private State state;
  private TableTab tab;

  @BeforeEach
  void open(@TempDir Path dir) throws Exception {
    rig = new TableRig(dir);
    rig.servers.values(
        BIG,
        List.of(
            List.of(1L, "Alice"), List.of(2L, "Bob"), List.of(3L, "Carol"), List.of(4L, "Dan")));
    var app = rig.shop();
    rig.c.run(app, table("big") + SETTLE);
    state = app.state();
    tab = rig.tab(app);
  }

  @Test
  void restoringTheLastCellShowsTheReplacementButUndoStillEditsTheOriginal() {
    var changes = tab.edits.changes;
    var alice = tab.rowAt(0);
    var bob = tab.rowAt(1);
    assertNull(GridInput.commitCell(state, tab, 0, 1, "Alicia"));
    assertNull(GridInput.commitCell(state, tab, 1, 1, "Robert"));

    var eve = List.<Object>of(5L, "Eve");
    tab.pages.replace(0, new Page(tab.fields(), List.of(eve)), -1, changes);
    assertSame(alice, tab.rowAt(0));
    assertNull(GridInput.commitCell(state, tab, 0, 1, "Alice"));
    assertSame(eve, tab.rowAt(0));
    assertSame(bob, tab.rowAt(1));

    changes.undo();
    tab.afterChange();
    assertSame(alice, tab.rowAt(0));
    assertEquals("Alicia", changes.cell(0, 1));
    changes.redo();
    tab.afterChange();
    assertSame(eve, tab.rowAt(0));

    // Editing Eve must not leave Alice's edits in this position's history.
    assertNull(GridInput.commitCell(state, tab, 0, 1, "Eva"));
    changes.undo();
    tab.afterChange();
    assertFalse(changes.canUndo());
    assertSame(eve, tab.rowAt(0));
    assertSame(bob, tab.rowAt(1));
  }

  @Test
  void aPasteKeepsOnlyTheBaseRowsStillChangedWhenTheCountTrimsTheirPage() {
    var changes = tab.edits.changes;
    GridInput.insertRow(tab, -1);
    GridInput.deleteRows(tab, List.of(new DataGrid.Range(4, 0, 4, DataGrid.Range.ALL)));
    GridInput.pasteCells(
        state,
        tab,
        List.of(
            new CellValue(1, 0, "11"),
            new CellValue(1, 1, "Alicia"),
            new CellValue(2, 1, "Robert")));
    changes.error(1, 1, "conflict");
    changes.error(2, 1, "conflict");

    GridInput.pasteCells(
        state,
        tab,
        List.of(
            new CellValue(0, 1, "New"),
            new CellValue(1, 0, "1"),
            new CellValue(3, 1, "temporary"),
            new CellValue(2, 1, "Bob"),
            new CellValue(4, 1, "ignored"),
            new CellValue(3, 1, "Carol")));
    tab.rows = 0;
    tab.pages.trim(0);
    assertEquals("New", changes.cell(0, 1));
    assertEquals("conflict", changes.errorText(1, 1));
    assertEquals("Alice", tab.rowAt(0).get(1));
    assertNull(changes.errorText(2, 1));
    assertFalse(tab.rowLoaded(1));
    assertFalse(tab.rowLoaded(2));
    assertEquals(DataGrid.Status.DELETED, changes.rowStatus(4));
    assertTrue(tab.rowLoaded(3));
    assertEquals(4, tab.rowCount());

    changes.undo();
    tab.afterChange();
    assertEquals("11", changes.cell(1, 0));
    assertEquals("Robert", changes.cell(2, 1));
    assertEquals("Bob", tab.rowAt(1).get(1));
  }
}
