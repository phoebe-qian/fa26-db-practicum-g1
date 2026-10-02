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

import java.util.List;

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

    @Test void rejectsDroppedClauses() {
        JSqlParserAdapter parser = new JSqlParserAdapter();
        for (String sql : List.of(
                "SELECT DISTINCT ON (name) name FROM data",
                "SELECT name AS n FROM data",
                "SELECT * FROM data ORDER BY age",
                "SELECT * FROM data LIMIT 1",
                "SELECT * FROM data LIMIT 1 OFFSET 2",
                "SELECT * FROM data OFFSET 2 ROWS",
                "SELECT * FROM data FETCH FIRST 1 ROW ONLY")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> parser.parse(sql));
            assertFalse(error.getMessage().startsWith("Invalid SQL"), sql);
        }
    }
}
