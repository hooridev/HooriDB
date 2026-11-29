package dev.hoori.db.app;

import static com.rethinkj.ui.El.col;
import static com.rethinkj.ui.El.row;

import com.rethinkj.ui.App;
import com.rethinkj.ui.El;
import com.rethinkj.ui.Style;
import com.rethinkj.ui.editor.CodeEditor;
import com.rethinkj.ui.json.Json;
import com.rethinkj.ui.kit.Badge;
import com.rethinkj.ui.kit.Button;
import com.rethinkj.ui.kit.Callout;
import com.rethinkj.ui.kit.Card;
import com.rethinkj.ui.kit.Divider;
import com.rethinkj.ui.kit.Icon;
import com.rethinkj.ui.kit.Label;
import com.rethinkj.ui.kit.Progress;
import com.rethinkj.ui.kit.Properties;
import com.rethinkj.ui.kit.Segmented;
import com.rethinkj.ui.kit.Split;
import com.rethinkj.ui.kit.Symbol;
import com.rethinkj.ui.kit.Theme;
import com.rethinkj.ui.kit.Tooltip;
import com.rethinkj.ui.kit.Tree;
import dev.hoori.db.core.sql.Explain;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Execution plan viewer for a console output: summary header with diagnostic badges, master-detail
 * plan tree with bottleneck share visualization and grouped Node Inspector, plus Text and formatted
 * Raw JSON views with clipboard copy.
 */
final class PlanView {

  enum Mode {
    PLAN("Plan"),
    TEXT("Text"),
    RAW("Raw");

    final String label;

    Mode(String label) {
      this.label = label;
    }
  }

  private static final Split.Position DEFAULT_SPLIT = Split.Position.share(0.58f);
  private static final String MS = "%.2f ms";
  private static final String COST = "%.2f";
  private static final String COUNT = "%,d";
  private static final String PERCENT = "%.1f%%";

  /** Mutable UI state of one execution plan output. */
  static final class State {
    Mode mode = Mode.PLAN;
    String selectedKey = "0";
    Split.Position split = DEFAULT_SPLIT;
    final Set<String> closedNodes = new HashSet<>();
    final CodeEditor.State textEditor = new CodeEditor.State().readOnly(true);
    final CodeEditor.State rawEditor = new CodeEditor.State().readOnly(true);
    final Button.Copied copied = new Button.Copied();
  }

  private record PlanItem(String key, Explain.Node node) {}

  private PlanView() {}

  /** Builds the full execution plan view (header, Plan/Text/Raw body, footer). */
  static El view(
      App<dev.hoori.db.app.State> app,
      Explain.Plan plan,
      State state,
      String statement,
      boolean rolledBack,
      El pin,
      Consumer<String> say) {
    Theme t = Theme.CURRENT.get();
    var rootItem = new PlanItem("0", plan.root());
    var hottest = findHottest(rootItem);
    var header = header(plan, state, hottest, rolledBack);
    El body = switch (state.mode) {
      case PLAN -> masterDetail(app, rootItem, state);
      case TEXT ->
        CodeEditor.embedded(CodeEditor.codeEditor(app, plan.asText(), state.textEditor, null, null)
                .key("plan-text")
                .label("Execution plan text"))
            .grow(1);
      case RAW ->
        CodeEditor.embedded(CodeEditor.codeEditor(
                    app, plan.formattedRaw(), state.rawEditor, plan.json() ? Json.of() : null, null)
                .key("plan-raw")
                .label("Raw execution plan"))
            .grow(1);
    };
    var copyLabel = copyLabel(state.mode, plan);
    var copyText = state.mode == Mode.TEXT ? plan.asText() : plan.formattedRaw();
    El copy = Tooltip.tooltip(
        Button.icon(Button.Variant.GHOST, Symbol.COPY, copyLabel, () -> {
              app.clipboard().write(copyText);
              say.accept(copyLabel + " copied");
            })
            .key("copy-plan"),
        copyLabel);
    var actions =
        row().gap(t.space().xs()).align(Style.Align.CENTER).child(copy).child(pin);
    return col()
        .grow(1)
        .minSize(0, 0)
        .child(header)
        .child(Divider.divider())
        .child(body)
        .child(Card.footer(
            Label.label(Label.Variant.MUTED, ConsoleTab.brief(statement)).ellipsis(),
            switcher(state),
            actions));
  }

  private static String copyLabel(Mode mode, Explain.Plan plan) {
    if (mode == Mode.TEXT) {
      return "Copy plan text";
    }
    return plan.json() ? "Copy plan JSON" : "Copy plan";
  }

  private static El header(Explain.Plan plan, State state, PlanItem hottest, boolean rolledBack) {
    Theme t = Theme.CURRENT.get();
    var header = row()
        .padding(t.space().s(), t.space().xl())
        .gap(t.space().m())
        .align(Style.Align.CENTER)
        .shrink(0)
        .child(Icon.icon(Symbol.FLASH, Icon.Variant.ACCENT))
        .child(Label.label(plan.summary()).key("plan-summary").grow(1).ellipsis());
    if (plan.analyzed()) {
      header.child(Badge.badge(Badge.Kind.ACCENT, "Analyzed").key("plan-analyzed"));
    }
    if (rolledBack) {
      header.child(Badge.badge(Badge.Kind.NEUTRAL, "Rolled back").key("plan-rolled-back"));
    }
    var findingSummary = plan.findingSummary();
    if (findingSummary != null) {
      header.child(Badge.badge(
          plan.maxSeverity() == Explain.Severity.CRITICAL ? Badge.Kind.DANGER : Badge.Kind.WARNING,
          findingSummary));
    }
    if (state.mode == Mode.PLAN
        && hottest != null
        && hottest.node().primaryShare() != null
        && hottest.node().primaryShare() >= 0.25
        && !hottest.key().equals(state.selectedKey)) {
      header.child(Button.button(
              Button.Variant.GHOST, "Jump to hotspot", () -> selectAndExpand(state, hottest.key()))
          .key("plan-hotspot"));
    }
    return header;
  }

  private static El masterDetail(App<dev.hoori.db.app.State> app, PlanItem rootItem, State state) {
    Theme t = Theme.CURRENT.get();
    var selected = findByKey(rootItem, state.selectedKey);
    if (selected == null) {
      selected = rootItem;
      state.selectedKey = rootItem.key();
    }
    El tree = planTree(rootItem, selected, state);
    El inspector = inspector(app, selected.node(), state);
    return Split.split(
            Split.Direction.ROW,
            state.split,
            DEFAULT_SPLIT,
            pos -> state.split = pos,
            tree,
            10 * t.size().control(),
            inspector,
            10 * t.size().control())
        .key("plan-split")
        .grow(1);
  }

  private static El planTree(PlanItem rootItem, PlanItem selected, State state) {
    var model = new Tree.Model<PlanItem>() {
      @Override
      public List<PlanItem> roots() {
        return List.of(rootItem);
      }

      @Override
      public Tree.Children<PlanItem> children(PlanItem item) {
        var kids = item.node().children();
        var list = new ArrayList<PlanItem>(kids.size());
        for (int i = 0; i < kids.size(); i++) {
          list.add(new PlanItem(item.key() + "." + i, kids.get(i)));
        }
        return Tree.ready(list);
      }

      @Override
      public boolean isLeaf(PlanItem item) {
        return item.node().children().isEmpty();
      }

      @Override
      public String label(PlanItem item) {
        return item.node().title();
      }

      @Override
      public El icon(PlanItem item) {
        var severity = item.node().maxSeverity();
        if (severity == Explain.Severity.CRITICAL) {
          return Icon.icon(Symbol.ERROR_CIRCLE, Icon.Variant.DANGER);
        }
        if (severity == Explain.Severity.WARNING) {
          return Icon.icon(Symbol.WARNING, Icon.Variant.WARNING);
        }
        var share = item.node().primaryShare();
        if (share != null && share >= 0.35) {
          return Icon.icon(Symbol.FLASH, Icon.Variant.ACCENT);
        }
        return Icon.icon(Symbol.FLASH, Icon.Variant.MUTED);
      }

      @Override
      public String detail(PlanItem item) {
        return item.node().metrics();
      }

      @Override
      public String key(PlanItem item) {
        return item.key();
      }
    };
    return Tree.tree(
            model,
            new Tree.Options<PlanItem>()
                .select(selected, item -> state.selectedKey = item.key())
                .open(item -> !state.closedNodes.contains(item.key()), (item, open) -> {
                  if (open) {
                    state.closedNodes.remove(item.key());
                  } else {
                    state.closedNodes.add(item.key());
                  }
                }))
        .key("plan-tree")
        .label("Execution plan")
        .grow(1);
  }

  private static El inspector(App<dev.hoori.db.app.State> app, Explain.Node node, State state) {
    Theme t = Theme.CURRENT.get();
    var content = col().padding(t.space().m(), t.space().xl()).gap(t.space().m());
    content.child(Label.label(Label.Variant.HEADING, node.title()).wrapText());

    var share = node.primaryShare();
    if (share != null) {
      String shareTitle = node.timeShare() != null ? "Self time share" : "Self cost share";
      content.child(Progress.labeled(shareTitle, share, shareValue(node, share), shareBar(share))
          .key("plan-share"));
    }

    for (var finding : node.findings()) {
      var kind = finding.severity() == Explain.Severity.CRITICAL
          ? Callout.Kind.DANGER
          : Callout.Kind.WARNING;
      content.child(Callout.callout(kind, finding.title(), finding.detail()));
    }

    var groups = propertyGroups(node);
    if (!groups.isEmpty()) {
      content.child(Properties.groups(groups, app.clipboard(), state.copied));
    }

    return col()
        .key("plan-inspector")
        .label("Node details")
        .grow(1)
        .minSize(0, 0)
        .child(content.scroll().grow(1).minSize(0, 0));
  }

  // The share with the self time it is of, else the self cost.
  private static String shareValue(Explain.Node node, double share) {
    var percent = String.format(Locale.ROOT, PERCENT, share * 100.0);
    if (node.timeShare() != null && node.selfTimeMs() != null) {
      return percent + String.format(Locale.ROOT, " · " + MS, node.selfTimeMs());
    }
    if (node.selfCost() != null) {
      return percent + String.format(Locale.ROOT, " · %.1f", node.selfCost());
    }
    return percent;
  }

  private static Progress.State shareBar(double share) {
    if (share >= 0.50) {
      return Progress.State.ERROR;
    }
    return share >= 0.25 ? Progress.State.PAUSED : Progress.State.NORMAL;
  }

  private static List<Properties.Group> propertyGroups(Explain.Node node) {
    var groups = new ArrayList<Properties.Group>();
    addGroup(groups, "Timing & Cost", timingAndCost(node));
    addGroup(groups, "Rows", rows(node));
    var buffers = node.buffers();
    if (buffers != null && buffers.any()) {
      addGroup(groups, "Buffers", buffers(buffers));
    }
    var byGroup = new LinkedHashMap<String, List<Properties.Property>>();
    for (var d : node.details()) {
      byGroup
          .computeIfAbsent(d.group(), _ -> new ArrayList<>())
          .add(Properties.property(d.name(), d.value()));
    }
    for (var entry : byGroup.entrySet()) {
      groups.add(Properties.group(entry.getKey(), entry.getValue()));
    }
    return groups;
  }

  private static void addGroup(
      List<Properties.Group> groups, String title, List<Properties.Property> properties) {
    if (!properties.isEmpty()) {
      groups.add(Properties.group(title, properties));
    }
  }

  // A property of the value in the format, where there is a value.
  private static void add(
      List<Properties.Property> into, String name, String format, Object value) {
    if (value != null) {
      into.add(Properties.property(name, String.format(Locale.ROOT, format, value)));
    }
  }

  private static List<Properties.Property> timingAndCost(Explain.Node node) {
    var timingCost = new ArrayList<Properties.Property>();
    add(timingCost, "Self time", MS, node.selfTimeMs());
    add(timingCost, "Total time", MS, node.actualTimeMs());
    add(timingCost, "Startup time", MS, node.actualStartupTimeMs());
    add(timingCost, "Self cost", COST, node.selfCost());
    add(timingCost, "Total cost", COST, node.totalCost());
    add(timingCost, "Startup cost", COST, node.startupCost());
    return timingCost;
  }

  private static List<Properties.Property> rows(Explain.Node node) {
    var rows = new ArrayList<Properties.Property>();
    add(rows, "Estimated rows", COUNT, node.planRows());
    if (node.actualRows() != null) {
      var total = node.totalActualRows();
      var text = node.actualLoops() != null && node.actualLoops() > 1
          ? String.format(Locale.ROOT, "%,d (%,.2f / loop)", total, node.actualRows())
          : String.format(Locale.ROOT, COUNT, total);
      rows.add(Properties.property("Actual rows", text));
    }
    add(rows, "Loops", COUNT, node.actualLoops());
    if (node.planRows() != null && node.actualRows() != null) {
      var ratioText = estimateAccuracy(node.planRows(), node.actualRows());
      if (ratioText != null) {
        rows.add(Properties.property("Estimate accuracy", ratioText));
      }
    }
    add(rows, "Removed by filter", COUNT, node.rowsRemovedByFilter());
    add(rows, "Filtered", PERCENT, node.filteredPercent());
    if (node.planWidth() != null) {
      rows.add(Properties.property("Row width", node.planWidth() + " bytes"));
    }
    return rows;
  }

  static List<Properties.Property> buffers(Explain.Buffers buffers) {
    var bufProps = new ArrayList<Properties.Property>();
    if (buffers.cacheHitRatio() != null) {
      add(bufProps, "Cache hit ratio", PERCENT, buffers.cacheHitRatio() * 100);
    }
    addBlocks(bufProps, "Shared hit", buffers.sharedHit());
    addBlocks(bufProps, "Shared read", buffers.sharedRead());
    addBlocks(bufProps, "Shared dirtied", buffers.sharedDirtied());
    addBlocks(bufProps, "Shared written", buffers.sharedWritten());
    addBlocks(bufProps, "Local hit", buffers.localHit());
    addBlocks(bufProps, "Local read", buffers.localRead());
    addBlocks(bufProps, "Temp read", buffers.tempRead());
    addBlocks(bufProps, "Temp written", buffers.tempWritten());
    return bufProps;
  }

  private static void addBlocks(List<Properties.Property> into, String name, long blocks) {
    if (blocks > 0) {
      add(into, name, "%,d blocks", blocks);
    }
  }

  // Per loop, unrounded: an average below one row, as 0.1, is compared as it is; no row at all
  // counts as one.
  static String estimateAccuracy(double est, double act) {
    if (est == act) {
      return "Exact";
    }
    double floor = Math.min(1.0, Math.min(est > 0 ? est : 1.0, act > 0 ? act : 1.0));
    double e = Math.max(floor, est);
    double a = Math.max(floor, act);
    double ratio = Math.max(a / e, e / a);
    if (ratio < 2.0) {
      return "Accurate";
    }
    return String.format(
        Locale.ROOT, "%.1f× %s", ratio, act > est ? "underestimated" : "overestimated");
  }

  private static El switcher(State state) {
    return Segmented.segmented(
            List.of(Mode.values()), state.mode, m -> m.label, choice -> state.mode = choice)
        .key("plan-mode")
        .label("Plan view");
  }

  private static PlanItem findByKey(PlanItem item, String key) {
    if (item.key().equals(key)) {
      return item;
    }
    var kids = item.node().children();
    for (int i = 0; i < kids.size(); i++) {
      var found = findByKey(new PlanItem(item.key() + "." + i, kids.get(i)), key);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  private static PlanItem findHottest(PlanItem item) {
    PlanItem best = item;
    double bestShare = shareOf(item.node());
    var kids = item.node().children();
    for (int i = 0; i < kids.size(); i++) {
      var candidate = findHottest(new PlanItem(item.key() + "." + i, kids.get(i)));
      double candShare = shareOf(candidate.node());
      if (candShare > bestShare) {
        best = candidate;
        bestShare = candShare;
      }
    }
    return best;
  }

  private static double shareOf(Explain.Node node) {
    var s = node.primaryShare();
    return s == null ? -1.0 : s;
  }

  private static void selectAndExpand(State state, String key) {
    state.selectedKey = key;
    // Ensure every ancestor is open so the node is visible in the tree.
    int dot = key.lastIndexOf('.');
    while (dot > 0) {
      key = key.substring(0, dot);
      state.closedNodes.remove(key);
      dot = key.lastIndexOf('.');
    }
  }
}
