
package dbms.planner;

import dbms.data.Database;
import dbms.data.Table;
import dbms.data.Column;
import dbms.parser.ast.*;
import dbms.planner.plan.*;

import java.util.List;
import java.util.ArrayList;

public final class SimplePlanner implements Planner {

    public Plan plan(AstNode ast) {
        return plan(ast, null);
    }

    @Override
    public Plan plan(AstNode ast, Database database) {

        if (ast instanceof CreateTableAst create) {
            return new CreateTablePlan(
                    create.tableName(),
                    create.columns());
        }

        if (ast instanceof ExplainAst explain) {
            return new ExplainPlan(
                    plan(explain.query(), database));
        }

        if (ast instanceof InsertAst insert) {
            return new InsertPlan(
                    insert.tableName(),
                    insert.columns(),
                    insert.rows());
        }

        if (ast instanceof UpdateAst update) {
            return new UpdatePlan(
                    update.tableName(),
                    update.assignments(),
                    update.where());
        }

        if (ast instanceof DeleteAst delete) {
            return new DeletePlan(
                    delete.tableName(),
                    delete.where());
        }

        if (!(ast instanceof SelectAst select)) {
            throw new IllegalArgumentException(
                    "Unsupported AST node: "
                    + ast.getClass().getSimpleName());
        }

        if (database != null) {
            validateNames(select, database);
        }

        Plan plan = new ScanPlan(select.tableName());
        if (select.join().isPresent()) {
            JoinAst join = select.join().get();
            plan = new JoinPlan(plan, new ScanPlan(join.tableName()), join.condition());
        }

        if (select.where().isPresent()) {
            plan = new FilterPlan(
                    plan,
                    select.where().get());
        }

        if (!select.orderBy().isEmpty()) {
            plan = new SortPlan(
                    plan,
                    select.orderBy());
        }

        plan = new ProjectPlan(plan, select.selections());
        if (select.distinct()) plan = new DistinctPlan(plan);
        if (select.limit().isPresent()) plan = new LimitPlan(plan, select.limit().get());
        return plan;
    }


    private void validateNames(SelectAst select, Database database) {
        Table shape = database.table(select.tableName());
        String scope = "table \"" + select.tableName() + "\"";

        if (select.join().isPresent()) {
            JoinAst join = select.join().get();
            Table right = database.table(join.tableName());
            List<Column> schema = new ArrayList<>(shape.qualifiedBy(select.tableName()).schema());
            schema.addAll(right.qualifiedBy(join.tableName()).schema());
            shape = new Table(schema, List.of());     // schema only: used purely for name lookup
            scope = "tables \"" + select.tableName() + "\" and \"" + join.tableName() + "\"";
            validateColumns(join.condition(), shape, scope);
        }

        for (ExpressionAst selection : select.selections()) validateColumns(selection, shape, scope);
        if (select.where().isPresent()) validateColumns(select.where().get(), shape, scope);
        for (OrderByAst order : select.orderBy()) validateColumns(order.expression(), shape, scope);
    }

 
    private void validateColumns(
            ExpressionAst expression,
            Table shape,
            String scope) {

        if (expression instanceof ColumnAst column) {
            if (column.name().equals("*")) return;
            try {
                shape.columnIndex(column.table(), column.name());
            } catch (IllegalArgumentException e) {
                if (e.getMessage().startsWith("Ambiguous")) throw e;
                String shown = column.table() == null ? column.name() : column.table() + "." + column.name();
                throw new IllegalArgumentException("Column \"" + shown + "\" is not in " + scope, e);
            }

        } else if (expression instanceof BinaryExpressionAst binary) {
            validateColumns(binary.left(), shape, scope);
            validateColumns(binary.right(), shape, scope);

        } else if (expression instanceof BooleanExpressionAst bool) {
            validateColumns(bool.left(), shape, scope);
            validateColumns(bool.right(), shape, scope);

        } else if (expression instanceof NotExpressionAst not) {
            validateColumns(not.expression(), shape, scope);

        } else if (expression instanceof BetweenExpressionAst between) {
            validateColumns(between.value(), shape, scope);
            validateColumns(between.low(), shape, scope);
            validateColumns(between.high(), shape, scope);

        } else if (expression instanceof IsNullAst isNull) {
            validateColumns(isNull.operand(), shape, scope);

        } else if (!(expression instanceof LiteralAst)) {
            throw new IllegalArgumentException(
                    "Unsupported expression: " + expression);
        }
    }
}
