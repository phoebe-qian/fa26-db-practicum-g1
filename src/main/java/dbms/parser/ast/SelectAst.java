package dbms.parser.ast;

import java.util.List;
import java.util.Optional;

public record SelectAst(String tableName, List<ExpressionAst> selections,
                        Optional<ExpressionAst> where, List<OrderByAst> orderBy,
                        Optional<Long> limit) implements AstNode {
    public SelectAst {
        selections = List.copyOf(selections);
        where = where == null ? Optional.empty() : where;
        orderBy = orderBy == null ? List.of() : List.copyOf(orderBy);
        limit = limit == null ? Optional.empty() : limit;
    }

    public SelectAst(String tableName, List<ExpressionAst> selections,
                     Optional<ExpressionAst> where) {
        this(tableName, selections, where, List.of(), Optional.empty());
    }

    public SelectAst(String tableName, List<ExpressionAst> selections,
                     Optional<ExpressionAst> where, List<OrderByAst> orderBy) {
        this(tableName, selections, where, orderBy, Optional.empty());
    }

    public SelectAst(String tableName, List<ExpressionAst> selections,
                     Optional<ExpressionAst> where, Optional<Long> limit) {
        this(tableName, selections, where, List.of(), limit);
    }
}