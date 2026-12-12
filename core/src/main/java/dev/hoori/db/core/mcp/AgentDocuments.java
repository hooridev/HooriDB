package dev.hoori.db.core.mcp;

import dev.hoori.db.core.document.Commands;
import dev.hoori.db.core.document.Document;
import dev.hoori.db.core.document.DocumentRun;
import dev.hoori.db.core.document.DocumentSession;
import dev.hoori.db.core.document.Request;
import dev.hoori.db.core.document.Script;
import dev.hoori.db.core.execution.Failure;
import dev.hoori.db.core.execution.Portion;
import dev.hoori.db.core.log.Purpose;
import dev.hoori.db.core.mcp.AgentQuery.ReadStep;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/** MongoDB shell restrictions and cursor handling shared by query and execute. */
final class AgentDocuments {
  private AgentDocuments() {}

  // The commands that open a cursor, whose first batch a raw command would give whole in its reply
  // and whose cursor it would leave open.
  private static final Set<String> CURSOR_COMMANDS =
      Set.of("find", "aggregate", "getMore", "listCollections", "listIndexes", "listSearchIndexes");

  /**
   * Why a MongoDB statement is refused unsent for any agent tool, or null: not one statement, not
   * valid, {@code use}, a session's or transaction's control, or a raw command that opens a
   * cursor, or the raw bulkWrite command.
   */
  static String refusal(Script.Parsed parsed, String tool) {
    var pieces = Script.split(parsed.statement());
    if (pieces.isEmpty()) {
      return "Statement must not be empty.";
    }
    if (pieces.size() != 1) {
      return "Only a single MongoDB shell statement is allowed per " + tool + " call.";
    }
    if (parsed.error() != null) {
      return parsed.error().getMessage();
    }
    var request = parsed.request();
    if (request.use() != null) {
      return "The shell's use is refused unsent. Pass the database argument instead.";
    }
    var command = request.command();
    if (command == null) {
      return null;
    }
    if (Commands.controlsSession(command)) {
      return "Sessions and transactions of the client (lsid, txnNumber, startTransaction,"
          + " autocommit, commitTransaction and the like) are refused unsent; every command runs"
          + " by itself.";
    }
    if (request.shape() == Request.Shape.REPLY && CURSOR_COMMANDS.contains(command.first())) {
      return "A command that opens a cursor is refused unsent as a raw command; use"
          + " db.collection.find(…) or db.collection.aggregate(…), whose rows are bounded.";
    }
    if (watches(command)) {
      return "A $changeStream stage is refused unsent; its cursor waits for changes and never"
          + " ends.";
    }
    // MongoDB 8's bulkWrite leaves a cursor of each write's result open and answers ok although
    // some of its writes failed.
    if (request.shape() == Request.Shape.REPLY && command.first().equals("bulkWrite")) {
      return "The raw bulkWrite command is refused unsent; it reports success although writes"
          + " fail and leaves a cursor open. Use one collection write per execute call.";
    }
    return null;
  }

  // An aggregation that watches for changes, whose cursor stays open on empty batches.
  private static boolean watches(Document command) {
    return command.first().equals("aggregate")
        && command.get("pipeline") instanceof List<?> stages
        && stages.stream()
            .anyMatch(stage -> stage instanceof Document d && d.first().equals("$changeStream"));
  }

  static ReadStep run(
      DocumentSession session,
      String database,
      Script.Parsed statement,
      AgentQuery.DocumentBuilder documents,
      Function<Portion, Failure> accept) {
    var run = new DocumentRun(session, database, statement, _ -> {}, Purpose.AGENT);
    return documents.read(run::next, run::close, accept);
  }
}
