package edu.cornell.cs4321.dbms;

import edu.cornell.cs4321.dbms.data.*;
import edu.cornell.cs4321.dbms.evaluator.SimpleEvaluator;
import edu.cornell.cs4321.dbms.parser.JSqlParserAdapter;
import edu.cornell.cs4321.dbms.planner.SimplePlanner;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EvaluatorTest {
    @Test void filtersRowsForInitialQuery() {
        Database database = new Database();
        database.addTable("data", new Table(List.of(new Column("name"), new Column("age")),
                List.of(new Row(List.of("Ada", 30L)), new Row(List.of("Lin", 20L)))));
        var ast = new JSqlParserAdapter().parse("SELECT * FROM data WHERE age > 21");
        Table result = new SimpleEvaluator().evaluate(new SimplePlanner().plan(ast), database);
        assertEquals(List.of(new Row(List.of("Ada", 30L))), result.rows());
    }
}
