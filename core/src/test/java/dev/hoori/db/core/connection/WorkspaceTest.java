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
    assertNull(TREE.path(UUID.randomUUID()));
    assertEquals(INNER, TREE.folder(INNER.id()));
    assertNull(TREE.folder(A.id()), "a connection");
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
  void queriesLiveBesideConnectionsInFolders() {
    var q1 = new Workspace.Query(
        UUID.randomUUID(), "Orders", "SELECT * FROM orders", Workspace.Language.SQL);
    var q2 = new Workspace.Query(
        UUID.randomUUID(), "Active", "db.users.find({active: true})", Workspace.Language.SHELL);
    var sub = folder("sub", q2);
    var root = folder("root", B, q1, sub);
    var ws = new Workspace(List.of(root, A));

    assertEquals(List.of(q1, q2), ws.queries());
    assertEquals(List.of(q1, q2), root.queries());
    assertEquals(List.of(q2), sub.queries());
    assertEquals(q1, ws.query(q1.id()));
    assertNull(ws.query(A.id()));
    assertEquals(List.of(root, sub), ws.path(q2.id()));

    // Put replaces in place at any depth, and adds at the top when new.
    var edited = q2.withText("db.users.find()");
    assertEquals(edited, ws.put(edited).query(q2.id()));
    assertEquals(
        List.of(root.id(), sub.id()),
        ws.put(edited).path(q2.id()).stream().map(Workspace.Folder::id).toList());
    var q3 = new Workspace.Query(UUID.randomUUID(), "Count", "SELECT 1", Workspace.Language.SQL);
    assertEquals(List.of(), ws.put(q3).path(q3.id()));

    // Rename, duplicate (after), move, remove, dissolve.
    assertEquals("All orders", ws.rename(q1.id(), "All orders").query(q1.id()).name());
    assertEquals(List.of(q1, q3, q2), ws.after(q1.id(), q3).queries());
    assertFalse(ws.canMove(A.id(), q1.id(), Place.INTO), "cannot move into a query");
    assertTrue(ws.canMove(q2.id(), q1.id(), Place.BEFORE));
    assertTrue(ws.canMove(q1.id(), null, Place.INTO));
    var moved = ws.move(q2.id(), null, Place.INTO);
    assertEquals(List.of(), moved.path(q2.id()));
    assertNull(ws.remove(q1.id()).query(q1.id()));
    assertEquals(
        List.of(root.id()),
        ws.dissolve(sub.id()).path(q2.id()).stream().map(Workspace.Folder::id).toList());

    // Unique id across queries, connections, and folders.
    var dup = new Workspace.Query(A.id(), "Dup", "", Workspace.Language.SQL);
    var both = List.<Workspace.Entry>of(A, dup);
    assertThrows(IllegalArgumentException.class, () -> new Workspace(both));
    assertEquals(Workspace.Language.SQL, Workspace.Language.of(Provider.POSTGRESQL));
    assertEquals(Workspace.Language.SHELL, Workspace.Language.of(Provider.MONGODB));
  }

  @Test
  void diagramsLiveBesideConnectionsAndQueriesInFolders() {
    var d1 = new Workspace.Diagram(
        UUID.randomUUID(),
        "Orders ER",
        A.id(),
        "shop",
        "public",
        "orders",
        2,
        Map.of("public.orders", new Pin(10.5, 20.0)),
        Mode.ALL,
        Map.of("public.customers", Mode.KEYS, "public.orders", Mode.ALL));
    // A per-table mode matching the global mode is dropped automatically.
    assertEquals(Map.of("public.customers", Mode.KEYS), d1.modes());

    var d2 = new Workspace.Diagram(
        UUID.randomUUID(),
        "Legacy ER",
        B.id(),
        "legacy",
        "",
        "accounts",
        3,
        Map.of(),
        Mode.COLLAPSED,
        Map.of("accounts", Mode.ALL));
    var sub = folder("sub", d2);
    var root = folder("root", B, d1, sub);
    var ws = new Workspace(List.of(root, A));

    assertEquals(List.of(d1, d2), ws.diagrams());
    assertEquals(List.of(d1, d2), root.diagrams());
    assertEquals(List.of(d2), sub.diagrams());
    assertEquals(d1, ws.diagram(d1.id()));
    assertNull(ws.diagram(A.id()));
    assertEquals(List.of(root, sub), ws.path(d2.id()));

    // Put replaces in place at any depth, and adds at the top when new.
    var updated = d2.withLayout(
        1, Map.of("accounts", new Pin(42, 84)), Mode.KEYS, Map.of("accounts", Mode.COLLAPSED));
    assertEquals(updated, ws.put(updated).diagram(d2.id()));
    assertEquals(
        List.of(root.id(), sub.id()),
        ws.put(updated).path(d2.id()).stream().map(Workspace.Folder::id).toList());
    var d3 = new Workspace.Diagram(
        UUID.randomUUID(),
        "Top ER",
        A.id(),
        "shop",
        "public",
        "users",
        1,
        Map.of(),
        Mode.ALL,
        Map.of());
    assertEquals(List.of(), ws.put(d3).path(d3.id()));

    // A schema or schemaless-database diagram carries an empty table name.
    var schemaDiagram = new Workspace.Diagram(
        UUID.randomUUID(),
        "Public schema",
        A.id(),
        "shop",
        "public",
        "",
        2,
        Map.of("public.orders", new Pin(5, 10)),
        Mode.KEYS,
        Map.of());
    assertEquals("", schemaDiagram.table());
    assertEquals("Renamed", schemaDiagram.withName("Renamed").name());
    assertEquals(
        Mode.COLLAPSED,
        schemaDiagram.withLayout(2, Map.of(), Mode.COLLAPSED, Map.of()).mode());

    // Rename, duplicate (after), move, remove, dissolve.
    assertEquals("Shop ER", ws.rename(d1.id(), "Shop ER").diagram(d1.id()).name());
    assertEquals(List.of(d1, d3, d2), ws.after(d1.id(), d3).diagrams());
    assertFalse(ws.canMove(A.id(), d1.id(), Place.INTO), "cannot move into a diagram");
    assertTrue(ws.canMove(d2.id(), d1.id(), Place.BEFORE));
    assertTrue(ws.canMove(d1.id(), null, Place.INTO));
    assertEquals(List.of(), ws.move(d2.id(), null, Place.INTO).path(d2.id()));
    assertNull(ws.remove(d1.id()).diagram(d1.id()));
    assertEquals(
        List.of(root.id()),
        ws.dissolve(sub.id()).path(d2.id()).stream().map(Workspace.Folder::id).toList());

    // Invalid depth or non-finite pin is refused; unique id across all entry kinds.
    assertThrows(IllegalArgumentException.class, () -> new Pin(Double.NaN, 0));
    assertThrows(IllegalArgumentException.class, () -> new Pin(0, Double.POSITIVE_INFINITY));
    var bad = UUID.randomUUID();
    var connection = A.id();
    assertThrows(
        IllegalArgumentException.class,
        () -> new Workspace.Diagram(
            bad, "Bad", connection, "shop", "", "t", 4, Map.of(), Mode.ALL, Map.of()));
    var dup = new Workspace.Diagram(
        A.id(), "Dup", A.id(), "shop", "", "t", 2, Map.of(), Mode.ALL, Map.of());
    var both = List.<Workspace.Entry>of(A, dup);
    assertThrows(IllegalArgumentException.class, () -> new Workspace(both));
  }
}
