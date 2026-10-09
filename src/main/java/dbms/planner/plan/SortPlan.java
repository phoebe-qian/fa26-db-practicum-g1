package dbms.planner.plan;

import dbms.parser.ast.OrderByAst;
import java.util.List;

public record SortPlan(Plan input, List<OrderByAst> orderBy) implements Plan {
    public SortPlan {
        orderBy = List.copyOf(orderBy);
    }
}