package dbms.parser.ast;

import java.util.List;
import java.util.Optional;

public record SelectAst(String tableName, List<ExpressionAst> selections,
                        Optional<JoinAst> join,
                        Optional<ExpressionAst> where, List<OrderByAst> orderBy,
                        Optional<Long> limit, boolean distinct, List<ExpressionAst> groupBy,
                        Optional<ExpressionAst> having,
                        Optional<String> tableAlias) implements AstNode {
    public SelectAst {
        selections = List.copyOf(selections);
        join = join == null ? Optional.empty() : join;
        where = where == null ? Optional.empty() : where;
        orderBy = orderBy == null ? List.of() : List.copyOf(orderBy);
        limit = limit == null ? Optional.empty() : limit;
        groupBy = groupBy == null ? List.of() : List.copyOf(groupBy);
        having = having == null ? Optional.empty() : having;
        tableAlias = tableAlias == null ? Optional.empty() : tableAlias;
    }

    public SelectAst(String tableName, List<ExpressionAst> selections,
                     Optional<ExpressionAst> where, List<OrderByAst> orderBy,
                     Optional<Long> limit, boolean distinct) {
        this(tableName, selections, Optional.empty(), where, orderBy, limit, distinct,
                List.of(), Optional.empty(), Optional.empty());
    }
}