package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.*;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class SubqueryTest {
    private final Database db = new Database();

    SubqueryTest() {
        execute("CREATE TABLE people (id INT, name TEXT)");
        execute("CREATE TABLE orders (person_id INT, item TEXT)");
        execute("INSERT INTO people VALUES (1, 'Ada'), (2, 'Lin'), (3, 'Bea'), (NULL, 'Null')");
        execute("INSERT INTO orders VALUES (1, 'a'), (1, 'b'), (2, 'c'), (NULL, 'd')");
    }

    private Table execute(String sql) {
        return new SimpleEvaluator().evaluate(new CostBasedPlanner().plan(new JSqlParserAdapter().parse(sql), db), db);
    }

    private void names(String predicate, String... expected) {
        String sql = "SELECT name FROM people WHERE " + predicate + " ORDER BY name";
        for (Planner planner : List.of(new SimplePlanner(), new CostBasedPlanner())) {
            Table result = new SimpleEvaluator().evaluate(planner.plan(new JSqlParserAdapter().parse(sql), db), db);
            assertEquals(List.of(expected), result.rows().stream().map(r -> r.valueAt(0)).toList(), sql);
        }
    }

    @Test void membershipAndDuplicates() {
        names("id IN (SELECT person_id FROM orders)", "Ada", "Lin");
        names("id NOT IN (SELECT person_id FROM orders)");
        names("id NOT IN (SELECT person_id FROM orders WHERE person_id IS NOT NULL)", "Bea");
        names("id IN (SELECT person_id FROM orders WHERE orders.person_id = people.id)", "Ada", "Lin");
        names("id NOT IN (SELECT person_id FROM orders WHERE orders.person_id = people.id)", "Bea", "Null");
    }

    @Test void existsAndCorrelation() {
        names("EXISTS (SELECT person_id FROM orders)", "Ada", "Bea", "Lin", "Null");
        names("NOT EXISTS (SELECT person_id FROM orders)");
        names("EXISTS (SELECT person_id, item FROM orders WHERE orders.person_id = people.id)", "Ada", "Lin");
        names("NOT EXISTS (SELECT person_id FROM orders WHERE orders.person_id = people.id)", "Bea", "Null");
        names("EXISTS (SELECT person_id FROM orders WHERE person_id = id)", "Ada", "Lin");
        names("NOT (id IN (SELECT person_id FROM orders)) OR id = 3", "Bea");
        names("EXISTS (SELECT person_id FROM orders WHERE EXISTS (SELECT id FROM people WHERE people.id = orders.person_id))",
                "Ada", "Bea", "Lin", "Null");
    }

    @Test void nestedScopesAndOuterProjections() {
        names("id IN (SELECT people.id FROM orders WHERE orders.person_id = people.id)", "Ada", "Lin");
        names("EXISTS (SELECT person_id FROM orders WHERE EXISTS (SELECT id FROM people WHERE orders.person_id = people.id))",
                "Ada", "Bea", "Lin", "Null");
        execute("CREATE TABLE flags (value INT)");
        execute("INSERT INTO flags VALUES (1)");
        names("EXISTS (SELECT person_id FROM orders WHERE EXISTS (SELECT value FROM flags WHERE orders.person_id = people.id))",
                "Ada", "Lin");
        assertTrue(execute("EXPLAIN SELECT name FROM people WHERE id IN (SELECT person_id FROM orders)")
                .rows().stream().anyMatch(r -> r.valueAt(0).toString().contains("Subquery")));
    }

    @Test void emptyAndNullResults() {
        names("id IN (SELECT person_id FROM orders WHERE person_id = 99)");
        names("id NOT IN (SELECT person_id FROM orders WHERE person_id = 99)", "Ada", "Bea", "Lin", "Null");
        names("EXISTS (SELECT person_id FROM orders WHERE person_id IS NULL)", "Ada", "Bea", "Lin", "Null");
        names("NOT EXISTS (SELECT person_id FROM orders WHERE person_id = 99)", "Ada", "Bea", "Lin", "Null");
        names("id IN (SELECT person_id FROM orders WHERE person_id IS NULL)");
        names("id NOT IN (SELECT person_id FROM orders WHERE person_id IS NULL)");
    }

    @Test void validatesEveryScopeEvenWhenEmpty() {
        execute("DELETE FROM people");
        for (String sql : List.of(
                "SELECT name FROM people WHERE id IN (SELECT person_id, item FROM orders)",
                "SELECT name FROM people WHERE id IN (SELECT * FROM orders)",
                "SELECT name FROM people WHERE EXISTS (SELECT missing FROM orders)",
                "SELECT name FROM people WHERE EXISTS (SELECT person_id FROM missing)",
                "SELECT name FROM people WHERE EXISTS (SELECT person_id FROM orders WHERE missing.id = 1)",
                "SELECT name FROM people WHERE EXISTS (SELECT person_id FROM orders WHERE people.missing = 1)",
                "SELECT name FROM people WHERE EXISTS (SELECT id FROM orders JOIN people ON orders.person_id = people.id WHERE name = item AND id = missing)",
                "SELECT name FROM people WHERE EXISTS (SELECT id FROM people JOIN people2 ON people.id = people2.id)")) {
            assertThrows(IllegalArgumentException.class, () -> execute(sql), sql);
        }
        execute("CREATE TABLE people2 (id INT)");
        assertThrows(IllegalArgumentException.class, () -> execute(
                "SELECT name FROM people WHERE EXISTS (SELECT id FROM people JOIN people2 ON people.id = people2.id)"));
    }

    @Test void rejectsOutOfScopeForms() {
        for (String sql : List.of("SELECT name FROM people WHERE id = (SELECT person_id FROM orders)",
                "SELECT * FROM (SELECT id FROM people)",
                "WITH p AS (SELECT id FROM people) SELECT * FROM p")) {
            assertThrows(IllegalArgumentException.class, () -> execute(sql), sql);
        }
    }
}
