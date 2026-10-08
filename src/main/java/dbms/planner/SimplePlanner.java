package dbms.planner;

import dbms.parser.ast.AstNode;
import dbms.parser.ast.ExplainAst;
import dbms.parser.ast.SelectAst;
import dbms.planner.plan.*;

public final class SimplePlanner implements Planner {
    @Override public Plan plan(AstNode ast) {
        if (ast instanceof ExplainAst explain) return new ExplainPlan(plan(explain.query()));
        if (!(ast instanceof SelectAst select)) {
            throw new IllegalArgumentException("Unsupported AST node: " + ast.getClass().getSimpleName());
        }
        // Temporary: reject LIMIT and ORDER BY until planning and evaluation support them, rather than silently ignoring them.
        if (select.limit().isPresent()) throw new IllegalArgumentException("LIMIT is not supported");
        if (!select.orderBy().isEmpty()) throw new IllegalArgumentException("ORDER BY is not supported");
        Plan plan = new ScanPlan(select.tableName());
        if (select.where().isPresent()) plan = new FilterPlan(plan, select.where().get());
        plan = new ProjectPlan(plan, select.selections());
        if (select.distinct()) plan = new DistinctPlan(plan);
        return plan;
    }
}
