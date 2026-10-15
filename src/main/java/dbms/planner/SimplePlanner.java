
package dbms.planner;

import dbms.data.Database;
import dbms.data.Table;
import dbms.parser.ast.*;
import dbms.planner.plan.*;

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
        Table table = database.table(select.tableName());

        for (ExpressionAst selection : select.selections()) {
            validateColumns(
                    selection,
                    table,
                    select.tableName());
        }

        if (select.where().isPresent()) {
            validateColumns(
                    select.where().get(),
                    table,
                    select.tableName());
        }

        for (OrderByAst order : select.orderBy()) {
            validateColumns(
                    order.expression(),
                    table,
                    select.tableName());
        }
    }

 
    private void validateColumns(
            ExpressionAst expression,
            Table table,
            String tableName) {

        if (expression instanceof ColumnAst column) {
            if (column.name().equals("*")) {
                return;
            }

            boolean known = table.schema().stream()
                    .anyMatch(c -> c.name().equalsIgnoreCase(
                            column.name()));

            if (!known) {
                throw new IllegalArgumentException(
                        "Column \"" + column.name()
                        + "\" is not in table \""
                        + tableName + "\"");
            }

        } else if (expression instanceof BinaryExpressionAst binary) {
            validateColumns(binary.left(), table, tableName);
            validateColumns(binary.right(), table, tableName);

        } else if (expression instanceof BooleanExpressionAst bool) {
            validateColumns(bool.left(), table, tableName);
            validateColumns(bool.right(), table, tableName);

        } else if (expression instanceof NotExpressionAst not) {
            validateColumns(not.expression(), table, tableName);

        } else if (expression instanceof BetweenExpressionAst between) {
            validateColumns(between.value(), table, tableName);
            validateColumns(between.low(), table, tableName);
            validateColumns(between.high(), table, tableName);

        } else if (expression instanceof IsNullAst isNull) {
            validateColumns(isNull.operand(), table, tableName);

        } else if (!(expression instanceof LiteralAst)) {
            throw new IllegalArgumentException(
                    "Unsupported expression: " + expression);
        }
    }
}
