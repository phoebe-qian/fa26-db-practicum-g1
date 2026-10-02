package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.planner.SimplePlanner;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EvaluatorTest {
    @Test void distinctRemovesDuplicatesAfterProjection() {
        Database database = new Database();
        database.addTable("data", new Table(List.of(new Column("name"), new Column("age")),
                List.of(new Row(List.of("Ada", 30L)), new Row(List.of("Lin", 20L)),
                        new Row(List.of("Ada", 40L)))));
        var ast = new JSqlParserAdapter().parse("SELECT DISTINCT name FROM data");
        Table result = new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast), database);
        assertEquals(List.of(new Row(List.of("Ada")), new Row(List.of("Lin"))), result.rows());
    }

    @Test void filtersRowsForInitialQuery() {
        Database database = new Database();
        database.addTable("data", new Table(List.of(new Column("name"), new Column("age")),
                List.of(new Row(List.of("Ada", 30L)), new Row(List.of("Lin", 20L)))));
        var ast = new JSqlParserAdapter().parse("SELECT * FROM data WHERE age > 21");
        Table result = new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast), database);
        assertEquals(List.of(new Row(List.of("Ada", 30L))), result.rows());
    }
}
