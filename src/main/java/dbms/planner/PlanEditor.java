package dbms.planner;

import dbms.data.Column;
import dbms.data.Database;
import dbms.data.Table;
import dbms.parser.ast.*;
import dbms.planner.plan.*;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

/** Immutable, rule-based edits of executable SELECT plans. Never evaluates rows to decide legality. */
public final class PlanEditor {
    private final CostBasedPlanner costs = new CostBasedPlanner();

    public record Choice(String label, Plan plan, double cost, String reason) {
        public boolean available() { return reason.isEmpty(); }
    }

    public static boolean editable(Plan plan) {
        if (plan == null) return false;
        if (plan instanceof ScanPlan || plan instanceof IndexScanPlan) return true;
        List<Plan> inputs = children(plan);
        return !inputs.isEmpty() && inputs.stream().allMatch(PlanEditor::editable);
    }

    public List<Choice> implementations(Plan root, Plan selected, Database database) {
        List<Choice> choices = new ArrayList<>();
        if (selected instanceof JoinPlan join) {
            for (JoinMethod method : JoinMethod.values()) {
                for (boolean leftFirst : method == JoinMethod.MERGE ? List.of(true) : List.of(true, false)) {
                    String label = switch (method) {
                        case NESTED_LOOP -> "Nested loop, read ";
                        case INDEX_NESTED_LOOP -> "Index nested loop, read ";
                        case HASH -> "Hash join, build ";
                        case MERGE -> "Merge join";
                    };
                    if (method != JoinMethod.MERGE) label += leftFirst ? "left input first" : "right input first";
                    if (join.method() == method && join.readLeftFirst() == leftFirst) label += " (current)";
                    try {
                        JoinPlan alternative = costs.joinAlternatives(join, database).stream()
                                .filter(p -> p.method() == method && p.readLeftFirst() == leftFirst)
                                .findFirst().orElseThrow(() -> new IllegalArgumentException(switch (method) {
                                    case HASH -> "Hash join requires equality between the two inputs.";
                                    case MERGE -> "Merge join requires equality between the two inputs.";
                                    case INDEX_NESTED_LOOP -> "Index nested loop requires equality and an index on the inner join column.";
                                    case NESTED_LOOP -> "Nested loop is unavailable.";
                                }));
                        boolean changed = join.method() != method || join.readLeftFirst() != leftFirst;
                        if (changed && belowLimit(root, selected)) {
                            throw new IllegalArgumentException("Changing row order below LIMIT can change which rows are returned.");
                        }
                        add(choices, label, replace(root, selected, alternative), database);
                    } catch (IllegalArgumentException exception) {
                        blocked(choices, label, exception.getMessage());
                    }
                }
            }
        } else {
            Plan owner = selected;
            Plan parent = parent(root, selected);
            if ((selected instanceof ScanPlan || selected instanceof IndexScanPlan) && parent instanceof FilterPlan) owner = parent;
            if (owner instanceof FilterPlan filter && (filter.input() instanceof ScanPlan || filter.input() instanceof IndexScanPlan)) {
                ExpressionAst predicate = filter.input() instanceof IndexScanPlan scan
                        ? new BooleanExpressionAst(bounds(scan), BooleanOperator.AND, filter.predicate()) : filter.predicate();
                // accessPaths builds scans from the table name alone, so give them back this scan's alias.
                String alias = filter.input() instanceof ScanPlan scan ? scan.alias() : tableName(filter.input());
                List<Plan> paths = new ArrayList<>(costs.accessPaths(tableName(filter.input()), predicate, database)
                        .stream().map(candidate -> withAlias(candidate, alias)).toList());
                if (filter.input() instanceof IndexScanPlan) paths.add(0, owner);
                int option = 0;
                for (Plan path : paths) {
                    String label = path instanceof FilterPlan f && f.input() instanceof ScanPlan
                            ? "Sequential scan with filter" : "Index scan: " + indexIn(path).column() + " (path " + ++option + ")";
                    if (path.equals(owner)) label += " (current)";
                    if (insideJoin(root, owner) && indexIn(path) != null) {
                        blocked(choices, label, "Join inputs currently use sequential scans with optional filters.");
                    } else if (!path.equals(owner) && belowLimit(root, owner)) {
                        blocked(choices, label, "Changing scan order below LIMIT can change which rows are returned.");
                    } else add(choices, label, replace(root, owner, path), database);
                }
                if (paths.size() == 1) blocked(choices, "Index scan", "No index can serve this filter.");
            } else if (selected instanceof IndexScanPlan scan) {
                Plan sequential = new FilterPlan(new ScanPlan(scan.tableName()), bounds(scan));
                add(choices, "Index scan: " + scan.column() + " (current)", root, database);
                if (belowLimit(root, selected)) blocked(choices, "Sequential scan with filter",
                        "Changing scan order below LIMIT can change which rows are returned.");
                else add(choices, "Sequential scan with filter", replace(root, selected, sequential), database);
            } else blocked(choices, "Other implementations", "This operation has no alternative implementation for this plan.");
        }
        return List.copyOf(choices);
    }

    public List<Choice> moves(Plan root, Plan selected, Database database) {
        List<Choice> choices = new ArrayList<>();
        Plan parent = parent(root, selected);
        if (parent != null && children(parent).size() == 1) {
            swap(choices, "Move above " + name(parent), root, parent, selected, database);
        }
        if (children(selected).size() == 1) {
            swap(choices, "Move below " + name(children(selected).get(0)), root,
                    selected, children(selected).get(0), database);
        }
        if (selected instanceof FilterPlan filter && filter.input() instanceof JoinPlan join) {
            for (boolean left : List.of(true, false)) {
                String label = "Push filter into " + (left ? "left" : "right") + " join input";
                try {
                    if (!belongsTo(filter.predicate(), join, left, database)) {
                        throw new IllegalArgumentException("The filter references columns outside this input.");
                    }
                    // The null-supplied side is padded after the join. A filter pushed there
                    // never sees those NULL rows, so a WHERE that should drop them keeps them.
                    if (left ? join.type().preservesRight() : join.type().preservesLeft()) {
                        throw new IllegalArgumentException(
                                "A filter on this side of an outer join has to stay above the join.");
                    }
                    Plan input = left ? join.left() : join.right();
                    Plan pushed = input instanceof FilterPlan existing
                            ? new FilterPlan(existing.input(), new BooleanExpressionAst(existing.predicate(),
                                    BooleanOperator.AND, filter.predicate()))
                            : new FilterPlan(input, filter.predicate());
                    JoinPlan changed = join(join, left ? pushed : join.left(), left ? join.right() : pushed);
                    add(choices, label, replace(root, selected, changed), database);
                } catch (IllegalArgumentException exception) { blocked(choices, label, exception.getMessage()); }
            }
        }
        if (selected instanceof FilterPlan filter && parent instanceof JoinPlan join) {
            // Qualify bare column names with the input's binding (its alias, or its table name).
            String table = binding(filter.input());
            ExpressionAst predicate = mapColumns(filter.predicate(), c ->
                    c.table() == null ? new ColumnAst(table, c.name()) : c);
            JoinPlan changed = join(join, join.left() == selected ? filter.input() : join.left(),
                    join.right() == selected ? filter.input() : join.right());
            add(choices, "Move filter above join", replace(root, parent, new FilterPlan(changed, predicate)), database);
        }
        if (choices.isEmpty()) blocked(choices, "Reorder", "No supported safe move at this position.");
        return List.copyOf(choices);
    }

    /** Rebuild choices against the current database so a removed index cannot leave a stale edit legal. */
    public Plan apply(Plan root, Plan selected, String label, Database database) {
        List<Choice> choices = new ArrayList<>(implementations(root, selected, database));
        choices.addAll(moves(root, selected, database));
        Choice choice = choices.stream().filter(c -> c.label().equals(label)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("This edit is no longer available."));
        if (!choice.available()) throw new IllegalArgumentException(choice.reason());
        validate(choice.plan(), database);
        return choice.plan();
    }

    /** Map a drop onto another node to an existing, validated rewrite. */
    public Choice dropChoice(Plan root, Plan source, Plan target, Database database) {
        if (source == target || target == null) return rejectedDrop("Drop onto a different operation.");
        if (!contains(root, source) || !contains(root, target)) return rejectedDrop("The plan has changed; select the operation again.");
        // Dropping a filter onto an input identifies which branch should receive it.
        if (source instanceof FilterPlan filter && filter.input() instanceof JoinPlan join) {
            if (contains(join.left(), target)) return moveChoice(root, source, "Push filter into left join input", database);
            if (contains(join.right(), target)) return moveChoice(root, source, "Push filter into right join input", database);
            if (target == join) return pushChoice(root, source, database);
        }
        if (target instanceof FilterPlan filter && filter.input() == source && source instanceof JoinPlan) {
            return pushChoice(root, target, database);
        }
        if (parent(root, source) == target) {
            return moveChoice(root, source, target instanceof JoinPlan && source instanceof FilterPlan
                    ? "Move filter above join" : "Move above " + name(target), database);
        }
        if (parent(root, target) == source) {
            if (source instanceof JoinPlan && target instanceof FilterPlan) {
                return moveChoice(root, target, "Move filter above join", database);
            }
            return moveChoice(root, source, "Move below " + name(target), database);
        }
        return rejectedDrop("Swap neighboring operations, or drag a filter onto its join or one of that join's inputs.");
    }

    public Plan drop(Plan root, Plan source, Plan target, Database database) {
        Choice choice = dropChoice(root, source, target, database);
        if (!choice.available()) throw new IllegalArgumentException(choice.reason());
        validate(choice.plan(), database);
        return choice.plan();
    }

    private Choice pushChoice(Plan root, Plan filter, Database database) {
        return moves(root, filter, database).stream()
                .filter(c -> c.label().startsWith("Push filter") && c.available()).findFirst()
                .orElseGet(() -> rejectedDrop("The filter cannot move into either join input because it references columns outside that input."));
    }

    private Choice moveChoice(Plan root, Plan selected, String label, Database database) {
        return moves(root, selected, database).stream().filter(c -> c.label().equals(label)).findFirst()
                .orElseGet(() -> rejectedDrop("These operations cannot be swapped safely."));
    }

    private Choice rejectedDrop(String reason) { return new Choice("Swap operations", null, Double.NaN, reason); }

    private boolean contains(Plan root, Plan node) { return root == node || parent(root, node) != null; }

    private void swap(List<Choice> choices, String label, Plan root, Plan outer, Plan inner, Database database) {
        // These operations preserve the surviving rows' order, including sort ties and duplicates.
        boolean safe = outer instanceof FilterPlan && (inner instanceof FilterPlan || inner instanceof SortPlan
                || inner instanceof DistinctPlan)
                || inner instanceof FilterPlan && (outer instanceof SortPlan || outer instanceof DistinctPlan);
        if (outer instanceof ProjectPlan || inner instanceof ProjectPlan) {
            try { safe = projectionCommutes(outer, inner, database); }
            catch (IllegalArgumentException exception) { safe = false; }
        }
        if (!safe) {
            blocked(choices, label, "This move is not proven safe: preserve column dependencies, grouping, and LIMIT/order semantics.");
            return;
        }
        Plan changed = withChildren(inner, List.of(withChildren(outer, children(inner))));
        add(choices, label, replace(root, outer, changed), database);
    }

    /** A projection that renames a column (an alias) is not a plain column pick, so it never commutes. */
    private boolean projectionCommutes(Plan outer, Plan inner, Database database) {
        ProjectPlan project = outer instanceof ProjectPlan p ? p : (ProjectPlan) inner;
        Plan other = outer == project ? inner : outer;
        List<ExpressionAst> references;
        if (other instanceof FilterPlan filter) references = List.of(filter.predicate());
        else if (other instanceof SortPlan sort) references = sort.orderBy().stream().map(OrderByAst::expression).toList();
        else return false;
        Table input = shape(project.input(), database);
        Table output = shape(project, database);
        List<Integer> source = new ArrayList<>();
        if (project.expressions().size() == 1 && project.expressions().get(0) instanceof ColumnAst c && c.name().equals("*")) {
            for (int i = 0; i < input.schema().size(); i++) source.add(i);
        } else {
            for (ExpressionAst expression : project.expressions()) {
                if (!(expression instanceof ColumnAst c)) return false;
                source.add(input.columnIndex(c.table(), c.name()));
            }
        }
        boolean[] sameColumns = {true};
        for (ExpressionAst expression : references) mapColumns(expression, c -> {
            if (source.get(output.columnIndex(c.table(), c.name())) != input.columnIndex(c.table(), c.name())) sameColumns[0] = false;
            return c;
        });
        return sameColumns[0];
    }

    private boolean belongsTo(ExpressionAst predicate, JoinPlan join, boolean left, Database database) {
        Table l = shape(join.left(), database).qualifiedBy(binding(join.left()));
        Table r = shape(join.right(), database).qualifiedBy(binding(join.right()));
        List<Column> columns = new ArrayList<>(l.schema());
        columns.addAll(r.schema());
        Table combined = new Table(columns, List.of());
        boolean[] belongs = {true};
        mapColumns(predicate, c -> {
            int index = combined.columnIndex(c.table(), c.name());
            if ((index < l.schema().size()) != left) belongs[0] = false;
            return c;
        });
        return belongs[0];
    }

    private void add(List<Choice> choices, String label, Plan plan, Database database) {
        try {
            Plan refreshed = refresh(plan, database);
            validate(refreshed, database);
            choices.add(new Choice(label, refreshed, estimate(refreshed, database), ""));
        } catch (IllegalArgumentException exception) { blocked(choices, label, exception.getMessage()); }
    }

    private void blocked(List<Choice> choices, String label, String reason) {
        choices.add(new Choice(label, null, Double.NaN, reason));
    }

    private Plan refresh(Plan plan, Database database) {
        List<Plan> inputs = children(plan);
        if (!inputs.isEmpty()) plan = withChildren(plan, inputs.stream().map(p -> refresh(p, database)).toList());
        if (plan instanceof JoinPlan join) {
            return costs.joinAlternatives(join, database).stream()
                    .filter(p -> p.method() == join.method() && p.readLeftFirst() == join.readLeftFirst())
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("The selected join implementation is no longer available."));
        }
        return plan;
    }

    public void validate(Plan root, Database database) {
        if (!editable(root)) throw new IllegalArgumentException("Only SELECT plans can be edited and run here.");
        shape(root, database);
    }

    /** Estimated work in equivalent row reads, using the planner's existing scan and join weights. */
    public double estimate(Plan plan, Database database) { return estimateRows(plan, database)[0]; }

    private double[] estimateRows(Plan plan, Database database) {
        if (plan instanceof ScanPlan scan) return new double[]{costs.cost(scan, database), database.table(scan.tableName()).rows().size()};
        if (plan instanceof IndexScanPlan scan) {
            double cost = costs.cost(scan, database);
            return new double[]{cost, Math.max(0, cost - CostBasedPlanner.descentCost(database.table(scan.tableName()).rows().size()))};
        }
        if (plan instanceof JoinPlan join) {
            JoinPlan priced = costs.joinAlternatives(join, database).stream()
                    .filter(p -> p.method() == join.method() && p.readLeftFirst() == join.readLeftFirst())
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("Join implementation is unavailable."));
            double rows = costs.cardinality(join.left(), database) * costs.cardinality(join.right(), database);
            return new double[]{priced.candidates().get(0).cost(), rows};
        }
        double[] input = estimateRows(children(plan).get(0), database);
        double work = input[1] * CostBasedPlanner.perRowCost();
        if (plan instanceof SortPlan) work *= Math.log(Math.max(2, input[1])) / Math.log(2);
        if (plan instanceof LimitPlan limit) return new double[]{input[0], Math.min(input[1], limit.count())};
        if (plan instanceof FilterPlan filter && filter.input() instanceof ScanPlan) {
            return new double[]{costs.cost(filter, database), costs.cardinality(filter, database)};
        }
        return new double[]{input[0] + work, input[1]};
    }

    private Table shape(Plan plan, Database database) {
        if (plan instanceof ScanPlan scan) return new Table(database.table(scan.tableName()).schema(), List.of());
        if (plan instanceof IndexScanPlan scan) {
            if (database.index(scan.tableName(), scan.column()).isEmpty()) throw new IllegalArgumentException("The scan's index no longer exists.");
            return new Table(database.table(scan.tableName()).schema(), List.of());
        }
        if (plan instanceof JoinPlan join) {
            boolean legal = costs.joinAlternatives(join, database).stream()
                    .anyMatch(p -> p.method() == join.method() && p.readLeftFirst() == join.readLeftFirst());
            if (!legal) throw new IllegalArgumentException("Join implementation is unavailable.");
            List<Column> columns = new ArrayList<>(shape(join.left(), database).qualifiedBy(binding(join.left())).schema());
            columns.addAll(shape(join.right(), database).qualifiedBy(binding(join.right())).schema());
            Table joined = new Table(columns, List.of());
            resolve(join.condition(), joined);
            return joined;
        }
        Table input = shape(children(plan).get(0), database);
        if (plan instanceof FilterPlan filter) resolve(filter.predicate(), input);
        if (plan instanceof SortPlan sort) sort.orderBy().forEach(o -> resolve(o.expression(), input));
        if (plan instanceof ProjectPlan project) {
            if (project.expressions().size() == 1 && project.expressions().get(0) instanceof ColumnAst c && c.name().equals("*")) return input;
            return new Table(project.expressions().stream().map(e -> {
                resolve(e, input);
                return projected(e, input);
            }).toList(), List.of());
        }
        if (plan instanceof GroupByPlan group) {
            List<Column> columns = new ArrayList<>();
            for (ExpressionAst expression : group.groupBy()) {
                ColumnAst c = (ColumnAst) expression;
                columns.add(new Column(c.name(), input.schema().get(input.columnIndex(c.name())).type()));
            }
            for (AggregateAst aggregate : group.aggregates()) {
                if (!(aggregate.argument() instanceof ColumnAst c && c.name().equals("*"))) resolve(aggregate.argument(), input);
                columns.add(new Column(aggregate.columnName()));
            }
            return new Table(columns, List.of());
        }
        return input;
    }

    /** The output column for one select item. An alias names the column and keeps the type of what it wraps. */
    private Column projected(ExpressionAst e, Table input) {
        if (e instanceof AliasAst alias) return new Column(alias.alias(), projected(alias.expression(), input).type());
        if (e instanceof ColumnAst c) {
            return new Column(c.name(), input.schema().get(input.columnIndex(c.table(), c.name())).type());
        }
        if (e instanceof AggregateAst a) return new Column(a.displayName());
        return new Column(String.valueOf(((LiteralAst) e).value()));
    }

    private void resolve(ExpressionAst expression, Table shape) {
        if (expression instanceof AggregateAst a) shape.columnIndex(a.columnName());
        else mapColumns(expression, c -> { shape.columnIndex(c.table(), c.name()); return c; });
    }

    private ExpressionAst mapColumns(ExpressionAst e, UnaryOperator<ColumnAst> map) {
        if (e instanceof AliasAst a) return new AliasAst(mapColumns(a.expression(), map), a.alias());
        if (e instanceof ColumnAst c) return map.apply(c);
        if (e instanceof AggregateAst a) return map.apply(new ColumnAst(a.columnName()));
        if (e instanceof BinaryExpressionAst b) return new BinaryExpressionAst(mapColumns(b.left(), map), b.operator(), mapColumns(b.right(), map));
        if (e instanceof BooleanExpressionAst b) return new BooleanExpressionAst(mapColumns(b.left(), map), b.operator(), mapColumns(b.right(), map));
        if (e instanceof NotExpressionAst n) return new NotExpressionAst(mapColumns(n.expression(), map));
        if (e instanceof IsNullAst n) return new IsNullAst(mapColumns(n.operand(), map), n.negated());
        if (e instanceof BetweenExpressionAst b) return new BetweenExpressionAst(mapColumns(b.value(), map), mapColumns(b.low(), map), mapColumns(b.high(), map));
        return e;
    }

    private ExpressionAst bounds(IndexScanPlan scan) {
        ColumnAst c = new ColumnAst(scan.tableName(), scan.column());
        ExpressionAst low = scan.low() == null ? null : new BinaryExpressionAst(c,
                scan.lowInclusive() ? BinaryOperator.GREATER_THAN_OR_EQUAL : BinaryOperator.GREATER_THAN, new LiteralAst(scan.low()));
        ExpressionAst high = scan.high() == null ? null : new BinaryExpressionAst(c,
                scan.highInclusive() ? BinaryOperator.LESS_THAN_OR_EQUAL : BinaryOperator.LESS_THAN, new LiteralAst(scan.high()));
        if (low == null && high == null) return new IsNullAst(c, true);
        return low == null ? high : high == null ? low : new BooleanExpressionAst(low, BooleanOperator.AND, high);
    }

    private IndexScanPlan indexIn(Plan plan) {
        if (plan instanceof IndexScanPlan scan) return scan;
        return plan instanceof FilterPlan filter && filter.input() instanceof IndexScanPlan scan ? scan : null;
    }

    /** Puts {@code alias} on the scan under a sequential path. Index paths and other plans are returned as they are. */
    private Plan withAlias(Plan path, String alias) {
        if (path instanceof FilterPlan f && f.input() instanceof ScanPlan s) {
            return new FilterPlan(new ScanPlan(s.tableName(), alias), f.predicate());
        }
        if (path instanceof ScanPlan s) return new ScanPlan(s.tableName(), alias);
        return path;
    }

    /** The stored table's name. Use for database and index lookups. */
    private String tableName(Plan plan) {
        if (plan instanceof ScanPlan scan) return scan.tableName();
        if (plan instanceof IndexScanPlan scan) return scan.tableName();
        if (plan instanceof FilterPlan filter) return tableName(filter.input());
        throw new IllegalArgumentException("Expected a single-table join input.");
    }

    /** The alias, or the table name when there is none. Use for column qualifiers. */
    private String binding(Plan plan) {
        if (plan instanceof ScanPlan scan) return scan.alias();
        if (plan instanceof IndexScanPlan scan) return scan.tableName();
        if (plan instanceof FilterPlan filter) return binding(filter.input());
        throw new IllegalArgumentException("Expected a single-table join input.");
    }

    private boolean belowLimit(Plan root, Plan node) {
        for (Plan p = parent(root, node); p != null; p = parent(root, p)) if (p instanceof LimitPlan) return true;
        return false;
    }

    private boolean insideJoin(Plan root, Plan node) {
        for (Plan p = parent(root, node); p != null; p = parent(root, p)) if (p instanceof JoinPlan) return true;
        return false;
    }

    private Plan parent(Plan root, Plan node) {
        for (Plan child : children(root)) {
            if (child == node) return root;
            Plan found = parent(child, node);
            if (found != null) return found;
        }
        return null;
    }

    private Plan replace(Plan root, Plan target, Plan replacement) {
        if (root == target) return replacement;
        List<Plan> inputs = children(root);
        if (inputs.isEmpty()) return root;
        return withChildren(root, inputs.stream().map(p -> replace(p, target, replacement)).toList());
    }

    private static String name(Plan plan) { return plan.getClass().getSimpleName().replaceFirst("Plan$", ""); }

    private static JoinPlan join(JoinPlan p, Plan left, Plan right) {
        return new JoinPlan(left, right, p.condition(), p.type(), p.method(), p.readLeftFirst(), List.of());
    }

    public static List<Plan> children(Plan plan) {
        if (plan instanceof JoinPlan p) return List.of(p.left(), p.right());
        if (plan instanceof FilterPlan p) return List.of(p.input());
        if (plan instanceof ProjectPlan p) return List.of(p.input());
        if (plan instanceof DistinctPlan p) return List.of(p.input());
        if (plan instanceof SortPlan p) return List.of(p.input());
        if (plan instanceof LimitPlan p) return List.of(p.input());
        if (plan instanceof GroupByPlan p) return List.of(p.input());
        return List.of();
    }

    private static Plan withChildren(Plan p, List<Plan> inputs) {
        if (p instanceof JoinPlan j) return join(j, inputs.get(0), inputs.get(1));
        Plan input = inputs.get(0);
        if (p instanceof FilterPlan f) return new FilterPlan(input, f.predicate());
        if (p instanceof ProjectPlan project) return new ProjectPlan(input, project.expressions());
        if (p instanceof SortPlan sort) return new SortPlan(input, sort.orderBy());
        if (p instanceof GroupByPlan group) return new GroupByPlan(input, group.groupBy(), group.aggregates());
        if (p instanceof DistinctPlan) return new DistinctPlan(input);
        if (p instanceof LimitPlan limit) return new LimitPlan(input, limit.count());
        throw new IllegalArgumentException("Cannot reorder this operation.");
    }
}
