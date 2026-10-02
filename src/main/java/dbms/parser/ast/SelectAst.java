package dbms.parser.ast;

import java.util.List;
import java.util.Optional;

public record SelectAst(String tableName, List<ExpressionAst> selections,
                        Optional<ExpressionAst> where, List<OrderByAst> orderBy) implements AstNode {
    public SelectAst {
        selections = List.copyOf(selections);
        where = where == null ? Optional.empty() : where;
        orderBy = List.copyOf(orderBy);
    }

    public SelectAst(String tableName, List<ExpressionAst> selections,
                     Optional<ExpressionAst> where) {
        this(tableName, selections, where, List.of());
    }
}
