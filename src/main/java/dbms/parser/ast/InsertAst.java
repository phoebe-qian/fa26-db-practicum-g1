package dbms.parser.ast;

import java.util.List;

public record InsertAst(String tableName, List<String> columns, List<List<ExpressionAst>> rows) implements AstNode {
    public InsertAst {
        columns = List.copyOf(columns);
        rows = rows.stream().map(List::copyOf).toList();
    }
}