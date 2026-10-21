package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.SimplePlanner;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EvaluatorTest {
    @Test void distinctRemovesDuplicatesAfterProjection() {
        Database database = new Database();
        database.addTable("data", new Table(List.of(new Column("name", ColumnType.TEXT), new Column("age", ColumnType.INTEGER)),
                List.of(new Row(List.of("Ada", 30L)), new Row(List.of("Lin", 20L)),
                        new Row(List.of("Ada", 40L)))));
        var ast = new JSqlParserAdapter().parse("SELECT DISTINCT name FROM data");
        Table result = new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast, database), database);
        assertEquals(List.of(new Row(List.of("Ada")), new Row(List.of("Lin"))), result.rows());
    }

    @Test void filtersRowsForInitialQuery() {
        Database database = new Database();
        database.addTable("data", new Table(List.of(new Column("name", ColumnType.TEXT), new Column("age", ColumnType.INTEGER)),
                List.of(new Row(List.of("Ada", 30L)), new Row(List.of("Lin", 20L)))));
        var ast = new JSqlParserAdapter().parse("SELECT * FROM data WHERE age > 21");
        Table result = new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast, database), database);
        assertEquals(List.of(new Row(List.of("Ada", 30L))), result.rows());
    }

    @Test void filtersBooleanWhere() {
        Database database = people();
        assertRows(database, "SELECT * FROM data WHERE age > 21 AND age < 40",
                row("Ada", 30L), row("Di", 25L));
        assertRows(database, "SELECT * FROM data WHERE age < 21 OR age >= 40",
                row("Lin", 20L), row("Cy", 40L));
        assertRows(database, "SELECT * FROM data WHERE NOT age > 21",
                row("Lin", 20L), row("Bea", 21L));
        assertRows(database, "SELECT * FROM data WHERE age BETWEEN 21 AND 30",
                row("Ada", 30L), row("Bea", 21L), row("Di", 25L));
        assertRows(database, "SELECT * FROM data WHERE age NOT BETWEEN 21 AND 30",
                row("Lin", 20L), row("Cy", 40L));
        assertRows(database, "SELECT * FROM data WHERE age > 21 AND NOT (age >= 30)",
                row("Di", 25L));
        assertRows(database, "SELECT * FROM data WHERE age BETWEEN 30 AND 21");
    }

    /** LIMIT n keeps the first n rows after WHERE; 0 returns none and a count past the end returns all. */
    @Test void limitReturnsFirstRows() {
        Database database = people();
        assertRows(database, "SELECT * FROM data LIMIT 2", row("Ada", 30L), row("Lin", 20L));
        assertRows(database, "SELECT * FROM data LIMIT 0");
        assertRows(database, "SELECT * FROM data LIMIT 10",
                row("Ada", 30L), row("Lin", 20L), row("Bea", 21L), row("Di", 25L), row("Cy", 40L));
        assertRows(database, "SELECT * FROM data WHERE age > 21 LIMIT 2", row("Ada", 30L), row("Di", 25L));
    }

    /** LIMIT counts distinct rows: limiting before DISTINCT would return only Ada here. */
    @Test void limitAppliesAfterDistinct() {
        Table table = new Table(List.of(new Column("name")), List.of(
                new Row(List.of("Ada")), new Row(List.of("Ada")), new Row(List.of("Lin"))));
        Table result = run(table, "SELECT DISTINCT name FROM data LIMIT 2");
        assertEquals(List.of(new Row(List.of("Ada")), new Row(List.of("Lin"))), result.rows());
    }

    /** LIMIT keeps the projected columns, not the table's full schema. */
    @Test void limitKeepsProjectedSchema() {
        Table result = run(people().table("data"), "SELECT name FROM data LIMIT 1");
        assertEquals(List.of(new Column("name")), result.schema());
        assertEquals(List.of(new Row(List.of("Ada"))), result.rows());
    }

    @Test void rejectsNonBooleanOperands() {
        var ast = new JSqlParserAdapter().parse("SELECT * FROM data WHERE name AND age > 21");
        Database database = people();
        assertThrows(IllegalArgumentException.class,
                () -> new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast, database), database));
    }

    private Database people() {
        Database database = new Database();
        database.addTable("data", new Table(List.of(new Column("name", ColumnType.TEXT), new Column("age", ColumnType.INTEGER)), List.of(
                row("Ada", 30L), row("Lin", 20L), row("Bea", 21L), row("Di", 25L), row("Cy", 40L))));
        return database;
    }

    private Row row(String name, long age) {
        return new Row(List.of(name, age));
    }

    private void assertRows(Database database, String sql, Row... expected) {
        var ast = new JSqlParserAdapter().parse(sql);
        Table result = new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast, database), database);
        assertEquals(List.of(expected), result.rows());
    }

    private static Table run(Table table, String sql) {
        Database database = new Database();
        database.addTable("data", table);
        var ast = new JSqlParserAdapter().parse(sql);
        return new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast, database), database);
    }

    private static final Table PEOPLE = new Table(List.of(new Column("name", ColumnType.TEXT), new Column("age", ColumnType.INTEGER)),
            List.of(new Row(List.of("Ada", 30L)),
                    new Row(List.of("Lin", 20L)),
                    new Row(List.of("Nobody", NullValue.INSTANCE))));

    @Test void nullIsNotGreaterThanValue() {
        Table result = run(PEOPLE, "SELECT * FROM data WHERE age > 21");
        assertEquals(List.of(new Row(List.of("Ada", 30L))), result.rows());
    }

    @Test void nullIsNotUnequalToValue() {
        // the surprising SQL rule: NULL != 30 is not true, so Nobody is excluded
        Table result = run(PEOPLE, "SELECT * FROM data WHERE age != 30");
        assertEquals(List.of(new Row(List.of("Lin", 20L))), result.rows());
    }

    @Test void nullEqualsNullIsNotTrue() {
        Table table = new Table(List.of(new Column("a", ColumnType.INTEGER), new Column("b", ColumnType.INTEGER)),
                List.of(new Row(List.of(NullValue.INSTANCE, NullValue.INSTANCE)),
                        new Row(List.of(1L, 1L))));
        Table result = run(table, "SELECT * FROM data WHERE a = b");
        assertEquals(List.of(new Row(List.of(1L, 1L))), result.rows());
    }

    @Test void booleanWhereTreatsNullAsUnknown() {
        Row nobody = new Row(List.of("Nobody", NullValue.INSTANCE));
        // Unknown is not true, so a null age is dropped. NOT unknown stays unknown (it is not true).
        assertEquals(List.of(new Row(List.of("Ada", 30L))),
                run(PEOPLE, "SELECT * FROM data WHERE age > 21 AND age < 40").rows());
        assertEquals(List.of(new Row(List.of("Lin", 20L))),
                run(PEOPLE, "SELECT * FROM data WHERE age < 21 OR age > 40").rows());
        assertEquals(List.of(new Row(List.of("Lin", 20L))),
                run(PEOPLE, "SELECT * FROM data WHERE NOT age > 21").rows());
        assertEquals(List.of(new Row(List.of("Ada", 30L))),
                run(PEOPLE, "SELECT * FROM data WHERE age BETWEEN 21 AND 40").rows());
        // Unknown OR true is true, so the null-age row is kept when the other side matches.
        assertEquals(List.of(new Row(List.of("Ada", 30L)), nobody),
                run(PEOPLE, "SELECT * FROM data WHERE age > 21 OR name = 'Nobody'").rows());
    }

    @Test void isNullKeepsOnlyNullRows() {
        Table result = run(PEOPLE, "SELECT * FROM data WHERE age IS NULL");
        assertEquals(List.of(new Row(List.of("Nobody", NullValue.INSTANCE))), result.rows());
    }

    @Test void isNotNullKeepsOnlyNonNullRows() {
        Table result = run(PEOPLE, "SELECT * FROM data WHERE age IS NOT NULL");
        assertEquals(List.of(new Row(List.of("Ada", 30L)), new Row(List.of("Lin", 20L))), result.rows());
    }

    @Test void isNullAndIsNotNullPartitionTheTable() {
        // unlike comparisons, IS [NOT] NULL is never "unknown", so no row is lost between the two
        int nulls = run(PEOPLE, "SELECT * FROM data WHERE age IS NULL").rows().size();
        int nonNulls = run(PEOPLE, "SELECT * FROM data WHERE age IS NOT NULL").rows().size();
        assertEquals(PEOPLE.rows().size(), nulls + nonNulls);
    }

    @Test void isNullOnTableWithoutNullsReturnsNothing() {
        Table table = new Table(List.of(new Column("a")),
                List.of(new Row(List.of(1L)), new Row(List.of(2L))));
        assertEquals(List.of(), run(table, "SELECT * FROM data WHERE a IS NULL").rows());
        assertEquals(table.rows(), run(table, "SELECT * FROM data WHERE a IS NOT NULL").rows());
    }

    @Test void equalsNullLiteralIsNeverTrue() {
        assertEquals(List.of(), run(PEOPLE, "SELECT * FROM data WHERE age = NULL").rows());
        assertEquals(List.of(), run(PEOPLE, "SELECT * FROM data WHERE age != NULL").rows());
    }

    @Test void nullLiteralIsNull() {
        assertEquals(PEOPLE.rows(), run(PEOPLE, "SELECT * FROM data WHERE NULL IS NULL").rows());
    }

    @Test void isNullWithOrKeepsNullRows() {
        Table result = run(PEOPLE, "SELECT * FROM data WHERE age IS NULL OR age < 25");
        assertEquals(List.of(new Row(List.of("Lin", 20L)),
                            new Row(List.of("Nobody", NullValue.INSTANCE))), result.rows());
    }

    @Test void isNotNullWithAnd() {
        Table result = run(PEOPLE, "SELECT * FROM data WHERE age IS NOT NULL AND age > 25");
        assertEquals(List.of(new Row(List.of("Ada", 30L))), result.rows());
    }

    @Test void notIsNullEqualsIsNotNull() {
        assertEquals(run(PEOPLE, "SELECT * FROM data WHERE age IS NOT NULL").rows(),
                    run(PEOPLE, "SELECT * FROM data WHERE NOT (age IS NULL)").rows());
    }

    @Test void ordersRowsAscendingByDefault() {
        assertRows(people(), "SELECT * FROM data ORDER BY age",
                row("Lin", 20L),
                row("Bea", 21L),
                row("Di", 25L),
                row("Ada", 30L),
                row("Cy", 40L));
    }

    @Test void ordersRowsDescending() {
        assertRows(people(), "SELECT * FROM data ORDER BY age DESC",
                row("Cy", 40L),
                row("Ada", 30L),
                row("Di", 25L),
                row("Bea", 21L),
                row("Lin", 20L));
    }

    @Test void ordersRowsByMultipleKeys() {
        Database database = new Database();
        database.addTable("data", new Table(
                List.of(new Column("name"), new Column("age")),
                List.of(
                        row("Bob", 25L),
                        row("Ada", 30L),
                        row("Grace", 25L),
                        row("Lin", 20L)
                )));

        assertRows(database, "SELECT * FROM data ORDER BY age ASC, name DESC",
                row("Lin", 20L),
                row("Grace", 25L),
                row("Bob", 25L),
                row("Ada", 30L));
    }

    @Test void sortsBeforeProjectionWhenOrderColumnIsNotSelected() {
        assertRows(people(), "SELECT name FROM data ORDER BY age",
                new Row(List.of("Lin")),
                new Row(List.of("Bea")),
                new Row(List.of("Di")),
                new Row(List.of("Ada")),
                new Row(List.of("Cy")));
    }

    @Test void groupsAndAggregatesRowsThenHavingDropsAGroup() {
        Table table = new Table(List.of(new Column("city"), new Column("age")), List.of(
                new Row(List.of("Boston", 20L)),
                new Row(List.of("Boston", 40L)),
                new Row(List.of("Boston", NullValue.INSTANCE)),
                new Row(List.of("NYC", 20L)),
                new Row(List.of("NYC", 30L)),
                new Row(List.of("Seattle", 50L))));

        Table result = run(table,
                "SELECT city, COUNT(*), COUNT(age), SUM(age), AVG(age), MIN(age), MAX(age) "
                        + "FROM data GROUP BY city HAVING AVG(age) > 25 ORDER BY city");

        assertEquals(List.of(
                new Row(List.of("Boston", 3L, 2L, 60L, 30.0, 20L, 40L)),
                new Row(List.of("Seattle", 1L, 1L, 50L, 50.0, 50L, 50L))
        ), result.rows());
    }

    @Test
    void havingCanCheckNullAggregateWithoutGroupBy() {
        Table table = new Table(
                List.of(new Column("age", ColumnType.INTEGER)),
                List.of(new Row(List.of(NullValue.INSTANCE)))
        );

        Table result = run(table,
                "SELECT 1 FROM data HAVING MIN(age) IS NULL");

        assertEquals(
                List.of(new Row(List.of(1L))),
                result.rows()
        );
    }

    @Test
    void rejectsUngroupedColumnInsideIsNullInHaving() {
        Table table = new Table(
                List.of(
                        new Column("city", ColumnType.TEXT),
                        new Column("age", ColumnType.INTEGER)
                ),
                List.of(new Row(List.of("Boston", 20L)))
        );

        Database database = new Database();
        database.addTable("data", table);

        var ast = new JSqlParserAdapter().parse(
                "SELECT city, COUNT(*) FROM data " +
                        "GROUP BY city HAVING age IS NULL"
        );

        assertThrows(
                IllegalArgumentException.class,
                () -> new SimplePlanner().plan(ast, database)
        );
    }

    @Test
    void preservesProjectedTypesAndGroupsByMultipleColumns() {
        Table table = new Table(
                List.of(
                        new Column("city", ColumnType.TEXT),
                        new Column("age", ColumnType.INTEGER)
                ),
                List.of(
                        new Row(List.of("Boston", 20L)),
                        new Row(List.of("Boston", 20L)),
                        new Row(List.of("Boston", 40L)),
                        new Row(List.of("NYC", 20L))
                )
        );

        // Regular projection must preserve the original column type.
        Table projected = run(table, "SELECT age FROM data");

        assertEquals(
                List.of(new Column("age", ColumnType.INTEGER)),
                projected.schema()
        );

        // GROUP BY must preserve types and create separate groups
        // for different combinations of city and age.
        Table grouped = run(table,
                "SELECT city, age, COUNT(*) " +
                        "FROM data GROUP BY city, age ORDER BY city, age");

        assertEquals(ColumnType.TEXT, grouped.schema().get(0).type());
        assertEquals(ColumnType.INTEGER, grouped.schema().get(1).type());

        assertEquals(
                List.of(
                        new Row(List.of("Boston", 20L, 2L)),
                        new Row(List.of("Boston", 40L, 1L)),
                        new Row(List.of("NYC", 20L, 1L))
                ),
                grouped.rows()
        );
    }

    @Test void distinctAggregatesDeduplicateValuesAndKeepOrdinaryAggregatesSeparate() {
        Table table = new Table(List.of(new Column("age")), List.of(
                new Row(List.of(10L)), new Row(List.of(10.0)),
                new Row(List.of(40L)), new Row(List.of(NullValue.INSTANCE))));

        Table result = run(table, "SELECT COUNT(*), COUNT(age), COUNT(DISTINCT age), "
                + "SUM(age), SUM(DISTINCT age), AVG(age), AVG(DISTINCT age), "
                + "MIN(DISTINCT age), MAX(DISTINCT age) FROM data");

        assertEquals(List.of(new Row(List.of(4L, 3L, 2L, 60L, 50L, 20.0, 25.0, 10L, 40L))),
                result.rows());
        assertEquals(List.of("COUNT(*)", "COUNT(age)", "COUNT(DISTINCT age)",
                "SUM(age)", "SUM(DISTINCT age)", "AVG(age)", "AVG(DISTINCT age)",
                "MIN(DISTINCT age)", "MAX(DISTINCT age)"),
                result.schema().stream().map(Column::name).toList());
    }

    @Test void distinctAggregatesWorkPerGroupInHavingAndOrderByAfterWhere() {
        Table table = new Table(List.of(new Column("city"), new Column("age")), List.of(
                new Row(List.of("Boston", 10L)), new Row(List.of("Boston", 10L)),
                new Row(List.of("Boston", 20L)), new Row(List.of("NYC", 30L)),
                new Row(List.of("NYC", 40L)), new Row(List.of("Seattle", 10L)),
                new Row(List.of("Seattle", 10L)), new Row(List.of("Boston", 100L))));

        Table result = run(table, "SELECT city, SUM(DISTINCT age) FROM data WHERE age < 100 "
                + "GROUP BY city HAVING COUNT(DISTINCT age) > 1 ORDER BY AVG(DISTINCT age) DESC");

        assertEquals(List.of(new Row(List.of("NYC", 70L)), new Row(List.of("Boston", 30L))),
                result.rows());
    }

    @Test void distinctAggregatesHandleEmptyAndAllNullInputs() {
        for (List<Row> rows : List.of(List.<Row>of(),
                List.of(new Row(List.of(NullValue.INSTANCE)), new Row(List.of(NullValue.INSTANCE))))) {
            Table table = new Table(List.of(new Column("age")), rows);
            Table result = run(table, "SELECT COUNT(DISTINCT age), SUM(DISTINCT age), "
                    + "AVG(DISTINCT age), MIN(DISTINCT age), MAX(DISTINCT age) FROM data");

            assertEquals(List.of(new Row(List.of(0L, NullValue.INSTANCE, NullValue.INSTANCE,
                    NullValue.INSTANCE, NullValue.INSTANCE))), result.rows());
        }
    }

    @Test void distinctAggregatesHandleTextValues() {
        Table table = new Table(List.of(new Column("city")), List.of(
                new Row(List.of("Boston")), new Row(List.of("Boston")),
                new Row(List.of("NYC")), new Row(List.of(NullValue.INSTANCE))));

        assertEquals(List.of(new Row(List.of(2L, "Boston", "NYC"))),
                run(table, "SELECT COUNT(DISTINCT city), MIN(DISTINCT city), MAX(DISTINCT city) FROM data")
                        .rows());
    }

    @Test void globalAggregateReturnsOneRowForEmptyInput() {
        Table empty = new Table(List.of(new Column("age")), List.of());

        assertEquals(List.of(new Row(List.of(0L))),
                run(empty, "SELECT COUNT(*) FROM data").rows());
    }
}
