package dbms.parser.ast;

import java.util.List;
import dbms.data.TableConstraints;

public record CreateTableAst(String tableName, List<ColumnDefinitionAst> columns, TableConstraints constraints) implements AstNode {
    public CreateTableAst {columns = List.copyOf(columns); }
    
}
