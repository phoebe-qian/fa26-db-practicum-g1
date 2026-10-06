package dbms.planner;

import dbms.data.Database;
import dbms.data.Table;
import dbms.parser.ast.AstNode;
import dbms.parser.ast.BetweenExpressionAst;
import dbms.parser.ast.BinaryExpressionAst;
import dbms.parser.ast.BooleanExpressionAst;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.ExpressionAst;
import dbms.parser.ast.LiteralAst;
import dbms.parser.ast.NotExpressionAst;
import dbms.parser.ast.SelectAst;
import dbms.planner.plan.*;

public final class SimplePlanner implements Planner {
    @Override public Plan plan(AstNode ast, Database database) {
        if (!(ast instanceof SelectAst select)) {
            throw new IllegalArgumentException("Unsupported AST node: " + ast.getClass().getSimpleName());
        }
        // Temporary: reject LIMIT and ORDER BY until planning and evaluation support them, rather than silently ignoring them.
        if (select.limit().isPresent()) throw new IllegalArgumentException("LIMIT is not supported");
        if (!select.orderBy().isEmpty()) throw new IllegalArgumentException("ORDER BY is not supported");
        validateNames(select, database);
        Plan plan = new ScanPlan(select.tableName());
        if (select.where().isPresent()) plan = new FilterPlan(plan, select.where().get());
        plan = new ProjectPlan(plan, select.selections());
        if (select.distinct()) plan = new DistinctPlan(plan);
        return plan;
    }

    /** Fails before evaluation, whatever the table size, when the table or a column it names does not exist. */
    private void validateNames(SelectAst select, Database database) {
        Table table = database.table(select.tableName());
        for (ExpressionAst selection : select.selections()) validateColumns(selection, table, select.tableName());
        if (select.where().isPresent()) validateColumns(select.where().get(), table, select.tableName());
    }

    private void validateColumns(ExpressionAst expression, Table table, String tableName) {
        if (expression instanceof ColumnAst column) {
            if (column.name().equals("*")) return;
            boolean known = table.schema().stream().anyMatch(c -> c.name().equalsIgnoreCase(column.name()));
            if (!known) throw new IllegalArgumentException(
                    "Column \"" + column.name() + "\" is not in table \"" + tableName + "\"");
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
        } else if (!(expression instanceof LiteralAst)) {
            // Fail loudly so a new expression type cannot slip past name checking.
            throw new IllegalArgumentException("Unsupported expression: " + expression);
        }
    }
}
