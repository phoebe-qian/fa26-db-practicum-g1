package dbms.planner.plan;

import dbms.parser.ast.AggregateAst;
import dbms.parser.ast.ExpressionAst;

import java.util.List;

public record GroupByPlan(Plan input, List<ExpressionAst> groupBy,
                          List<AggregateAst> aggregates) implements Plan {
    public GroupByPlan {
        groupBy = List.copyOf(groupBy);
        aggregates = List.copyOf(aggregates);
    }
}