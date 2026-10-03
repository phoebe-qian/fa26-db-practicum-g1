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
import dbms.parser.ast.OrderByAst;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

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
                "SELECT * FROM data LIMIT 1 OFFSET 2",
                "SELECT * FROM data LIMIT 2, 1",
                "SELECT * FROM data LIMIT ALL",
                "SELECT * FROM data LIMIT NULL",
                "SELECT * FROM data LIMIT age",
                "SELECT * FROM data LIMIT ?",
                "SELECT * FROM data LIMIT -1",
                "SELECT * FROM data LIMIT 1.5",
                "SELECT * FROM data OFFSET 2 ROWS",
                "SELECT * FROM data FETCH FIRST 1 ROW ONLY")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> parser.parse(sql));
            assertFalse(error.getMessage().startsWith("Invalid SQL"), sql);
        }
    }

    @Test void parsesOrderByAscending() {
        SelectAst ast = assertInstanceOf(SelectAst.class,
                new JSqlParserAdapter().parse("SELECT * FROM data ORDER BY age;"));

        assertEquals(1, ast.orderBy().size());

        OrderByAst orderBy = ast.orderBy().get(0);
        assertEquals(new ColumnAst("age"), orderBy.expression());
        assertTrue(orderBy.ascending());
    }

    @Test void parsesOrderByDescending() {
        SelectAst ast = assertInstanceOf(SelectAst.class,
                new JSqlParserAdapter().parse("SELECT * FROM data ORDER BY age DESC;"));

        assertEquals(1, ast.orderBy().size());

        OrderByAst orderBy = ast.orderBy().get(0);
        assertEquals(new ColumnAst("age"), orderBy.expression());
        assertFalse(orderBy.ascending());
    }

    @Test void parsesMultipleOrderByExpressions() {
        SelectAst ast = assertInstanceOf(SelectAst.class,
                new JSqlParserAdapter().parse(
                        "SELECT * FROM data ORDER BY age DESC, name ASC;"));

        assertEquals(2, ast.orderBy().size());

        assertEquals(new ColumnAst("age"), ast.orderBy().get(0).expression());
        assertFalse(ast.orderBy().get(0).ascending());

        assertEquals(new ColumnAst("name"), ast.orderBy().get(1).expression());
        assertTrue(ast.orderBy().get(1).ascending());
    }

    /** LIMIT n is stored on the AST alongside other clauses; absent LIMIT stays empty. */
    @Test void parsesLimit() {
        JSqlParserAdapter parser = new JSqlParserAdapter();
        SelectAst limited = assertInstanceOf(SelectAst.class,
                parser.parse("SELECT name FROM data WHERE age > 21 LIMIT 2"));
        assertEquals(Optional.of(2L), limited.limit());
        assertTrue(limited.where().isPresent());
        SelectAst zero = assertInstanceOf(SelectAst.class, parser.parse("SELECT * FROM data LIMIT 0"));
        assertEquals(Optional.of(0L), zero.limit());
        SelectAst unlimited = assertInstanceOf(SelectAst.class, parser.parse("SELECT * FROM data"));
        assertEquals(Optional.empty(), unlimited.limit());
    }

    /** The largest long is accepted; one past it gets a clear error instead of a raw NumberFormatException. */
    @Test void limitBoundsAtLongMax() {
        JSqlParserAdapter parser = new JSqlParserAdapter();
        SelectAst max = assertInstanceOf(SelectAst.class,
                parser.parse("SELECT * FROM data LIMIT " + Long.MAX_VALUE));
        assertEquals(Optional.of(Long.MAX_VALUE), max.limit());
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> parser.parse("SELECT * FROM data LIMIT 9223372036854775808"));
        assertFalse(error instanceof NumberFormatException);
        assertTrue(error.getMessage().startsWith("LIMIT is too large"));
    }

    /** Parsed LIMIT must not be silently dropped while the planner cannot execute it. */
    @Test void plannerRejectsLimitUntilSupported() {
        var ast = new JSqlParserAdapter().parse("SELECT * FROM data LIMIT 1");
        assertThrows(IllegalArgumentException.class, () -> new SimplePlanner().plan(ast));
    }
}
