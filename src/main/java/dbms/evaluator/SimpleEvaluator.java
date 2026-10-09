package dbms.evaluator;

import dbms.data.*;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.ExpressionAst;
import dbms.planner.plan.*;
import dbms.parser.ast.OrderByAst;
import dbms.parser.ast.AggregateAst;
import dbms.parser.ast.AggregateFunction;
import dbms.parser.ast.LiteralAst;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.ArrayList;

import java.util.List;

public final class SimpleEvaluator implements Evaluator {
    private final ExpressionEvaluator expressions = new ExpressionEvaluator();

    @Override public Table evaluate(Plan plan, Database database) {
        if (plan instanceof ScanPlan scan) return database.table(scan.tableName());
        if (plan instanceof FilterPlan filter) return filter(filter, database);
        if (plan instanceof GroupByPlan groupBy) return groupBy(groupBy, database);
        if (plan instanceof SortPlan sort) return sort(sort, database);
        if (plan instanceof ProjectPlan project) return project(project, database);
        if (plan instanceof DistinctPlan distinct) return distinct(distinct, database);
        throw new UnsupportedOperationException("Unsupported plan: " + plan);
    }

    private Table filter(FilterPlan plan, Database database) {
        Table input = evaluate(plan.input(), database);
        List<Row> rows = input.rows().stream().filter(row -> {
            Object value = expressions.evaluate(plan.predicate(), row, input);
            // WHERE keeps a row only when the predicate is TRUE; "unknown" (NULL) drops it.
            if (NullValue.isNull(value)) return false;
            if (!(value instanceof Boolean result)) {
                throw new IllegalArgumentException("WHERE expression must evaluate to boolean");
            }
            return result;
        }).toList();
        return new Table(input.schema(), rows);
    }

    private Table groupBy(GroupByPlan plan, Database database) {
        Table input = evaluate(plan.input(), database);
        Map<List<Object>, List<Row>> groups = new LinkedHashMap<>();

        for (Row row : input.rows()) {
            List<Object> key = plan.groupBy().stream()
                    .map(expression -> expressions.evaluate(expression, row, input)).toList();
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
        }

        // An aggregate query without GROUP BY still returns one row when the input is empty.
        if (plan.groupBy().isEmpty() && groups.isEmpty()) {
            groups.put(List.of(), new ArrayList<>());
        }

        List<Column> schema = new ArrayList<>();
        for (ExpressionAst expression : plan.groupBy()) {
            schema.add(new Column(((ColumnAst) expression).name()));
        }
        for (AggregateAst aggregate : plan.aggregates()) {
            schema.add(new Column(aggregate.columnName()));
        }

        List<Row> rows = new ArrayList<>();
        for (Map.Entry<List<Object>, List<Row>> group : groups.entrySet()) {
            List<Object> values = new ArrayList<>(group.getKey());
            for (AggregateAst aggregate : plan.aggregates()) {
                values.add(aggregate(aggregate, group.getValue(), input));
            }
            rows.add(new Row(values));
        }

        return new Table(schema, rows);
    }

    private Object aggregate(AggregateAst aggregate, List<Row> rows, Table input) {
        if (aggregate.function() == AggregateFunction.COUNT
                && aggregate.argument() instanceof ColumnAst column && column.name().equals("*")) {
            return (long) rows.size();
        }

        List<Object> values = new ArrayList<>();
        for (Row row : rows) {
            Object value = expressions.evaluate(aggregate.argument(), row, input);
            if (!NullValue.isNull(value)) values.add(value);
        }

        return switch (aggregate.function()) {
            case COUNT -> (long) values.size();
            case SUM -> sum(values);
            case AVG -> average(values);
            case MIN -> extreme(values, true);
            case MAX -> extreme(values, false);
        };
    }

    private Object sum(List<Object> values) {
        if (values.isEmpty()) return NullValue.INSTANCE;

        BigDecimal total = BigDecimal.ZERO;
        for (Object value : values) {
            if (!(value instanceof Number number)) {
                throw new IllegalArgumentException("SUM requires numeric values");
            }
            total = total.add(new BigDecimal(number.toString()));
        }

        try {
            return total.longValueExact();
        } catch (ArithmeticException e) {
            if (total.stripTrailingZeros().scale() <= 0) return total;
            return total.doubleValue();
        }
    }

    private Object average(List<Object> values) {
        if (values.isEmpty()) return NullValue.INSTANCE;

        BigDecimal total = BigDecimal.ZERO;
        for (Object value : values) {
            if (!(value instanceof Number number)) {
                throw new IllegalArgumentException("AVG requires numeric values");
            }
            total = total.add(new BigDecimal(number.toString()));
        }

        return total.divide(BigDecimal.valueOf(values.size()), MathContext.DECIMAL64).doubleValue();
    }

    private Object extreme(List<Object> values, boolean minimum) {
        if (values.isEmpty()) return NullValue.INSTANCE;

        Object result = values.get(0);
        for (int i = 1; i < values.size(); i++) {
            Object value = values.get(i);
            int comparison = expressions.compare(value, result);
            if ((minimum && comparison < 0) || (!minimum && comparison > 0)) {
                result = value;
            }
        }

        return result;
    }

    private Table sort(SortPlan plan, Database database) {
        Table input = evaluate(plan.input(), database);
        List<Row> rows = new ArrayList<>(input.rows());

        rows.sort((left, right) -> {
            for (OrderByAst orderBy : plan.orderBy()) {
                Object leftValue = expressions.evaluate(orderBy.expression(), left, input);
                Object rightValue = expressions.evaluate(orderBy.expression(), right, input);

                int comparison;
                if (NullValue.isNull(leftValue) || NullValue.isNull(rightValue)) {
                    if (NullValue.isNull(leftValue) && NullValue.isNull(rightValue)) {
                        comparison = 0;
                    } else {
                        comparison = NullValue.isNull(leftValue) ? -1 : 1;
                    }
                } else {
                    comparison = expressions.compare(leftValue, rightValue);
                }

                if (comparison != 0) {
                    return orderBy.ascending() ? comparison : -comparison;
                }
            }
            return 0;
        });

        return new Table(input.schema(), rows);
    }

    private Table project(ProjectPlan plan, Database database) {
        Table input = evaluate(plan.input(), database);
        if (plan.expressions().size() == 1 && plan.expressions().get(0) instanceof ColumnAst column
                && column.name().equals("*")) return input;

        List<Column> schema = plan.expressions().stream().map(this::projectedColumn).toList();
        List<Row> rows = input.rows().stream().map(row -> {
            List<Object> values = plan.expressions().stream()
                    .map(expression -> expressions.evaluate(expression, row, input)).toList();
            return new Row(values);
        }).toList();
        return new Table(schema, rows);
    }

    private Table distinct(DistinctPlan plan, Database database) {
        Table input = evaluate(plan.input(), database);
        List<Row> rows = input.rows().stream().distinct().toList();
        return new Table(input.schema(), rows);
    }

    private Column projectedColumn(ExpressionAst expression) {
        if (expression instanceof ColumnAst column) return new Column(column.name());
        if (expression instanceof AggregateAst aggregate) return new Column(aggregate.displayName());
        if (expression instanceof LiteralAst literal) return new Column(String.valueOf(literal.value()));

        throw new UnsupportedOperationException("Only columns, literals, and aggregate functions can be projected");
    }
}
