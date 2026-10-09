package dbms.planner.plan;

import dbms.parser.ast.ExpressionAst;

import java.util.List;

public record InsertPlan(String tableName, List<String> columns, List<List<ExpressionAst>> rows) implements Plan {
    public InsertPlan {
        columns = List.copyOf(columns);
        rows = rows.stream().map(List::copyOf).toList();
    }
}