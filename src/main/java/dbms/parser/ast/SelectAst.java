package dbms.parser.ast;

import java.util.List;
import java.util.Optional;

public record SelectAst(String tableName, List<ExpressionAst> selections,
                        Optional<ExpressionAst> where, Optional<Long> limit) implements AstNode {
    public SelectAst {
        selections = List.copyOf(selections);
        where = where == null ? Optional.empty() : where;
        limit = limit == null ? Optional.empty() : limit;
    }
}
