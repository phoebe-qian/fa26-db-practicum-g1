package dbms.parser.ast;

import java.util.Optional;

public record DeleteAst(String tableName, Optional<ExpressionAst> where) implements AstNode {
    public DeleteAst {
        where = where == null ? Optional.empty() : where;
    }
}