package edu.cornell.cs4321.dbms;

import edu.cornell.cs4321.dbms.parser.JSqlParserAdapter;
import edu.cornell.cs4321.dbms.parser.ast.BinaryExpressionAst;
import edu.cornell.cs4321.dbms.parser.ast.BinaryOperator;
import edu.cornell.cs4321.dbms.parser.ast.ColumnAst;
import edu.cornell.cs4321.dbms.parser.ast.SelectAst;
import edu.cornell.cs4321.dbms.planner.SimplePlanner;
import edu.cornell.cs4321.dbms.planner.plan.FilterPlan;
import edu.cornell.cs4321.dbms.planner.plan.ProjectPlan;
import edu.cornell.cs4321.dbms.planner.plan.ScanPlan;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class ParserPlannerTest {
    @Test void parsesAndPlansInitialQueryShape() {
        SelectAst ast = assertInstanceOf(SelectAst.class,
                new JSqlParserAdapter().parse("SELECT * FROM data WHERE age > 21;"));
        assertEquals("data", ast.tableName());
        assertEquals(new ColumnAst("*"), ast.selections().get(0));
        BinaryExpressionAst predicate = assertInstanceOf(BinaryExpressionAst.class, ast.where().orElseThrow());
        assertEquals(BinaryOperator.GREATER_THAN, predicate.operator());

        ProjectPlan project = assertInstanceOf(ProjectPlan.class, new SimplePlanner().plan(ast));
        FilterPlan filter = assertInstanceOf(FilterPlan.class, project.input());
        ScanPlan scan = assertInstanceOf(ScanPlan.class, filter.input());
        assertEquals("data", scan.tableName());
    }
}
