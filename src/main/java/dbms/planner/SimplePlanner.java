package dbms.planner;

import dbms.parser.ast.*;
import dbms.planner.plan.*;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

public final class SimplePlanner implements Planner {
    @Override public Plan plan(AstNode ast) {
        if (!(ast instanceof SelectAst select)) {
            throw new IllegalArgumentException("Unsupported AST node: " + ast.getClass().getSimpleName());
        }

        // Temporary: reject LIMIT until planning and evaluation support it, rather than silently ignoring it.
        if (select.limit().isPresent()) throw new IllegalArgumentException("LIMIT is not supported");

        Plan plan = new ScanPlan(select.tableName());
        if (select.where().isPresent()) plan = new FilterPlan(plan, select.where().get());

        boolean hasAggregate = select.selections().stream().anyMatch(this::containsAggregate)
                || select.having().map(this::containsAggregate).orElse(false)
                || select.orderBy().stream().anyMatch(order -> containsAggregate(order.expression()));
        boolean groupedQuery = !select.groupBy().isEmpty() || select.having().isPresent() || hasAggregate;

        if (groupedQuery) {
            if (select.groupBy().isEmpty() && select.having().isPresent() && !hasAggregate) {
                throw new IllegalArgumentException("HAVING requires GROUP BY or an aggregate function");
            }

            Set<String> groupColumns = new LinkedHashSet<>();
            for (ExpressionAst expression : select.groupBy()) {
                if (!(expression instanceof ColumnAst column) || column.name().equals("*")) {
                    throw new IllegalArgumentException("GROUP BY currently supports columns only");
                }
                groupColumns.add(column.name().toLowerCase(Locale.ROOT));
            }

            for (ExpressionAst selection : select.selections()) {
                if (!(selection instanceof ColumnAst || selection instanceof LiteralAst
                        || selection instanceof AggregateAst)) {
                    throw new IllegalArgumentException(
                            "Grouped SELECT supports columns, literals, and aggregate functions only");
                }
                validateGroupedExpression(selection, groupColumns);
            }

            select.having().ifPresent(expression -> validateGroupedExpression(expression, groupColumns));
            select.orderBy().forEach(order -> validateGroupedExpression(order.expression(), groupColumns));

            LinkedHashSet<AggregateAst> aggregates = new LinkedHashSet<>();
            select.selections().forEach(expression -> collectAggregates(expression, aggregates));
            select.having().ifPresent(expression -> collectAggregates(expression, aggregates));
            select.orderBy().forEach(order -> collectAggregates(order.expression(), aggregates));

            plan = new GroupByPlan(plan, select.groupBy(), new ArrayList<>(aggregates));
            if (select.having().isPresent()) plan = new FilterPlan(plan, select.having().get());
            if (!select.orderBy().isEmpty()) plan = new SortPlan(plan, select.orderBy());
        } else if (!select.orderBy().isEmpty()) {
            plan = new SortPlan(plan, select.orderBy());
        }

        plan = new ProjectPlan(plan, select.selections());
        if (select.distinct()) plan = new DistinctPlan(plan);
        return plan;
    }

    private boolean containsAggregate(ExpressionAst expression) {
        if (expression instanceof AggregateAst) return true;
        if (expression instanceof BinaryExpressionAst binary) {
            return containsAggregate(binary.left()) || containsAggregate(binary.right());
        }
        if (expression instanceof BooleanExpressionAst bool) {
            return containsAggregate(bool.left()) || containsAggregate(bool.right());
        }
        if (expression instanceof NotExpressionAst not) return containsAggregate(not.expression());
        if (expression instanceof BetweenExpressionAst between) {
            return containsAggregate(between.value()) || containsAggregate(between.low())
                    || containsAggregate(between.high());
        }
        return false;
    }

    private void collectAggregates(ExpressionAst expression, LinkedHashSet<AggregateAst> aggregates) {
        if (expression instanceof AggregateAst aggregate) {
            aggregates.add(aggregate);
        } else if (expression instanceof BinaryExpressionAst binary) {
            collectAggregates(binary.left(), aggregates);
            collectAggregates(binary.right(), aggregates);
        } else if (expression instanceof BooleanExpressionAst bool) {
            collectAggregates(bool.left(), aggregates);
            collectAggregates(bool.right(), aggregates);
        } else if (expression instanceof NotExpressionAst not) {
            collectAggregates(not.expression(), aggregates);
        } else if (expression instanceof BetweenExpressionAst between) {
            collectAggregates(between.value(), aggregates);
            collectAggregates(between.low(), aggregates);
            collectAggregates(between.high(), aggregates);
        }
    }

    private void validateGroupedExpression(ExpressionAst expression, Set<String> groupColumns) {
        if (expression instanceof AggregateAst || expression instanceof LiteralAst) return;

        if (expression instanceof ColumnAst column) {
            if (!groupColumns.contains(column.name().toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException(
                        "Column " + column.name() + " must appear in GROUP BY or be used in an aggregate");
            }
        } else if (expression instanceof BinaryExpressionAst binary) {
            validateGroupedExpression(binary.left(), groupColumns);
            validateGroupedExpression(binary.right(), groupColumns);
        } else if (expression instanceof BooleanExpressionAst bool) {
            validateGroupedExpression(bool.left(), groupColumns);
            validateGroupedExpression(bool.right(), groupColumns);
        } else if (expression instanceof NotExpressionAst not) {
            validateGroupedExpression(not.expression(), groupColumns);
        } else if (expression instanceof BetweenExpressionAst between) {
            validateGroupedExpression(between.value(), groupColumns);
            validateGroupedExpression(between.low(), groupColumns);
            validateGroupedExpression(between.high(), groupColumns);
        }
    }
}