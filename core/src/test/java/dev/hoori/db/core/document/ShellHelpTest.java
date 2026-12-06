package dev.hoori.db.core.document;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.document.ShellHelp.OperatorScope;
import java.util.List;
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
    assertEquals(
        OperatorScope.STAGE,
        ShellHelp.operatorScope("db.orders.aggregate([{ $lookup: { from: 'c', pipeline: [{ "));
    assertEquals(
        OperatorScope.STAGE,
        ShellHelp.operatorScope("db.orders.aggregate([{ $facet: { recent: [{ "));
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
    assertTrue(updateOps.containsAll(List.of("$set", "$unset", "$min", "$max", "$push")));
    assertFalse(updateOps.contains("$gt"));
    assertFalse(updateOps.contains("$group"));

    var stageOps = ShellHelp.operators(OperatorScope.STAGE).stream()
        .map(ShellHelp.Entry::name)
        .toList();
    assertTrue(stageOps.containsAll(List.of("$match", "$group", "$set", "$unset")));
    assertFalse(stageOps.contains("$gt"));

    var exprOps = ShellHelp.operators(OperatorScope.EXPRESSION).stream()
        .map(ShellHelp.Entry::name)
        .toList();
    assertTrue(exprOps.containsAll(List.of("$sum", "$avg", "$min", "$max", "$push", "$addToSet")));

    assertNotNull(ShellHelp.method("find"));
    assertNotNull(ShellHelp.method("aggregate"));
    assertNotNull(ShellHelp.method("sort"));
    assertTrue(ShellHelp.method("getIndexes").signature().endsWith("()"));
  }
}
