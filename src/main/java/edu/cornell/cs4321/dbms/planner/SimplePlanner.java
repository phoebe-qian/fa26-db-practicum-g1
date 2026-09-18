package edu.cornell.cs4321.dbms.planner;

import edu.cornell.cs4321.dbms.parser.ast.AstNode;
import edu.cornell.cs4321.dbms.parser.ast.SelectAst;
import edu.cornell.cs4321.dbms.planner.plan.*;

public final class SimplePlanner implements Planner {
    @Override public Plan plan(AstNode ast) {
        if (!(ast instanceof SelectAst select)) {
            throw new IllegalArgumentException("Unsupported AST node: " + ast.getClass().getSimpleName());
        }
        Plan plan = new ScanPlan(select.tableName());
        if (select.where().isPresent()) plan = new FilterPlan(plan, select.where().get());
        return new ProjectPlan(plan, select.selections());
    }
}
