package dbms;

import dbms.parser.JSqlParserAdapter;
import dbms.parser.ast.BetweenExpressionAst;
import dbms.parser.ast.BinaryExpressionAst;
import dbms.parser.ast.BinaryOperator;
import dbms.parser.ast.BooleanExpressionAst;
import dbms.parser.ast.BooleanOperator;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.ExpressionAst;
import dbms.parser.ast.LiteralAst;
import dbms.parser.ast.NotExpressionAst;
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

    @Test void parsesBooleanWhere() {
        JSqlParserAdapter parser = new JSqlParserAdapter();
        BooleanExpressionAst and = booleanWhere(parser, "SELECT * FROM data WHERE age > 21 AND age < 40");
        assertEquals(BooleanOperator.AND, and.operator());
        assertInstanceOf(BinaryExpressionAst.class, and.left());
        assertInstanceOf(BinaryExpressionAst.class, and.right());

        BooleanExpressionAst or = booleanWhere(parser, "SELECT * FROM data WHERE age < 21 OR age > 40");
        assertEquals(BooleanOperator.OR, or.operator());

        NotExpressionAst not = assertInstanceOf(NotExpressionAst.class,
                where(parser, "SELECT * FROM data WHERE NOT age > 21"));
        assertInstanceOf(BinaryExpressionAst.class, not.expression());

        BetweenExpressionAst between = assertInstanceOf(BetweenExpressionAst.class,
                where(parser, "SELECT * FROM data WHERE age BETWEEN 21 AND 40"));
        assertEquals(new ColumnAst("age"), between.value());
        assertEquals(new LiteralAst(21L), between.low());
        assertEquals(new LiteralAst(40L), between.high());

        NotExpressionAst notBetween = assertInstanceOf(NotExpressionAst.class,
                where(parser, "SELECT * FROM data WHERE age NOT BETWEEN 21 AND 40"));
        assertInstanceOf(BetweenExpressionAst.class, notBetween.expression());

        BooleanExpressionAst nested = booleanWhere(parser,
                "SELECT * FROM data WHERE age > 21 AND NOT (age >= 30)");
        assertEquals(BooleanOperator.AND, nested.operator());
        NotExpressionAst nestedNot = assertInstanceOf(NotExpressionAst.class, nested.right());
        BinaryExpressionAst inner = assertInstanceOf(BinaryExpressionAst.class, nestedNot.expression());
        assertEquals(BinaryOperator.GREATER_THAN_OR_EQUAL, inner.operator());
    }

    private BooleanExpressionAst booleanWhere(JSqlParserAdapter parser, String sql) {
        return assertInstanceOf(BooleanExpressionAst.class, where(parser, sql));
    }

    private ExpressionAst where(JSqlParserAdapter parser, String sql) {
        return assertInstanceOf(SelectAst.class, parser.parse(sql)).where().orElseThrow();
    }

    @Test void rejectsDroppedClauses() {
        JSqlParserAdapter parser = new JSqlParserAdapter();
        for (String sql : List.of(
                "SELECT DISTINCT name FROM data",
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
