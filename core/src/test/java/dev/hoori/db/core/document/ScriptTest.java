package dev.hoori.db.core.document;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.hoori.db.core.document.Request.Shape;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class ScriptTest {

  @Test
  void statementsEndAtSemicolonsAndLinesThatAreComplete() {
    var text = """
        db.a.find({
          x: 1
        })
          .sort({ x: -1 })
        // a comment
        db.b.find(); db.c.find({ s: 'a;b' })

        use shop
        """;
    var pieces = Script.split(text);
    assertEquals(
        List.of(
            "db.a.find({\n  x: 1\n})\n  .sort({ x: -1 })",
            "db.b.find();",
            "db.c.find({ s: 'a;b' })",
            "use shop"),
        pieces.stream().map(Script.Piece::text).toList());
    assertEquals(text.indexOf("db.b"), pieces.get(1).start());
    assertEquals(text.indexOf("use shop") + 8, pieces.get(3).end());
  }

  @Test
  void aStatementEndsBeforeTheCommentsAfterIt() {
    var text = "db.a.find() // note; not an end\ndb.b.find({ x: /* c */ /[(]/ })\nuse shop// x";
    assertEquals(
        List.of("db.a.find()", "db.b.find({ x: /* c */ /[(]/ })", "use shop"),
        Script.split(text).stream().map(Script.Piece::text).toList());
  }

  /** Where the scans of the shell's syntax disagreed before they were one lexer. */
  @Test
  void aSlashAfterAnOperatorAndAStringNotClosedEndStatementsAsTheEditorShowsThem() {
    // A slash after an operator starts a regular expression: its quote starts no string.
    assertEquals(
        List.of("db.a.find({ x: a + /'/ })", "db.b.find()"),
        Script.split("db.a.find({ x: a + /'/ })\ndb.b.find()").stream()
            .map(Script.Piece::text)
            .toList());
    // A string not closed on its line ends before the line break, which ends the statement.
    assertEquals(
        List.of("use 'shop", "show dbs"),
        Script.split("use 'shop\nshow dbs").stream().map(Script.Piece::text).toList());
    assertWhere(4, "use 'shop");
    // A regular expression ends with its line, as in JavaScript, also after a backslash.
    assertWhere(15, "db.a.find({ x: /a\\\nb/ })");
    // A block comment over lines between the calls of a chain leaves it one statement.
    assertEquals(
        List.of("db.a.find({})\n/* a\n b */ .limit(1)"),
        Script.split("db.a.find({})\n/* a\n b */ .limit(1)").stream()
            .map(Script.Piece::text)
            .toList());
  }

  @Test
  void aUseNameEndsAtAComment() throws Exception {
    assertEquals("shop", Script.parse("use shop// note").use());
    assertEquals("shop", Script.parse("use shop/* note */").use());
    // A no-break space ends it, as JavaScript reads one as space.
    assertEquals("shop", Script.parse("use shop\u00a0").use());
    // A quote in an unquoted name stays in it, and the line still ends the statement.
    assertEquals(
        List.of("use shop'24", "show dbs"),
        Script.split("use shop'24\nshow dbs").stream().map(Script.Piece::text).toList());
    assertEquals("shop'24", Script.parse("use shop'24").use());
  }

  @Test
  void aFindWithItsCursorIsOneCommand() throws Exception {
    var request = Script.parse(
        "db.orders.find({ total: { $gt: 5 } }, { total: 1 }).sort({ total: -1 }).skip(10).limit(5)");
    assertEquals(Shape.CURSOR, request.shape());
    assertNull(request.database());
    assertEquals(
        Document.of(
            "find",
            "orders",
            "filter",
            Document.of("total", Document.of("$gt", 5)),
            "projection",
            Document.of("total", 1),
            "sort",
            Document.of("total", -1),
            "skip",
            10,
            "limit",
            5),
        request.command());
    assertTrue(request.reads());
  }

  @Test
  void collectionsAreNamedInEachWay() throws Exception {
    assertEquals(
        "system.users", Script.parse("db.system.users.find()").command().get("find"));
    assertEquals("a-b", Script.parse("db['a-b'].find()").command().get("find"));
    assertEquals("x y", Script.parse("db.getCollection('x y').find()").command().get("find"));
    var other = Script.parse("db.getSiblingDB('logs').events.find()");
    assertEquals("logs", other.database());
    assertEquals("events", other.command().get("find"));
    // getSisterDB, the older name, does the same; a method that names its own database keeps it.
    assertEquals("logs", Script.parse("db.getSisterDB('logs').getName()").database());
    assertEquals(
        "admin", Script.parse("db.getSisterDB('logs').adminCommand('ping')").database());
    assertFalse(Script.DATABASE_METHODS.contains("getSisterDB"));
  }

  @Test
  void writesAreCommandsThatDoNotRead() throws Exception {
    var insert = Script.parse("db.a.insertOne({ x: 1 })");
    assertEquals(Shape.WRITE, insert.shape());
    var documents = (List<?>) insert.command().get("documents");
    var inserted = assertInstanceOf(Document.class, documents.getFirst());
    assertEquals(List.of("_id", "x"), inserted.names());
    assertFalse(insert.reads());

    var update = Script.parse("db.a.updateMany({ x: 1 }, { $set: { y: 2 } }, { upsert: true })");
    assertEquals(
        Document.of(
            "update",
            "a",
            "updates",
            Document.array(Document.of(
                "q",
                Document.of("x", 1),
                "u",
                Document.of("$set", Document.of("y", 2)),
                "multi",
                true,
                "upsert",
                true))),
        update.command());
    assertFalse(update.reads());

    var delete = Script.parse("db.a.deleteOne({})");
    assertEquals(
        Document.of(
            "delete", "a", "deletes", Document.array(Document.of("q", Document.EMPTY, "limit", 1))),
        delete.command());
    for (var statement : List.of(
        "db.a.drop()",
        "db.a.createIndex({ x: 1 })",
        "db.a.findOneAndDelete({})",
        "db.a.findOneAndUpdate({}, { $inc: { n: 1 } })",
        "db.dropDatabase()",
        "db.createCollection('x')",
        "db.runCommand({ insert: 'a', documents: [] })",
        "db.adminCommand({ shutdown: 1 })",
        "db.a.aggregate([{ $match: {} }, { $out: 'b' }])",
        "db.a.aggregate([{ $facet: { x: [{ $merge: 'b' }] } }])",
        "db.a.aggregate([{ $lookup: { from: 'b', pipeline: [{ $out: 'c' }], as: 'd' } }])",
        "db.a.explain().updateOne({}, { $set: { x: 1 } })",
        "db.runCommand({ explain: { delete: 'a', deletes: [] } })")) {
      assertFalse(Script.parse(statement).reads(), statement);
    }
  }

  @Test
  void aCommandWithANameTwiceIsNoRead() {
    // What is checked must be what is sent: the server could take either pipeline.
    var twice = new Document(List.of(
        new Document.Entry("aggregate", "a"),
        new Document.Entry("pipeline", Document.array(Document.of("$match", Document.EMPTY))),
        new Document.Entry("pipeline", Document.array(Document.of("$out", "b"))),
        new Document.Entry("cursor", Document.EMPTY)));
    assertFalse(Commands.reads(twice));
    var deep = Document.of(
        "find",
        "a",
        "filter",
        new Document(List.of(new Document.Entry("x", 1), new Document.Entry("x", 2))));
    assertFalse(Commands.reads(deep));
    assertTrue(Commands.reads(Document.of("find", "a", "filter", Document.of("x", 1))));
  }

  @Test
  void aLiteralIsNoStage() throws Exception {
    assertTrue(Script.parse("db.a.aggregate([{ $project: { x: { $literal: { $out: 'b' } } } }])")
        .reads());
    assertFalse(Script.parse("db.a.aggregate([{ $project: { $out: 'b' } }])").reads());
  }

  @Test
  void aWriteKeepsItsOptionsAndRefusesThoseItDoesNotSend() throws Exception {
    var delete = Script.parse("db.a.deleteMany({ x: 1 }, { hint: 'x_1', comment: 'c' })");
    assertEquals(
        Document.of(
            "delete",
            "a",
            "comment",
            "c",
            "deletes",
            Document.array(Document.of("q", Document.of("x", 1), "limit", 0, "hint", "x_1"))),
        delete.command());
    var update = Script.parse("db.a.updateOne({}, { $set: { x: 1 } }, { let: { v: 1 } })");
    assertEquals(Document.of("v", 1), update.command().get("let"));
    assertWhere(26, "db.a.deleteMany({ x: 1 }, { justOne: true })");
    assertWhere(39, "db.a.updateOne({}, { $set: { x: 1 } }, { bogus: 1 })");
  }

  @Test
  void optionsGoWhereTheServerTakesThemAndReplaceNothing() throws Exception {
    var insert = Script.parse("db.a.insertOne({ _id: 1 }, { writeConcern: { w: 'majority' } })");
    assertEquals(Document.of("w", "majority"), insert.command().get("writeConcern"));
    var one = Script.parse("db.a.findOne({}, {}, { sort: { total: -1 } })").command();
    assertEquals(Document.of("total", -1), one.get("sort"));
    assertEquals(1, one.get("limit"));
    var count = Script.parse("db.a.countDocuments({}, { hint: '_id_', maxTimeMS: 100 })");
    assertEquals("_id_", count.command().get("hint"));
    assertEquals(100, count.command().get("maxTimeMS"));
    var indexes =
        Script.parse("db.a.createIndexes([{ email: 1 }], { unique: true })").command();
    var index = (Document) ((List<?>) indexes.get("indexes")).getFirst();
    assertEquals(true, index.get("unique"));
    var view = Script.parse("db.createView('v', 'a', [], { collation: { locale: 'en' } })");
    assertEquals(Document.of("locale", "en"), view.command().get("collation"));
    var aggregate = Script.parse("db.aggregate([{ $currentOp: {} }], { maxTimeMS: 5 })");
    assertEquals(5, aggregate.command().get("maxTimeMS"));
    // What the call says it is stays what it is.
    assertWhere(46, "db.a.findOneAndUpdate({}, { $set: { x: 1 } }, { query: { y: 1 } })");
    assertWhere(19, "db.a.aggregate([], { pipeline: [{ $out: 'b' }] })");
  }

  @Test
  void roundThreeOfTheShellsEdges() throws Exception {
    assertEquals(
        List.of("db.a.find({})\n/* cap */ .limit(1)"),
        Script.split("db.a.find({})\n/* cap */ .limit(1)").stream()
            .map(Script.Piece::text)
            .toList());
    assertWhere(5, "db.a.insertMany({ x: 1 })");
    assertEquals(
        1, ((List<?>) Script.parse("db.a.insert({ x: 1 })").command().get("documents")).size());
    assertWhere(5, "db.a.dropIndex(['a_1', 'b_1'])");
    assertEquals("a_1", Script.parse("db.a.dropIndex('a_1')").command().get("index"));
    assertEquals(
        2147483648L, Script.parse("db.a.find().limit(-2147483648)").command().get("limit"));
  }

  @Test
  void roundFourOfTheShellsEdges() throws Exception {
    assertEquals(
        Shape.REPLY, Script.parse("db.a.aggregate([], { explain: true })").shape());
    assertEquals(Shape.CURSOR, Script.parse("db.a.aggregate([])").shape());
    var batched = Script.parse("db.aggregate([{ $currentOp: {} }], { cursor: { batchSize: 1 } })");
    assertEquals(Document.of("batchSize", 1), batched.command().get("cursor"));
    assertEquals(
        5,
        Script.parse("db.a.estimatedDocumentCount({ maxTimeMS: 5 })").command().get("maxTimeMS"));
    var counted = Script.parse(
            "db.a.find({ n: 'ada' }).collation({ locale: 'en', strength: 2 }).hint('n_1').itcount()")
        .command();
    assertEquals(Document.of("locale", "en", "strength", 2), counted.get("collation"));
    assertEquals("n_1", counted.get("hint"));
  }

  @Test
  void anUnclosedCommentStaysInItsStatement() {
    var text = "db.a.insertOne({ x: 1 }) /* not closed";
    var pieces = Script.split(text);
    assertEquals(text, pieces.getFirst().text());
    assertThrows(SyntaxException.class, () -> Script.parse(pieces.getFirst().text()));
  }

  @Test
  void theShellsMethodsDoWhatTheShellDoes() throws Exception {
    assertWhere(26, "db.a.findOneAndUpdate({}, { x: 1 })");
    assertWhere(27, "db.a.findOneAndReplace({}, { $set: { x: 1 } })");
    assertWhere(5, "db.a.dropIndex()");
    assertWhere(5, "db.a.dropIndex('*')");
    assertEquals("*", Script.parse("db.a.dropIndexes()").command().get("index"));

    var batch = Script.parse("db.a.find().limit(-2)").command();
    assertEquals(2, batch.get("limit"));
    assertEquals(true, batch.get("singleBatch"));

    var counted = Script.parse("db.a.find({ x: 1 }).skip(1).limit(5).itcount()");
    assertEquals(Shape.ESTIMATE, counted.shape());
    assertEquals(
        Document.of("count", "a", "query", Document.of("x", 1), "skip", 1, "limit", 5),
        counted.command());

    var name = Script.parse("db.getName()");
    assertEquals(Shape.NAME, name.shape());
    assertNull(name.command());
    assertTrue(name.reads());
    assertEquals("logs", Script.parse("db.getSiblingDB('logs').getName()").database());
  }

  @Test
  void cursorOptionsKeepTheirValuesAndCompatibilityCallsLeaveTheRequestAlone() throws Exception {
    var query = Script.parse("db.a.find().project({ name: 1 }).allowDiskUse()");
    assertEquals(Document.of("name", 1), query.command().get("projection"));
    assertEquals(true, query.command().get("allowDiskUse"));
    var pipeline = Script.parse("db.a.aggregate([]).allowDiskUse(false)");
    assertEquals(false, pipeline.command().get("allowDiskUse"));
    assertEquals(
        pipeline,
        Script.parse(
            "db.a.aggregate([]).allowDiskUse(false).pretty().toArray().batchSize(10).readPref('primary').noCursorTimeout()"));
  }

  @Test
  void readsAreLetThrough() throws Exception {
    for (var statement : List.of(
        "db.a.find()",
        "db.a.findOne({ _id: 1 })",
        "db.a.aggregate([{ $group: { _id: '$x' } }])",
        "db.a.aggregate([{ $lookup: { from: 'b', pipeline: [{ $match: {} }], as: 'd' } }])",
        "db.a.countDocuments({ x: 1 })",
        "db.a.estimatedDocumentCount()",
        "db.a.distinct('x', { y: 1 })",
        "db.a.getIndexes()",
        "db.a.find().explain('executionStats')",
        "db.a.explain().find({})",
        "db.a.stats()",
        "db.stats()",
        "db.getCollectionNames()",
        "db.runCommand({ ping: 1 })",
        "db.runCommand('buildInfo')",
        "show dbs",
        "show collections",
        "use other")) {
      assertTrue(Script.parse(statement).reads(), statement);
    }
  }

  @Test
  void aCountIsAPipeline() throws Exception {
    var count = Script.parse("db.a.countDocuments({ x: 1 })");
    assertEquals(Shape.COUNT, count.shape());
    assertEquals("aggregate", count.command().first());
    var size = Script.parse("db.a.find({ x: 1 }).count()");
    assertEquals(Shape.ESTIMATE, size.shape());
    assertEquals(Document.of("count", "a", "query", Document.of("x", 1)), size.command());
  }

  @Test
  void explainAsksForTheStatisticsOfAReadAlone() throws Exception {
    var find = Script.Parsed.of("db.getSiblingDB('x').orders.find({ a: 1 })").explained();
    assertTrue(find.explains());
    assertEquals(Shape.REPLY, find.request().shape());
    assertEquals("x", find.request().database());
    assertEquals(
        Document.of(
            "explain",
            Script.parse("db.orders.find({ a: 1 })").command(),
            "verbosity",
            "executionStats"),
        find.request().command());
    for (var read : List.of(
        "db.a.aggregate([{ $match: { x: 1 } }])",
        "db.a.countDocuments({ x: 1 })",
        "db.a.find({ x: 1 }).count()",
        "db.a.distinct('x')",
        "db.a.findOne()")) {
      var explained = Script.Parsed.of(read).explained();
      assertEquals(
          Script.parse(read).command(), explained.request().command().get("explain"), read);
      assertTrue(Commands.reads(explained.request().command()), read);
    }
    // An explain already asked for takes the statistics in place of its own verbosity.
    var again = Script.Parsed.of("db.a.find({ x: 1 }).explain()").explained();
    assertEquals(
        Document.of(
            "explain",
            Script.parse("db.a.find({ x: 1 })").command(),
            "verbosity",
            "executionStats"),
        again.request().command());
    assertFalse(Script.Parsed.of("db.a.find()").explains());
    assertTrue(Script.Parsed.of("db.a.find().explain()").explains());
    // So does aggregate's own option, which the statistics take the place of.
    var option = Script.Parsed.of("db.a.aggregate([{ $match: { x: 1 } }], { explain: true })");
    assertTrue(option.explains());
    assertEquals(
        Script.parse("db.a.aggregate([{ $match: { x: 1 } }])").command(),
        option.explained().request().command().get("explain"));
  }

  @Test
  void explainTakesTheTimeLimitOfWhatItExplains() throws Exception {
    for (var read : List.of(
        "db.a.find().maxTimeMS(5)",
        "db.a.aggregate([], { maxTimeMS: 5 })",
        "db.a.countDocuments({}, { maxTimeMS: 5 })")) {
      var explained = Script.Parsed.of(read).explained().request().command();
      assertEquals(5, explained.get("maxTimeMS"), read);
      assertEquals(5, ((Document) explained.get("explain")).get("maxTimeMS"), read);
    }
    assertEquals(5, Script.parse("db.a.find().maxTimeMS(5).explain()").command().get("maxTimeMS"));
    assertFalse(Script.Parsed.of("db.a.find()").explained().request().command().has("maxTimeMS"));
    // An explain's own limit stays, whatever that of what it explains.
    var own = Script.Parsed.of(
            "db.runCommand({ explain: { find: 'a', maxTimeMS: 60000 }, maxTimeMS: 100 })")
        .explained()
        .request()
        .command();
    assertEquals(100, own.get("maxTimeMS"));
  }

  @Test
  void explainRefusesWhatIsNoReadAndLeavesAnErrorAsItIs() {
    for (var other : List.of(
        "db.a.insertOne({ x: 1 })",
        "db.a.deleteMany({})",
        "use shop",
        "db.getName()",
        "db.runCommand({ ping: 1 })")) {
      var explained = Script.Parsed.of(other).explained();
      assertNull(explained.request(), other);
      assertEquals(
          "Explain takes a find, an aggregate, a count or a distinct",
          explained.error().getMessage(),
          other);
    }
    var writing = Script.Parsed.of("db.a.aggregate([{ $out: 'b' }])").explained();
    assertNull(writing.request());
    assertTrue(writing.error().getMessage().contains("$out"));
    var broken = Script.Parsed.of("db.a.find({ x: })");
    assertEquals(broken, broken.explained());
  }

  @Test
  void useAndShow() throws Exception {
    assertEquals("shop", Script.parse("use shop").use());
    assertEquals("shop", Script.parse("use 'shop';").use());
    assertEquals(Shape.DATABASES, Script.parse("show dbs").shape());
    assertEquals("admin", Script.parse("show dbs").database());
  }

  @Test
  void whatIsNotAStatementSaysWhere() {
    assertWhere(0, "select * from a");
    assertWhere(5, "db.a.frob()");
    assertWhere(19, "db.a.aggregate([]).sort({})");
    assertWhere(10, "db.a.find(1)");
    assertWhere(12, "db.a.find() db.b.find()");
    assertWhere(19, "db.a.updateOne({}, { x: 1 })");
  }

  @Test
  void excessiveNestingIsARecoverableSyntaxError() {
    int deep = 201;
    var arrays = "[".repeat(deep) + "0" + "]".repeat(deep);
    var parsed = Script.Parsed.of("db.c.find({ a: " + arrays + " })");
    assertNull(parsed.request());
    assertEquals(
        "A value cannot be nested more than 200 levels deep",
        assertInstanceOf(SyntaxException.class, parsed.error()).getMessage());
    assertTrue(parsed.error().tooLarge());
  }

  @Test
  void chainedCallsAreBoundedLikeValues() throws Exception {
    int maximum = 200;
    var explained = Script.parse("db.c" + ".explain()".repeat(maximum) + ".find()");
    assertEquals(Shape.REPLY, explained.shape());
    assertEquals("explain", explained.command().first());

    var sibling = Script.parse("db" + ".getSiblingDB('a')".repeat(maximum) + ".c.find()");
    assertEquals("a", sibling.database());
    assertEquals("c", sibling.command().get("find"));

    assertTooDeepCall(
        "db.c".length() + maximum * ".explain()".length() + 1,
        "db.c" + ".explain()".repeat(maximum + 1) + ".find()");
    assertTooDeepCall(
        "db.c".length() + maximum * ".explain()".length() + 1,
        "db.c" + ".explain()".repeat(5_000) + ".find()");
    assertTooDeepCall(
        "db".length() + maximum * ".getSiblingDB('a')".length() + 1,
        "db" + ".getSiblingDB('a')".repeat(maximum + 1) + ".c.find()");
    assertTooDeepCall(
        "db".length() + maximum * ".getSisterDB('a')".length() + 1,
        "db" + ".getSisterDB('a')".repeat(maximum + 1) + ".c.find()");
    assertTooDeepCall(
        "db".length() + maximum * ".getSiblingDB('a')".length() + 1,
        "db" + ".getSiblingDB('a')".repeat(5_000) + ".c.find()");
  }

  @Test
  void anAggregationIsCutAfterTheStageAtTheCaret() {
    var text = """
        db.a.aggregate([
          { $match: { x: '])' } }, // first
          { $group: { _id: '$x', n: { $sum: 1 } } },
          { $lookup: { from: 'b', pipeline: [{ $match: {} }, { $limit: 1 }], as: 'c' } }, /* ]) */
          { $out: 'd' },
        ]).maxTimeMS(5)""";
    var parsed = Script.Parsed.of(text);
    assertFalse(parsed.request().reads());
    // In $group: the stages after it go, and with them $out, so that it only reads.
    var group = parsed.upTo(text.indexOf("$sum")).orElseThrow();
    assertEquals("""
        db.a.aggregate([
          { $match: { x: '])' } }, // first
          { $group: { _id: '$x', n: { $sum: 1 } } }]).maxTimeMS(5)""", group.statement());
    assertEquals(2, stages(Optional.of(group)));
    assertEquals(5, group.request().command().get("maxTimeMS"));
    assertTrue(group.request().reads());
    assertTrue(group.readsCursor());
    // A stage reaches from after the comma before it, as at the start of its line, to that after.
    assertEquals(2, stages(parsed.upTo(text.indexOf("  { $group"))));
    assertEquals(1, stages(parsed.upTo(text.indexOf(", // first"))));
    // In a pipeline of a stage: that stage.
    assertEquals(3, stages(parsed.upTo(text.indexOf("$limit"))));
    // The last stage, up to the bracket that closes the pipeline: all of it, as it is.
    assertSame(parsed, parsed.upTo(text.indexOf("$out")).orElseThrow());
    assertSame(parsed, parsed.upTo(text.indexOf("]).max")).orElseThrow());
    // Outside the pipeline: none.
    assertTrue(parsed.upTo(text.indexOf("maxTimeMS")).isEmpty());
    assertTrue(parsed.upTo(text.indexOf("aggregate")).isEmpty());
    assertTrue(parsed.upTo(text.indexOf("[") + 1).isPresent());
    assertTrue(parsed.upTo(text.indexOf("[")).isEmpty());
  }

  @Test
  void stagesAsArgumentsAndAnAggregationOfTheDatabaseAreCutToo() {
    var arguments = "db.a.aggregate({ $match: {} }, { $skip: 1 }, { $limit: 2 })";
    var stage = Script.Parsed.of(arguments).upTo(arguments.indexOf("$skip")).orElseThrow();
    assertEquals("db.a.aggregate({ $match: {} }, { $skip: 1 })", stage.statement());
    // Its second argument is a stage, not options of the command.
    assertEquals(
        List.of("aggregate", "pipeline", "cursor"), stage.request().command().names());
    assertEquals(2, stages(Optional.of(stage)));
    var database = "db.aggregate([{ $currentOp: {} }, { $match: {} }], { maxTimeMS: 5 })";
    var cut = Script.Parsed.of(database).upTo(database.indexOf("$currentOp")).orElseThrow();
    assertEquals("db.aggregate([{ $currentOp: {} }], { maxTimeMS: 5 })", cut.statement());
    assertEquals(5, cut.request().command().get("maxTimeMS"));
    // Outside the pipeline, in its options: none.
    assertTrue(Script.Parsed.of(database).upTo(database.indexOf("maxTimeMS")).isEmpty());
    // A collection named aggregate.
    var named = "db.aggregate.aggregate([{ $match: {} }, { $skip: 1 }])";
    assertEquals(
        "db.aggregate.aggregate([{ $match: {} }])",
        Script.Parsed.of(named).upTo(named.indexOf("$match")).orElseThrow().statement());
  }

  @Test
  void onlyAnAggregationWhoseCursorIsReadIsCut() {
    for (var statement : List.of(
        "db.a.find({ x: 1 })",
        "db.a.countDocuments({ x: 1 })",
        "db.a.aggregate([{ $match: {} }, { $skip: 1 }], { explain: true })",
        "db.a.explain().aggregate([{ $match: {} }, { $skip: 1 }])",
        "db.a.aggregate([{ $match: {} }, { $skip: 1 }]).explain()",
        "db.a.aggregate([{ $match: {} }, { $skip: 1 }",
        "db.a.aggregate([])")) {
      assertTrue(Script.Parsed.of(statement).upTo(statement.indexOf("{")).isEmpty(), statement);
    }
  }

  // The number of stages of the pipeline cut.
  private static int stages(Optional<Script.Parsed> cut) {
    return ((List<?>) cut.orElseThrow().request().command().get("pipeline")).size();
  }

  private static void assertTooDeepCall(int offset, String statement) {
    var e = assertThrows(SyntaxException.class, () -> Script.parse(statement));
    assertEquals("A statement cannot be nested more than 200 levels deep", e.getMessage());
    assertEquals(offset, e.offset());
    assertTrue(e.tooLarge());
  }

  /**
   * A statement that only reads, as a read-only connection lets it through, whatever its reply's
   * shape; one that may write does not, also where its reply is one document.
   */
  @Test
  void aStatementReadsWhereItsCommandOnlyReadsWhateverItsReply() {
    for (var read : List.of(
        "db.big.countDocuments({ x: { $gt: 0 } })",
        "db.big.estimatedDocumentCount()",
        "db.big.distinct('x')",
        "db.big.findOne({ x: 1 })",
        "db.big.find({ x: 1 }).explain('executionStats')",
        "db.runCommand({ count: 'big' })")) {
      var parsed = Script.Parsed.of(read);
      assertTrue(parsed.reads(), read);
      assertFalse(parsed.readsCursor(), read);
    }
    // The Explain button's statement of a count reads too.
    var explained = Script.Parsed.of("db.big.countDocuments({ x: { $gt: 0 } })").explained();
    assertTrue(explained.reads(), explained.statement());
    assertTrue(Script.Parsed.of("db.big.find({ x: 1 })").readsCursor());
    for (var write : List.of(
        "db.big.updateOne({ x: 1 }, { $set: { y: 2 } })",
        "db.big.deleteMany({})",
        "db.big.findOneAndUpdate({ x: 1 }, { $set: { y: 2 } })",
        "db.runCommand({ insert: 'big', documents: [{ x: 1 }] })",
        "db.big.aggregate([{ $match: {} }, { $out: 'copy' }])",
        "db.big.aggregate([{ $merge: { into: 'copy' } }])",
        "db.runCommand({ getMore: NumberLong(1), collection: 'big' })",
        "use other",
        "db.big.find({ x: { $gt: ")) {
      var parsed = Script.Parsed.of(write);
      assertFalse(parsed.reads(), write);
      assertFalse(parsed.readsCursor(), write);
    }
  }

  private static void assertWhere(int offset, String statement) {
    var e = assertThrows(SyntaxException.class, () -> Script.parse(statement));
    assertEquals(offset, e.offset(), e.getMessage());
  }
}
