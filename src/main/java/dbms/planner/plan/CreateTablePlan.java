package dbms.planner.plan;

import java.util.List;
import dbms.data.TableConstraints;
import dbms.parser.ast.ColumnDefinitionAst;

public record CreateTablePlan(String tableName, List<ColumnDefinitionAst> columns, TableConstraints constraints) implements Plan {
    public CreateTablePlan {columns = List.copyOf(columns); }
}
