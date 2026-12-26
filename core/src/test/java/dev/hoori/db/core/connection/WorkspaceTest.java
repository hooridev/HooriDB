package dev.hoori.db.core.connection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.connection.Workspace.Diagram.Mode;
import dev.hoori.db.core.connection.Workspace.Diagram.Pin;
import dev.hoori.db.core.connection.Workspace.Place;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class WorkspaceTest {

  private static final ConnectionProfile A = profile("a");
  private static final ConnectionProfile B = profile("b");
  private static final ConnectionProfile C = profile("c");

  private static ConnectionProfile profile(String name) {
    return ConnectionProfile.of(Provider.POSTGRESQL).withName(name);
  }

  private static Workspace.Folder folder(String name, Workspace.Entry... entries) {
    return new Workspace.Folder(UUID.randomUUID(), name, false, List.of(entries));
  }

  private static Workspace.Folder with(Workspace.Folder folder, Workspace.Entry... entries) {
    return new Workspace.Folder(folder.id(), folder.name(), folder.open(), List.of(entries));
  }

  private static final Workspace.Folder INNER = folder("inner", B);
  private static final Workspace.Folder OUTER = folder("outer", INNER, C);
  private static final Workspace.Folder EMPTY = folder("empty");
  private static final Workspace TREE = new Workspace(List.of(OUTER, A, EMPTY));

  @Test
  void theConnectionsGoFromTheTopDown() {
    assertEquals(List.of(B, C, A), TREE.connections());
    assertEquals(List.of(B, C), OUTER.connections(), "a folder's, its folders' too");
    assertEquals(List.of(), EMPTY.connections());
  }

  @Test
  void anIdIsUniqueInTheWholeTree() {
    var twice = List.<Workspace.Entry>of(A, A);
    assertThrows(IllegalArgumentException.class, () -> new Workspace(twice));
    var inFolder = List.<Workspace.Entry>of(A, folder("f", A));
    assertThrows(IllegalArgumentException.class, () -> new Workspace(inFolder));
    var shared = List.<Workspace.Entry>of(A, new Workspace.Folder(A.id(), "f", true, List.of()));
    assertThrows(IllegalArgumentException.class, () -> new Workspace(shared));
    var self = new Workspace.Folder(UUID.randomUUID(), "f", true, List.of());
    var inItself = List.<Workspace.Entry>of(with(self, self));
    assertThrows(IllegalArgumentException.class, () -> new Workspace(inItself));
    var b = B.id();
    assertThrows(IllegalArgumentException.class, () -> TREE.after(b, C), "C is there");
  }

  @Test
  void putReplacesInPlaceAtAnyDepthAndAddsAtTheEndOfTheTop() {
    var renamed = B.withName("b2");
    assertEquals(
        new Workspace(List.of(with(OUTER, with(INNER, renamed), C), A, EMPTY)), TREE.put(renamed));
    var d = profile("d");
    assertEquals(new Workspace(List.of(OUTER, A, EMPTY, d)), TREE.put(d));
    assertEquals(TREE, TREE.put(A), "the same again");
  }

  @Test
  void afterPutsAnEntryBesideAnotherInItsFolder() {
    var d = profile("d");
    assertEquals(
        new Workspace(List.of(with(OUTER, with(INNER, B, d), C), A, EMPTY)), TREE.after(B.id(), d));
    assertEquals(new Workspace(List.of(OUTER, A, d, EMPTY)), TREE.after(A.id(), d));
    var nowhere = UUID.randomUUID();
    assertThrows(IllegalArgumentException.class, () -> TREE.after(nowhere, d));
  }

  @Test
  void removeTakesAConnectionOutAndLeavesItsFolder() {
    assertEquals(
        new Workspace(List.of(with(OUTER, with(INNER), C), A, EMPTY)), TREE.remove(B.id()));
    assertEquals(new Workspace(List.of(A, EMPTY)), TREE.remove(OUTER.id()), "with what it held");
    assertEquals(TREE, TREE.remove(UUID.randomUUID()));
  }

  @Test
  void aPathGoesFromTheTopDown() {
    assertEquals(List.of(OUTER, INNER), TREE.path(B.id()));
    assertEquals(List.of(OUTER), TREE.path(INNER.id()));
    assertEquals(List.of(), TREE.path(A.id()));
    var missing = UUID.randomUUID();
    assertNull(TREE.path(missing));
    assertEquals(INNER.id(), TREE.parentId(B.id()));
    assertNull(TREE.parentId(A.id()));
    assertNull(TREE.parentId(missing));
    assertEquals(INNER, TREE.folder(INNER.id()));
    assertNull(TREE.folder(A.id()), "a connection");
  }

  @Test
  void revealingAnEntryOpensOnlyItsAncestors() {
    var visible = TREE.reveal(B.id());
    assertTrue(visible.folder(OUTER.id()).open());
    assertTrue(visible.folder(INNER.id()).open());
    assertFalse(visible.folder(EMPTY.id()).open());
    assertFalse(TREE.folder(INNER.id()).open());
    assertEquals(TREE, TREE.reveal(A.id()));
  }

  @Test
  void intoPutsAnEntryLastInAFolderOrAtTheTop() {
    var d = profile("d");
    assertEquals(
        new Workspace(List.of(with(OUTER, INNER, C, d), A, EMPTY)), TREE.into(OUTER.id(), d));
    assertEquals(new Workspace(List.of(OUTER, A, with(EMPTY, d))), TREE.into(EMPTY.id(), d));
    assertEquals(new Workspace(List.of(OUTER, A, EMPTY, d)), TREE.into(null, d));
    var a = A.id();
    assertThrows(IllegalArgumentException.class, () -> TREE.into(a, d), "not a folder");
    var nowhere = UUID.randomUUID();
    assertThrows(IllegalArgumentException.class, () -> TREE.into(nowhere, d));
  }

  @Test
  void moveTakesAnEntryWithWhatItHolds() {
    assertEquals(
        new Workspace(List.of(with(OUTER, C), A, with(EMPTY, INNER))),
        TREE.move(INNER.id(), EMPTY.id(), Place.INTO));
    assertEquals(
        new Workspace(List.of(with(OUTER, with(INNER, B, A), C), EMPTY)),
        TREE.move(A.id(), INNER.id(), Place.INTO));
    assertEquals(
        new Workspace(List.of(A, OUTER, EMPTY)), TREE.move(A.id(), OUTER.id(), Place.BEFORE));
    assertEquals(
        new Workspace(List.of(with(OUTER, with(INNER, B, A), C), EMPTY)),
        TREE.move(A.id(), B.id(), Place.AFTER));
    assertEquals(
        new Workspace(List.of(with(OUTER, with(INNER), B, C), A, EMPTY)),
        TREE.move(B.id(), C.id(), Place.BEFORE),
        "out of its folder");
    assertEquals(
        new Workspace(List.of(with(OUTER, with(INNER), C), A, EMPTY, B)),
        TREE.move(B.id(), null, Place.INTO),
        "last at the top");
    assertEquals(
        new Workspace(List.of(with(OUTER, C, INNER), A, EMPTY)),
        TREE.move(INNER.id(), C.id(), Place.AFTER),
        "within its folder");
  }

  @Test
  void nothingMovesIntoItselfOrNowhere() {
    assertFalse(TREE.canMove(OUTER.id(), OUTER.id(), Place.INTO));
    assertFalse(TREE.canMove(OUTER.id(), INNER.id(), Place.INTO), "into its own folder");
    assertFalse(TREE.canMove(OUTER.id(), B.id(), Place.AFTER), "beside what it holds");
    assertFalse(TREE.canMove(A.id(), A.id(), Place.BEFORE));
    assertFalse(TREE.canMove(A.id(), C.id(), Place.INTO), "into a connection");
    assertFalse(TREE.canMove(A.id(), null, Place.AFTER));
    assertFalse(TREE.canMove(A.id(), UUID.randomUUID(), Place.INTO));
    assertFalse(TREE.canMove(UUID.randomUUID(), OUTER.id(), Place.INTO));
    assertTrue(TREE.canMove(INNER.id(), OUTER.id(), Place.BEFORE));
    var outer = OUTER.id();
    var inner = INNER.id();
    assertThrows(IllegalArgumentException.class, () -> TREE.move(outer, inner, Place.INTO));
  }

  @Test
  void moveTargetsIncludeTheCurrentParentButSkipTheMovingSubtree() {
    assertEquals(
        List.of(
            new Workspace.MoveTarget(null, List.of(), true, true),
            new Workspace.MoveTarget(EMPTY.id(), List.of("empty"), false, true)),
        TREE.moveTargets(OUTER.id()));
    assertTrue(TREE.moveTargets(UUID.randomUUID()).isEmpty());
  }

  /** A change never nests folders deeper than a save takes, and one at the limit fits. */
  @Test
  void foldersNestNoDeeperThanTheLimit() {
    var deepest = folder("deepest", A);
    Workspace.Entry chain = deepest;
    for (int i = 1; i < Workspace.DEPTH; i++) {
      chain = folder("f" + i, chain);
    }
    var other = folder("other");
    var deep = new Workspace(List.of(chain, other));
    assertEquals(Workspace.DEPTH, deep.path(A.id()).size());
    var two = folder("two", folder("one"));
    assertFalse(deep.fits(deepest.id(), folder("new")));
    assertTrue(deep.fits(deepest.id(), B));
    assertTrue(deep.canMove(A.id(), other.id(), Place.INTO));
    var below = deep.path(A.id()).get(Workspace.DEPTH - 2).id();
    var shallow = new Workspace(List.of(chain, two));
    assertTrue(shallow.canMove(two.id(), below, Place.BEFORE), "as deep as its neighbor");
    assertFalse(shallow.canMove(two.id(), below, Place.INTO));
    assertFalse(shallow.canMove(two.id(), A.id(), Place.AFTER));
    var targets = shallow.moveTargets(two.id());
    assertEquals(Workspace.DEPTH + 1, targets.size(), "the top and the whole chain");
    assertTrue(targets.get(Workspace.DEPTH - 2).fits());
    assertFalse(targets.get(Workspace.DEPTH - 1).fits());
    assertTrue(shallow.moveTargets(A.id()).get(Workspace.DEPTH).fits());
    var lowest = deepest.id();
    var added = folder("new");
    assertThrows(IllegalArgumentException.class, () -> deep.into(lowest, added));
  }

  @Test
  void aFolderOpensIsRenamedAndDissolvesInPlace() {
    var opened = TREE.open(INNER.id(), true);
    assertTrue(opened.folder(INNER.id()).open());
    assertEquals(List.of(B), opened.folder(INNER.id()).entries());
    assertEquals("deep", TREE.rename(INNER.id(), "deep").folder(INNER.id()).name());
    assertEquals(new Workspace(List.of(with(OUTER, B, C), A, EMPTY)), TREE.dissolve(INNER.id()));
    assertEquals(new Workspace(List.of(INNER, C, A, EMPTY)), TREE.dissolve(OUTER.id()));
    assertEquals(new Workspace(List.of(OUTER, A)), TREE.dissolve(EMPTY.id()));
    var a = A.id();
    assertThrows(IllegalArgumentException.class, () -> TREE.open(a, true), "a connection");
    var nowhere = UUID.randomUUID();
    assertThrows(IllegalArgumentException.class, () -> TREE.dissolve(nowhere));
  }

  @Test
  void savedQueriesAndDiagramsKeepTheirFolderAcrossEdits() {
    var query = new Workspace.Query(
        UUID.randomUUID(), "Active", "db.users.find()", Workspace.Language.SHELL);
    var diagram = diagram("accounts");
    var sub = folder("sub", query, diagram);
    var root = folder("root", B, sub);
    var ws = new Workspace(List.of(root, A));
    var edited = query.withText("db.users.find({active: true})");
    var layout = diagram.withLayout(
        1, Map.of("accounts", new Pin(42, 84)), Mode.KEYS, Map.of("accounts", Mode.COLLAPSED));
    var changed = ws.put(edited).put(layout);
    assertEquals(edited, changed.query(query.id()));
    assertEquals(layout, changed.diagram(diagram.id()));
    assertEquals(sub.id(), changed.parentId(query.id()));
    assertEquals(sub.id(), changed.parentId(diagram.id()));
    assertEquals(List.of(query), root.queries());
    assertEquals(List.of(diagram), root.diagrams());
    assertNull(ws.query(A.id()));
    assertNull(ws.diagram(A.id()));
  }

  @Test
  void savedItemsCanBeRenamedAndMovedBesideEachOther() {
    var query =
        new Workspace.Query(UUID.randomUUID(), "Orders", "SELECT 1", Workspace.Language.SQL);
    var diagram = diagram("orders");
    var ws = TREE.put(query).put(diagram);
    assertFalse(ws.canMove(A.id(), query.id(), Place.INTO));
    assertFalse(ws.canMove(A.id(), diagram.id(), Place.INTO));
    var moved =
        ws.move(query.id(), B.id(), Place.AFTER).move(diagram.id(), query.id(), Place.BEFORE);
    assertEquals(List.of(B, diagram, query), moved.folder(INNER.id()).entries());
    var renamed = moved.rename(query.id(), "All orders").rename(diagram.id(), "Sales");
    assertEquals("All orders", renamed.query(query.id()).name());
    assertEquals("Sales", renamed.diagram(diagram.id()).name());
    var remaining = renamed.remove(INNER.id());
    assertTrue(remaining.queries().isEmpty());
    assertTrue(remaining.diagrams().isEmpty());
  }

  @Test
  void aQueryUsesTheLanguageOfItsProvider() {
    assertEquals(Workspace.Language.SQL, Workspace.Language.of(Provider.POSTGRESQL));
    assertEquals(Workspace.Language.SHELL, Workspace.Language.of(Provider.MONGODB));
  }

  private static Workspace.Diagram diagram(String table) {
    return new Workspace.Diagram(
        UUID.randomUUID(),
        "Shop",
        A.id(),
        "shop",
        "public",
        table,
        2,
        Map.of("public.orders", new Pin(10.5, 20.0)),
        Mode.ALL,
        Map.of("public.customers", Mode.KEYS, "public.orders", Mode.ALL));
  }

  @Test
  void aSchemaDiagramKeepsOnlyTheOverridesOfItsDefaultMode() {
    var schema = diagram("");
    assertEquals("", schema.table());
    assertEquals(Map.of("public.customers", Mode.KEYS), schema.modes());
    var changed = schema.withLayout(2, Map.of(), Mode.COLLAPSED, Map.of());
    assertEquals(Mode.COLLAPSED, changed.mode());
    assertTrue(changed.pins().isEmpty());
  }

  @Test
  void diagramsRejectInvalidDepthAndNonFinitePins() {
    assertThrows(IllegalArgumentException.class, () -> new Pin(Double.NaN, 0));
    assertThrows(IllegalArgumentException.class, () -> new Pin(0, Double.POSITIVE_INFINITY));
    var diagram = diagram("orders");
    assertThrows(
        IllegalArgumentException.class, () -> diagram.withLayout(4, Map.of(), Mode.ALL, Map.of()));
  }
}
