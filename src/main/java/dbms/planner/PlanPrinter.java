package dbms.planner;

import dbms.data.Database;
import dbms.data.NullValue;
import dbms.data.Values;
import dbms.parser.ast.AggregateAst;
import dbms.parser.ast.BetweenExpressionAst;
import dbms.parser.ast.BinaryExpressionAst;
import dbms.parser.ast.BinaryOperator;
import dbms.parser.ast.BooleanExpressionAst;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.ExpressionAst;
import dbms.parser.ast.IsNullAst;
import dbms.parser.ast.LiteralAst;
import dbms.parser.ast.NotExpressionAst;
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
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;

/** One readable line per plan step, leaf first. */
public final class PlanPrinter {
    private PlanPrinter() {}

    public static List<String> lines(Plan plan, Database database) {
        List<String> lines = new ArrayList<>();
        write(plan, lines, database);
        return lines;
    }

    private static void write(Plan plan, List<String> lines, Database database) {
        if (plan instanceof ScanPlan scan) {
            add(lines, "Scan " + scan.tableName(), plan, database);
        } else if (plan instanceof IndexScanPlan scan) {
            add(lines, "IndexScan " + scan.tableName() + "." + scan.column() + " " + bounds(scan), plan, database);
        } else if (plan instanceof JoinPlan join) {
            Plan first = join.readLeftFirst() ? join.left() : join.right();
            Plan second = join.readLeftFirst() ? join.right() : join.left();
            write(first, lines, database);
            if (join.method() == JoinMethod.INDEX_NESTED_LOOP) writeProbe(second, join.condition(), lines);
            else write(second, lines, database);
            lines.add("Join: " + expression(join.condition()));
            for (JoinCandidate candidate : join.candidates()) {
                lines.add(candidate.label() + ": est cost " + formatCost(candidate.cost()) + " rows"
                        + (candidate.chosen() ? " (chosen)" : ""));
            }
        } else if (plan instanceof FilterPlan filter) {
            write(filter.input(), lines, database);
            add(lines, "Filter " + expression(filter.predicate()), priceable(filter) ? filter : null, database);
        } else if (plan instanceof GroupByPlan group) {
            write(group.input(), lines, database);
            String columns = group.groupBy().stream().map(PlanPrinter::expression).collect(Collectors.joining(", "));
            lines.add(columns.isEmpty() ? "GroupBy" : "GroupBy: " + columns);
        } else if (plan instanceof SortPlan sort) {
            write(sort.input(), lines, database);
            lines.add("Sort: " + sort.orderBy().stream()
                    .map(order -> expression(order.expression()) + (order.ascending() ? "" : " DESC"))
                    .collect(Collectors.joining(", ")));
        } else if (plan instanceof ProjectPlan project) {
            write(project.input(), lines, database);
            lines.add("Project: " + project.expressions().stream().map(PlanPrinter::expression).collect(Collectors.joining(", ")));
        } else if (plan instanceof DistinctPlan distinct) {
            write(distinct.input(), lines, database);
            lines.add("Distinct");
        } else if (plan instanceof LimitPlan limit) {
            write(limit.input(), lines, database);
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
        String table = tableName(leaf);
        String column = columnForTable(condition, table);
        if (column == null) {
            lines.add("IndexScan " + table);
        } else {
            lines.add("IndexScan " + table + "." + column + " per outer row");
        }
        if (inner instanceof FilterPlan filter) lines.add("Filter " + expression(filter.predicate()));
    }

    private static String columnForTable(ExpressionAst condition, String tableName) {
        if (!(condition instanceof BinaryExpressionAst comparison) || tableName == null) return null;
        for (ExpressionAst side : List.of(comparison.left(), comparison.right())) {
            if (side instanceof ColumnAst column && column.table() != null
                    && column.table().equalsIgnoreCase(tableName)) {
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

    private static void add(List<String> lines, String text, Plan priced, Database database) {
        if (priced != null && database != null && tableExists(priced, database)) {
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

    private static String tableName(Plan plan) {
        if (plan instanceof ScanPlan scan) return scan.tableName();
        if (plan instanceof IndexScanPlan scan) return scan.tableName();
        return null;
    }

    /** Groups thousands and keeps at most two decimal places. A whole number stays whole. */
    private static String formatCost(double cost) {
        DecimalFormat format = new DecimalFormat("#,##0.##", DecimalFormatSymbols.getInstance(Locale.US));
        format.setRoundingMode(RoundingMode.HALF_UP);
        return format.format(cost);
    }

    private static String expression(ExpressionAst expression) {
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
