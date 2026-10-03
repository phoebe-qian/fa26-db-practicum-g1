package dbms.evaluator;

import dbms.data.Row;
import dbms.data.Table;
import dbms.data.NullValue;
import dbms.parser.ast.*;

import java.math.BigDecimal;

public final class ExpressionEvaluator {
    public Object evaluate(ExpressionAst expression, Row row, Table input) {
        if (expression instanceof ColumnAst column) {
            return row.valueAt(input.columnIndex(column.name()));
        }
        if (expression instanceof LiteralAst literal) return literal.value();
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
            boolean left = booleanValue(evaluate(bool.left(), row, input));
            boolean right = booleanValue(evaluate(bool.right(), row, input));
            return switch (bool.operator()) {
                case AND -> left && right;
                case OR -> left || right;
            };
        }
        if (expression instanceof NotExpressionAst not) {
            return !booleanValue(evaluate(not.expression(), row, input));
        }
        if (expression instanceof BetweenExpressionAst between) {
            Object value = evaluate(between.value(), row, input);
            Object low = evaluate(between.low(), row, input);
            Object high = evaluate(between.high(), row, input);
            return compare(value, low) >= 0 && compare(value, high) <= 0;
        }
        throw new UnsupportedOperationException("Unsupported expression: " + expression);
    }

    private boolean booleanValue(Object value) {
        if (value instanceof Boolean result) return result;
        throw new IllegalArgumentException("Boolean operator requires a boolean operand");
    }

    private int compare(Object left, Object right) {
        if (left instanceof Number l && right instanceof Number r) {
            return new BigDecimal(l.toString()).compareTo(new BigDecimal(r.toString()));
        }
        if (left instanceof String l && right instanceof String r) return l.compareTo(r);
        throw new IllegalArgumentException("Cannot compare values: " + left + " and " + right);
    }
}
