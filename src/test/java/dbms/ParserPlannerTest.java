package dbms;

import dbms.parser.JSqlParserAdapter;
import dbms.parser.ast.BinaryExpressionAst;
import dbms.parser.ast.BinaryOperator;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.SelectAst;
import dbms.planner.SimplePlanner;
import dbms.planner.plan.FilterPlan;
import dbms.planner.plan.ProjectPlan;
import dbms.planner.plan.ScanPlan;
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
