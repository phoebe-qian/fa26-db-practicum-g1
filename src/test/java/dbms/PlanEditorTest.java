package dbms;

import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.parser.ast.*;
import dbms.planner.CostBasedPlanner;
import dbms.planner.PlanEditor;
import dbms.planner.plan.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PlanEditorTest {
    private final PlanEditor editor = new PlanEditor();

    @Test void everyJoinImplementationAndReadOrderExecutesWithDuplicatesAndNulls() {
        Database db = seeded();
        JoinPlan original = join(plan(db, "SELECT * FROM a JOIN b ON a.id = b.id"));
        List<PlanEditor.Choice> choices = editor.implementations(original, original, db);
        assertEquals(7, choices.size());
        assertEquals(1, choices.stream().filter(c -> c.label().startsWith("Merge join")).count());
        assertTrue(choices.stream().allMatch(PlanEditor.Choice::available));
        Table expected = evaluate(original, db);
        assertEquals(4, expected.rows().size());
        for (PlanEditor.Choice choice : choices) {
            JoinPlan edited = (JoinPlan) editor.apply(original, original, choice.label(), db);
            assertEquals(choice.plan(), edited);
            assertSameRows(expected, evaluate(edited, db));
            assertEquals(1, edited.candidates().size());
            assertTrue(edited.candidates().get(0).chosen());
            assertEquals(choice.cost(), editor.estimate(edited, db));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"<", ">", "<=", ">=", "!="})
    void nonEqualityJoinsRejectHashAndIndexImplementations(String operator) {
        Database db = seeded();
        JoinPlan original = join(plan(db, "SELECT * FROM a JOIN b ON a.id " + operator + " b.id"));
        for (PlanEditor.Choice choice : editor.implementations(original, original, db)) {
            if (choice.available()) assertSameRows(evaluate(original, db), evaluate(choice.plan(), db));
            else assertThrows(IllegalArgumentException.class, () -> editor.apply(original, original, choice.label(), db));
        }
        assertEquals(2, editor.implementations(original, original, db).stream().filter(PlanEditor.Choice::available).count());
    }

    @Test void missingAndRemovedIndexesAreRejectedWithoutReplacingThePlan() {
        Database db = seeded();
        JoinPlan original = join(plan(db, "SELECT * FROM a JOIN b ON a.id = b.id"));
        PlanEditor.Choice indexed = editor.implementations(original, original, db).stream()
                .filter(c -> c.plan() instanceof JoinPlan p && p.method() == JoinMethod.INDEX_NESTED_LOOP && p.readLeftFirst())
                .findFirst().orElseThrow();
        db.dropIndex("b_idx");
        Table before = evaluate(original, db);
        assertThrows(IllegalArgumentException.class, () -> editor.apply(original, original, indexed.label(), db));
        assertThrows(IllegalArgumentException.class, () -> editor.validate(indexed.plan(), db));
        assertEquals(before, evaluate(original, db));
        assertTrue(editor.implementations(original, original, db).stream()
                .anyMatch(c -> !c.available() && c.reason().contains("index")));
    }

    @Test void filterCanMoveAcrossJoinInBothDirectionsAndCostsRefresh() {
        Database db = seeded();
        JoinPlan original = join(plan(db, "SELECT * FROM a JOIN b ON a.id = b.id"));
        // An unqualified column is valid on a single input but ambiguous above the join.
        FilterPlan filter = new FilterPlan(original.left(), comparison(new ColumnAst("id"), BinaryOperator.GREATER_THAN, 1L));
        JoinPlan filtered = new JoinPlan(filter, original.right(), original.condition(), original.type());
        PlanEditor.Choice lift = choice(editor.moves(filtered, filter, db), "Move filter above join");
        assertTrue(lift.available());
        FilterPlan above = (FilterPlan) editor.apply(filtered, filter, lift.label(), db);
        assertEquals("a", ((ColumnAst) ((BinaryExpressionAst) above.predicate()).left()).table());
        assertSameRows(evaluate(filtered, db), evaluate(above, db));
        PlanEditor.Choice push = choice(editor.moves(above, above, db), "Push filter into left join input");
        Plan pushed = editor.apply(above, above, push.label(), db);
        assertSameRows(evaluate(filtered, db), evaluate(pushed, db));
        assertEquals(editor.estimate(filtered, db), editor.estimate(pushed, db));
        assertNotEquals(editor.estimate(above, db), editor.estimate(pushed, db));
        assertFalse(choice(editor.moves(above, above, db), "Push filter into right join input").available());
    }

    @Test void aFilterOnTheNullSuppliedSideStaysAboveTheOuterJoin() {
        Database db = seeded();
        Plan leftJoin = plan(db, "SELECT * FROM a LEFT JOIN b ON a.id = b.id WHERE b.tag = 'x'");
        FilterPlan above = filterOver(leftJoin, join(leftJoin));
        assertFalse(choice(editor.moves(leftJoin, above, db), "Push filter into right join input").available());
        assertThrows(IllegalArgumentException.class,
                () -> editor.apply(leftJoin, above, "Push filter into right join input", db));
        JoinPlan join = join(leftJoin);
        JoinPlan pushed = new JoinPlan(join.left(), new FilterPlan(join.right(), above.predicate()),
                join.condition(), join.type(), join.method(), join.readLeftFirst(), List.of());
        assertTrue(evaluate(leftJoin, db).rows().size() < evaluate(pushed, db).rows().size());

        Plan rightJoin = plan(db, "SELECT * FROM a RIGHT JOIN b ON a.id = b.id WHERE a.tag = 'a'");
        assertFalse(choice(editor.moves(rightJoin, filterOver(rightJoin, join(rightJoin)), db),
                "Push filter into left join input").available());

        Plan fullJoin = plan(db, "SELECT * FROM a FULL JOIN b ON a.id = b.id WHERE b.tag = 'x'");
        FilterPlan fullFilter = filterOver(fullJoin, join(fullJoin));
        assertFalse(choice(editor.moves(fullJoin, fullFilter, db), "Push filter into right join input").available());
        assertFalse(choice(editor.moves(fullJoin, fullFilter, db), "Push filter into left join input").available());

        Plan preserved = plan(db, "SELECT * FROM a LEFT JOIN b ON a.id = b.id WHERE a.tag = 'a'");
        assertTrue(choice(editor.moves(preserved, (FilterPlan) join(preserved).left(), db),
                "Move filter above join").available());
    }

    /** The filter sitting directly above this join, under any projection. */
    private static FilterPlan filterOver(Plan root, JoinPlan join) {
        Plan cursor = root;
        while (cursor instanceof ProjectPlan project) cursor = project.input();
        FilterPlan filter = (FilterPlan) cursor;
        assertSame(join, filter.input());
        return filter;
    }

    @Test void pushingCombinesExistingFiltersAndPreservesIndexedJoinResiduals() {
        Database db = seeded();
        JoinPlan base = join(plan(db, "SELECT * FROM a JOIN b ON a.id = b.id WHERE b.id >= 1"));
        JoinPlan indexed = (JoinPlan) editor.implementations(base, base, db).stream()
                .map(PlanEditor.Choice::plan).filter(p -> p instanceof JoinPlan j
                        && j.method() == JoinMethod.INDEX_NESTED_LOOP && j.readLeftFirst()).findFirst().orElseThrow();
        FilterPlan root = new FilterPlan(indexed, comparison(new ColumnAst("b", "tag"), BinaryOperator.NOT_EQUAL, "z"));
        Plan edited = editor.apply(root, root, "Push filter into right join input", db);
        assertSameRows(evaluate(root, db), evaluate(edited, db));
        assertInstanceOf(BooleanExpressionAst.class, ((FilterPlan) ((JoinPlan) edited).right()).predicate());
    }

    @Test void mixedAndAmbiguousPredicatesCannotBePushedOntoOneInput() {
        Database db = seeded();
        JoinPlan base = join(plan(db, "SELECT * FROM a JOIN b ON a.id <= b.id"));
        for (ExpressionAst predicate : List.of(
                new BinaryExpressionAst(new ColumnAst("a", "tag"), BinaryOperator.NOT_EQUAL, new ColumnAst("b", "tag")),
                comparison(new ColumnAst("id"), BinaryOperator.GREATER_THAN, 1L))) {
            FilterPlan root = new FilterPlan(base, predicate);
            assertTrue(editor.moves(root, root, db).stream().noneMatch(PlanEditor.Choice::available));
        }
    }

    @Test void swapsFiltersWithSortAndDistinctWhileKeepingOrderAndDuplicates() {
        Database db = seeded();
        FilterPlan filter = new FilterPlan(new ScanPlan("a"), comparison(new ColumnAst("id"), BinaryOperator.GREATER_THAN, 1L));
        for (Plan root : List.of(new SortPlan(filter, List.of(new OrderByAst(new ColumnAst("tag"), false))),
                new DistinctPlan(filter), new FilterPlan(filter, new IsNullAst(new ColumnAst("tag"), true)))) {
            PlanEditor.Choice move = editor.moves(root, filter, db).stream().filter(PlanEditor.Choice::available).findFirst().orElseThrow();
            Plan changed = editor.apply(root, filter, move.label(), db);
            assertEquals(evaluate(root, db), evaluate(changed, db));
            PlanEditor.Choice back = editor.moves(changed, changed, db).stream().filter(PlanEditor.Choice::available).findFirst().orElseThrow();
            assertEquals(evaluate(root, db), evaluate(editor.apply(changed, changed, back.label(), db), db));
        }
    }

    @Test void blocksMovesAcrossProjectionGroupingAndLimit() {
        Database db = seeded();
        FilterPlan filter = new FilterPlan(new ScanPlan("a"), comparison(new ColumnAst("id"), BinaryOperator.GREATER_THAN, 1L));
        for (Plan root : List.of(new ProjectPlan(filter, List.of(new ColumnAst("tag"))),
                new GroupByPlan(filter, List.of(new ColumnAst("tag")), List.of()), new LimitPlan(filter, 1))) {
            PlanEditor.Choice move = editor.moves(root, filter, db).get(0);
            assertFalse(move.available());
            Table before = evaluate(root, db);
            assertThrows(IllegalArgumentException.class, () -> editor.apply(root, filter, move.label(), db));
            assertEquals(before, evaluate(root, db));
        }
        Plan limitedSort = plan(db, "SELECT tag FROM a ORDER BY id LIMIT 1");
        SortPlan sort = (SortPlan) ((ProjectPlan) ((LimitPlan) limitedSort).input()).input();
        assertTrue(editor.moves(limitedSort, sort, db).stream().noneMatch(PlanEditor.Choice::available));
    }

    @Test void implementationChangesBelowLimitAreBlockedEvenWithSortTies() {
        Database db = seeded();
        Plan root = plan(db, "SELECT * FROM a JOIN b ON a.id = b.id ORDER BY a.id LIMIT 1");
        JoinPlan selected = join(root);
        Table before = evaluate(root, db);
        for (PlanEditor.Choice choice : editor.implementations(root, selected, db)) {
            if (choice.available()) assertEquals(before, evaluate(choice.plan(), db));
            else assertTrue(choice.reason().contains("LIMIT"));
        }
        assertEquals(1, editor.implementations(root, selected, db).stream().filter(PlanEditor.Choice::available).count());
    }

    @Test void projectionMovesKeepTheSameColumnBindingsAndOrdering() {
        Database db = seeded();
        Plan base = new ScanPlan("a");
        for (Plan operation : List.of(new FilterPlan(base, comparison(new ColumnAst("id"), BinaryOperator.GREATER_THAN, 1L)),
                new SortPlan(base, List.of(new OrderByAst(new ColumnAst("id"), false))))) {
            ProjectPlan root = new ProjectPlan(operation, List.of(new ColumnAst("tag"), new ColumnAst("id")));
            Plan edited = editor.apply(root, root, "Move below " + (operation instanceof FilterPlan ? "Filter" : "Sort"), db);
            assertEquals(evaluate(root, db), evaluate(edited, db));
            Plan back = editor.apply(edited, PlanEditor.children(edited).get(0),
                    "Move above " + (operation instanceof FilterPlan ? "Filter" : "Sort"), db);
            assertEquals(evaluate(root, db), evaluate(back, db));
        }

        JoinPlan joined = join(plan(db, "SELECT * FROM a JOIN b ON a.id = b.id"));
        FilterPlan filter = new FilterPlan(joined, comparison(new ColumnAst("a", "id"), BinaryOperator.GREATER_THAN, 1L));
        ProjectPlan changesBinding = new ProjectPlan(filter, List.of(new ColumnAst("b", "id")));
        assertFalse(choice(editor.moves(changesBinding, changesBinding, db), "Move below Filter").available());
    }

    @ParameterizedTest
    @ValueSource(strings = {"id >= 2", "id BETWEEN 1 AND 2", "2 < id", "id >= 1 AND tag != 'z'"})
    void scanImplementationChoicesPreserveBoundsAndResidualFilters(String predicate) {
        Database db = seeded();
        Plan root = plan(db, "SELECT * FROM a WHERE " + predicate);
        Plan selected = ((ProjectPlan) root).input();
        List<PlanEditor.Choice> choices = editor.implementations(root, selected, db);
        assertTrue(choices.stream().anyMatch(c -> c.available() && c.label().startsWith("Sequential")));
        assertTrue(choices.stream().anyMatch(c -> c.available() && c.label().startsWith("Index")));
        for (PlanEditor.Choice choice : choices) {
            if (!choice.available()) continue;
            Plan changed = editor.apply(root, selected, choice.label(), db);
            assertSameRows(evaluate(root, db), evaluate(changed, db));
        }
    }

    @Test void emptyInputsKeepSchemaForEveryJoinImplementation() {
        for (String empty : List.of("a", "b", "both")) {
            Database db = seeded();
            if (!empty.equals("b")) db.replaceTable("a", new Table(db.table("a").schema(), List.of()));
            if (!empty.equals("a")) db.replaceTable("b", new Table(db.table("b").schema(), List.of()));
            JoinPlan root = join(plan(db, "SELECT * FROM a JOIN b ON a.id = b.id"));
            for (PlanEditor.Choice choice : editor.implementations(root, root, db)) {
                assertTrue(choice.available());
                assertEquals(evaluate(root, db), evaluate(choice.plan(), db));
            }
        }
    }

    @Test void cannotRunWritesAndChecksColumnDependenciesOnEmptyInputs() {
        Database db = seeded();
        Plan write = plan(db, "DELETE FROM a");
        assertFalse(PlanEditor.editable(write));
        assertThrows(IllegalArgumentException.class, () -> editor.validate(write, db));
        Plan invalid = new FilterPlan(new ProjectPlan(new ScanPlan("a"), List.of(new ColumnAst("tag"))),
                comparison(new ColumnAst("id"), BinaryOperator.EQUAL, 1L));
        assertThrows(IllegalArgumentException.class, () -> editor.validate(invalid, db));
        Plan grouped = plan(db, "SELECT id, COUNT(*) FROM a GROUP BY id HAVING COUNT(*) > 1 ORDER BY id");
        assertDoesNotThrow(() -> editor.validate(grouped, db));
    }

    @Test void droppingFilterOntoASpecificJoinInputUsesThatBranchAndRejectsTheOther() {
        Database db = seeded();
        JoinPlan join = join(plan(db, "SELECT * FROM a JOIN b ON a.id = b.id"));
        FilterPlan original = new FilterPlan(join, comparison(new ColumnAst("b", "id"), BinaryOperator.GREATER_THAN, 1L));
        Table before = evaluate(original, db);
        PlanEditor.Choice wrong = editor.dropChoice(original, original, join.left(), db);
        assertFalse(wrong.available());
        assertTrue(wrong.reason().contains("outside this input"));
        assertThrows(IllegalArgumentException.class, () -> editor.drop(original, original, join.left(), db));
        assertEquals(before, evaluate(original, db));
        JoinPlan changed = (JoinPlan) editor.drop(original, original, join.right(), db);
        assertInstanceOf(FilterPlan.class, changed.right());
        assertInstanceOf(ScanPlan.class, changed.left());
        assertSameRows(before, evaluate(changed, db));
        // Dropping on the join itself chooses the input the predicate belongs to.
        assertEquals(changed, editor.drop(original, original, join, db));
        assertEquals(changed, editor.drop(original, join, original, db));
        // Dragging either member of the join/filter pair reverses the move.
        assertSameRows(before, evaluate(editor.drop(changed, changed, changed.right(), db), db));
        assertSameRows(before, evaluate(editor.drop(changed, changed.right(), changed, db), db));
    }

    @Test void unrelatedSameNodeAndStaleDropsAreRejected() {
        Database db = seeded();
        JoinPlan root = join(plan(db, "SELECT * FROM a JOIN b ON a.id = b.id"));
        Table before = evaluate(root, db);
        for (Plan target : List.of(root, new ScanPlan("a"))) {
            assertFalse(editor.dropChoice(root, root, target, db).available());
            assertThrows(IllegalArgumentException.class, () -> editor.drop(root, root, target, db));
        }
        assertFalse(editor.dropChoice(root, root.left(), root.right(), db).available());
        assertThrows(IllegalArgumentException.class, () -> editor.drop(root, root.left(), null, db));
        assertEquals(before, evaluate(root, db));
    }

    private static PlanEditor.Choice choice(List<PlanEditor.Choice> choices, String label) {
        return choices.stream().filter(c -> c.label().equals(label)).findFirst().orElseThrow();
    }

    private static BinaryExpressionAst comparison(ColumnAst column, BinaryOperator operator, Object value) {
        return new BinaryExpressionAst(column, operator, new LiteralAst(value));
    }

    private static JoinPlan join(Plan root) {
        if (root instanceof JoinPlan join) return join;
        return join(PlanEditor.children(root).get(0));
    }

    private static Plan plan(Database db, String sql) {
        return new CostBasedPlanner().plan(new JSqlParserAdapter().parse(sql), db);
    }

    private static Table evaluate(Plan plan, Database db) { return new SimpleEvaluator().evaluate(plan, db); }

    private static Database seeded() {
        Database db = new Database();
        for (String sql : List.of("CREATE TABLE a (id INTEGER, tag TEXT)", "CREATE TABLE b (id INTEGER, tag TEXT)",
                "INSERT INTO a VALUES (3, 'z'), (1, 'a'), (2, 'b'), (2, 'b'), (NULL, 'null-left')",
                "INSERT INTO b VALUES (2, 'x'), (2, 'y'), (4, 'z'), (NULL, 'null-right')",
                "CREATE INDEX a_idx ON a (id)", "CREATE INDEX b_idx ON b (id)")) evaluate(plan(db, sql), db);
        return db;
    }

    private static void assertSameRows(Table expected, Table actual) {
        assertEquals(expected.schema(), actual.schema());
        assertEquals(expected.rows().stream().sorted(Comparator.comparing(Row::toString)).toList(),
                actual.rows().stream().sorted(Comparator.comparing(Row::toString)).toList());
    }
}
