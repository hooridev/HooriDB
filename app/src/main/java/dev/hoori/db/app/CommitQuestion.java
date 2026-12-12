package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;
import static com.rethinkj.ui.kit.Button.Variant.SECONDARY;
import static com.rethinkj.ui.kit.Button.button;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Dialog;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Theme;
import java.util.ArrayList;
import java.util.List;

/** Common dialog for pending grid edits and for the console transaction that can outlive them. */
record CommitQuestion(String title, String text, List<El> actions) {
  El dialog(Runnable cancel, boolean waiting, ConsoleTab.Problem problem) {
    Theme t = Theme.CURRENT.get();
    var buttons = new ArrayList<El>();
    buttons.add(button(SECONDARY, ConsoleTab.CANCEL_BUTTON, cancel).key("answer-cancel"));
    buttons.addAll(actions);
    El content = col()
        .w(ConnectionDialog.width())
        .gap(t.space().m())
        .child(Label.label(text).wrapText());
    if (waiting) {
      content.child(row()
          .gap(t.space().s())
          .align(Style.Align.CENTER)
          .child(Progress.spinner().label("Waiting"))
          .child(Label.label(Label.Variant.MUTED, "Waiting for the server…")));
    } else if (problem != null) {
      content.child(Callout.callout(Callout.Kind.DANGER, problem.title(), problem.text())
          .key("question-problem"));
    }
    return Dialog.dialog(title, content, buttons, cancel).key("transaction-question");
  }
}
