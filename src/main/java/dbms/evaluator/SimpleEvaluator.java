package dbms.evaluator;

import dbms.data.*;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.ExpressionAst;
import dbms.planner.plan.*;

import java.util.List;

public final class SimpleEvaluator implements Evaluator {
    private final ExpressionEvaluator expressions = new ExpressionEvaluator();

    @Override public Table evaluate(Plan plan, Database database) {
        if (plan instanceof ScanPlan scan) return database.table(scan.tableName());
        if (plan instanceof FilterPlan filter) return filter(filter, database);
        if (plan instanceof ProjectPlan project) return project(project, database);
        if (plan instanceof DistinctPlan distinct) return distinct(distinct, database);
        if (plan instanceof LimitPlan limit) return limit(limit, database);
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

    /** Keeps the first {@code count} rows of the input, in input order. */
    private Table limit(LimitPlan plan, Database database) {
        Table input = evaluate(plan.input(), database);
        List<Row> rows = input.rows().stream().limit(plan.count()).toList();
        return new Table(input.schema(), rows);
    }

    private Column projectedColumn(ExpressionAst expression) {
        if (expression instanceof ColumnAst column) return new Column(column.name());
        throw new UnsupportedOperationException("Only column projection is supported");
    }
}
