package dbms.planner.plan;

import dbms.parser.ast.ExpressionAst;

import java.util.Optional;

public record DeletePlan(String tableName, Optional<ExpressionAst> where) implements Plan {
    public DeletePlan {
        where = where == null ? Optional.empty() : where;
    }
}