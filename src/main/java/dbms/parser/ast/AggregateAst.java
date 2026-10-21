package dbms.parser.ast;

import java.util.Locale;

public record AggregateAst(AggregateFunction function, ExpressionAst argument, boolean distinct) implements ExpressionAst {
    public AggregateAst(AggregateFunction function, ExpressionAst argument) {
        this(function, argument, false);
    }

    public String columnName() {
        String argumentName;
        if (argument instanceof ColumnAst column) {
            argumentName = column.name().toLowerCase(Locale.ROOT);
        } else {
            argumentName = argument.toString().toLowerCase(Locale.ROOT);
        }
        argumentName = argumentName.replaceAll("[^a-z0-9_]", "_");
        return "__agg_" + (distinct ? "distinct_" : "")
                + function.name().toLowerCase(Locale.ROOT) + "_" + argumentName;
    }

    public String displayName() {
        String argumentName = argument instanceof ColumnAst column ? column.name() : argument.toString();
        return function.name() + "(" + (distinct ? "DISTINCT " : "") + argumentName + ")";
    }
}
