package dev.hoori.db.core.document;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.document.ShellHelp.OperatorScope;
import org.junit.jupiter.api.Test;

/** Context-scoped MongoDB shell operators and method metadata. */
class ShellHelpTest {

  @Test
  void detectsOperatorScopeAcrossQueryUpdateAndAggregationContexts() {
    assertEquals(OperatorScope.QUERY, ShellHelp.operatorScope("db.orders.find({ total: { "));
    assertEquals(OperatorScope.QUERY, ShellHelp.operatorScope("db.orders.deleteMany({ "));
    assertEquals(OperatorScope.QUERY, ShellHelp.operatorScope("db.orders.updateOne({ "));
    assertEquals(OperatorScope.UPDATE, ShellHelp.operatorScope("db.orders.updateOne({}, { "));
    assertEquals(
        OperatorScope.UPDATE, ShellHelp.operatorScope("db.orders.updateMany({ a: 1 }, { "));
    assertEquals(OperatorScope.STAGE, ShellHelp.operatorScope("db.orders.aggregate([{ "));
    assertEquals(OperatorScope.STAGE, ShellHelp.operatorScope("db.orders.updateOne({}, [{ "));
    assertEquals(
        OperatorScope.QUERY, ShellHelp.operatorScope("db.orders.aggregate([{ $match: { total: { "));
    assertEquals(
        OperatorScope.EXPRESSION,
        ShellHelp.operatorScope("db.orders.aggregate([{ $group: { _id: '$c', s: { "));
    assertEquals(OperatorScope.ALL, ShellHelp.operatorScope("db.runCommand({ "));
  }

  @Test
  void filtersOperatorsByScopeAndDocumentsMethods() {
    var queryOps = ShellHelp.operators(OperatorScope.QUERY).stream()
        .map(ShellHelp.Entry::name)
        .toList();
    assertTrue(queryOps.contains("$gt"));
    assertFalse(queryOps.contains("$set"));
    assertFalse(queryOps.contains("$match"));

    var updateOps = ShellHelp.operators(OperatorScope.UPDATE).stream()
        .map(ShellHelp.Entry::name)
        .toList();
    assertTrue(updateOps.contains("$set"));
    assertFalse(updateOps.contains("$gt"));
    assertFalse(updateOps.contains("$group"));

    var stageOps = ShellHelp.operators(OperatorScope.STAGE).stream()
        .map(ShellHelp.Entry::name)
        .toList();
    assertTrue(stageOps.contains("$match"));
    assertTrue(stageOps.contains("$group"));
    assertFalse(stageOps.contains("$gt"));

    assertNotNull(ShellHelp.method("find"));
    assertNotNull(ShellHelp.method("aggregate"));
    assertNotNull(ShellHelp.method("sort"));
  }
}
