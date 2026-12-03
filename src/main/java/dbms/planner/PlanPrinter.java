package dbms.planner;

import dbms.data.Database;
import dbms.data.NullValue;
import dbms.data.Values;
import dbms.parser.ast.AggregateAst;
import dbms.parser.ast.AliasAst;
import dbms.parser.ast.BetweenExpressionAst;
import dbms.parser.ast.BinaryExpressionAst;
import dbms.parser.ast.BinaryOperator;
import dbms.parser.ast.BooleanExpressionAst;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.ExpressionAst;
import dbms.parser.ast.IsNullAst;
import dbms.parser.ast.LiteralAst;
import dbms.parser.ast.NotExpressionAst;
import dbms.parser.ast.JoinType;
import dbms.planner.plan.DistinctPlan;
import dbms.planner.plan.FilterPlan;
import dbms.planner.plan.GroupByPlan;
import dbms.planner.plan.IndexScanPlan;
import dbms.planner.plan.JoinCandidate;
import dbms.planner.plan.JoinMethod;
import dbms.planner.plan.JoinPlan;
import dbms.planner.plan.LimitPlan;
import dbms.planner.plan.Plan;
import dbms.planner.plan.ProjectPlan;
import dbms.planner.plan.ScanPlan;
import dbms.planner.plan.SortPlan;

import java.math.RoundingMode;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * One readable line per plan step, leaf first. A priced join lists each mode, cheapest first.
 * A join input has two names: {@link #tableName} is the stored table (database lookups) and
 * {@link #binding} is its alias, or the table name when there is none (qualifiers and labels).
 */
public final class PlanPrinter {
    private static final Pattern READ_ORDER = Pattern.compile("(?:read|build) (\\S+) then (?:read )?(\\S+)");

    private PlanPrinter() {}

    public static List<String> lines(Plan plan, Database database) {
        JoinPlan join = findJoin(plan);
        if (join != null && !join.candidates().isEmpty()) return joinLines(plan, join, database);
        List<String> lines = new ArrayList<>();
        write(plan, lines, database, true);
        return lines;
    }

    /** Cheapest join first. The lines under a mode are the steps that mode runs, in order. */
    private static List<String> joinLines(Plan root, JoinPlan join, Database database) {
        List<JoinCandidate> ordered = new ArrayList<>(join.candidates());
        ordered.sort(Comparator.comparingDouble(JoinCandidate::cost));
        List<String> lines = new ArrayList<>();
        lines.add("plan | est. cost (equiv. row reads)");
        for (JoinCandidate candidate : ordered) {
            String title = planTitle(candidate.label());
            if (candidate.chosen()) title = title + " (chosen)";
            lines.add(title + " | " + formatCost(candidate.cost()));
            List<String> steps = new ArrayList<>();
            writeAround(root, join, candidate, steps, database);
            lines.addAll(alignCosts(steps));
        }
        return lines;
    }

    /** Steps above the join stay in place. The join itself is printed in this candidate's read order. */
    private static void writeAround(Plan plan, JoinPlan join, JoinCandidate candidate, List<String> steps,
                                    Database database) {
        if (plan == join) {
            steps.addAll(joinSteps(join, candidate, database));
        } else if (plan instanceof FilterPlan filter) {
            writeAround(filter.input(), join, candidate, steps, database);
            steps.add(charge("Filter " + expression(filter.predicate()), 0, 1));
        } else if (plan instanceof ProjectPlan project) {
            writeAround(project.input(), join, candidate, steps, database);
            steps.add(charge("Project: " + project.expressions().stream()
                    .map(PlanPrinter::expression).collect(Collectors.joining(", ")), 0, 1));
        } else if (plan instanceof DistinctPlan distinct) {
            writeAround(distinct.input(), join, candidate, steps, database);
            steps.add(charge("Distinct", 0, 1));
        } else if (plan instanceof SortPlan sort) {
            writeAround(sort.input(), join, candidate, steps, database);
            steps.add(charge("Sort: " + sort.orderBy().stream()
                    .map(order -> expression(order.expression()) + (order.ascending() ? "" : " DESC"))
                    .collect(Collectors.joining(", ")), 0, 1));
        } else if (plan instanceof LimitPlan limit) {
            writeAround(limit.input(), join, candidate, steps, database);
            steps.add(charge("Limit: " + limit.count(), 0, 1));
        }
    }

    private static List<String> joinSteps(JoinPlan join, JoinCandidate candidate, Database database) {
        if (candidate.label().startsWith("Merge join")) return mergeSteps(join, database);
        Matcher order = READ_ORDER.matcher(candidate.label());
        if (!order.find()) return List.of();
        // The label names bindings (aliases), which are also the qualifiers in the join condition.
        String firstName = order.group(1);
        String secondName = order.group(2);
        Plan first = side(join, firstName);
        Plan second = side(join, secondName);
        CostBasedPlanner costs = new CostBasedPlanner();
        List<String> steps = new ArrayList<>();
        String label = candidate.label();
        if (label.startsWith("Hash join")) {
            steps.addAll(sideSteps(first, 1, costs, database));
            steps.addAll(sideSteps(second, 1, costs, database));
            steps.add(charge("Build hash table on " + key(join.condition(), firstName),
                    CostBasedPlanner.perRowCost() * costs.cardinality(first, database), 1));
            steps.add(charge("Probe hash table with " + key(join.condition(), secondName) + keeps(join.type()),
                    CostBasedPlanner.perRowCost() * costs.cardinality(second, database), 1));
        } else if (label.startsWith("Index nested loop")) {
            steps.addAll(sideSteps(first, 1, costs, database));
            double times = costs.cardinality(first, database);
            steps.add(charge("Look up " + key(join.condition(), firstName) + " in "
                + indexName(second, join.condition(), database) + keeps(join.type()),
                probeCost(second, join.condition(), database, costs), times));
            if (second instanceof FilterPlan filter) {
                steps.add(charge("Filter " + expression(filter.predicate()),
                        matches(second, join.condition(), database, costs) * CostBasedPlanner.perRowCost(),
                        times));
            }
            boolean innerIsLeft = binding(second).equalsIgnoreCase(binding(join.left()));
            boolean innerPreserved = innerIsLeft ? join.type().preservesLeft() : join.type().preservesRight();
            if (innerPreserved) {
                steps.add(charge("Emit unmatched " + binding(second) + " rows",
                        CostBasedPlanner.perRowCost() * database.table(tableName(second)).rows().size(), 1));
            }
        } else {
            steps.addAll(sideSteps(first, 1, costs, database));
            steps.addAll(sideSteps(second, costs.cardinality(first, database), costs, database));
            steps.add(charge("Match " + expression(join.condition()) + keeps(join.type()), 0, 1));
        }
        return steps;
    }

    /** Returns a string indicating which rows are kept by the join. */
    private static String keeps(JoinType type) {
        return type == JoinType.INNER ? "" : " (" + type + " join keeps unmatched rows)";
    }

    /** Written order. An indexed key is read in index order. The other key is sorted. */
    private static List<String> mergeSteps(JoinPlan join, Database database) {
        CostBasedPlanner costs = new CostBasedPlanner();
        List<String> steps = new ArrayList<>();
        steps.addAll(mergeSide(join.left(), join.condition(), costs, database));
        steps.addAll(mergeSide(join.right(), join.condition(), costs, database));
        steps.add(charge("Merge " + expression(join.condition()) + keeps(join.type()),
                CostBasedPlanner.perRowCost() * (costs.cardinality(join.left(), database)
                        + costs.cardinality(join.right(), database)), 1));
        return steps;
    }

    private static List<String> mergeSide(Plan side, ExpressionAst condition,
                                          CostBasedPlanner costs, Database database) {
        List<String> steps = new ArrayList<>(sideSteps(side, 1, costs, database));
        String bindingName = binding(side);
        String stored = tableName(side);
        String column = columnForTable(condition, bindingName);
        String key = column == null ? bindingName : bindingName + "." + column;

        if (column != null && database.index(stored, column).isPresent()) {
            String index = database.indexName(stored, column).orElse(key);
            int bracket = steps.get(0).lastIndexOf(" [");
            steps.set(0, "Read " + key + " in " + index + " order"
                    + steps.get(0).substring(bracket));
        } else {
            steps.add(charge("Sort " + key,
                    CostBasedPlanner.sortCost(costs.cardinality(side, database)), 1));
        }
        return steps;
    }

    /** One pass of a scan, and of a filter over it. {@code times} is how often this join repeats that pass. */
    private static List<String> sideSteps(Plan side, double times, CostBasedPlanner costs, Database database) {
        if (side instanceof FilterPlan filter) {
            List<String> steps = new ArrayList<>(sideSteps(filter.input(), times, costs, database));
            double marginal = costs.cost(filter, database) - costs.cost(filter.input(), database);
            steps.add(charge("Filter " + expression(filter.predicate()), marginal, times));
            return steps;
        }
        if (side instanceof ScanPlan scan) {
            return List.of(charge("Scan " + scanLabel(scan), costs.cost(scan, database), times));
        }
        return List.of(charge(side.getClass().getSimpleName(), 0, times));
    }

    /** The cost of one lookup into the inner table's index, plus the rows it returns. */
    private static double probeCost(Plan inner, ExpressionAst condition, Database database,
                                    CostBasedPlanner costs) {
        return CostBasedPlanner.descentCost(database.table(tableName(inner)).rows().size())
                + matches(inner, condition, database, costs);
    }

    private static double matches(Plan inner, ExpressionAst condition, Database database,
                                  CostBasedPlanner costs) {
        String column = columnForTable(condition, binding(inner));
        if (column == null) return 0;
        int distinct = database.index(tableName(inner), column).map(index -> index.distinctValues()).orElse(0);
        if (distinct == 0) return 0;
        return costs.cardinality(inner, database) / distinct;
    }

    private static String indexName(Plan side, ExpressionAst condition, Database database) {
        String bindingName = binding(side);
        String column = columnForTable(condition, bindingName);
        if (column == null) return bindingName;
        return database.indexName(tableName(side), column).orElse(bindingName + "." + column);
    }

    /** {@code bindingName.column} for the join column that belongs to this binding. */
    private static String key(ExpressionAst condition, String bindingName) {
        String column = columnForTable(condition, bindingName);
        return column == null ? bindingName : bindingName + "." + column;
    }

    /** Number the steps, then line up each {@code [cost]} with the longest step in this plan. */
    private static List<String> alignCosts(List<String> steps) {
        List<String> numbered = new ArrayList<>();
        for (int i = 0; i < steps.size(); i++) numbered.add((i + 1) + ". " + steps.get(i));
        int column = 0;
        for (String line : numbered) column = Math.max(column, line.lastIndexOf(" ["));
        List<String> aligned = new ArrayList<>();
        for (String line : numbered) {
            int bracket = line.lastIndexOf(" [");
            if (bracket < 0) aligned.add(line);
            else aligned.add(line.substring(0, bracket) + " ".repeat(column - bracket) + line.substring(bracket));
        }
        return aligned;
    }

    /** One pass costs {@code unit}. A repeat is shown only when this step runs more than once. */
    private static String charge(String text, double unit, double times) {
        String line = text + " [" + formatCost(unit) + "]";
        if (times > 1 + 1e-9) line = line + " x" + formatCost(times);
        return line;
    }

    /** Display name. The candidate label stays in the planner's own words. */
    private static String planTitle(String label) {
        Matcher order = READ_ORDER.matcher(label);
        if (!order.find()) return label;
        String kind = label.startsWith("Index nested loop") ? "Index nested loop join"
                : label.startsWith("Hash join") ? "Hash join"
                : "Nested loop join";
        return kind + ", " + order.group(1) + " then " + order.group(2);
    }

    /** The join input whose binding (alias, or table name without one) is {@code bindingName}. */
    private static Plan side(JoinPlan join, String bindingName) {
        if (bindingName.equalsIgnoreCase(binding(join.left()))) return join.left();
        return join.right();
    }

    private static JoinPlan findJoin(Plan plan) {
        if (plan instanceof JoinPlan join) return join;
        if (plan instanceof ProjectPlan project) return findJoin(project.input());
        if (plan instanceof FilterPlan filter) return findJoin(filter.input());
        if (plan instanceof DistinctPlan distinct) return findJoin(distinct.input());
        if (plan instanceof SortPlan sort) return findJoin(sort.input());
        if (plan instanceof LimitPlan limit) return findJoin(limit.input());
        return null;
    }

    private static void write(Plan plan, List<String> lines, Database database, boolean price) {
        if (plan instanceof dbms.planner.plan.SubqueriesPlan nested) {
            write(nested.input(), lines, database, price);
            for (Plan query : nested.queries().values()) {
                lines.add("Subquery (evaluated for each outer row):");
                write(query, lines, database, false);
            }
        } else if (plan instanceof ScanPlan scan) {
            add(lines, "Scan " + scanLabel(scan), plan, database, price);
        } else if (plan instanceof IndexScanPlan scan) {
            add(lines, "IndexScan " + scan.tableName() + "." + scan.column() + " " + bounds(scan), plan, database, price);
        } else if (plan instanceof JoinPlan join) {
            Plan first = join.readLeftFirst() ? join.left() : join.right();
            Plan second = join.readLeftFirst() ? join.right() : join.left();
            write(first, lines, database, price);
            if (join.method() == JoinMethod.INDEX_NESTED_LOOP) writeProbe(second, join.condition(), lines);
            else write(second, lines, database, price);
            lines.add((join.type() == JoinType.INNER ? "Join" : "Join (" + join.type() + ")")
                    + ": " + expression(join.condition()));
            for (JoinCandidate candidate : join.candidates()) {
                lines.add(candidate.label() + ": est cost " + formatCost(candidate.cost()) + " rows"
                        + (candidate.chosen() ? " (chosen)" : ""));
            }
        } else if (plan instanceof FilterPlan filter) {
            write(filter.input(), lines, database, price);
            add(lines, "Filter " + expression(filter.predicate()), priceable(filter) ? filter : null, database, price);
        } else if (plan instanceof GroupByPlan group) {
            write(group.input(), lines, database, price);
            String columns = group.groupBy().stream().map(PlanPrinter::expression).collect(Collectors.joining(", "));
            lines.add(columns.isEmpty() ? "GroupBy" : "GroupBy: " + columns);
        } else if (plan instanceof SortPlan sort) {
            write(sort.input(), lines, database, price);
            lines.add("Sort: " + sort.orderBy().stream()
                    .map(order -> expression(order.expression()) + (order.ascending() ? "" : " DESC"))
                    .collect(Collectors.joining(", ")));
        } else if (plan instanceof ProjectPlan project) {
            write(project.input(), lines, database, price);
            lines.add("Project: " + project.expressions().stream().map(PlanPrinter::expression).collect(Collectors.joining(", ")));
        } else if (plan instanceof DistinctPlan distinct) {
            write(distinct.input(), lines, database, price);
            lines.add("Distinct");
        } else if (plan instanceof LimitPlan limit) {
            write(limit.input(), lines, database, price);
            lines.add("Limit: " + limit.count());
        } else {
            lines.add(plan.getClass().getSimpleName());
        }
    }

    private static String bounds(IndexScanPlan scan) {
        boolean equality = scan.low() != null && scan.high() != null && scan.lowInclusive() && scan.highInclusive()
                && Values.compare(scan.low(), scan.high()) == 0;
        if (equality) return "= " + literal(scan.low());
        if (scan.low() != null && scan.high() != null && scan.lowInclusive() && scan.highInclusive()) {
            return "BETWEEN " + literal(scan.low()) + " AND " + literal(scan.high());
        }
        List<String> parts = new ArrayList<>();
        if (scan.low() != null) parts.add((scan.lowInclusive() ? ">= " : "> ") + literal(scan.low()));
        if (scan.high() != null) parts.add((scan.highInclusive() ? "<= " : "< ") + literal(scan.high()));
        return String.join(" AND ", parts);
    }

    /** The inner input of an index nested loop is one lookup per outer row, not a second full scan. */
    private static void writeProbe(Plan inner, ExpressionAst condition, List<String> lines) {
        Plan leaf = inner instanceof FilterPlan filter ? filter.input() : inner;
        String table = binding(leaf);
        String column = columnForTable(condition, table);
        if (column == null) {
            lines.add("IndexScan " + table);
        } else {
            lines.add("IndexScan " + table + "." + column + " per outer row");
        }
        if (inner instanceof FilterPlan filter) lines.add("Filter " + expression(filter.predicate()));
    }

    /** The column of the comparison whose qualifier is this binding (alias, or table name without one). */
    private static String columnForTable(ExpressionAst condition, String bindingName) {
        if (!(condition instanceof BinaryExpressionAst comparison) || bindingName == null) return null;
        for (ExpressionAst side : List.of(comparison.left(), comparison.right())) {
            if (side instanceof ColumnAst column && column.table() != null
                    && column.table().equalsIgnoreCase(bindingName)) {
                return column.name();
            }
        }
        return null;
    }

    /** A scan, an index lookup, or a filter over one of those. Other steps are not priced. */
    private static boolean priceable(Plan plan) {
        if (plan instanceof ScanPlan || plan instanceof IndexScanPlan) return true;
        return plan instanceof FilterPlan filter
                && (filter.input() instanceof ScanPlan || filter.input() instanceof IndexScanPlan);
    }

    private static void add(List<String> lines, String text, Plan priced, Database database, boolean price) {
        if (price && priced != null && database != null && tableExists(priced, database)) {
            text = text + ": est cost " + formatCost(new CostBasedPlanner().cost(priced, database)) + " rows";
        }
        lines.add(text);
    }

    private static boolean tableExists(Plan plan, Database database) {
        String table = plan instanceof ScanPlan scan ? scan.tableName()
                : plan instanceof IndexScanPlan scan ? scan.tableName()
                : plan instanceof FilterPlan filter ? tableName(filter.input())
                : null;
        return table != null && database.hasTable(table);
    }

    /** The stored table's name. Use for database lookups. */
    private static String tableName(Plan plan) {
        if (plan instanceof ScanPlan scan) return scan.tableName();
        if (plan instanceof IndexScanPlan scan) return scan.tableName();
        if (plan instanceof FilterPlan filter) return tableName(filter.input());
        return null;
    }

    /** The alias, or the table name when there is none. Use for qualifiers and labels. */
    private static String binding(Plan plan) {
        if (plan instanceof ScanPlan scan) return scan.alias();
        if (plan instanceof IndexScanPlan scan) return scan.tableName();
        if (plan instanceof FilterPlan filter) return binding(filter.input());
        return null;
    }

    /** {@code people} for a plain scan, {@code people employee} when the table has a different alias. */
    private static String scanLabel(ScanPlan scan) {
        return scan.alias().equalsIgnoreCase(scan.tableName())
                ? scan.tableName() : scan.tableName() + " " + scan.alias();
    }

    /** Groups thousands and keeps at most two decimal places. A whole number stays whole. */
    private static String formatCost(double cost) {
        DecimalFormat format = new DecimalFormat("#,##0.##", DecimalFormatSymbols.getInstance(Locale.US));
        format.setRoundingMode(RoundingMode.HALF_UP);
        return format.format(cost);
    }

    private static String expression(ExpressionAst expression) {
        if (expression instanceof AliasAst alias) return expression(alias.expression()) + " AS " + alias.alias();
        if (expression instanceof ColumnAst column) {
            return column.table() == null ? column.name() : column.table() + "." + column.name();
        }
        if (expression instanceof LiteralAst literal) return literal(literal.value());
        if (expression instanceof AggregateAst aggregate) return aggregate.displayName();
        if (expression instanceof BinaryExpressionAst binary) {
            return expression(binary.left()) + " " + operator(binary.operator()) + " " + expression(binary.right());
        }
        if (expression instanceof BooleanExpressionAst bool) {
            return expression(bool.left()) + " " + bool.operator() + " " + expression(bool.right());
        }
        if (expression instanceof NotExpressionAst not) return "NOT " + expression(not.expression());
        if (expression instanceof IsNullAst isNull) return expression(isNull.operand()) + (isNull.negated() ? " IS NOT NULL" : " IS NULL");
        if (expression instanceof BetweenExpressionAst between) {
            return expression(between.value()) + " BETWEEN " + expression(between.low()) + " AND " + expression(between.high());
        }
        return expression.toString();
    }

    private static String operator(BinaryOperator operator) {
        return switch (operator) {
            case EQUAL -> "=";
            case NOT_EQUAL -> "!=";
            case GREATER_THAN -> ">";
            case GREATER_THAN_OR_EQUAL -> ">=";
            case LESS_THAN -> "<";
            case LESS_THAN_OR_EQUAL -> "<=";
        };
    }

    private static String literal(Object value) {
        if (NullValue.isNull(value)) return "NULL";
        if (value instanceof String text) return "'" + text + "'";
        return String.valueOf(value);
    }
}
