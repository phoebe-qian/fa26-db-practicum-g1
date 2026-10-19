package dbms.parser.ast;

import java.util.List;
import java.util.Optional;

public record SelectAst(String tableName, List<ExpressionAst> selections,
                        Optional<JoinAst> join, 
                        Optional<ExpressionAst> where, List<OrderByAst> orderBy,
                        Optional<Long> limit, boolean distinct) implements AstNode {
    public SelectAst {
        selections = List.copyOf(selections);
        join = join == null ? Optional.empty() : join;
        where = where == null ? Optional.empty() : where;
        orderBy = orderBy == null ? List.of() : List.copyOf(orderBy);
        limit = limit == null ? Optional.empty() : limit;
    }
}