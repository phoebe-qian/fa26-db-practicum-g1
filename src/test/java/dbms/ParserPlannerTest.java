package dbms;

import dbms.data.Column;
import dbms.data.Database;
import dbms.data.Table;
import dbms.data.ColumnType;
import dbms.parser.JSqlParserAdapter;
import dbms.parser.ast.BetweenExpressionAst;
import dbms.parser.ast.BinaryExpressionAst;
import dbms.parser.ast.BinaryOperator;
import dbms.parser.ast.BooleanExpressionAst;
import dbms.parser.ast.BooleanOperator;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.ColumnDefinitionAst;
import dbms.parser.ast.CreateTableAst;
import dbms.parser.ast.ExpressionAst;
import dbms.parser.ast.LiteralAst;
import dbms.parser.ast.NotExpressionAst;
import dbms.parser.ast.OrderByAst;
import dbms.parser.ast.SelectAst;
import dbms.parser.ast.AggregateAst;
import dbms.parser.ast.AggregateFunction;
import dbms.parser.ast.IsNullAst;
import dbms.parser.ast.TransactionAst;
import dbms.parser.ast.TransactionCommand;
import dbms.planner.SimplePlanner;
import dbms.planner.plan.DistinctPlan;
import dbms.planner.plan.FilterPlan;
import dbms.planner.plan.LimitPlan;
import dbms.planner.plan.ProjectPlan;
import dbms.planner.plan.ScanPlan;
import dbms.planner.plan.CreateTablePlan;
import dbms.data.NullValue;
import dbms.planner.plan.SortPlan;
import dbms.planner.plan.GroupByPlan;
import dbms.planner.plan.TransactionPlan;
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

        Database database = new Database();
        database.addTable("data", new Table(List.of(new Column("name"), new Column("age")), List.of()));
        ProjectPlan project = assertInstanceOf(ProjectPlan.class, new SimplePlanner().plan(ast, database));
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
                "SELECT DISTINCT ON (name) name FROM data",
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
    
    @Test void acceptsColumnAliases() {
        JSqlParserAdapter parser = new JSqlParserAdapter();

        assertDoesNotThrow(() -> parser.parse(
                "SELECT name AS n FROM data"
        ));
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

    /** LIMIT is planned as the outermost step, above DISTINCT, carrying the parsed count. */
    @Test void plansLimitAboveDistinct() {
        var ast = new JSqlParserAdapter().parse("SELECT DISTINCT name FROM data LIMIT 2");
        LimitPlan limit = assertInstanceOf(LimitPlan.class, new SimplePlanner().plan(ast));
        assertEquals(2L, limit.count());
        DistinctPlan distinct = assertInstanceOf(DistinctPlan.class, limit.input());
        assertInstanceOf(ProjectPlan.class, distinct.input());
    }

    @Test void plannerCreatesSortPlanForOrderBy() {
    SelectAst ast = assertInstanceOf(SelectAst.class,
            new JSqlParserAdapter().parse(
                    "SELECT * FROM data ORDER BY age"));

    Database database = new Database();
    database.addTable("data", new Table(
            List.of(new Column("name"), new Column("age")),
            List.of()));

    ProjectPlan project = assertInstanceOf(
            ProjectPlan.class,
            new SimplePlanner().plan(ast, database));

    SortPlan sort = assertInstanceOf(
            SortPlan.class,
            project.input());

    assertEquals(ast.orderBy(), sort.orderBy());
}

    @Test void parsesIsNullAndIsNotNull() {
        SelectAst isNull = assertInstanceOf(SelectAst.class,
                new JSqlParserAdapter().parse("SELECT * FROM data WHERE age IS NULL"));
        assertEquals(new IsNullAst(new ColumnAst("age"), false), isNull.where().orElseThrow());

        SelectAst isNotNull = assertInstanceOf(SelectAst.class,
                new JSqlParserAdapter().parse("SELECT * FROM data WHERE age IS NOT NULL"));
        assertEquals(new IsNullAst(new ColumnAst("age"), true), isNotNull.where().orElseThrow());
    }

    @Test void parsesNullLiteral() {
        SelectAst ast = assertInstanceOf(SelectAst.class,
                new JSqlParserAdapter().parse("SELECT * FROM data WHERE age = NULL"));
        assertEquals(new BinaryExpressionAst(new ColumnAst("age"), BinaryOperator.EQUAL,
                new LiteralAst(NullValue.INSTANCE)), ast.where().orElseThrow());
    }

    @Test void parsesCreateTable() {
        CreateTableAst ast = assertInstanceOf(CreateTableAst.class,
                new JSqlParserAdapter().parse("CREATE TABLE people (name TEXT, age INTEGER, score DOUBLE);"));
        assertEquals("people", ast.tableName());
        assertEquals(List.of(
                new ColumnDefinitionAst("name", ColumnType.TEXT),
                new ColumnDefinitionAst("age", ColumnType.INTEGER),
                new ColumnDefinitionAst("score", ColumnType.DOUBLE)), ast.columns());
    }

    @Test void mapsTypeAliasesCaseInsensitively() {
        JSqlParserAdapter parser = new JSqlParserAdapter();
        CreateTableAst ast = assertInstanceOf(CreateTableAst.class, parser.parse(
                "CREATE TABLE t (a int, b INTEGER, c bigint, d double, e FLOAT, f real, g varchar, h text)"));
        assertEquals(List.of(ColumnType.INTEGER, ColumnType.INTEGER, ColumnType.INTEGER,
                        ColumnType.DOUBLE, ColumnType.DOUBLE, ColumnType.DOUBLE,
                        ColumnType.TEXT, ColumnType.TEXT),
                ast.columns().stream().map(ColumnDefinitionAst::type).toList());
    }

    @Test void createTableKeepsColumnOrderAndNameSpelling() {
        CreateTableAst ast = assertInstanceOf(CreateTableAst.class,
                new JSqlParserAdapter().parse("CREATE TABLE T (Zed INT, alpha TEXT)"));
        assertEquals(List.of("Zed", "alpha"), ast.columns().stream().map(ColumnDefinitionAst::name).toList());
    }

    @Test void rejectsMalformedCreateTable() {
        JSqlParserAdapter parser = new JSqlParserAdapter();
        for (String sql : List.of(
                "CREATE TABLE t (a INT, a TEXT)",             // duplicate column
                "CREATE TABLE t (a INT, A INT)",              // duplicate, case-insensitive
                "CREATE TABLE t (a BOOLEAN)",                 // unsupported type
                "CREATE TABLE t (a DATE)",
                "CREATE TABLE t (a INT NOT NULL)",            // constraints
                "CREATE TABLE t (a INT PRIMARY KEY)",
                "CREATE TABLE t (a INT, PRIMARY KEY (a))",    // table-level constraint
                "CREATE TABLE t (a VARCHAR(20))",             // type parameters
                "CREATE TABLE t (a DECIMAL(10, 2))",
                "CREATE TABLE IF NOT EXISTS t (a INT)",
                "CREATE TABLE t AS SELECT * FROM data",
                "CREATE TABLE t LIKE data")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> parser.parse(sql), sql);
            assertFalse(error.getMessage().startsWith("Invalid SQL"), sql);
        }
    }

    @Test void rejectsSyntacticallyBrokenCreateTable() {
        JSqlParserAdapter parser = new JSqlParserAdapter();
        for (String sql : List.of("CREATE TABLE t ()", "CREATE TABLE t", "CREATE TABLE (a INT)",
                "CREATE TABLE t (a)", "CREATE TABLE t (a INT,)", "CREATE TABLE t (a INT")) {
            assertThrows(IllegalArgumentException.class, () -> parser.parse(sql), sql);
        }
    }

    @Test
    void duplicateColumnMessageNamesTheColumn() {
        IllegalArgumentException error = assertThrows(
                IllegalArgumentException.class,
                () -> new JSqlParserAdapter().parse(
                        "CREATE TABLE t (age INT, age TEXT)")
        );

        assertEquals("Duplicate column: age", error.getMessage());
    }

    @Test
    void plansCreateTable() {
        var ast = new JSqlParserAdapter().parse(
                "CREATE TABLE people (name TEXT, age INTEGER)");

        Database database = new Database();

        CreateTablePlan plan = assertInstanceOf(
                CreateTablePlan.class,
                new SimplePlanner().plan(ast, database)
        );

        assertEquals("people", plan.tableName());

        assertEquals(
                List.of(
                        new ColumnDefinitionAst("name", ColumnType.TEXT),
                        new ColumnDefinitionAst("age", ColumnType.INTEGER)
                ),
                plan.columns()
        );
    }

    @Test void parsesGroupByHavingAndPlansGrouping() {
        SelectAst ast = assertInstanceOf(SelectAst.class, new JSqlParserAdapter().parse(
                "SELECT city, COUNT(*) FROM data GROUP BY city HAVING COUNT(*) > 1"));

        assertEquals(List.of(new ColumnAst("city")), ast.groupBy());
        assertEquals(Optional.of(new BinaryExpressionAst(
                new AggregateAst(AggregateFunction.COUNT, new ColumnAst("*")),
                BinaryOperator.GREATER_THAN, new LiteralAst(1L))), ast.having());

        ProjectPlan project = assertInstanceOf(ProjectPlan.class, new SimplePlanner().plan(ast));
        FilterPlan having = assertInstanceOf(FilterPlan.class, project.input());
        GroupByPlan groupBy = assertInstanceOf(GroupByPlan.class, having.input());

        assertEquals(List.of(new ColumnAst("city")), groupBy.groupBy());
        assertEquals(List.of(new AggregateAst(AggregateFunction.COUNT, new ColumnAst("*"))),
                groupBy.aggregates());
    }

    @Test void plansOrdinaryAndDistinctAggregatesSeparately() {
        var ast = new JSqlParserAdapter().parse(
                "SELECT COUNT(age), COUNT(DISTINCT age) FROM data");
        ProjectPlan project = assertInstanceOf(ProjectPlan.class, new SimplePlanner().plan(ast));
        GroupByPlan groupBy = assertInstanceOf(GroupByPlan.class, project.input());

        assertEquals(List.of(
                new AggregateAst(AggregateFunction.COUNT, new ColumnAst("age")),
                new AggregateAst(AggregateFunction.COUNT, new ColumnAst("age"), true)),
                groupBy.aggregates());
    }

    @Test void rejectsInvalidDistinctAggregateArguments() {
        for (String sql : List.of("SELECT COUNT(DISTINCT *) FROM data",
                "SELECT SUM(DISTINCT *) FROM data", "SELECT COUNT(DISTINCT age, city) FROM data",
                "SELECT SUM(DISTINCT COUNT(age)) FROM data")) {
            assertThrows(IllegalArgumentException.class,
                    () -> new JSqlParserAdapter().parse(sql), sql);
        }
    }

    @Test
    void rejectsAggregateInsideIsNullInWhere() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new JSqlParserAdapter().parse(
                        "SELECT * FROM data WHERE MIN(age) IS NULL"
                )
        );
    }

    @Test void parsesAndPlansTransactionCommandsInAnyCaseWithOptionalSemicolon() {
        JSqlParserAdapter parser = new JSqlParserAdapter();
        for (TransactionCommand command : TransactionCommand.values()) {
            String name = command.name();
            for (String sql : List.of(name, name.toLowerCase(), name.charAt(0) + name.substring(1).toLowerCase(),
                    name + ";", name.toLowerCase() + " ;")) {
                var ast = parser.parse(sql);
                assertEquals(new TransactionAst(command), ast, sql);
                assertEquals(new TransactionPlan(command), new SimplePlanner().plan(ast, new Database()), sql);
            }
        }
    }

    @Test void beginLookalikesAreNotBegin() {
        JSqlParserAdapter parser = new JSqlParserAdapter();
        assertThrows(IllegalArgumentException.class, () -> parser.parse("BEGIN WORK"));
        assertInstanceOf(SelectAst.class, parser.parse("SELECT begin_x FROM data"));
        assertInstanceOf(SelectAst.class, parser.parse("SELECT * FROM begin_x"));
    }

    @Test void rejectsRollbackFormsAsNotSupported() {
        JSqlParserAdapter parser = new JSqlParserAdapter();
        for (String sql : List.of("ROLLBACK WORK", "ROLLBACK TO SAVEPOINT s", "ROLLBACK FORCE 'x'")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> parser.parse(sql), sql);
            assertTrue(error.getMessage().endsWith("is not supported"), sql);
            assertFalse(error.getMessage().startsWith("Invalid SQL"), sql);
        }
    }
}
