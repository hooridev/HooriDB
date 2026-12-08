package dev.hoori.db.core.document;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Finding the collection that a statement of the shell names. */
class CollectionNamesTest {

  @Test
  void aNameWithDotsIsTheCollectionsUpToTheDotAfterIt() {
    var text = "db.system.users.";
    assertTrue(CollectionNames.endsWithDot(text, code(text)));
    assertEquals("system.users", CollectionNames.first(text, code(text)));
  }

  @Test
  void aNameWithDotsEndsBeforeTheMethodCalled() {
    var text = "db.system.users.find(";
    assertFalse(CollectionNames.endsWithDot(text, code(text)));
    assertEquals("system.users", CollectionNames.first(text, code(text)));
  }

  @Test
  void getCollectionNamesItsString() {
    var text = "db.getCollection('orders').";
    assertTrue(CollectionNames.endsWithDot(text, code(text)));
    assertEquals("orders", CollectionNames.first(text, code(text)));
    var escaped = "db.getCollection('\\x6frders', ).find({ ";
    assertEquals("orders", CollectionNames.first(escaped, code(escaped)));
  }

  @Test
  void anUnfinishedStringIsNoCollectionsName() {
    var text = "db.getCollection('ord";
    assertFalse(CollectionNames.endsWithDot(text, code(text)));
    // As for a name with dots, the name before the call stands for the collection.
    assertEquals("getCollection", CollectionNames.first(text, code(text)));
    var key = "db.orders.find({'na";
    assertEquals("orders", CollectionNames.first(key, code(key)));
  }

  @Test
  void noDbNamesNone() {
    var text = "orders.find(";
    assertFalse(CollectionNames.endsWithDot(text, code(text)));
    assertNull(CollectionNames.first(text, code(text)));
  }

  @Test
  void theCollectionAtAnOffsetIsTheOneItsNameIsAt() {
    var text = "db.orders.find({ a: 'db.x' }); db.getCollection('a.b').count(); db.stats()";
    assertEquals("orders", CollectionNames.at(text, code(text), text.indexOf("orders")));
    assertNull(CollectionNames.at(text, code(text), text.indexOf("find")));
    assertNull(CollectionNames.at(text, code(text), text.indexOf("db.x") + 3));
    assertEquals("a.b", CollectionNames.at(text, code(text), text.indexOf("'a.b'")));
    // A method of db is no collection, even where one has its name.
    assertNull(CollectionNames.at(text, code(text), text.indexOf("stats")));
  }

  // The tokens of code, as the console hands them: without comments.
  private static List<Lexer.Token> code(String text) {
    return Lexer.tokens(text).stream()
        .filter(t -> t.kind() != Lexer.Kind.COMMENT)
        .toList();
  }
}
