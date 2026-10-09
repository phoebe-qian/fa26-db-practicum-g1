package dbms.evaluator;

import dbms.data.*;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.ExpressionAst;
import dbms.planner.plan.*;
import dbms.parser.ast.OrderByAst;
import java.util.ArrayList;

import java.util.List;

public final class SimpleEvaluator implements Evaluator {
    private final ExpressionEvaluator expressions = new ExpressionEvaluator();

    @Override public Table evaluate(Plan plan, Database database) {
        if (plan instanceof ScanPlan scan) return database.table(scan.tableName());
        if (plan instanceof FilterPlan filter) return filter(filter, database);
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
        throw new UnsupportedOperationException("Only column projection is supported");
    }
}
