
package dbms.planner;

import dbms.data.Database;
import dbms.data.Table;
import dbms.data.Column;
import dbms.parser.ast.*;
import dbms.planner.plan.*;

import java.util.List;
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

        if (ast instanceof CreateIndexAst create) {
            return new CreateIndexPlan(create.name(), create.tableName(), create.column(), create.unique());
        }

        if (ast instanceof DropIndexAst drop) {
            return new DropIndexPlan(drop.name());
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

        if (SubqueryPlanner.needed(select)) return SubqueryPlanner.plan(select, database);
        if (database != null) {
            validateNames(select, database);
        }
        return finish(select, scanned(select));
    }

    private static Plan scanned(SelectAst select) {
        Plan plan = new ScanPlan(select.tableName());
        if (select.join().isPresent()) {
            JoinAst join = select.join().get();
            plan = new JoinPlan(plan, new ScanPlan(join.tableName()), join.condition(), join.joinType());
        }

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
      
        for (ExpressionAst expression : select.groupBy()) {
            validateColumns(expression, shape, scope);
        }

        if (select.having().isPresent()) {
            validateColumns(select.having().get(), shape, scope);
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

        } else if (expression instanceof AggregateAst aggregate) {
            validateColumns(aggregate.argument(), shape, scope);
          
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
