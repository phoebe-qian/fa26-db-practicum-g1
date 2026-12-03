package dbms.evaluator;

import dbms.data.Row;
import dbms.data.Table;
import dbms.data.NullValue;
import dbms.data.Values;
import dbms.parser.ast.*;

public final class ExpressionEvaluator {
    interface Subqueries {
        Table run(SubqueryAst subquery, Row row, Table input);
        Object outer(OuterColumnAst column);
    }
    private final Subqueries subqueries;
    public ExpressionEvaluator() { this(null); }
    ExpressionEvaluator(Subqueries subqueries) { this.subqueries = subqueries; }

    public Object evaluate(ExpressionAst expression, Row row, Table input) {
        if (expression instanceof OuterColumnAst column) return subqueries.outer(column);
        if (expression instanceof SubqueryAst sub) {
            Table result = subqueries.run(sub, row, input);
            Object value;
            if (sub.operand() == null) value = !result.rows().isEmpty();
            else {
                Object operand = evaluate(sub.operand(), row, input);
                value = false;
                for (Row candidate : result.rows()) {
                    Object item = candidate.valueAt(0);
                    if (NullValue.isNull(operand) || NullValue.isNull(item)) value = NullValue.INSTANCE;
                    else if (compare(operand, item) == 0) { value = true; break; }
                }
            }
            return sub.negated() && !NullValue.isNull(value) ? !((Boolean) value) : value;
        }
        if (expression instanceof ColumnAst column) {
            return row.valueAt(input.columnIndex(column.table(), column.name()));
        }
        if (expression instanceof LiteralAst literal) return literal.value();
        if (expression instanceof AggregateAst aggregate) return row.valueAt(input.columnIndex(aggregate.columnName()));
        if (expression instanceof IsNullAst isNull) {
            //Unlike comparisons, IS [NOT] NULL never yeiles "unknown" (NullValue) but always true or false.
            boolean isNullValue = NullValue.isNull(evaluate(isNull.operand(), row, input));
            return isNull.negated() ? !isNullValue : isNullValue;
        }
        if (expression instanceof AliasAst alias) return evaluate(alias.expression(), row, input);
        if (expression instanceof BinaryExpressionAst binary) {
            Object left = evaluate(binary.left(), row, input);
            Object right = evaluate(binary.right(), row, input);
            // SQL three-valued logic: any comparison involving NULL is "unknown" (represented by NullValue).
            if (NullValue.isNull(left) || NullValue.isNull(right)) return NullValue.INSTANCE;
            int comparison = compare(left, right);
            return switch (binary.operator()) {
                case EQUAL -> comparison == 0;
                case NOT_EQUAL -> comparison != 0;
                case GREATER_THAN -> comparison > 0;
                case GREATER_THAN_OR_EQUAL -> comparison >= 0;
                case LESS_THAN -> comparison < 0;
                case LESS_THAN_OR_EQUAL -> comparison <= 0;
            };
        }
        if (expression instanceof BooleanExpressionAst bool) {
            Object left = evaluate(bool.left(), row, input);
            Object right = evaluate(bool.right(), row, input);
            return switch (bool.operator()) {
                case AND -> and(left, right);
                case OR -> or(left, right);
            };
        }
        if (expression instanceof NotExpressionAst not) {
            Boolean value = truth(evaluate(not.expression(), row, input));
            return value == null ? NullValue.INSTANCE : !value;
        }
        if (expression instanceof BetweenExpressionAst between) {
            Object value = evaluate(between.value(), row, input);
            Object low = evaluate(between.low(), row, input);
            Object high = evaluate(between.high(), row, input);
            // value >= low AND value <= high; a NULL bound is unknown, and false still wins.
            Object lower = NullValue.isNull(value) || NullValue.isNull(low)
                    ? NullValue.INSTANCE : compare(value, low) >= 0;
            Object upper = NullValue.isNull(value) || NullValue.isNull(high)
                    ? NullValue.INSTANCE : compare(value, high) <= 0;
            return and(lower, upper);
        }
        throw new UnsupportedOperationException("Unsupported expression: " + expression);
    }

    /** TRUE, FALSE, or null when the operand is SQL unknown. */
    private Boolean truth(Object value) {
        if (NullValue.isNull(value)) return null;
        if (value instanceof Boolean result) return result;
        throw new IllegalArgumentException("Boolean operator requires a boolean operand");
    }

    private Object and(Object left, Object right) {
        Boolean l = truth(left);
        Boolean r = truth(right);
        if (Boolean.FALSE.equals(l) || Boolean.FALSE.equals(r)) return false;
        if (l == null || r == null) return NullValue.INSTANCE;
        return true;
    }

    private Object or(Object left, Object right) {
        Boolean l = truth(left);
        Boolean r = truth(right);
        if (Boolean.TRUE.equals(l) || Boolean.TRUE.equals(r)) return true;
        if (l == null || r == null) return NullValue.INSTANCE;
        return false;
    }

    int compare(Object left, Object right) {
        return Values.compare(left, right);
    }
}
