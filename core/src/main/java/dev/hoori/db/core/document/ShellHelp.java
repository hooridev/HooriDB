package dev.hoori.db.core.document;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * MongoDB shell completion metadata and context detection: context-scoped operators (query,
 * update, aggregation stage, expression), method signatures, and one-line summaries for completion
 * documentation.
 */
public final class ShellHelp {

  /** Where a MongoDB {@code $}-operator is valid. */
  public enum OperatorScope {
    /** Filter / query predicates (e.g. {@code find}, {@code $match}). */
    QUERY,
    /** Document update operators (e.g. second argument of {@code updateOne}). */
    UPDATE,
    /** Top-level pipeline stages in {@code aggregate([...])}, update pipelines, or sub-pipelines. */
    STAGE,
    /** Aggregation expressions / accumulators (e.g. inside {@code $group}, {@code $project}). */
    EXPRESSION,
    /** Context unknown or accepts any operator (e.g. {@code runCommand}). */
    ALL
  }

  /** One MongoDB operator or shell method with its signature, summary, and valid scopes. */
  public record Entry(String name, String signature, String summary, Set<OperatorScope> scopes) {}

  private record Frame(char open, String call, int argIndex, String lastKey) {}

  private static final Set<String> QUERY_METHODS = Set.of(
      Script.FIND_COMMAND,
      "findOne",
      "countDocuments",
      "count",
      "deleteOne",
      "deleteMany",
      "findOneAndDelete",
      "distinct");

  private static final Set<String> UPDATE_METHODS =
      Set.of("updateOne", "updateMany", "findOneAndUpdate");

  private static final Set<String> EXPRESSION_STAGES =
      Set.of("$group", "$project", "$addFields", "$set", "$bucket", "$replaceRoot");

  /** Operators offered after {@code $}, tagged with their valid contexts and summary. */
  private static final List<Entry> KNOWN_OPERATORS = List.of(
      // Query operators
      op("$eq", "$eq: value", "Matches values equal to a specified value.", OperatorScope.QUERY),
      op(
          "$ne",
          "$ne: value",
          "Matches values not equal to a specified value.",
          OperatorScope.QUERY),
      op(
          "$gt",
          "$gt: value",
          "Matches values greater than a specified value.",
          OperatorScope.QUERY),
      op(
          "$gte",
          "$gte: value",
          "Matches values greater than or equal to a specified value.",
          OperatorScope.QUERY),
      op("$lt", "$lt: value", "Matches values less than a specified value.", OperatorScope.QUERY),
      op(
          "$lte",
          "$lte: value",
          "Matches values less than or equal to a specified value.",
          OperatorScope.QUERY),
      op("$in", "$in: [v1, v2, …]", "Matches any of the values in an array.", OperatorScope.QUERY),
      op(
          "$nin",
          "$nin: [v1, v2, …]",
          "Matches none of the values in an array.",
          OperatorScope.QUERY),
      op("$and", "$and: [expr1, expr2, …]", "Joins clauses with logical AND.", OperatorScope.QUERY),
      op("$or", "$or: [expr1, expr2, …]", "Joins clauses with logical OR.", OperatorScope.QUERY),
      op("$nor", "$nor: [expr1, expr2, …]", "Matches when all clauses fail.", OperatorScope.QUERY),
      op(
          "$not",
          "$not: { operator }",
          "Inverts the effect of a query expression.",
          OperatorScope.QUERY),
      op(
          "$exists",
          "$exists: true | false",
          "Matches documents that have (or lack) the specified field.",
          OperatorScope.QUERY),
      op(
          "$type",
          "$type: bsonType",
          "Selects documents where a field has the specified BSON type.",
          OperatorScope.QUERY),
      op(
          "$regex",
          "$regex: pattern",
          "Matches strings against a regular expression.",
          OperatorScope.QUERY),
      op(
          "$options",
          "$options: 'imxs'",
          "Modifies behavior of a sibling $regex expression.",
          OperatorScope.QUERY),
      op(
          "$expr",
          "$expr: { expression }",
          "Allows aggregation expressions within a query predicate.",
          OperatorScope.QUERY),
      op(
          "$elemMatch",
          "$elemMatch: { query }",
          "Matches arrays containing an element satisfying all conditions.",
          OperatorScope.QUERY),
      op(
          "$size",
          "$size: n",
          "Matches arrays with the specified number of elements.",
          OperatorScope.QUERY),
      op(
          "$all",
          "$all: [v1, v2, …]",
          "Matches arrays containing all specified elements.",
          OperatorScope.QUERY),
      op(
          "$text",
          "$text: { $search: text }",
          "Performs a full-text search on a text index.",
          OperatorScope.QUERY),
      op("$search", "$search: text", "Search terms inside a $text query.", OperatorScope.QUERY),
      // Update operators (some also valid as aggregation stages or $group accumulators)
      op(
          "$set",
          "$set: { field: value }",
          "Sets field values (update operator and aggregation stage).",
          OperatorScope.UPDATE,
          OperatorScope.STAGE),
      op(
          "$unset",
          "$unset: { field: '' } | 'field'",
          "Removes fields (update operator and aggregation stage).",
          OperatorScope.UPDATE,
          OperatorScope.STAGE),
      op(
          "$inc",
          "$inc: { field: amount }",
          "Increments a numeric field by the specified amount.",
          OperatorScope.UPDATE),
      op(
          "$mul",
          "$mul: { field: factor }",
          "Multiplies a numeric field by the specified factor.",
          OperatorScope.UPDATE),
      op(
          "$min",
          "$min: value | expr",
          "Updates to the minimum value, or returns the minimum in $group.",
          OperatorScope.UPDATE,
          OperatorScope.EXPRESSION),
      op(
          "$max",
          "$max: value | expr",
          "Updates to the maximum value, or returns the maximum in $group.",
          OperatorScope.UPDATE,
          OperatorScope.EXPRESSION),
      op("$rename", "$rename: { old: 'new' }", "Renames a field.", OperatorScope.UPDATE),
      op(
          "$push",
          "$push: value | expr",
          "Appends to an array, or accumulates values into an array in $group.",
          OperatorScope.UPDATE,
          OperatorScope.EXPRESSION),
      op(
          "$pull",
          "$pull: { array: condition }",
          "Removes array elements matching a condition.",
          OperatorScope.UPDATE),
      op(
          "$addToSet",
          "$addToSet: value | expr",
          "Adds unique values to an array, or collects distinct values in $group.",
          OperatorScope.UPDATE,
          OperatorScope.EXPRESSION),
      op(
          "$pop",
          "$pop: { array: -1 | 1 }",
          "Removes the first (-1) or last (1) element of an array.",
          OperatorScope.UPDATE),
      op(
          "$currentDate",
          "$currentDate: { field: true }",
          "Sets a field to the current date or timestamp.",
          OperatorScope.UPDATE),
      op(
          "$setOnInsert",
          "$setOnInsert: { field: value }",
          "Sets a field only when an upsert inserts a new document.",
          OperatorScope.UPDATE),
      // Aggregation pipeline stages
      op(
          "$match",
          "$match: { query }",
          "Filters documents entering the next stage.",
          OperatorScope.STAGE),
      op(
          "$group",
          "$group: { _id: expr, field: { accumulator } }",
          "Groups documents by _id and computes accumulators.",
          OperatorScope.STAGE),
      op(
          "$project",
          "$project: { field: 1 | 0 | expr }",
          "Reshapes documents by including, excluding, or computing fields.",
          OperatorScope.STAGE),
      op(
          "$sort",
          "$sort: { field: 1 | -1 }",
          "Orders documents by the specified keys.",
          OperatorScope.STAGE),
      op("$limit", "$limit: n", "Passes only the first n documents.", OperatorScope.STAGE),
      op("$skip", "$skip: n", "Skips the first n documents.", OperatorScope.STAGE),
      op(
          "$unwind",
          "$unwind: '$arrayField'",
          "Deconstructs an array field into one document per element.",
          OperatorScope.STAGE),
      op(
          "$lookup",
          "$lookup: { from, localField, foreignField, as }",
          "Performs a left outer join with another collection.",
          OperatorScope.STAGE),
      op(
          "$count",
          "$count: 'fieldName'",
          "Outputs the count of documents at this stage.",
          OperatorScope.STAGE),
      op(
          "$addFields",
          "$addFields: { field: expr }",
          "Adds or overwrites fields.",
          OperatorScope.STAGE),
      op(
          "$replaceRoot",
          "$replaceRoot: { newRoot: expr }",
          "Replaces each input document with the specified document.",
          OperatorScope.STAGE),
      op(
          "$facet",
          "$facet: { out1: [pipeline], … }",
          "Runs multiple aggregation pipelines in parallel.",
          OperatorScope.STAGE),
      op(
          "$bucket",
          "$bucket: { groupBy, boundaries, default, output }",
          "Categorizes documents into groups by specified boundaries.",
          OperatorScope.STAGE),
      op(
          "$sortByCount",
          "$sortByCount: expr",
          "Groups by expression and sorts by descending count.",
          OperatorScope.STAGE),
      op("$sample", "$sample: { size: n }", "Randomly selects n documents.", OperatorScope.STAGE),
      // Aggregation accumulators / expressions
      op(
          "$sum",
          "$sum: expr | 1",
          "Sums numeric values across grouped documents.",
          OperatorScope.EXPRESSION),
      op("$avg", "$avg: expr", "Computes the average of numeric values.", OperatorScope.EXPRESSION),
      op(
          "$first",
          "$first: expr",
          "Returns the value from the first document in a group.",
          OperatorScope.EXPRESSION),
      op(
          "$last",
          "$last: expr",
          "Returns the value from the last document in a group.",
          OperatorScope.EXPRESSION));

  private static final Map<String, Entry> METHODS = List.of(
          method(
              Script.FIND_COMMAND,
              "find([filter [, projection]])",
              "Selects documents matching the filter."),
          method("findOne", "findOne([filter [, projection]])", "Returns one matching document."),
          method(
              Script.AGGREGATE_COMMAND,
              "aggregate(pipeline [, options])",
              "Runs an aggregation pipeline."),
          method(
              "countDocuments",
              "countDocuments([filter [, options]])",
              "Counts documents matching the filter."),
          method(
              "estimatedDocumentCount",
              "estimatedDocumentCount([options])",
              "Returns an approximate total document count from metadata."),
          method("distinct", "distinct(field [, filter])", "Finds distinct values for a field."),
          method("insertOne", "insertOne(document)", "Inserts a single document."),
          method("insertMany", "insertMany([doc1, doc2, …])", "Inserts multiple documents."),
          method(
              "updateOne",
              "updateOne(filter, update [, options])",
              "Updates the first document matching the filter."),
          method(
              "updateMany",
              "updateMany(filter, update [, options])",
              "Updates all documents matching the filter."),
          method(
              "replaceOne",
              "replaceOne(filter, replacement [, options])",
              "Replaces a single document matching the filter."),
          method("deleteOne", "deleteOne(filter)", "Deletes at most one matching document."),
          method("deleteMany", "deleteMany(filter)", "Deletes all documents matching the filter."),
          method(
              "findOneAndUpdate",
              "findOneAndUpdate(filter, update [, options])",
              "Finds and updates a single document atomically."),
          method(
              "findOneAndDelete",
              "findOneAndDelete(filter [, options])",
              "Finds and deletes a single document atomically."),
          method(
              "createIndex",
              "createIndex(keys [, options])",
              "Creates an index on the collection."),
          method("dropIndex", "dropIndex(name | keys)", "Drops an index from the collection."),
          method("getIndexes", "getIndexes()", "Lists all indexes on the collection."),
          method("count", "count([filter])", "Counts documents matching the filter."),
          method("runCommand", "runCommand({ command })", "Runs a database command document."),
          method(
              "getCollection",
              "getCollection(name)",
              "Returns a collection handle by its exact name."),
          method(
              "getCollectionNames", "getCollectionNames()", "Lists collections in the database."),
          method("getName", "getName()", "Returns the current database name."),
          method("stats", "stats()", "Returns storage statistics."))
      .stream()
      .collect(Collectors.toMap(Entry::name, Function.identity()));

  private ShellHelp() {}

  /** Metadata for a known MongoDB shell method, or null. */
  public static Entry method(String name) {
    var entry = METHODS.get(name);
    var cursor = CursorMethod.named(name);
    return entry != null || cursor == null ? entry : cursor.help();
  }

  /** Methods on the cursor immediately before the final dot, excluding comments from the tokens. */
  public static List<Entry> cursorMethods(String text, List<Lexer.Token> code) {
    int close = code.size() - 2;
    while (close >= 0 && code.get(close).is(text, ')')) {
      int open = openingParenthesis(text, code, close);
      if (open < 2 || !code.get(open - 2).is(text, '.')) {
        return List.of();
      }
      var name = callBefore(text, code, open);
      if (name.equals(Script.FIND_COMMAND)) {
        return CursorMethod.FIND_METHODS;
      }
      if (name.equals(Script.AGGREGATE_COMMAND)) {
        return aggregateMethods(text, code, close);
      }
      var method = CursorMethod.named(name);
      if (method == null || method.terminal()) {
        return List.of();
      }
      close = open - 3;
    }
    return List.of();
  }

  // Only an aggregate with an options document can ask for a plan instead of a cursor.
  private static List<Entry> aggregateMethods(String text, List<Lexer.Token> code, int close) {
    if (code.get(close - 1).is(text, '}')) {
      var parsed = Script.Parsed.of(text.substring(0, code.get(close).end()));
      if (parsed.explains()
          && Script.AGGREGATE_COMMAND.equals(parsed.request().command().first())) {
        return List.of();
      }
    }
    return CursorMethod.AGGREGATE_METHODS;
  }

  private static int openingParenthesis(String text, List<Lexer.Token> code, int close) {
    int depth = 1;
    for (int i = close - 1; i >= 0; i--) {
      var token = code.get(i);
      if (token.is(text, ')')) {
        depth++;
      } else if (token.is(text, '(')) {
        depth--;
        if (depth == 0) {
          return i;
        }
      }
    }
    return -1;
  }

  /** Operators matching {@code scope}. */
  public static List<Entry> operators(OperatorScope scope) {
    if (scope == OperatorScope.ALL) {
      return KNOWN_OPERATORS;
    }
    return KNOWN_OPERATORS.stream().filter(e -> matchesScope(e.scopes(), scope)).toList();
  }

  private static boolean matchesScope(Set<OperatorScope> opScopes, OperatorScope active) {
    return switch (active) {
      case QUERY -> opScopes.contains(OperatorScope.QUERY);
      case UPDATE -> opScopes.contains(OperatorScope.UPDATE);
      case STAGE -> opScopes.contains(OperatorScope.STAGE);
      case EXPRESSION ->
        opScopes.contains(OperatorScope.EXPRESSION) || opScopes.contains(OperatorScope.QUERY);
      case ALL -> true;
    };
  }

  /**
   * Determines which operator scope applies at the end of {@code before} (the statement text before
   * the current {@code $}-word).
   */
  public static OperatorScope operatorScope(String before) {
    var tokens = Lexer.tokens(before).stream()
        .filter(t -> t.kind() != Lexer.Kind.COMMENT)
        .toList();
    var stack = new ArrayDeque<Frame>();
    for (int i = 0; i < tokens.size(); i++) {
      if (tokens.get(i).kind() == Lexer.Kind.PUNCTUATION) {
        applyPunctuation(before, tokens, i, stack);
      }
    }
    return classify(List.copyOf(stack));
  }

  private static void applyPunctuation(
      String before, List<Lexer.Token> tokens, int i, ArrayDeque<Frame> stack) {
    char c = before.charAt(tokens.get(i).start());
    switch (c) {
      case '(' -> stack.push(new Frame('(', callBefore(before, tokens, i), 0, ""));
      case '{', '[' -> stack.push(new Frame(c, "", 0, keyBeforeValue(before, tokens, i)));
      case ')', '}', ']' -> stack.poll();
      case ',' -> nextArgument(stack);
      default -> {
        // other punctuation does not change nesting
      }
    }
  }

  private static void nextArgument(ArrayDeque<Frame> stack) {
    var top = stack.poll();
    if (top != null) {
      stack.push(new Frame(top.open(), top.call(), top.argIndex() + 1, top.lastKey()));
    }
  }

  private static String callBefore(String text, List<Lexer.Token> tokens, int i) {
    if (i > 0 && tokens.get(i - 1).kind() == Lexer.Kind.NAME) {
      return text.substring(tokens.get(i - 1).start(), tokens.get(i - 1).end());
    }
    return "";
  }

  private static String keyBeforeValue(String text, List<Lexer.Token> tokens, int i) {
    if (i < 2 || !tokens.get(i - 1).is(text, ':')) {
      return "";
    }
    var k = tokens.get(i - 2);
    if (k.kind() == Lexer.Kind.NAME) {
      return text.substring(k.start(), k.end());
    }
    if (k.kind() == Lexer.Kind.STRING && !k.open() && k.end() - k.start() >= 2) {
      return text.substring(k.start() + 1, k.end() - 1);
    }
    return "";
  }

  private static OperatorScope classify(List<Frame> frames) {
    if (isSubPipelineStage(frames)) {
      return OperatorScope.STAGE;
    }
    for (int i = 0; i < frames.size(); i++) {
      var f = frames.get(i);
      if (f.open() == '{' && f.lastKey().equals("$match")) {
        return OperatorScope.QUERY;
      }
      if (f.open() == '{' && EXPRESSION_STAGES.contains(f.lastKey())) {
        return OperatorScope.EXPRESSION;
      }
      if (f.open() == '(' && !f.call().isEmpty()) {
        return scopeForCall(frames, i, f.call(), f.argIndex());
      }
    }
    return OperatorScope.ALL;
  }

  // Sub-pipeline stage object: $lookup: { pipeline: [{ | }] } or $facet: { out: [{ | }] }.
  private static boolean isSubPipelineStage(List<Frame> frames) {
    if (frames.size() < 2 || frames.get(0).open() != '{' || frames.get(1).open() != '[') {
      return false;
    }
    if (frames.get(1).lastKey().equals("pipeline")) {
      return true;
    }
    return frames.size() >= 3
        && frames.get(2).open() == '{'
        && frames.get(2).lastKey().equals("$facet");
  }

  private static OperatorScope scopeForCall(
      List<Frame> frames, int callIdx, String call, int argIndex) {
    if (call.equals(Script.AGGREGATE_COMMAND)) {
      return isPipelineStageObject(frames, callIdx)
          ? OperatorScope.STAGE
          : OperatorScope.EXPRESSION;
    }
    if (UPDATE_METHODS.contains(call)) {
      return scopeForUpdate(frames, callIdx, argIndex);
    }
    if (QUERY_METHODS.contains(call) && argIndex == 0) {
      return OperatorScope.QUERY;
    }
    return OperatorScope.ALL;
  }

  private static OperatorScope scopeForUpdate(List<Frame> frames, int callIdx, int argIndex) {
    if (argIndex == 0) {
      return OperatorScope.QUERY;
    }
    if (argIndex != 1) {
      return OperatorScope.ALL;
    }
    boolean pipeline = callIdx >= 1 && frames.get(callIdx - 1).open() == '[';
    if (!pipeline) {
      return OperatorScope.UPDATE;
    }
    return isPipelineStageObject(frames, callIdx) ? OperatorScope.STAGE : OperatorScope.EXPRESSION;
  }

  // Inside call([ { | } ]), frames[callIdx - 1] is '[' and frames[callIdx - 2] (innermost) is '{'.
  private static boolean isPipelineStageObject(List<Frame> frames, int callIdx) {
    return callIdx == 2 && frames.get(1).open() == '[' && frames.get(0).open() == '{';
  }

  private static Entry op(String name, String signature, String summary, OperatorScope... scopes) {
    return new Entry(name, signature, summary, Set.of(scopes));
  }

  private static Entry method(String name, String signature, String summary) {
    return new Entry(name, signature, summary, Set.of(OperatorScope.ALL));
  }
}
