package dbms.planner.plan;

import java.util.List;
import dbms.parser.ast.ColumnDefinitionAst;

public record CreateTablePlan(String tableName, List<ColumnDefinitionAst> columns) implements Plan {
    public CreateTablePlan {columns = List.copyOf(columns); }
}
