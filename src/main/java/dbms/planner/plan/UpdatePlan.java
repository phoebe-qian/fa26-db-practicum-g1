package dbms.planner.plan;

import dbms.parser.ast.AssignmentAst;
import dbms.parser.ast.ExpressionAst;

import java.util.List;
import java.util.Optional;

public record UpdatePlan(String tableName, List<AssignmentAst> assignments,
                         Optional<ExpressionAst> where) implements Plan {
    public UpdatePlan {
        assignments = List.copyOf(assignments);
        where = where == null ? Optional.empty() : where;
    }
}