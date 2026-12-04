package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;

import com.rethinkj.ui.El;
import com.rethinkj.ui.Len;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Skeleton;
import com.rethinkj.ui.kit.Theme;

/**
 * Shared {@link Skeleton} layouts for views waiting on their initial data: code/text blocks,
 * tabular grids, and compact list rows. Each outer container carries {@code role=status}, {@code
 * busy}, and the caller's descriptive label so assistive tools and tests see what is loading.
 */
final class Skeletons {

  private static final String STATUS = "status";

  private static final float[][] GRID_ROWS = {
    {0.14f, 0.28f, 0.22f, 0.30f},
    {0.18f, 0.24f, 0.30f, 0.22f},
    {0.12f, 0.32f, 0.20f, 0.28f},
    {0.16f, 0.26f, 0.26f, 0.24f},
    {0.14f, 0.30f, 0.18f, 0.32f},
    {0.18f, 0.22f, 0.28f, 0.20f}
  };

  private Skeletons() {}

  /** Code or formatted text placeholder: two blocks of lines filling the available width. */
  static El code(String label) {
    Theme t = Theme.CURRENT.get();
    return col()
        .grow(1)
        .minSize(0, 0)
        .padding(t.space().xl())
        .gap(t.space().l())
        .role(STATUS)
        .busy(true)
        .label(label)
        .child(percentLine(0.55f))
        .child(Skeleton.lines(4).wFull())
        .child(percentLine(0.45f))
        .child(Skeleton.lines(3).wFull());
  }

  /** Table or monitor grid placeholder: a header row, divider, and six varied data rows. */
  static El grid(String label) {
    Theme t = Theme.CURRENT.get();
    El box = col()
        .grow(1)
        .minSize(0, 0)
        .padding(t.space().xl())
        .gap(t.space().m())
        .role(STATUS)
        .busy(true)
        .label(label)
        .child(gridRow(t, new float[] {0.15f, 0.25f, 0.22f, 0.26f}))
        .child(Divider.divider());
    for (float[] widths : GRID_ROWS) {
      box.child(gridRow(t, widths));
    }
    return box;
  }

  /** Compact two-line placeholder matching the height of a {@code Group.row}. */
  static El rowPlaceholder(String label) {
    Theme t = Theme.CURRENT.get();
    return col()
        .wFull()
        .gap(t.space().xs())
        .role(STATUS)
        .busy(true)
        .label(label)
        .child(Skeleton.line(96))
        .child(Skeleton.line(180));
  }

  private static El gridRow(Theme t, float[] shares) {
    El line = row().wFull().gap(t.space().l());
    for (float share : shares) {
      line.child(percentLine(share));
    }
    return line;
  }

  private static El percentLine(float share) {
    El line = Skeleton.line(0).shrink(1).minSize(0, 0);
    line.style().width = Len.percent(share);
    return line;
  }
}
