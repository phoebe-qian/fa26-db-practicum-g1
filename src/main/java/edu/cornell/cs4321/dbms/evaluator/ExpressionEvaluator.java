package edu.cornell.cs4321.dbms.evaluator;

import edu.cornell.cs4321.dbms.data.Row;
import edu.cornell.cs4321.dbms.data.Table;
import edu.cornell.cs4321.dbms.parser.ast.*;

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
        throw new UnsupportedOperationException("Unsupported expression: " + expression);
    }

    private int compare(Object left, Object right) {
        if (left instanceof Number l && right instanceof Number r) {
            return new BigDecimal(l.toString()).compareTo(new BigDecimal(r.toString()));
        }
        if (left instanceof String l && right instanceof String r) return l.compareTo(r);
        throw new IllegalArgumentException("Cannot compare values: " + left + " and " + right);
    }
}
