package dbms.parser.ast;

import java.util.List;

public record InsertAst(String tableName, List<String> columns, List<ExpressionAst> values) implements AstNode {
    public InsertAst {
        columns = List.copyOf(columns);
        values = List.copyOf(values);
    }
}