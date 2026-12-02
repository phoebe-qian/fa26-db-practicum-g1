
package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.SimplePlanner;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AliasingTest {

    private static Table run(Database database, String sql) {
        var ast = new JSqlParserAdapter().parse(sql);
        return new SimpleEvaluator().evaluate(
                new SimplePlanner().plan(ast, database), database);
    }

    private static Database seeded() {
        Database db = new Database();
        run(db, "CREATE TABLE people (id INTEGER, name TEXT, manager_id INTEGER)");
        run(db, "CREATE TABLE orders (id INTEGER, person_id INTEGER, item TEXT)");
        run(db, "INSERT INTO people VALUES "
                + "(1, 'Ada', NULL), (2, 'Lin', 1), (3, 'Bea', 1)");
        run(db, "INSERT INTO orders VALUES "
                + "(10, 1, 'pen'), (11, 1, 'ink'), (12, 2, 'cap')");
        return db;
    }

    @Test void tableAliasWithoutAs() {
        Table result = run(seeded(),
                "SELECT p.name FROM people p ORDER BY p.id");

        assertEquals(List.of(new Row(List.of("Ada")),
                new Row(List.of("Lin")),
                new Row(List.of("Bea"))), result.rows());
    }

    @Test void tableAliasWithAs() {
        Table result = run(seeded(),
                "SELECT p.name FROM people AS p ORDER BY p.id");

        assertEquals(List.of(new Row(List.of("Ada")),
                new Row(List.of("Lin")),
                new Row(List.of("Bea"))), result.rows());
    }

    @Test void originalTableNameCannotBeUsedAfterAliasing() {
        Database db = seeded();

        assertThrows(IllegalArgumentException.class,
                () -> run(db, "SELECT people.name FROM people p"));
    }

    @Test void tableAliasesWorkInJoin() {
        Table result = run(seeded(),
                "SELECT p.name, o.item FROM people p "
                        + "JOIN orders o ON p.id = o.person_id "
                        + "ORDER BY p.id, o.id");

        assertEquals(List.of(
                new Row(List.of("Ada", "pen")),
                new Row(List.of("Ada", "ink")),
                new Row(List.of("Lin", "cap"))
        ), result.rows());
    }

    @Test void selfJoinUsesDistinctAliases() {
        Table result = run(seeded(),
                "SELECT employee.name, manager.name "
                        + "FROM people employee "
                        + "JOIN people manager "
                        + "ON employee.manager_id = manager.id "
                        + "ORDER BY employee.id");

        assertEquals(List.of(
                new Row(List.of("Lin", "Ada")),
                new Row(List.of("Bea", "Ada"))
        ), result.rows());
    }

    @Test void selfJoinCanUseAs() {
        Table result = run(seeded(),
                "SELECT e.name, m.name "
                        + "FROM people AS e "
                        + "JOIN people AS m "
                        + "ON e.manager_id = m.id "
                        + "ORDER BY e.id");

        assertEquals(List.of(
                new Row(List.of("Lin", "Ada")),
                new Row(List.of("Bea", "Ada"))
        ), result.rows());
    }

    @Test void duplicateTableAliasesAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> run(seeded(),
                        "SELECT * FROM people p "
                                + "JOIN orders p ON p.id = p.person_id"));
    }

    @Test void selfJoinWithoutAliasesIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> run(seeded(),
                        "SELECT * FROM people "
                                + "JOIN people ON people.id = people.manager_id"));
    }

    @Test void unknownAliasIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> run(seeded(),
                        "SELECT x.name FROM people p"));
    }

    @Test void ambiguousColumnIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> run(seeded(),
                        "SELECT id FROM people p "
                                + "JOIN orders o ON p.id = o.person_id"));
    }

    @Test void columnAliasWithoutAs() {
        Table result = run(seeded(),
                "SELECT name person FROM people ORDER BY person");

        assertEquals(List.of(
                new Row(List.of("Ada")),
                new Row(List.of("Bea")),
                new Row(List.of("Lin"))
        ), result.rows());
    }

    @Test void columnAliasWithAs() {
        Table result = run(seeded(),
                "SELECT name AS person FROM people ORDER BY person");

        assertEquals(List.of(
                new Row(List.of("Ada")),
                new Row(List.of("Bea")),
                new Row(List.of("Lin"))
        ), result.rows());
    }

    @Test void columnAliasCanBeUsedInGroupBy() {
        Table result = run(seeded(),
                "SELECT manager_id AS mgr, COUNT(*) AS total "
                        + "FROM people GROUP BY mgr ORDER BY mgr");

        assertEquals(List.of(
                new Row(List.of(NullValue.INSTANCE, 1L)),
                new Row(List.of(1L, 2L))
        ), result.rows());
    }

    @Test void columnAliasCanBeUsedInHaving() {
        Table result = run(seeded(),
                "SELECT manager_id AS mgr, COUNT(*) AS total "
                        + "FROM people GROUP BY manager_id "
                        + "HAVING total > 1");

        assertEquals(List.of(
                new Row(List.of(1L, 2L))
        ), result.rows());
    }

    @Test void ambiguousColumnAliasReferencesAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> run(seeded(),
                        "SELECT name AS x, id AS x FROM people ORDER BY x"));
    }

    @Test void aliasesAreNotAvailableInWhere() {
        assertThrows(IllegalArgumentException.class,
                () -> run(seeded(),
                        "SELECT name AS n FROM people WHERE n = 'Ada'"));
    }

    @Test void aliasesAreNotAvailableInJoinOn() {
        assertThrows(IllegalArgumentException.class,
                () -> run(seeded(),
                        "SELECT p.id AS x, o.item FROM people p "
                                + "JOIN orders o ON x = o.person_id"));
    }

    @Test void aliasesAreNotAvailableInAggregateArguments() {
        assertThrows(IllegalArgumentException.class,
                () -> run(seeded(),
                        "SELECT name AS n, COUNT(n) FROM people"));
    }
}
