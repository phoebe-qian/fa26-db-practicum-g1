package dbms.planner.plan;

import dbms.parser.ast.ExpressionAst;
import java.util.List;

public record ProjectPlan(Plan input, List<ExpressionAst> expressions) implements Plan {
    public ProjectPlan { expressions = List.copyOf(expressions); }
}
