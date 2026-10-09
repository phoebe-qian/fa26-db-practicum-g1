package dbms.parser;

import dbms.parser.ast.*;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NotExpression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Locale;

public final class JSqlParserAdapter implements SqlParser {
    private static final Map<Class<? extends Expression>, BinaryOperator> COMPARISONS = Map.of(
            EqualsTo.class, BinaryOperator.EQUAL,
            NotEqualsTo.class, BinaryOperator.NOT_EQUAL,
            GreaterThan.class, BinaryOperator.GREATER_THAN,
            GreaterThanEquals.class, BinaryOperator.GREATER_THAN_OR_EQUAL,
            MinorThan.class, BinaryOperator.LESS_THAN,
            MinorThanEquals.class, BinaryOperator.LESS_THAN_OR_EQUAL);

    @Override public AstNode parse(String sql) {
        try {
            Statement statement = CCJSqlParserUtil.parse(sql);
            if (!(statement instanceof Select select)) {
                throw unsupported("Only simple SELECT statements are supported");
            }
            PlainSelect plain;
            try {
                plain = select.getPlainSelect();
            } catch (ClassCastException e) {
                throw unsupported("Only simple SELECT statements are supported");
            }
            if (!(plain.getFromItem() instanceof Table table)) {
                throw unsupported("SELECT must read from one named table");
            }
            if (plain.getJoins() != null) {
                throw unsupported("Joins are not supported");
            }
            if (plain.getGroupBy() != null && (plain.getGroupBy().isMysqlWithRollup()
                    || (plain.getGroupBy().getGroupingSets() != null
                    && !plain.getGroupBy().getGroupingSets().isEmpty()))) {
                throw unsupported("GROUPING SETS and ROLLUP are not supported");
            }
            if (plain.getDistinct() != null && plain.getDistinct().getOnSelectItems() != null) {
                throw unsupported("DISTINCT ON is not supported");
            }
            if (plain.getOffset() != null || plain.getFetch() != null) {
                throw unsupported("OFFSET and FETCH are not supported");
            }
            List<ExpressionAst> selections = new ArrayList<>();
            for (SelectItem<?> item : plain.getSelectItems()) {
                if (item.getAlias() != null) {
                    throw unsupported("Select-item aliases are not supported");
                }
                Expression expression = item.getExpression();
                selections.add(expression instanceof AllColumns ? new ColumnAst("*") : expression(expression));
            }
            List<ExpressionAst> groupBy = new ArrayList<>();
            if (plain.getGroupBy() != null && plain.getGroupBy().getGroupByExpressionList() != null) {
                for (Object item : plain.getGroupBy().getGroupByExpressionList()) {
                    if (!(item instanceof Expression groupExpression)) {
                        throw unsupported("Unsupported GROUP BY expression");
                    }
                    groupBy.add(expression(groupExpression));
                }
            }

            Optional<ExpressionAst> where = Optional.ofNullable(plain.getWhere()).map(this::expression);
            if (where.isPresent() && containsAggregate(where.get())) {
                throw unsupported("Aggregate functions are not allowed in WHERE");
            }
            if (groupBy.stream().anyMatch(this::containsAggregate)) {
                throw unsupported("Aggregate functions are not allowed in GROUP BY");
            }
            List<OrderByAst> orderBy = new ArrayList<>();
            if (plain.getOrderByElements() != null) {
                for (OrderByElement item : plain.getOrderByElements()) {
                    orderBy.add(new OrderByAst(
                            expression(item.getExpression()),
                            item.isAsc()
                    ));
                }
            }
            Optional<ExpressionAst> having = Optional.ofNullable(plain.getHaving()).map(this::expression);
            return new SelectAst(table.getName(), selections,
                    where, orderBy,
                    Optional.ofNullable(plain.getLimit()).map(this::limit),
                    plain.getDistinct() != null, groupBy, having);
        } catch (JSQLParserException e) {
            throw new IllegalArgumentException("Invalid SQL: " + e.getMessage(), e);
        }
    }

    private ExpressionAst expression(Expression expression) {
        if (expression instanceof ParenthesedExpressionList<?> list && list.size() == 1) {
            return expression(list.get(0));
        }
        if (expression instanceof Column column) return new ColumnAst(column.getColumnName());
        if (expression instanceof LongValue value) return new LiteralAst(value.getValue());
        if (expression instanceof DoubleValue value) return new LiteralAst(value.getValue());
        if (expression instanceof StringValue value) return new LiteralAst(value.getValue());
        if (expression instanceof Function function) return aggregate(function);
        if (expression instanceof NotExpression not) return new NotExpressionAst(expression(not.getExpression()));
        if (expression instanceof Between between) return between(between);
        BinaryOperator comparison = COMPARISONS.get(expression.getClass());
        if (comparison != null) return binary((BinaryExpression) expression, comparison);
        if (expression instanceof AndExpression and) return booleanExpression(and, BooleanOperator.AND);
        if (expression instanceof OrExpression or) return booleanExpression(or, BooleanOperator.OR);
        throw unsupported("Unsupported expression: " + expression);
    }

    /** Returns the row count of a plain {@code LIMIT n}; rejects offsets, non-literals, and values beyond a long. */
    private long limit(Limit limit) {
        if (limit.getOffset() != null) { // MySQL-style LIMIT offset, count
            throw unsupported("OFFSET and FETCH are not supported");
        }
        if (limit.getByExpressions() != null || !(limit.getRowCount() instanceof LongValue value)) {
            throw unsupported("LIMIT must be a non-negative integer literal");
        }
        try {
            return value.getValue();
        } catch (NumberFormatException e) {
            throw unsupported("LIMIT is too large: " + value.getStringValue());
        }
    }

    private ExpressionAst aggregate(Function function) {
        AggregateFunction aggregateFunction;
        try {
            aggregateFunction = AggregateFunction.valueOf(
                    function.getName().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw unsupported("Unsupported function: " + function.getName());
        }
        if (function.isDistinct()) {
            throw unsupported("DISTINCT aggregate arguments are not supported");
        }
        ExpressionAst argument;
        boolean countStar = function.getParameters() != null
                && function.getParameters().size() == 1
                && function.getParameters().get(0) instanceof AllColumns;
        if (function.isAllColumns() || countStar) {
            if (aggregateFunction != AggregateFunction.COUNT) {
                throw unsupported("Only COUNT(*) may use *");
            }
            argument = new ColumnAst("*");
        } else {
            if (function.getParameters() == null
                    || function.getParameters().size() != 1) {
                throw unsupported(aggregateFunction + " requires exactly one argument");
            }
            argument = expression(function.getParameters().get(0));
            if (containsAggregate(argument)) {
                throw unsupported("Nested aggregate functions are not supported");
            }

            if (argument instanceof ColumnAst column && column.name().equals("*")) {
                throw unsupported("Only COUNT(*) may use *");
            }
        }
        return new AggregateAst(aggregateFunction, argument);
    }

    private boolean containsAggregate(ExpressionAst expression) {
        if (expression instanceof AggregateAst) return true;

        if (expression instanceof BinaryExpressionAst binary) {
            return containsAggregate(binary.left()) || containsAggregate(binary.right());
        }
        if (expression instanceof BooleanExpressionAst bool) {
            return containsAggregate(bool.left()) || containsAggregate(bool.right());
        }
        if (expression instanceof NotExpressionAst not) {
            return containsAggregate(not.expression());
        }
        if (expression instanceof BetweenExpressionAst between) {
            return containsAggregate(between.value()) || containsAggregate(between.low())
                    || containsAggregate(between.high());
        }
        return false;
    }

    private ExpressionAst binary(BinaryExpression expression, BinaryOperator operator) {
        return new BinaryExpressionAst(expression(expression.getLeftExpression()), operator,
                expression(expression.getRightExpression()));
    }

    private ExpressionAst booleanExpression(BinaryExpression expression, BooleanOperator operator) {
        return new BooleanExpressionAst(expression(expression.getLeftExpression()), operator,
                expression(expression.getRightExpression()));
    }

    private ExpressionAst between(Between between) {
        BetweenExpressionAst range = new BetweenExpressionAst(expression(between.getLeftExpression()),
                expression(between.getBetweenExpressionStart()),
                expression(between.getBetweenExpressionEnd()));
        return between.isNot() ? new NotExpressionAst(range) : range;
    }

    private IllegalArgumentException unsupported(String message) {
        return new IllegalArgumentException(message);
    }
}
