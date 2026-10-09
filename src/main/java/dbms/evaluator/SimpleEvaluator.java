package dbms.evaluator;

import dbms.data.*;
import dbms.parser.ast.AssignmentAst;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.ExpressionAst;
import dbms.planner.plan.*;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class SimpleEvaluator implements Evaluator {
    private final ExpressionEvaluator expressions = new ExpressionEvaluator();

    @Override public Table evaluate(Plan plan, Database database) {
        if (plan instanceof ScanPlan scan) return database.table(scan.tableName());
        if (plan instanceof FilterPlan filter) return filter(filter, database);
        if (plan instanceof ProjectPlan project) return project(project, database);
        if (plan instanceof DistinctPlan distinct) return distinct(distinct, database);
        if (plan instanceof InsertPlan insert) return insert(insert, database);
        if (plan instanceof UpdatePlan update) return update(update, database);
        if (plan instanceof DeletePlan delete) return delete(delete, database);
        throw new UnsupportedOperationException("Unsupported plan: " + plan);
    }

    private Table insert(InsertPlan plan, Database database) {
        Table input = database.table(plan.tableName());
        List<String> columns = plan.columns().isEmpty()
                ? input.schema().stream().map(Column::name).toList() : plan.columns();
        List<Row> rows = new ArrayList<>(input.rows());
        for (List<ExpressionAst> row : plan.rows()) {
            if (columns.size() != row.size()) {
                throw new IllegalArgumentException("INSERT column and value counts do not match");
            }
            List<Object> values = new ArrayList<>(Collections.nCopies(input.schema().size(), NullValue.INSTANCE));
            for (int i = 0; i < columns.size(); i++) {
                int columnIndex = input.columnIndex(columns.get(i));
                if (!(row.get(i) instanceof dbms.parser.ast.LiteralAst literal)) {
                    throw new IllegalArgumentException("INSERT values must be literals");
                }
                values.set(columnIndex, literal.value());
            }
            rows.add(new Row(values));
        }
        Table updated = new Table(input.schema(), rows);
        database.replaceTable(plan.tableName(), updated);
        return updated;
    }

    private Table update(UpdatePlan plan, Database database) {
        Table input = database.table(plan.tableName());
        List<Row> rows = input.rows().stream().map(row -> {
            if (!matches(plan.where(), row, input)) return row;
            List<Object> values = new ArrayList<>(row.values());
            for (AssignmentAst assignment : plan.assignments()) {
                int columnIndex = input.columnIndex(assignment.columnName());
                values.set(columnIndex, expressions.evaluate(assignment.value(), row, input));
            }
            return new Row(values);
        }).toList();
        Table updated = new Table(input.schema(), rows);
        database.replaceTable(plan.tableName(), updated);
        return updated;
    }

    private Table delete(DeletePlan plan, Database database) {
        Table input = database.table(plan.tableName());
        List<Row> rows = input.rows().stream()
                .filter(row -> !matches(plan.where(), row, input)).toList();
        Table updated = new Table(input.schema(), rows);
        database.replaceTable(plan.tableName(), updated);
        return updated;
    }

    private boolean matches(java.util.Optional<ExpressionAst> where, Row row, Table input) {
        if (where.isEmpty()) return true;
        Object value = expressions.evaluate(where.get(), row, input);
        if (NullValue.isNull(value)) return false;
        if (!(value instanceof Boolean result)) {
            throw new IllegalArgumentException("WHERE expression must evaluate to boolean");
        }
        return result;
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

    private Column projectedColumn(ExpressionAst expression) {
        if (expression instanceof ColumnAst column) return new Column(column.name());
        throw new UnsupportedOperationException("Only column projection is supported");
    }
}
