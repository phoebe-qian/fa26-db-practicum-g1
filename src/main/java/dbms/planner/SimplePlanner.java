package dbms.planner;

import dbms.parser.ast.AstNode;
import dbms.parser.ast.SelectAst;
import dbms.planner.plan.*;

public final class SimplePlanner implements Planner {
    @Override public Plan plan(AstNode ast) {
        if (!(ast instanceof SelectAst select)) {
            throw new IllegalArgumentException("Unsupported AST node: " + ast.getClass().getSimpleName());
        }
        // Temporary: reject LIMIT until planning and evaluation support it, rather than silently ignoring it.
        if (select.limit().isPresent()) throw new IllegalArgumentException("LIMIT is not supported");
        Plan plan = new ScanPlan(select.tableName());
        if (select.where().isPresent()) plan = new FilterPlan(plan, select.where().get());
        if (!select.orderBy().isEmpty()) plan = new SortPlan(plan, select.orderBy());
        plan = new ProjectPlan(plan, select.selections());
        if (select.distinct()) plan = new DistinctPlan(plan);
        return plan;
    }
}
