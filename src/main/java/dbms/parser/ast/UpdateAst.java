package dbms.parser.ast;

import java.util.List;
import java.util.Optional;

public record UpdateAst(String tableName, List<AssignmentAst> assignments,
                        Optional<ExpressionAst> where) implements AstNode {
    public UpdateAst {
        assignments = List.copyOf(assignments);
        where = where == null ? Optional.empty() : where;
    }
}