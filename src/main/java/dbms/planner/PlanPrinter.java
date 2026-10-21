package dbms.planner;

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
import dbms.planner.plan.LimitPlan;
import dbms.planner.plan.Plan;
import dbms.planner.plan.ProjectPlan;
import dbms.planner.plan.ScanPlan;
import dbms.planner.plan.SortPlan;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** One readable line per plan step, leaf first. */
public final class PlanPrinter {
    private PlanPrinter() {}

    public static List<String> lines(Plan plan) {
        List<String> lines = new ArrayList<>();
        write(plan, lines);
        return lines;
    }

    private static void write(Plan plan, List<String> lines) {
        if (plan instanceof ScanPlan scan) {
            lines.add("Scan " + scan.tableName());
        } else if (plan instanceof IndexScanPlan scan) {
            lines.add("IndexScan " + scan.tableName() + "." + scan.column() + " " + bounds(scan));
        } else if (plan instanceof FilterPlan filter) {
            write(filter.input(), lines);
            lines.add("Filter " + expression(filter.predicate()));
        } else if (plan instanceof GroupByPlan group) {
            write(group.input(), lines);
            String columns = group.groupBy().stream().map(PlanPrinter::expression).collect(Collectors.joining(", "));
            lines.add(columns.isEmpty() ? "GroupBy" : "GroupBy " + columns);
        } else if (plan instanceof SortPlan sort) {
            write(sort.input(), lines);
            lines.add("Sort " + sort.orderBy().stream()
                    .map(order -> expression(order.expression()) + (order.ascending() ? "" : " DESC"))
                    .collect(Collectors.joining(", ")));
        } else if (plan instanceof ProjectPlan project) {
            write(project.input(), lines);
            lines.add("Project " + project.expressions().stream().map(PlanPrinter::expression).collect(Collectors.joining(", ")));
        } else if (plan instanceof DistinctPlan distinct) {
            write(distinct.input(), lines);
            lines.add("Distinct");
        } else if (plan instanceof LimitPlan limit) {
            write(limit.input(), lines);
            lines.add("Limit " + limit.count());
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

    private static String expression(ExpressionAst expression) {
        if (expression instanceof ColumnAst column) return column.name();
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
