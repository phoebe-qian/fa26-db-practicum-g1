package dbms.planner.plan;

import dbms.parser.ast.ExpressionAst;

import java.util.List;

public record InsertPlan(String tableName, List<String> columns, List<ExpressionAst> values) implements Plan {
    public InsertPlan {
        columns = List.copyOf(columns);
        values = List.copyOf(values);
    }
}