package dev.hoori.db.app;

import dev.hoori.db.core.connection.ConnectionProfile;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.document.Lexer;
import dev.hoori.db.core.document.Script;
import dev.hoori.db.core.document.Shell;
import dev.hoori.db.core.document.SyntaxException;
import dev.hoori.db.core.sql.EveryRow;
import dev.hoori.db.core.sql.ReadWrite;
import dev.hoori.db.core.sql.Secrets;
import dev.hoori.db.core.sql.TransactionControl;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/** Prepared once for an agent approval, then passed unchanged to the execution lane. */
final class AgentStatement {
  private static final Pattern QUOTES = Pattern.compile("(^[\"'`])|([\"'`]$)");

  final String text;
  final Script.Parsed parsed;
  final String masked;

  AgentStatement(State s, ConnectionProfile profile, String text) {
    this.text = text;
    var provider = profile.provider();
    parsed = provider.keepsDocuments() ? Script.Parsed.of(text) : null;
    masked = maskStatement(s, profile.id(), provider, text, parsed);
  }

  /**
   * Masks SQL passwords, MongoDB {@code secretFields}, and any occurrence of the connection's
   * password before UI or history.
   */
  private static String maskStatement(
      State s, UUID connectionId, Provider provider, String statement, Script.Parsed parsed) {
    String masked = parsed != null
        ? maskDocumentStatement(parsed, provider)
        : Secrets.masked(statement, provider);
    var live = s.catalog.live(connectionId);
    if (live != null && live.password != null && Probe.contains(masked, live.password)) {
      return Recorded.WITHHELD;
    }
    return masked;
  }

  /** A database named by getSiblingDB or adminCommand overrides the tool argument. */
  String targetDatabase(String requested) {
    var named =
        parsed == null || parsed.request() == null ? null : parsed.request().database();
    return named != null ? named : requested;
  }

  String forHistory(State s, UUID connectionId) {
    var profile = s == null ? null : s.profile(connectionId);
    return profile == null
        ? masked
        : maskStatement(s, connectionId, profile.provider(), text, parsed);
  }

  // The text may hold a secret the command dropped, as one a duplicate field overwrote: where it
  // names a secret field, the command shows masked, or nothing shows where there is none.
  private static String maskDocumentStatement(Script.Parsed parsed, Provider provider) {
    var dialect = provider.documents();
    var secrets = dialect.secretFields();
    String text = parsed.statement();
    boolean named = namesSecret(text, secrets);
    // A secret's name as a value, as $setField's field: "pwd", leaves its value under another key.
    if (named && namesSecretAsValue(text, secrets)) {
      return Recorded.WITHHELD;
    }
    var cmd = parsed.request() == null ? null : parsed.request().command();
    if (cmd != null && (named || !cmd.masked(secrets, "a").equals(cmd.masked(secrets, "b")))) {
      return dialect.shown(cmd);
    }
    return named ? Recorded.WITHHELD : parsed.statement();
  }

  private static boolean namesSecret(String text, Set<String> secrets) {
    for (var token : Lexer.tokens(text)) {
      String word = text.substring(token.start(), token.end());
      String name = switch (token.kind()) {
        case NAME -> word;
        case STRING -> decoded(word);
        default -> null;
      };
      if (name != null && secrets.contains(name)) {
        return true;
      }
    }
    return false;
  }

  private static boolean namesSecretAsValue(String text, Set<String> secrets) {
    for (var token : Lexer.tokens(text)) {
      if (token.kind() == Lexer.Kind.STRING
          && secrets.contains(decoded(text.substring(token.start(), token.end())))
          && !text.substring(token.end()).stripLeading().startsWith(":")) {
        return true;
      }
    }
    return false;
  }

  // A name in quotes as the shell reads it, escapes decoded, as "p\x77d" is pwd.
  private static String decoded(String word) {
    try {
      return Shell.parse(word) instanceof String text ? text : null;
    } catch (SyntaxException _) {
      return QUOTES.matcher(word).replaceAll("");
    }
  }

  /** Use the exact command the user sees, including generated MongoDB ids. */
  List<String> warnings(Provider provider, boolean write) {
    if (provider.keepsDocuments()) {
      if (!write || parsed == null) {
        return List.of();
      }
      var every = parsed.every();
      return every.isPresent()
          ? List.of(every.get().verb() + " with an empty filter may affect every document.")
          : List.of();
    }
    var list = new ArrayList<String>();
    var every = EveryRow.of(text, provider);
    if (every.isPresent()) {
      list.add(every.get().verb() + " without WHERE may affect every row.");
    }
    if (TransactionControl.commits(text, provider)) {
      list.add(
          write
              ? "This statement commits implicitly and takes effect immediately."
              : "This statement commits implicitly.");
    }
    if (write) {
      return List.copyOf(list);
    }
    if (TransactionControl.in(text, provider)) {
      list.add("This statement controls transactions.");
    }
    if (TransactionControl.mayEndUnseen(text, provider)) {
      list.add("This statement may end a transaction unseen.");
    }
    if (ReadWrite.in(text, provider)) {
      list.add("Mentions changing read-only mode; will be refused unsent on a read-only session.");
    }
    return List.copyOf(list);
  }
}
