package edu.cornell.cs4321.dbms.planner.plan;

import edu.cornell.cs4321.dbms.parser.ast.ExpressionAst;
import java.util.List;

public record ProjectPlan(Plan input, List<ExpressionAst> expressions) implements Plan {
    public ProjectPlan { expressions = List.copyOf(expressions); }
}
