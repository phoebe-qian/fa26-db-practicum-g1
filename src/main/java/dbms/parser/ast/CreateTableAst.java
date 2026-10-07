package dbms.parser.ast;

import java.util.List;

public record CreateTableAst(String tableName, List<ColumnDefinitionAst> columns) implements AstNode {
    public CreateTableAst {columns = List.copyOf(columns); }
    
}
