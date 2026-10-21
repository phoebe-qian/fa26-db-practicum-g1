
package dbms.planner;

import dbms.data.Database;
import dbms.data.Table;
import dbms.parser.ast.*;
import dbms.planner.plan.*;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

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

        if (ast instanceof TransactionAst transaction) {
            return new TransactionPlan(transaction.command());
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
        return finish(select, scanned(select));
    }

    private static Plan scanned(SelectAst select) {
        Plan plan = new ScanPlan(select.tableName());
        if (select.where().isPresent()) {
            plan = new FilterPlan(plan, select.where().get());
        }
        return plan;
    }

    /** Group, sort, project, distinct, and limit over an access path chosen by the caller. */
    Plan finish(SelectAst select, Plan plan) {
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
            if (select.having().isPresent()) {
                plan = new FilterPlan(plan, select.having().get());
            }
            if (!select.orderBy().isEmpty()) {
                plan = new SortPlan(plan, select.orderBy());
            }
        } else if (!select.orderBy().isEmpty()) {
            plan = new SortPlan(plan, select.orderBy());
        }

        plan = new ProjectPlan(plan, select.selections());
        if (select.distinct()) plan = new DistinctPlan(plan);
        if (select.limit().isPresent()) plan = new LimitPlan(plan, select.limit().get());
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
        if (expression instanceof IsNullAst isNull) return containsAggregate(isNull.operand());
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
        } else if (expression instanceof IsNullAst isNull) {
            collectAggregates(isNull.operand(), aggregates);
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
        } else if (expression instanceof IsNullAst isNull) {
            validateGroupedExpression(isNull.operand(), groupColumns);
        } else if (expression instanceof BetweenExpressionAst between) {
            validateGroupedExpression(between.value(), groupColumns);
            validateGroupedExpression(between.low(), groupColumns);
            validateGroupedExpression(between.high(), groupColumns);
        }
    }

    void validateNames(SelectAst select, Database database) {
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
      
        for (ExpressionAst expression : select.groupBy()) {
            validateColumns(expression, table, select.tableName());
        }

        if (select.having().isPresent()) {
            validateColumns(select.having().get(), table, select.tableName());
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

        } else if (expression instanceof AggregateAst aggregate) {
            validateColumns(aggregate.argument(), table, tableName);
          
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
