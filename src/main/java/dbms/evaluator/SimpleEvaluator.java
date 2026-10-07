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
        if (plan instanceof CreateTablePlan create) return createTable(create, database);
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

        List<Column> schema = plan.expressions().stream().map(e -> projectedColumn(e, input)).toList();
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

    private Column projectedColumn(ExpressionAst expression, Table input) {
        if (expression instanceof ColumnAst column) {
            return new Column(column.name(), input.schema().get(input.columnIndex(column.name())).type());
        }
        throw new UnsupportedOperationException("Only column projection is supported");
    }

    private Table createTable(CreateTablePlan plan, Database database) {
        if (database.hasTable(plan.tableName())) {
            throw new IllegalArgumentException("Table already exists: " + plan.tableName());
        }
        List<Column> schema = plan.columns().stream()
                .map(column -> new Column(column.name(), column.type())).toList();
        Table table = new Table(schema, List.of());
        database.addTable(plan.tableName(), table);
        return table;
    }
}
