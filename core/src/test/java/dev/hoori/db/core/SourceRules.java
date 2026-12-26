package dev.hoori.db.core;

import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.BreakTree;
import com.sun.source.tree.CaseTree;
import com.sun.source.tree.CatchTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ConstantCaseLabelTree;
import com.sun.source.tree.ContinueTree;
import com.sun.source.tree.DoWhileLoopTree;
import com.sun.source.tree.EnhancedForLoopTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.ForLoopTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.IfTree;
import com.sun.source.tree.ImportTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.PatternCaseLabelTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.SwitchExpressionTree;
import com.sun.source.tree.SwitchTree;
import com.sun.source.tree.ThrowTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.tree.WhileLoopTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.lang.model.element.Modifier;
import javax.tools.ToolProvider;

/**
 * Rules for a module's Java sources that the compiler does not check, read from javac's syntax
 * trees: the SonarCloud rules that new code breaks most often, checked here so that {@code mvn
 * verify} fails before a pull request does, and rules of HooriDB's own. SonarCloud stays the gate
 * for the rules it alone checks (S6878, S1172, S1130) and counts some a little differently, so
 * this is the stricter or the equal of it where both check.
 *
 * <p>What the code held when a rule came is listed in the module's {@code
 * src/test/resources/source-rules-baseline.txt}, one line per finding, which may only shrink: a
 * finding not listed fails, and so does a line whose finding is gone, until it is deleted. CI
 * refuses a pull request that adds a line to it.
 */
public final class SourceRules {

  /** The baseline of a module, as a path under its folder. */
  public static final String BASELINE = "src/test/resources/source-rules-baseline.txt";

  private static final int COMPLEXITY = 15;
  private static final int PACKAGE_TYPES = 20;
  private static final int LITERAL_LENGTH = 5;
  private static final int LITERAL_TIMES = 3;

  private static final Set<String> PROVIDERS =
      Set.of("POSTGRESQL", "MARIADB", "MYSQL", "MONGODB", "SQLITE", "H2");

  /** Where code names a provider: its dialect and the few places that map each one. */
  private static final List<String> NAMES_PROVIDERS = List.of(
      "core/src/main/java/dev/hoori/db/core/dialect/",
      "core/src/main/java/dev/hoori/db/core/connection/Provider.java",
      "core/src/main/java/dev/hoori/db/core/sql/Functions.java",
      "app/src/main/java/dev/hoori/db/app/Syntax.java",
      "app/src/main/java/dev/hoori/db/app/ConnectionDialog.java");

  private static final String MONGO_BRIDGE = "core/src/main/java/dev/hoori/db/core/document/mongo/";

  private static final Set<String> STATEMENTS =
      Set.of("createStatement", "prepareStatement", "prepareCall");

  /** British spellings, as whole words of text or parts of names; their American forms are used. */
  private static final Set<String> BRITISH = Set.of(
      "colour",
      "colours",
      "coloured",
      "colouring",
      "grey",
      "greys",
      "greyed",
      "behaviour",
      "behaviours",
      "favour",
      "favourite",
      "honour",
      "labour",
      "neighbour",
      "neighbours",
      "centre",
      "centres",
      "centred",
      "licence",
      "licences",
      "defence",
      "catalogue",
      "catalogues",
      "dialogue",
      "dialogues",
      "analyse",
      "analysed",
      "analysing",
      "initialise",
      "initialised",
      "initialises",
      "initialising",
      "organise",
      "organised",
      "recognise",
      "recognised",
      "serialise",
      "serialised",
      "serialises",
      "serialising",
      "normalise",
      "normalised",
      "normalises",
      "normalising",
      "customise",
      "customised",
      "optimise",
      "optimised",
      "summarise",
      "summarised",
      "prioritise",
      "finalise",
      "finalised",
      "synchronise",
      "synchronised",
      "visualise",
      "minimise",
      "minimised",
      "maximise",
      "maximised",
      "utilise",
      "authorise",
      "authorised",
      "artefact",
      "artefacts",
      "labelled",
      "labelling",
      "modelling",
      "travelled",
      "whilst",
      "amongst");

  // Split a name at a lower-to-upper transition, keeping a run of capitals together.
  private static final Pattern WORD = Pattern.compile("[A-Z]+[a-z]*|[a-z]+");

  private static final Map<String, String> HINTS = new TreeMap<>();

  static {
    HINTS.put("S3776", "cognitive complexity over 15: move nesting or branches into methods");
    HINTS.put("S3358", "a ternary inside another: make the inner one a statement or a method");
    HINTS.put("S112", "a generic exception thrown: throw a specific one of the JDK or our own");
    HINTS.put("S1192", "a string literal used 3 times or more: make it a constant");
    HINTS.put("S135", "a loop with more than one break or continue");
    HINTS.put("S1168", "null returned for a collection or an array: return an empty one");
    HINTS.put("S1186", "an empty method: say why in a comment inside it");
    HINTS.put("S6126", "text of several lines joined with +: use a text block");
    HINTS.put("S1117", "a local variable named as a field of its class");
    HINTS.put("S1845", "a method named as a field of its class in another case");
    HINTS.put("S6916", "a lone if at the top of a pattern case: use a when guard");
    HINTS.put("S7467", "an unused catch or lambda parameter: name it _");
    HINTS.put(
        "S6539", "a class using more than 20 types of its own package: move some into a type");
    HINTS.put("S2925", "Thread.sleep in a test: wait on a gate, await or a condition");
    HINTS.put(
        "providers", "a provider named outside its dialect: ask provider.dialect() for a trait");
    HINTS.put(
        "journal", "a JDBC statement made where Journal is not named: send it through Journal");
    HINTS.put("mongo", "the MongoDB driver named outside the bridge, or in MongoBridge itself");
    HINTS.put("english", "a British spelling: write American English");
  }

  private SourceRules() {}

  /**
   * The problems of the module in a folder: findings its baseline does not list and lines of the
   * baseline whose finding is gone, each on a line of its own, or none.
   */
  public static List<String> problems(Path module) {
    var found = findings(module.toAbsolutePath().normalize());
    var baselineFile = module.resolve(BASELINE);
    var listed = new HashMap<String, Integer>();
    for (var line : read(baselineFile)) {
      if (!line.isBlank() && !line.startsWith("#")) {
        listed.merge(line.strip(), 1, Integer::sum);
      }
    }
    var problems = new ArrayList<String>();
    var counts = new HashMap<String, Integer>();
    for (var finding : found) {
      var seen = counts.merge(finding.key(), 1, Integer::sum);
      if (seen > listed.getOrDefault(finding.key(), 0)) {
        problems.add(
            finding.where() + ": " + HINTS.get(finding.rule()) + " [" + finding.key() + "]");
      }
    }
    listed.forEach((key, times) -> {
      for (int i = counts.getOrDefault(key, 0); i < times; i++) {
        problems.add(BASELINE + ": no longer found, delete the line [" + key + "]");
      }
    });
    return problems;
  }

  /** A finding: its rule, the key that the baseline lists it by and where it is. */
  record Finding(String rule, String key, String where) {}

  static List<Finding> findings(Path module) {
    var root = module.getParent();
    var files = new ArrayList<Path>();
    for (var part : List.of("src/main/java", "src/test/java")) {
      var dir = module.resolve(part);
      if (Files.isDirectory(dir)) {
        try (Stream<Path> walk = Files.walk(dir)) {
          walk.filter(p -> p.toString().endsWith(".java")).forEach(files::add);
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
      }
    }
    var compiler = ToolProvider.getSystemJavaCompiler();
    var manager = compiler.getStandardFileManager(null, null, null);
    var task = (JavacTask) compiler.getTask(
        null,
        manager,
        _ -> {
          // Only the syntax is read; what does not resolve does not matter here.
        },
        List.of("-proc:none"),
        null,
        manager.getJavaFileObjectsFromPaths(files));
    Iterable<? extends CompilationUnitTree> units;
    try {
      units = task.parse();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    var types = new HashMap<String, Set<String>>();
    for (var unit : units) {
      for (var type : unit.getTypeDecls()) {
        if (type instanceof ClassTree c) {
          types
              .computeIfAbsent(packageOf(unit), _ -> new HashSet<>())
              .add(c.getSimpleName().toString());
        }
      }
    }
    var findings = new ArrayList<Finding>();
    var positions = Trees.instance(task).getSourcePositions();
    for (var unit : units) {
      var path =
          root.relativize(Path.of(unit.getSourceFile().toUri())).toString().replace('\\', '/');
      var test = path.contains("/src/test/");
      var unitTypes = test ? Set.<String>of() : types.getOrDefault(packageOf(unit), Set.of());
      new Unit(unit, path, test, unitTypes, positions, findings).check();
    }
    return findings;
  }

  private static String packageOf(CompilationUnitTree unit) {
    return unit.getPackageName() == null ? "" : unit.getPackageName().toString();
  }

  private static List<String> read(Path file) {
    try {
      return Files.exists(file) ? Files.readAllLines(file) : List.of();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static ExpressionTree bare(ExpressionTree e) {
    var inner = e;
    while (inner instanceof ParenthesizedTree p) {
      inner = p.getExpression();
    }
    return inner;
  }

  private static boolean unnamed(String name) {
    return name.isEmpty() || name.equals("_");
  }

  private static boolean names(Tree tree, String name) {
    var found = new boolean[] {false};
    new TreeScanner<Void, Void>() {
      @Override
      public Void visitIdentifier(IdentifierTree id, Void v) {
        found[0] |= id.getName().contentEquals(name);
        return null;
      }
    }.scan(tree, null);
    return found[0];
  }

  /** The checks of one compilation unit. */
  private static final class Unit extends TreeScanner<Void, Void> {

    private final CompilationUnitTree unit;
    private final String path;
    private final boolean test;
    private final Set<String> packageTypes;
    private final SourcePositions positions;
    private final List<Finding> findings;
    private final String text;
    private final Deque<String> classes = new ArrayDeque<>();
    private String member = "";

    Unit(
        CompilationUnitTree unit,
        String path,
        boolean test,
        Set<String> packageTypes,
        SourcePositions positions,
        List<Finding> findings) {
      this.unit = unit;
      this.path = path;
      this.test = test;
      this.packageTypes = packageTypes;
      this.positions = positions;
      this.findings = findings;
      try {
        this.text = unit.getSourceFile().getCharContent(true).toString();
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    }

    void check() {
      if (!path.contains("/SourceRules")) {
        english();
      }
      for (var imported : unit.getImports()) {
        mongo(imported);
      }
      scan(unit, null);
      if (!test && !mentions("Journal")) {
        journal();
      }
    }

    private boolean mentions(String name) {
      return names(unit, name);
    }

    private void add(String rule, Tree tree, String detail) {
      var line = unit.getLineMap().getLineNumber(positions.getStartPosition(unit, tree));
      findings.add(new Finding(rule, rule + " " + path + detail, path + ":" + line));
    }

    private void inMember(String rule, Tree tree) {
      add(rule, tree, "#" + member);
    }

    private void english() {
      var words = WORD.matcher(text);
      while (words.find()) {
        var word = words.group();
        var lower = word.toLowerCase();
        if (BRITISH.contains(lower) && !word.equals(word.toUpperCase())) {
          var line = unit.getLineMap().getLineNumber(words.start());
          findings.add(new Finding("english", "english " + path + " " + lower, path + ":" + line));
        }
      }
    }

    private void mongo(ImportTree imported) {
      var name = imported.getQualifiedIdentifier().toString();
      var driver = name.startsWith("com.mongodb.") || name.startsWith("org.bson.");
      var bridge = path.startsWith(MONGO_BRIDGE) && !path.endsWith("/MongoBridge.java");
      if (driver && !test && !bridge) {
        add("mongo", imported, " " + name);
      }
    }

    private void journal() {
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitMethodInvocation(MethodInvocationTree call, Void v) {
          if (call.getMethodSelect() instanceof MemberSelectTree select
              && STATEMENTS.contains(select.getIdentifier().toString())) {
            add("journal", call, " " + select.getIdentifier());
          }
          return super.visitMethodInvocation(call, v);
        }
      }.scan(unit, null);
    }

    @Override
    public Void visitClass(ClassTree type, Void v) {
      classes.push(type.getSimpleName().toString());
      var outer = member;
      member = String.join(".", classes.reversed());
      if (!test) {
        classRules(type);
      }
      super.visitClass(type, v);
      member = outer;
      classes.pop();
      return null;
    }

    private void classRules(ClassTree type) {
      var fields = new HashSet<String>();
      var methods = new HashSet<String>();
      for (var m : type.getMembers()) {
        if (m instanceof VariableTree field) {
          fields.add(field.getName().toString());
        } else if (m instanceof MethodTree method) {
          methods.add(method.getName().toString());
        }
      }
      for (var method : methods) {
        for (var field : fields) {
          if (!method.equals(field) && method.equalsIgnoreCase(field)) {
            add("S1845", type, "#" + member + " " + method + "/" + field);
          }
        }
      }
      for (var m : type.getMembers()) {
        if (m instanceof MethodTree method
            && method.getBody() != null
            && !method.getModifiers().getFlags().contains(Modifier.STATIC)
            && !method.getName().contentEquals("<init>")) {
          shadows(method, fields);
        }
      }
      if (unit.getTypeDecls().contains(type)) {
        literals(type);
        packageTypes(type);
      }
    }

    private void shadows(MethodTree method, Set<String> fields) {
      var name = member + "." + method.getName();
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitClass(ClassTree inner, Void v) {
          return null;
        }

        @Override
        public Void visitVariable(VariableTree variable, Void v) {
          if (fields.contains(variable.getName().toString())) {
            add("S1117", variable, "#" + name + " " + variable.getName());
          }
          return super.visitVariable(variable, v);
        }
      }.scan(method.getBody(), null);
    }

    private void literals(ClassTree type) {
      var counts = new TreeMap<String, List<Tree>>();
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitAnnotation(AnnotationTree annotation, Void v) {
          return null;
        }

        @Override
        public Void visitLiteral(LiteralTree literal, Void v) {
          var start = (int) positions.getStartPosition(unit, literal);
          if (literal.getValue() instanceof String s
              && s.length() >= LITERAL_LENGTH
              && !text.startsWith("\"\"\"", start)) {
            counts.computeIfAbsent(s, _ -> new ArrayList<>()).add(literal);
          }
          return null;
        }
      }.scan(type, null);
      counts.forEach((literal, uses) -> {
        if (uses.size() >= LITERAL_TIMES) {
          var shown = literal.replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t");
          add("S1192", uses.getFirst(), " \"" + shown + "\"");
        }
      });
    }

    private void packageTypes(ClassTree type) {
      var used = new TreeMap<String, Tree>();
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitIdentifier(IdentifierTree id, Void v) {
          var name = id.getName().toString();
          if (packageTypes.contains(name)) {
            used.putIfAbsent(name, id);
          }
          return null;
        }
      }.scan(type, null);
      used.remove(type.getSimpleName().toString());
      if (used.size() > PACKAGE_TYPES) {
        used.forEach((name, id) -> add("S6539", type, "#" + member + " uses " + name));
      }
    }

    @Override
    public Void visitVariable(VariableTree variable, Void v) {
      if (member.equals(String.join(".", classes.reversed()))
          && variable.getInitializer() != null) {
        var outer = member;
        member = outer + "." + variable.getName();
        super.visitVariable(variable, v);
        member = outer;
        return null;
      }
      return super.visitVariable(variable, v);
    }

    @Override
    public Void visitMethod(MethodTree method, Void v) {
      var outer = member;
      var name = method.getName().contentEquals("<init>")
          ? classes.peek()
          : method.getName().toString();
      member = outer + "." + name;
      if (!test && method.getBody() != null) {
        methodRules(method);
      }
      super.visitMethod(method, v);
      member = outer;
      return null;
    }

    private void methodRules(MethodTree method) {
      var complexity = new Complexity(method.getName().toString());
      complexity.scan(method.getBody(), 0);
      if (complexity.total > COMPLEXITY) {
        inMember("S3776", method);
      }
      var body = method.getBody();
      if (body.getStatements().isEmpty() && !method.getName().contentEquals("<init>")) {
        var start = (int) positions.getStartPosition(unit, body);
        var end = (int) positions.getEndPosition(unit, body);
        var inside = text.substring(start, end);
        if (!inside.contains("//") && !inside.contains("/*")) {
          inMember("S1186", method);
        }
      }
      if (method.getReturnType() != null && returnsMany(method.getReturnType())) {
        nullReturns(body);
      }
    }

    private static boolean returnsMany(Tree type) {
      var name = type.toString();
      return type.getKind() == Tree.Kind.ARRAY_TYPE
          || name.matches(
              "(List|Set|Map|Collection|SequencedCollection|SequencedSet|SequencedMap|SortedSet"
                  + "|SortedMap|NavigableSet|NavigableMap)(<.*)?");
    }

    private void nullReturns(BlockTree body) {
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitLambdaExpression(LambdaExpressionTree lambda, Void v) {
          return null;
        }

        @Override
        public Void visitClass(ClassTree type, Void v) {
          return null;
        }

        @Override
        public Void visitReturn(ReturnTree ret, Void v) {
          if (ret.getExpression() != null
              && bare(ret.getExpression()).getKind() == Tree.Kind.NULL_LITERAL) {
            inMember("S1168", ret);
          }
          return null;
        }
      }.scan(body, null);
    }

    @Override
    public Void visitMemberSelect(MemberSelectTree select, Void v) {
      if (!test
          && select.getExpression() instanceof IdentifierTree owner
          && owner.getName().contentEquals("Provider")
          && PROVIDERS.contains(select.getIdentifier().toString())
          && NAMES_PROVIDERS.stream().noneMatch(path::startsWith)) {
        add("providers", select, " " + select);
      }
      return super.visitMemberSelect(select, v);
    }

    @Override
    public Void visitCase(CaseTree c, Void v) {
      if (!test) {
        caseRules(c);
      }
      return super.visitCase(c, v);
    }

    private void caseRules(CaseTree c) {
      for (var label : c.getLabels()) {
        if (label instanceof ConstantCaseLabelTree constant
            && constant.getConstantExpression() instanceof IdentifierTree id
            && PROVIDERS.contains(id.getName().toString())
            && NAMES_PROVIDERS.stream().noneMatch(path::startsWith)) {
          add("providers", c, " " + id.getName());
        }
      }
      var pattern = c.getLabels().stream().anyMatch(PatternCaseLabelTree.class::isInstance);
      if (pattern && c.getGuard() == null && loneIf(c)) {
        inMember("S6916", c);
      }
    }

    private static boolean loneIf(CaseTree c) {
      StatementTree only = null;
      if (c.getBody() instanceof BlockTree block && block.getStatements().size() == 1) {
        only = block.getStatements().getFirst();
      } else if (c.getBody() instanceof StatementTree statement) {
        only = statement;
      } else if (c.getStatements() != null && c.getStatements().size() == 1) {
        only = c.getStatements().getFirst();
      }
      return only instanceof IfTree lone && lone.getElseStatement() == null;
    }

    @Override
    public Void visitConditionalExpression(ConditionalExpressionTree ternary, Void v) {
      if (!test
          && Stream.of(
                  ternary.getCondition(), ternary.getTrueExpression(), ternary.getFalseExpression())
              .anyMatch(e -> bare(e) instanceof ConditionalExpressionTree)) {
        inMember("S3358", ternary);
      }
      return super.visitConditionalExpression(ternary, v);
    }

    @Override
    public Void visitThrow(ThrowTree thrown, Void v) {
      if (!test
          && thrown.getExpression() instanceof NewClassTree created
          && created
              .getIdentifier()
              .toString()
              .matches("(java\\.lang\\.)?(RuntimeException|Exception|Throwable|Error)")) {
        inMember("S112", thrown);
      }
      return super.visitThrow(thrown, v);
    }

    @Override
    public Void visitCatch(CatchTree caught, Void v) {
      var name = caught.getParameter().getName().toString();
      if (!test && !unnamed(name) && !names(caught.getBlock(), name)) {
        inMember("S7467", caught);
      }
      return super.visitCatch(caught, v);
    }

    @Override
    public Void visitLambdaExpression(LambdaExpressionTree lambda, Void v) {
      if (!test) {
        for (var parameter : lambda.getParameters()) {
          var name = parameter.getName().toString();
          if (!unnamed(name) && !names(lambda.getBody(), name)) {
            inMember("S7467", lambda);
          }
        }
      }
      return super.visitLambdaExpression(lambda, v);
    }

    @Override
    public Void visitMethodInvocation(MethodInvocationTree call, Void v) {
      if (test && call.getMethodSelect().toString().equals("Thread.sleep")) {
        inMember("S2925", call);
      }
      return super.visitMethodInvocation(call, v);
    }

    @Override
    public Void visitBinary(BinaryTree binary, Void v) {
      if (!test
          && binary.getKind() == Tree.Kind.PLUS
          && lastLiteral(binary.getLeftOperand()) instanceof String left
          && left.contains("\n")
          && lastLiteral(binary.getRightOperand()) != null
          && line(binary.getLeftOperand()) != line(binary.getRightOperand())) {
        inMember("S6126", binary);
      }
      return super.visitBinary(binary, v);
    }

    private long line(Tree tree) {
      return unit.getLineMap().getLineNumber(positions.getStartPosition(unit, tree));
    }

    private static String lastLiteral(ExpressionTree e) {
      var inner = bare(e);
      if (inner instanceof LiteralTree literal && literal.getValue() instanceof String s) {
        return s;
      }
      if (inner instanceof BinaryTree b && b.getKind() == Tree.Kind.PLUS) {
        return lastLiteral(b.getRightOperand());
      }
      return null;
    }

    @Override
    public Void visitWhileLoop(WhileLoopTree loop, Void v) {
      jumps(loop, loop.getStatement());
      return super.visitWhileLoop(loop, v);
    }

    @Override
    public Void visitDoWhileLoop(DoWhileLoopTree loop, Void v) {
      jumps(loop, loop.getStatement());
      return super.visitDoWhileLoop(loop, v);
    }

    @Override
    public Void visitForLoop(ForLoopTree loop, Void v) {
      jumps(loop, loop.getStatement());
      return super.visitForLoop(loop, v);
    }

    @Override
    public Void visitEnhancedForLoop(EnhancedForLoopTree loop, Void v) {
      jumps(loop, loop.getStatement());
      return super.visitEnhancedForLoop(loop, v);
    }

    private void jumps(Tree loop, StatementTree body) {
      if (!test && new Jumps(false).count(body) > 1) {
        inMember("S135", loop);
      }
    }
  }

  /** The unlabeled breaks and continues that leave or go on with one loop, as S135 counts them. */
  private static final class Jumps extends TreeScanner<Void, Void> {

    private final boolean inSwitch;
    private int count;

    Jumps(boolean inSwitch) {
      this.inSwitch = inSwitch;
    }

    int count(Tree body) {
      scan(body, null);
      return count;
    }

    @Override
    public Void visitBreak(BreakTree jump, Void v) {
      if (!inSwitch && jump.getLabel() == null) {
        count++;
      }
      return null;
    }

    @Override
    public Void visitContinue(ContinueTree jump, Void v) {
      if (jump.getLabel() == null) {
        count++;
      }
      return null;
    }

    @Override
    public Void visitSwitch(SwitchTree s, Void v) {
      var inner = new Jumps(true);
      inner.scan(s.getCases(), null);
      count += inner.count;
      return null;
    }

    @Override
    public Void visitWhileLoop(WhileLoopTree loop, Void v) {
      return null;
    }

    @Override
    public Void visitDoWhileLoop(DoWhileLoopTree loop, Void v) {
      return null;
    }

    @Override
    public Void visitForLoop(ForLoopTree loop, Void v) {
      return null;
    }

    @Override
    public Void visitEnhancedForLoop(EnhancedForLoopTree loop, Void v) {
      return null;
    }

    @Override
    public Void visitLambdaExpression(LambdaExpressionTree lambda, Void v) {
      return null;
    }

    @Override
    public Void visitClass(ClassTree type, Void v) {
      return null;
    }
  }

  /** A method's cognitive complexity, as SonarCloud's S3776 counts it, with the nesting passed. */
  private static final class Complexity extends TreeScanner<Void, Integer> {

    private final String method;
    private int total;

    Complexity(String method) {
      this.method = method;
    }

    private void nested(Tree tree, int nesting) {
      total += 1 + nesting;
      scan(tree, nesting + 1);
    }

    @Override
    public Void visitIf(IfTree branch, Integer nesting) {
      total += 1 + nesting;
      scan(branch.getCondition(), nesting);
      scan(branch.getThenStatement(), nesting + 1);
      var rest = branch.getElseStatement();
      while (rest instanceof IfTree next) {
        total++;
        scan(next.getCondition(), nesting);
        scan(next.getThenStatement(), nesting + 1);
        rest = next.getElseStatement();
      }
      if (rest != null) {
        total++;
        scan(rest, nesting + 1);
      }
      return null;
    }

    @Override
    public Void visitConditionalExpression(ConditionalExpressionTree ternary, Integer nesting) {
      total += 1 + nesting;
      scan(ternary.getCondition(), nesting);
      scan(ternary.getTrueExpression(), nesting + 1);
      scan(ternary.getFalseExpression(), nesting + 1);
      return null;
    }

    @Override
    public Void visitSwitch(SwitchTree s, Integer nesting) {
      scan(s.getExpression(), nesting);
      total += 1 + nesting;
      scan(s.getCases(), nesting + 1);
      return null;
    }

    @Override
    public Void visitSwitchExpression(SwitchExpressionTree s, Integer nesting) {
      scan(s.getExpression(), nesting);
      total += 1 + nesting;
      scan(s.getCases(), nesting + 1);
      return null;
    }

    @Override
    public Void visitForLoop(ForLoopTree loop, Integer nesting) {
      scan(loop.getInitializer(), nesting);
      scan(loop.getCondition(), nesting);
      scan(loop.getUpdate(), nesting);
      nested(loop.getStatement(), nesting);
      return null;
    }

    @Override
    public Void visitEnhancedForLoop(EnhancedForLoopTree loop, Integer nesting) {
      scan(loop.getExpression(), nesting);
      nested(loop.getStatement(), nesting);
      return null;
    }

    @Override
    public Void visitWhileLoop(WhileLoopTree loop, Integer nesting) {
      scan(loop.getCondition(), nesting);
      nested(loop.getStatement(), nesting);
      return null;
    }

    @Override
    public Void visitDoWhileLoop(DoWhileLoopTree loop, Integer nesting) {
      scan(loop.getCondition(), nesting);
      nested(loop.getStatement(), nesting);
      return null;
    }

    @Override
    public Void visitCatch(CatchTree caught, Integer nesting) {
      nested(caught.getBlock(), nesting);
      return null;
    }

    @Override
    public Void visitLambdaExpression(LambdaExpressionTree lambda, Integer nesting) {
      scan(lambda.getBody(), nesting + 1);
      return null;
    }

    @Override
    public Void visitClass(ClassTree type, Integer nesting) {
      scan(type.getMembers(), nesting + 1);
      return null;
    }

    @Override
    public Void visitBreak(BreakTree jump, Integer nesting) {
      if (jump.getLabel() != null) {
        total++;
      }
      return null;
    }

    @Override
    public Void visitContinue(ContinueTree jump, Integer nesting) {
      if (jump.getLabel() != null) {
        total++;
      }
      return null;
    }

    @Override
    public Void visitBinary(BinaryTree binary, Integer nesting) {
      if (!logical(binary)) {
        return super.visitBinary(binary, nesting);
      }
      var operators = new ArrayList<Tree.Kind>();
      flatten(binary, operators, nesting);
      Tree.Kind last = null;
      for (var operator : operators) {
        if (operator != last) {
          total++;
        }
        last = operator;
      }
      return null;
    }

    private static boolean logical(ExpressionTree e) {
      return e.getKind() == Tree.Kind.CONDITIONAL_AND || e.getKind() == Tree.Kind.CONDITIONAL_OR;
    }

    private void flatten(ExpressionTree e, List<Tree.Kind> operators, int nesting) {
      if (e instanceof BinaryTree b && logical(b)) {
        flatten(b.getLeftOperand(), operators, nesting);
        operators.add(b.getKind());
        flatten(b.getRightOperand(), operators, nesting);
      } else {
        scan(e, nesting);
      }
    }

    @Override
    public Void visitMethodInvocation(MethodInvocationTree call, Integer nesting) {
      if (call.getMethodSelect() instanceof IdentifierTree id
          && id.getName().contentEquals(method)) {
        total++;
      }
      return super.visitMethodInvocation(call, nesting);
    }
  }
}
