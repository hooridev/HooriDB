package dev.hoori.db.app;

import com.rethinkj.ui.kit.Markdown;
import com.rethinkj.ui.kit.MarkdownDocument;
import dev.hoori.db.app.Suggestions.Target;
import dev.hoori.db.core.catalog.Column;
import dev.hoori.db.core.catalog.ForeignKey;
import dev.hoori.db.core.catalog.Index;
import dev.hoori.db.core.catalog.Routine;
import dev.hoori.db.core.catalog.Table;
import dev.hoori.db.core.connection.Provider;
import dev.hoori.db.core.document.DocumentSession.SampledPath;
import java.util.List;
import java.util.Locale;

/** Metadata captured before the editor renders documentation on a background thread. */
sealed interface SqlDocumentation {
  String PRIMARY_KEY = " · primary key";

  MarkdownDocument render();

  static SqlDocumentation of(Suggestions.Known known, Target target) {
    var provider = known.provider;
    return switch (target) {
      case Target.OfTable(var table)
      when Language.of(provider).documents() ->
        new CollectionInfo(
            table, List.copyOf(known.paths(table)), List.copyOf(known.indexes(table)));
      case Target.OfTable(var table) ->
        new TableInfo(
            table,
            List.copyOf(known.columns(table)),
            List.copyOf(known.foreignKeys(table)),
            List.copyOf(known.indexes(table)),
            provider);
      case Target.OfColumn(var column) ->
        new ColumnInfo(column, List.copyOf(known.foreignKeys(column.table())), provider);
      case Target.OfRoutine(var routine) -> new RoutineInfo(routine);
      case Target.OfFunction(var fn) -> new BuiltIn("Function", fn.signature(), fn.summary());
      case Target.OfDataType(var type) -> new BuiltIn("Type", type.name(), type.summary());
      case Target.OfShell(var entry) ->
        new BuiltIn(
            entry.name().startsWith("$") ? "Operator" : "Method",
            entry.signature(),
            entry.summary());
    };
  }

  record BuiltIn(String heading, String signature, String summary) implements SqlDocumentation {
    @Override
    public MarkdownDocument render() {
      return Markdown.parse("**" + heading + "** " + code(signature) + "\n\n" + summary);
    }
  }

  record RoutineInfo(Routine routine) implements SqlDocumentation {
    @Override
    public MarkdownDocument render() {
      var kind = switch (routine.kind()) {
        case FUNCTION -> "Function";
        case PROCEDURE -> "Procedure";
        case AGGREGATE -> "Aggregate";
        case WINDOW -> "Window function";
      };
      var md = new StringBuilder();
      md.append("**")
          .append(kind)
          .append("** ")
          .append(code(routine.container().name() + "." + routine.label()));
      if (!routine.returns().isEmpty()) {
        md.append("\n\nReturns ").append(code(routine.returns()));
      }
      if (!routine.parameters().isEmpty()) {
        md.append("\n\n**Parameters**\n\n");
        for (int i = 0; i < routine.parameters().size(); i++) {
          if (i > 0) {
            md.append('\n');
          }
          var p = routine.parameters().get(i);
          md.append("- ");
          if (p.mode() != Routine.Mode.IN) {
            md.append(p.mode().name()).append(' ');
          }
          if (!p.name().isEmpty()) {
            md.append(code(p.name())).append(' ');
          }
          md.append(code(p.type()));
        }
      }
      return Markdown.parse(md.toString());
    }
  }

  record TableInfo(
      Table table,
      List<Column> columns,
      List<ForeignKey> keys,
      List<Index> indexes,
      Provider provider)
      implements SqlDocumentation {
    @Override
    public MarkdownDocument render() {
      var md = new StringBuilder();
      md.append("**").append(kind(table.kind())).append("** ").append(code(qualified(table)));
      if (!columns.isEmpty()) {
        md.append("\n\n");
        for (int i = 0; i < columns.size(); i++) {
          if (i > 0) {
            md.append('\n');
          }
          var c = columns.get(i);
          md.append("- ").append(code(c.name())).append(' ').append(code(c.type()));
          if (c.keyPosition() > 0) {
            md.append(PRIMARY_KEY);
          }
        }
      }
      appendKeys(md, "References", table, ForeignKeys.outgoing(table, keys), false, provider);
      appendKeys(md, "Referenced by", table, ForeignKeys.incoming(table, keys), true, provider);
      appendIndexes(md, indexes);
      return Markdown.parse(md.toString());
    }
  }

  record CollectionInfo(Table collection, List<SampledPath> paths, List<Index> indexes)
      implements SqlDocumentation {
    @Override
    public MarkdownDocument render() {
      var md = new StringBuilder();
      md.append(collection.kind() == Table.Kind.VIEW ? "**View** " : "**Collection** ")
          .append(code(qualified(collection)));
      if (!paths.isEmpty() && paths.getFirst().sampled() > 0) {
        md.append("\n\n**Sampled fields**\n\n");
        for (int i = 0; i < paths.size(); i++) {
          if (i > 0) {
            md.append('\n');
          }
          var path = paths.get(i);
          md.append("- ")
              .append(code(path.field().name()))
              .append(' ')
              .append(code(path.field().type()))
              .append(" · in ")
              .append(path.present())
              .append(" of ")
              .append(path.sampled());
        }
      }
      appendIndexes(md, indexes);
      return Markdown.parse(md.toString());
    }
  }

  record ColumnInfo(Column column, List<ForeignKey> keys, Provider provider)
      implements SqlDocumentation {
    @Override
    public MarkdownDocument render() {
      var md = new StringBuilder();
      md.append("**Column** ").append(code(column.name())).append(' ').append(code(column.type()));
      if (column.keyPosition() > 0) {
        md.append(PRIMARY_KEY);
      } else if (!column.nullable()) {
        md.append(" · not null");
      }
      md.append("\n\nIn ")
          .append(kind(column.table().kind()).toLowerCase(Locale.ROOT))
          .append(' ')
          .append(code(qualified(column.table())));
      var targets = ForeignKeys.columnTargets(column, keys, provider);
      if (!targets.isEmpty()) {
        md.append("\n\n**References**\n\n");
        for (int i = 0; i < targets.size(); i++) {
          if (i > 0) {
            md.append('\n');
          }
          var t = targets.get(i);
          md.append("- → ").append(code(t.target())).append(t.rules());
        }
      }
      appendKeys(
          md,
          "Referenced by",
          column.table(),
          ForeignKeys.referencingColumn(column, keys),
          true,
          provider);
      return Markdown.parse(md.toString());
    }
  }

  private static void appendKeys(
      StringBuilder md,
      String heading,
      Table table,
      List<ForeignKey> keys,
      boolean incoming,
      Provider provider) {
    if (keys.isEmpty()) {
      return;
    }
    md.append("\n\n**").append(heading).append("**\n\n");
    for (int i = 0; i < keys.size(); i++) {
      if (i > 0) {
        md.append('\n');
      }
      var key = keys.get(i);
      md.append("- ")
          .append(code(key.name()))
          .append(" · ")
          .append(code(ForeignKeys.mapping(table, key, incoming)))
          .append(ForeignKeys.rules(key, provider));
    }
  }

  private static void appendIndexes(StringBuilder md, List<Index> indexes) {
    if (indexes.isEmpty()) {
      return;
    }
    md.append("\n\n**Indexes**\n\n");
    for (int i = 0; i < indexes.size(); i++) {
      if (i > 0) {
        md.append('\n');
      }
      var index = indexes.get(i);
      md.append("- ").append(code(index.name())).append(" (");
      for (int c = 0; c < index.columns().size(); c++) {
        if (c > 0) {
          md.append(", ");
        }
        md.append(code(index.columns().get(c)));
      }
      md.append(')');
      if (index.primary()) {
        md.append(PRIMARY_KEY);
      } else if (index.unique()) {
        md.append(" · unique");
      }
      if (!index.detail().isEmpty()) {
        md.append(" · ").append(index.detail());
      }
    }
  }

  private static String kind(Table.Kind kind) {
    return switch (kind) {
      case TABLE -> "Table";
      case FOREIGN -> "Foreign table";
      case VIEW -> "View";
      case MATERIALIZED -> "Materialized view";
    };
  }

  private static String qualified(Table table) {
    return table.container().name() + "." + table.name();
  }

  /** Wraps text in a Markdown inline code span, choosing enough backticks to escape any inside. */
  private static String code(String text) {
    int max = 0;
    int run = 0;
    for (int i = 0; i < text.length(); i++) {
      if (text.charAt(i) == '`') {
        max = Math.max(max, ++run);
      } else {
        run = 0;
      }
    }
    var ticks = "`".repeat(max + 1);
    boolean pad =
        !text.isEmpty() && (text.charAt(0) == '`' || text.charAt(text.length() - 1) == '`');
    return pad ? ticks + " " + text + " " + ticks : ticks + text + ticks;
  }
}
