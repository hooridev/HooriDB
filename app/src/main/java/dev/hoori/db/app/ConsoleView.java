package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.PRIMARY;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Key;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Find;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Menu;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Segmented;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.TextField;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import com.rethinkj.ui.text.Font;
import dev.hoori.db.core.execution.Transaction;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * What a console shows around its editor and its results area: the toolbar with the database, the
 * transaction's mode and ends and the runs; the status line with the transaction's badge; and the
 * questions it asks in its window. It shows the console's state and calls its handlers.
 */
final class ConsoleView {
  private static final String EXPLAIN_LABEL = "Explain";

  private static final String ENTER = "Enter";
  private static final String COMMIT_LABEL = "Commit";

  private final ConsoleTab tab;
  private final Menu.State databases = new Menu.State(); // the database switch's menu
  private final Menu.State explainMenu = new Menu.State(); // Explain / Explain Analyze menu

  ConsoleView(ConsoleTab tab) {
    this.tab = tab;
  }

  /**
   * The Query menu: the runs of the console in front, its transaction's ends and its cancel, so
   * that the palette lists them; each off where that console cannot do it now, or none is in front.
   * The keys the console takes itself are shown, not bound, so that they act in the console alone,
   * as before; Explain and Run to stage keep the keys the File menu bound for them.
   */
  static Menu.Item queryMenu(State s, Tab active, boolean modal) {
    var c = !modal && active instanceof ConsoleTab console ? console : null;
    return Menu.submenu(
        "Query",
        List.of(
            Menu.item("Run", on(c, t -> t.canRun(s), t -> t.run(s)))
                .icon(Symbol.PLAY)
                .shortcut(keys(Key.CONTROL, ENTER)),
            Menu.item("Run all", on(c, t -> t.canRun(s), t -> t.runAll(s)))
                .icon(Symbol.PLAY)
                .shortcut(keys(Key.CONTROL | Key.SHIFT, ENTER)),
            Menu.item("Run to stage", on(c, t -> t.canRunToStage(s), t -> t.runToStage(s)))
                .icon(Symbol.FILTER)
                .shortcut(Key.CONTROL | Key.ALT, ENTER),
            Menu.item(EXPLAIN_LABEL, on(c, t -> t.canExplain(s), t -> t.explain(s)))
                .icon(Symbol.FLASH)
                .shortcut(Key.CONTROL | Key.SHIFT, "E"),
            Menu.item(
                    "Explain Analyze",
                    on(c, t -> t.canExplain(s) && !t.documents(s), t -> t.explainAnalyze(s)))
                .icon(Symbol.FLASH)
                .shortcut(Key.CONTROL | Key.SHIFT, "A"),
            Menu.item(ConsoleTab.CANCEL_BUTTON, on(c, ConsoleTab::stoppable, t -> t.cancel(s)))
                .icon(Symbol.STOP),
            Menu.separator(),
            Menu.item(
                    COMMIT_LABEL,
                    on(c, t -> t.canCommit() && free(s, t), t -> t.commitTransaction(s)))
                .icon(Symbol.CHECKMARK)
                .shortcut(keys(Key.CONTROL | Key.SHIFT, "C")),
            Menu.item(
                    ConsoleTab.ROLLBACK_BUTTON,
                    on(c, t -> t.rollbackOffered() && free(s, t), t -> t.rollBackTransaction(s)))
                .icon(Symbol.ARROW_UNDO)
                .shortcut(keys(Key.CONTROL | Key.SHIFT, "R"))));
  }

  /**
   * The Edit menu of the console in front's editor, in the window of {@code app}. Its keys are
   * shown, not bound: the editor takes them itself while it has the focus, and elsewhere they keep
   * their own meaning.
   */
  static Menu.Item editMenu(App<State> app, Tab active, boolean modal) {
    var c = !modal && active instanceof ConsoleTab console ? console : null;
    Predicate<ConsoleTab> editable = t -> t.field != null && !t.definition;
    Predicate<ConsoleTab> shown = t -> t.field != null;
    return Menu.submenu(
        "Edit",
        List.of(
            Menu.item("Undo", on(c, editable, t -> app.undo(t.field)))
                .icon(Symbol.ARROW_UNDO)
                .shortcut(keys(Key.CONTROL, "Z")),
            Menu.item("Redo", on(c, editable, t -> app.redo(t.field)))
                .shortcut(keys(Key.CONTROL, "Y")),
            Menu.separator(),
            Menu.item("Find…", on(c, shown, t -> Find.open(t.editor.find())))
                .icon(Symbol.SEARCH)
                .shortcut(keys(Key.CONTROL, "F")),
            Menu.item("Replace…", on(c, editable, t -> Find.openReplace(t.editor.find())))
                .shortcut(keys(Key.CONTROL, "H")),
            Menu.item("Go to line…", on(c, shown, t -> Find.goToLine(t.editor.find())))
                .shortcut(keys(Key.CONTROL, "G")),
            Menu.separator(),
            Menu.item(
                    "Format",
                    on(c, editable, t -> CodeEditor.run(app, t.editor, CodeEditor.Command.FORMAT)))
                .shortcut(keys(Key.CONTROL | Key.ALT, "L")),
            Menu.item(
                    "Toggle comment",
                    on(
                        c,
                        editable,
                        t -> CodeEditor.run(app, t.editor, CodeEditor.Command.TOGGLE_COMMENT)))
                .shortcut(keys(Key.CONTROL, "/"))));
  }

  /** Whether no act of the app holds the console's connection, which Commit and Rollback wait for. */
  private static boolean free(State s, ConsoleTab t) {
    return s.guard.locked(t) == null;
  }

  /** What a menu item does on the console, or null, which turns it off, where it cannot now. */
  private static Runnable on(ConsoleTab c, Predicate<ConsoleTab> can, Consumer<ConsoleTab> act) {
    return c != null && can.test(c) ? () -> act.accept(c) : null;
  }

  /** A combination as a menu shows it, without binding it. */
  private static String keys(int modifiers, String name) {
    return Menu.shortcutText(new Key(name, modifiers, false));
  }

  /** Keys go up from the focused element: these work from the editor and from the grids. */
  Predicate<Key> keys(State s) {
    return key -> handles(s, key);
  }

  private boolean handles(State s, Key key) {
    if (key.modifiers() == Key.ALT) {
      switch (key.name()) {
        case "PageUp" -> tab.jumpStatement(s, -1);
        case "PageDown" -> tab.jumpStatement(s, 1);
        default -> {
          return false;
        }
      }
      return true;
    }
    if (key.modifiers() == (Key.CONTROL | Key.ALT)) {
      switch (key.name()) {
        case "ArrowUp" -> tab.jumpStatement(s, -1);
        case "ArrowDown" -> tab.jumpStatement(s, 1);
        default -> {
          return false;
        }
      }
      return true;
    }
    if (key.modifiers() != (Key.CONTROL | Key.SHIFT)) {
      return false;
    }
    switch (key.name()) {
      case "C" -> tab.commitTransaction(s);
      case "R" -> tab.rollBackTransaction(s);
      case "E" -> tab.explain(s);
      case "A" -> {
        if (tab.documents(s)) {
          return false;
        }
        tab.explainAnalyze(s);
      }
      default -> {
        return false;
      }
    }
    return true;
  }

  /** The toolbar's actions: the runs, run to stage (shell), explain, and the statements kept. */
  List<El> actions(State s) {
    String locked = s.guard.locked(tab);
    var actions = new ArrayList<El>();
    actions.add(runs(s, locked));
    actions.add(runAllButton(s, locked));
    if (tab.documents(s)) {
      actions.add(runToStageButton(s, locked));
      actions.add(documentExplainButton(s, locked));
    } else {
      actions.add(explainButton(s, locked));
    }
    actions.add(Card.spacer());
    actions.addAll(kept(s));
    return actions;
  }

  // The shell's explain, always with execution statistics: no Analyze beside it.
  private El documentExplainButton(State s, String locked) {
    boolean disabled = tab.definition || tab.firm() || tab.working() || locked != null;
    return Button.button(
            Button.Variant.GHOST,
            EXPLAIN_LABEL,
            disabled ? null : () -> tab.explain(s),
            Button.options().icon(Symbol.FLASH).shortcut(Key.CONTROL | Key.SHIFT, "E"))
        .key("explain")
        .keepFocus();
  }

  private El explainButton(State s, String locked) {
    boolean disabled =
        tab.definition || tab.firm() || tab.working() || tab.explaining() || locked != null;
    var items = List.of(
        Menu.item(EXPLAIN_LABEL, disabled ? null : () -> tab.explain(s))
            .icon(Symbol.FLASH)
            .shortcut(Key.CONTROL | Key.SHIFT, "E"),
        Menu.item("Explain Analyze", disabled ? null : () -> tab.explainAnalyze(s))
            .icon(Symbol.FLASH)
            .shortcut(Key.CONTROL | Key.SHIFT, "A"));
    return Button.split(
            Button.Variant.GHOST,
            EXPLAIN_LABEL,
            disabled ? null : () -> tab.explain(s),
            explainMenu,
            items,
            Button.options()
                .icon(Symbol.FLASH)
                .state(
                    tab.explaining() && !tab.firm() && locked == null
                        ? Button.State.BUSY
                        : Button.State.READY)
                .shortcut(Key.CONTROL | Key.SHIFT, "E"))
        .key("explain")
        .keepFocus();
  }

  private El runToStageButton(State s, String locked) {
    return Tooltip.tooltip(
        button(
                Button.Variant.GHOST,
                "Run to stage",
                tab.definition || tab.firm() || tab.working() || locked != null
                    ? null
                    : () -> tab.runToStage(s),
                Button.options().icon(Symbol.FILTER).shortcut(Key.CONTROL | Key.ALT, ENTER))
            .key("run-to-stage")
            .keepFocus(),
        "Runs the aggregation at the caret up to the stage the caret is in");
  }

  private El runAllButton(State s, String locked) {
    return button(
            Button.Variant.GHOST,
            "Run all",
            tab.definition || tab.firm() || tab.working() || locked != null
                ? null
                : () -> tab.runAll(s),
            Button.options().icon(Symbol.PLAY).shortcut(Key.CONTROL | Key.SHIFT, ENTER))
        .key("run-all")
        .keepFocus();
  }

  /** The database to switch to, which its window's title bar shows while the console is in front. */
  El database(State s) {
    return databases(s);
  }

  /**
   * The transaction's parts, which its window's title bar shows at its end while the console is in
   * front: Auto or Manual, Commit and Rollback. All stay in place whatever the mode or the
   * transaction, so nothing moves when they change; what cannot be used is off. None without
   * transactions.
   */
  List<El> transaction(State s, Language language) {
    if (!language.transactions()) {
      return List.of();
    }
    // Off where Manual cannot be made sure of, which its tooltip and a note say.
    boolean switchable = !tab.busy() && s.guard.locked(tab) == null && tab.unavailable == null;
    return List.of(modes(s, switchable), commitButton(s), rollbackButton(s));
  }

  /** Auto or Manual, with what each does, or why Manual is unavailable. */
  private El modes(State s, boolean switchable) {
    return Tooltip.tooltip(
        Segmented.segmented(
                List.of(ConsoleTab.Mode.values()),
                tab.mode,
                m -> m.title,
                switchable ? m -> tab.switchMode(s, m) : null)
            .key("mode")
            .label("Transactions"),
        tab.unavailable == null
            ? "Auto commits each statement by itself; in Manual, Commit or Rollback ends the"
                + " transaction"
            : "Manual is unavailable: " + tab.unavailable);
  }

  private El commitButton(State s) {
    return Button.icon(
            Button.Variant.GHOST,
            Symbol.CHECKMARK,
            COMMIT_LABEL,
            tab.canCommit() ? () -> tab.commitTransaction(s) : null,
            Button.options()
                .state(busyWith(ConsoleTab.COMMIT))
                .tone(Button.Tone.SUCCESS)
                .shortcut(Key.CONTROL | Key.SHIFT, "C"))
        .key("commit")
        .keepFocus();
  }

  private El rollbackButton(State s) {
    return Button.icon(
            Button.Variant.GHOST,
            Symbol.ARROW_UNDO,
            ConsoleTab.ROLLBACK_BUTTON,
            tab.rollbackOffered() ? () -> tab.rollBackTransaction(s) : null,
            Button.options()
                .state(busyWith(ConsoleTab.ROLLBACK))
                .tone(Button.Tone.ACCENT)
                .shortcut(Key.CONTROL | Key.SHIFT, "R"))
        .key("rollback")
        .keepFocus();
  }

  /** Busy while Commit's or Rollback's own statement runs. */
  private Button.State busyWith(String sql) {
    return tab.firm() && sql.equals(tab.running) ? Button.State.BUSY : Button.State.READY;
  }

  /**
   * Run, or Cancel in its place while work has run for a while; Run all is Control+Shift+Enter. In
   * a place of their own, which the focus stays in when one takes the other's place.
   */
  private El runs(State s, String locked) {
    Theme t = Theme.CURRENT.get();
    float width = 3.5f * t.size().control();
    El button;
    if (tab.stoppable()) {
      button = button(
              Button.Variant.SECONDARY,
              ConsoleTab.CANCEL_BUTTON,
              () -> tab.cancel(s),
              Button.options().icon(Filled.STOP).tone(Button.Tone.DANGER))
          .w(width)
          // Its own key: a press begun on Cancel does not end on Run, which takes its place.
          .key("cancel");
    } else {
      button = button(
              PRIMARY,
              "Run",
              tab.definition || tab.firm() || locked != null ? null : () -> tab.run(s),
              Button.options()
                  .icon(Filled.PLAY)
                  // Off, not busy, while a change of its connection is saved or deleted.
                  .state(
                      tab.working() && !tab.firm() && locked == null
                          ? Button.State.BUSY
                          : Button.State.READY)
                  .shortcut(Key.CONTROL, ENTER))
          .w(width)
          .key("run");
    }
    return row().key("runs").child(button.keepFocus());
  }

  /** Fluent's filled Play and Stop (ic_fluent_*_16_filled) alone; the kit's symbols are outlines. */
  private static final class Filled {
    static final Font FONT = Font.resource(ConsoleView.class, "filled-icons.ttf");
    static final Icon PLAY = Icon.glyph(FONT, 0xE9A2, "Run");
    static final Icon STOP = Icon.glyph(FONT, 0xF741, "Stop");
  }

  /** Save to workspace (for consoles not already in the workspace) and History. */
  private List<El> kept(State s) {
    var items = new ArrayList<El>();
    if (!tab.isQuery()) {
      items.add(Tooltip.tooltip(
          Button.icon(
                  Button.Variant.GHOST,
                  Symbol.SAVE,
                  "Save to workspace",
                  s.canChange() ? () -> tab.saveToWorkspace(s) : null)
              .key("query-save-open")
              .keepFocus(),
          "Save to workspace: the selection, or else the whole text"));
    }
    items.add(Tooltip.tooltip(
        Button.icon(
                Button.Variant.GHOST,
                Symbol.HISTORY,
                "History",
                tab.id != null ? tab::openHistory : null)
            .key("history-open")
            .keepFocus(),
        "History"));
    return items;
  }

  /**
   * The databases to switch to, those the tree read and the one it is on, behind a quiet button that
   * names the one it is on, as the title bar's connection does.
   */
  private El databases(State s) {
    var names = new LinkedHashSet<String>();
    names.add(tab.database);
    names.addAll(s.catalog.databases(tab.id));
    var items = new ArrayList<Menu.Item>();
    for (var name : names) {
      items.add(Menu.item(name(name), tab.id == null ? null : () -> tab.use(s, name))
          .icon(Symbol.DATABASE)
          .checked(name.equals(tab.database)));
    }
    return Button.menu(
            Button.Variant.GHOST,
            name(tab.database),
            databases,
            items,
            Button.options().icon(Symbol.DATABASE))
        .key("database")
        .label("Database");
  }

  private static String name(String database) {
    return database.isEmpty() ? "No database" : database;
  }

  /** The last run's time and rows, or that it runs. */
  El footer(State s) {
    El status = runStatus(s).key("run-status");
    El badge = badge();
    var end = new ArrayList<El>();
    if (tab.said != null) {
      end.add(Label.label(Label.Variant.MUTED, tab.said).key("said"));
    }
    if (badge != null) {
      end.add(badge);
    }
    return Card.footer(status, end.toArray(El[]::new));
  }

  /** That the console waits for the user's answer, what runs, or how the last run went. */
  private El runStatus(State s) {
    Theme t = Theme.CURRENT.get();
    if (tab.confirming != null) {
      return Label.label(Label.Variant.MUTED, "Waiting for your answer");
    }
    if (tab.busy() || tab.explaining()) {
      return row()
          .gap(t.space().s())
          .align(Style.Align.CENTER)
          .child(Progress.spinner()
              .label(tab.explaining() && !tab.working() ? "Explaining" : "Running"))
          .child(Label.label(Label.Variant.MUTED, underWay()));
    }
    return Label.label(Label.Variant.MUTED, tab.status(s)).ellipsis();
  }

  /** What runs or waits, as the status line says it. */
  private String underWay() {
    if (tab.explaining() && !tab.working()) {
      return tab.explainWaiting() ? "Connecting…" : "Explaining…";
    }
    if (tab.activity instanceof ConsoleTab.Waiting) {
      return "Connecting…";
    }
    if (tab.switching != null) {
      return "Switching to " + (tab.switching.isEmpty() ? "no database" : tab.switching) + "…";
    }
    if (!tab.firm()) {
      return tab.writes() ? "Running; rows show once all are read…" : "Running…";
    }
    if (ConsoleTab.COMMIT.equals(tab.running)) {
      return "Committing…";
    }
    return ConsoleTab.ROLLBACK.equals(tab.running) ? "Rolling back…" : "Switching auto-commit…";
  }

  /** The transaction, as the server last said it; in Auto none while none is open. */
  private El badge() {
    var o = Badge.options().toolbar();
    if (tab.doubt != null) {
      o.kind(Badge.Kind.DANGER).strong().icon(Symbol.ERROR_CIRCLE);
      return Badge.badge("Outcome not known", o).key("transaction");
    }
    String label = switch (tab.transaction) {
      case NONE -> {
        o.kind(Badge.Kind.NEUTRAL);
        yield tab.mode == ConsoleTab.Mode.MANUAL ? "No transaction" : null;
      }
      case OPEN -> {
        if (tab.empty) {
          o.kind(Badge.Kind.NEUTRAL);
          yield "Transaction open · empty";
        }
        o.kind(Badge.Kind.WARNING).strong().icon(Symbol.LOCK_OPEN);
        yield "Transaction open"
            + (tab.inTransaction > 0 ? " · " + ConsoleTab.counted(tab.inTransaction) : "");
      }
      case FAILED -> {
        o.kind(Badge.Kind.DANGER).strong().icon(Symbol.ERROR_CIRCLE);
        yield "Transaction failed";
      }
      case UNKNOWN -> {
        o.kind(Badge.Kind.WARNING).icon(Symbol.LOCK_OPEN);
        yield "Transaction may be open";
      }
    };
    return label == null ? null : Badge.badge(label, o).key("transaction");
  }

  /** What the question about what may be open says, and the buttons it adds to Cancel. */
  private record Wording(String title, String text, List<El> buttons) {}

  /**
   * The question about what may be open, while it is asked; in the console's window. What it
   * offers follows what is known: Commit only where the server said a transaction is open,
   * Rollback where anything may be, and while Commit or Rollback runs nothing but waiting.
   */
  El question(State s) {
    Theme t = Theme.CURRENT.get();
    var asked = tab.asked(s);
    if (asked == null) {
      return null;
    }
    var buttons = new ArrayList<El>();
    buttons.add(button(SECONDARY, ConsoleTab.CANCEL_BUTTON, () -> tab.answer(s, null))
        .key("answer-cancel"));
    boolean unpinnedOnly = asked.scope() == Guard.Scope.CHANGES;
    boolean discarding = asked.scope() != Guard.Scope.TRANSACTION
        && (tab.writingChanges(unpinnedOnly) || tab.pendingChanges(unpinnedOnly) > 0);
    boolean waits = !discarding && tab.waits() || discarding && tab.writingChanges(unpinnedOnly);
    var wording = wording(s, s.title(tab), asked, waits, discarding);
    buttons.addAll(wording.buttons());
    var body = wording.text();
    if (!discarding && tab.endFailed && !tab.firm() && tab.work() == null && tab.doubt == null) {
      body += " Or end the connection: it is closed, and the server rolls back what was not"
          + " committed.";
      buttons.add(1, endIt(s));
    }
    El content = col()
        .w(ConnectionDialog.width())
        .gap(t.space().m())
        .child(Label.label(body).wrapText())
        .child(
            waits && (discarding || tab.doubt == null)
                ? row()
                    .gap(t.space().s())
                    .align(Style.Align.CENTER)
                    .child(Progress.spinner().label("Waiting"))
                    .child(Label.label(Label.Variant.MUTED, "Waiting for the server…"))
                : null)
        // Why the last Commit or Rollback did not end it, where it did not.
        .child(
            discarding || tab.problem == null || waits || tab.doubt != null
                ? null
                : Callout.callout(Callout.Kind.DANGER, tab.problem.title(), tab.problem.text())
                    .key("question-problem"));
    return Dialog.dialog(wording.title(), content, buttons, () -> tab.answer(s, null))
        .key("transaction-question");
  }

  /** What the question says before pending changes of a result are lost, or while one commits. */
  private Wording discarding(State s, String name, Guard.Pending.Question asked) {
    boolean unpinnedOnly = asked.scope() == Guard.Scope.CHANGES;
    boolean unsure =
        tab.outputs.stream().anyMatch(o -> (!unpinnedOnly || !o.pinned) && o.edits.unknown);
    var d = ResultEdits.discardWording(
        name,
        asked.what(),
        tab.writingChanges(unpinnedOnly),
        tab.pendingChanges(unpinnedOnly),
        unsure,
        () -> tab.answer(s, ConsoleTab.STOP_WRITES),
        () -> tab.answer(s, ConsoleTab.DISCARD));
    return new Wording(d.title(), d.text(), d.buttons());
  }

  /** What the question says on the console {@code name} before the act {@code asked}. */
  private Wording wording(
      State s, String name, Guard.Pending.Question asked, boolean waits, boolean discarding) {
    String before = asked.what();
    if (discarding) {
      return discarding(s, name, asked);
    }
    if (tab.doubt != null) {
      return new Wording(
          ConsoleTab.UNSURE,
          "On " + name + ", " + tab.doubt + " Go on, and " + before + "?",
          List.of(button(PRIMARY, "Continue", () -> tab.answer(s, ConsoleTab.CONTINUE))
              .key("answer-continue")));
    }
    if (tab.firm()) {
      return waitingForEnd(s, name, before, tab.firm.overdue());
    }
    if (waits) {
      // What it promises nothing of: no Rollback, which could not say what it undid.
      return new Wording(
          "Waiting for " + tab.briefOf(tab.running),
          tab.briefOf(tab.running) + " still runs on " + name
              + ". Wait: once it has ended with nothing"
              + " left open, " + before + ". Or go on now: the connection ends, the server rolls"
              + " back what was not committed, and what it did with this statement will not be"
              + " known.",
          List.of(button(
                  SECONDARY,
                  "Go on now",
                  () -> tab.answer(s, ConsoleTab.GO_ON),
                  Button.options().tone(Button.Tone.DANGER))
              .key("answer-go-on")));
    }
    if (tab.work() != null) {
      return rollBackFirst(
          s,
          "A statement still runs on " + name + ", and a transaction may be open. Roll back,"
              + " which cancels the statement, or wait: once it has ended with nothing open, "
              + before + ".");
    }
    if (tab.transaction == Transaction.FAILED) {
      return rollBackFirst(
          s,
          "The transaction of " + name + " failed: the server takes nothing more in it but a"
              + " rollback. Roll it back before " + before + ".");
    }
    if (!tab.canCommit()) {
      return rollBackFirst(
          s,
          "A transaction may be open on " + name + ": the server has not said. Roll it back"
              + " before " + before + ".");
    }
    // A transaction is open, which is not to say that anything in it changed.
    return new Wording(
        "Commit the transaction?",
        name + " has a transaction open"
            + (tab.inTransaction > 0 ? ", after " + ConsoleTab.counted(tab.inTransaction) : "")
            + ". Commit it or roll it back before " + before + ".",
        List.of(
            button(SECONDARY, ConsoleTab.ROLLBACK_BUTTON, () -> tab.answer(s, ConsoleTab.ROLLBACK))
                .key("answer-rollback"),
            button(PRIMARY, COMMIT_LABEL, () -> tab.answer(s, ConsoleTab.COMMIT))
                .key("answer-commit")));
  }

  /** Commit, Rollback or a switch of auto-commit runs: the question waits for it. */
  private Wording waitingForEnd(State s, String name, String before, boolean overdue) {
    String title;
    if (ConsoleTab.COMMIT.equals(tab.running)) {
      title = "Waiting for the commit";
    } else if (ConsoleTab.ROLLBACK.equals(tab.running)) {
      title = "Waiting for the rollback";
    } else {
      title = "Waiting for the server";
    }
    var body = name + " waits for the server's answer. Once nothing is left open, " + before + ".";
    if (!overdue) {
      return new Wording(title, body, List.of());
    }
    return new Wording(
        title,
        body + " It has not answered for a while. Or end the connection now: it is closed, the"
            + " server rolls back what was not committed, and what this did is not known.",
        List.of(endIt(s)));
  }

  /** The question that offers Rollback alone, with Cancel. */
  private Wording rollBackFirst(State s, String text) {
    return new Wording(
        ConsoleTab.ROLL_BACK_FIRST,
        text,
        List.of(
            button(PRIMARY, ConsoleTab.ROLLBACK_BUTTON, () -> tab.answer(s, ConsoleTab.ROLLBACK))
                .key("answer-rollback")));
  }

  /** What is asked before a statement is sent, while it is; in the console's window. */
  El confirmation(State s) {
    if (tab.parameterPrompt != null) {
      return parametersDialog(tab.parameterPrompt);
    }
    Theme t = Theme.CURRENT.get();
    var asked = tab.confirming;
    if (asked == null) {
      return null;
    }
    var options = asked.danger() ? Button.options().tone(Button.Tone.DANGER) : Button.options();
    return Dialog.dialog(
            asked.title(),
            col()
                .w(ConnectionDialog.width())
                .gap(t.space().m())
                .child(Label.label(asked.text()).wrapText()),
            List.of(
                button(SECONDARY, ConsoleTab.CANCEL_BUTTON, tab::decline).key("confirm-cancel"),
                button(PRIMARY, "Run anyway", tab.working() ? null : () -> tab.proceed(s), options)
                    .key("confirm-run")),
            tab::decline)
        .key("run-question");
  }

  /** The way out where the server does not answer, or its answer keeps failing. */
  private El endIt(State s) {
    return button(
            SECONDARY,
            "End the connection",
            () -> tab.answer(s, ConsoleTab.GO_ON),
            Button.options().tone(Button.Tone.DANGER))
        .key("answer-go-on");
  }

  private El parametersDialog(ConsoleTab.ParameterPrompt prompt) {
    Theme t = Theme.CURRENT.get();
    El fields = col().w(ConnectionDialog.width()).gap(t.space().s());
    fields.child(Label.label(
            Label.Variant.MUTED,
            "Enter parameter values. Numbers, true/false and NULL stay unquoted; text is quoted"
                + " automatically.")
        .wrapText());
    boolean first = true;
    for (var name : prompt.names) {
      var val = prompt.draft.getOrDefault(name, "");
      El input = (prompt.secret.contains(name)
              ? TextField.passwordField(val, "NULL", v -> prompt.draft.put(name, v))
              : TextField.textField(val, "NULL", v -> prompt.draft.put(name, v)))
          .key("param-" + name)
          .label(name)
          .font(t.type().mono().font().get())
          .fontSize(t.type().mono().size())
          .grow(1);
      if (first) {
        input.autofocus(prompt);
        first = false;
      }
      fields.child(row()
          .gap(t.space().m())
          .align(Style.Align.CENTER)
          .child(Label.label(":" + name)
              .font(t.type().mono().font().get())
              .fontSize(t.type().mono().size())
              .w(4.5f * t.size().control())
              .shrink(0))
          .child(input));
    }
    El run = button(
            PRIMARY,
            "Run",
            tab.working()
                ? null
                : () -> prompt.onRun.accept(new java.util.LinkedHashMap<>(prompt.draft)))
        .key("parameters-run");
    El cancel =
        button(SECONDARY, ConsoleTab.CANCEL_BUTTON, prompt.onCancel).key("parameters-cancel");
    return Dialog.dialog(
            "Query parameters",
            fields,
            List.of(cancel, run),
            prompt.onCancel,
            Dialog.options().defaultButton(run))
        .key("parameters-dialog");
  }
}
