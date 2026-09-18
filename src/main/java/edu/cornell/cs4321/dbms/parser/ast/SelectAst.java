package edu.cornell.cs4321.dbms.parser.ast;

import java.util.List;
import java.util.Optional;

public record SelectAst(String tableName, List<ExpressionAst> selections,
                        Optional<ExpressionAst> where) implements AstNode {
    public SelectAst {
        selections = List.copyOf(selections);
        where = where == null ? Optional.empty() : where;
    }
}
