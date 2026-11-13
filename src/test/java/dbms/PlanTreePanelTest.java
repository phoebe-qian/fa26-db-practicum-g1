package dbms;

import dbms.parser.JSqlParserAdapter;
import dbms.parser.ast.LiteralAst;
import dbms.parser.ast.JoinType;
import dbms.planner.SimplePlanner;
import dbms.data.*;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.ast.BinaryExpressionAst;
import dbms.parser.ast.BinaryOperator;
import dbms.parser.ast.ColumnAst;
import dbms.planner.PlanEditor;
import dbms.planner.plan.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PlanTreePanelTest {
    @BeforeAll static void useHeadlessSwing() {
        System.setProperty("java.awt.headless", "true");
    }

    @Test void rendersParsedPlanAndInspectsOperatorsOnClick() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            PlanTreePanel panel = new PlanTreePanel();
            panel.setPlan(new SimplePlanner().plan(new JSqlParserAdapter().parse(
                    "SELECT name FROM data WHERE age > 21")));
            JPanel canvas = canvas(panel);
            BufferedImage image = render(canvas);
            // Project -> Filter -> Scan: edges run upward from each input.
            assertEquals(Color.GRAY.getRGB(), image.getRGB(105, 85));
            assertEquals(Color.GRAY.getRGB(), image.getRGB(105, 175));
            click(canvas, 105, 40);
            assertTrue(properties(panel).getText().startsWith("Project\nExpressions:"));
            click(canvas, 105, 130);
            assertTrue(properties(panel).getText().contains("GREATER_THAN"));
            click(canvas, 105, 220);
            assertEquals("Scan\nTable: data", properties(panel).getText());
            assertNotEquals(image.getRGB(105, 260), render(canvas).getRGB(105, 260));
            assertEquals(Color.WHITE.getRGB(), image.getRGB(36, 201));
        });
    }

    @Test void preservesNestedJoinBranchesAndReplacesSelectionWithNewPlan() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            PlanTreePanel panel = new PlanTreePanel();
            panel.setPlan(new JoinPlan(new JoinPlan(new ScanPlan("a"), new ScanPlan("b"),
                new LiteralAst(true), JoinType.INNER), new ScanPlan("c"), new LiteralAst(false), JoinType.INNER));
            JPanel canvas = canvas(panel);
            BufferedImage image = render(canvas);
            // Root spans three leaves; left subtree spans a and b, right input is c.
            assertEquals("a", PlanTreePanel.label(new ScanPlan("a")));
            assertEquals("b", PlanTreePanel.label(new ScanPlan("b")));
            assertEquals("c", PlanTreePanel.label(new ScanPlan("c")));
            assertEquals("Nested loop (LEFT)", PlanTreePanel.label(new JoinPlan(
                    new ScanPlan("a"), new ScanPlan("b"), new LiteralAst(true), JoinType.LEFT)));
            assertEquals("Nested loop (RIGHT)", PlanTreePanel.label(new JoinPlan(
                    new ScanPlan("a"), new ScanPlan("b"), new LiteralAst(true), JoinType.RIGHT)));
            assertEquals("Nested loop (FULL)", PlanTreePanel.label(new JoinPlan(
                    new ScanPlan("a"), new ScanPlan("b"), new LiteralAst(true), JoinType.FULL)));
            assertEquals(Color.GRAY.getRGB(), image.getRGB(275, 85));
            assertEquals(Color.GRAY.getRGB(), image.getRGB(190, 105));
            assertEquals(Color.GRAY.getRGB(), image.getRGB(445, 105));
            click(canvas, 190, 130);
            assertTrue(properties(panel).getText().contains("value=true"));
            click(canvas, 105, 220);
            assertEquals("Scan\nTable: a", properties(panel).getText());
            click(canvas, 275, 220);
            assertEquals("Scan\nTable: b", properties(panel).getText());
            click(canvas, 445, 130);
            assertEquals("Scan\nTable: c", properties(panel).getText());

            panel.setPlan(new ExplainPlan(new ScanPlan("replacement")));
            assertTrue(properties(panel).getText().startsWith("Click an operator"));
            click(canvas, 445, 130);
            assertTrue(properties(panel).getText().startsWith("Click an operator"));
            click(canvas, 105, 40);
            assertEquals("Scan\nTable: replacement", properties(panel).getText());
            assertEquals(new Dimension(210, 120), canvas.getPreferredSize());
            panel.setPlan(null);
            click(canvas, 105, 40);
            assertTrue(properties(panel).getText().startsWith("Click an operator"));
        });
    }

    @Test void scrollableLayoutHasNoFixedDepthLimitAndHandlesAllUnaryOperators() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Plan plan = new ScanPlan("deep");
            for (int i = 0; i < 1000; i++) plan = new LimitPlan(plan, i);
            plan = new DistinctPlan(new ProjectPlan(new SortPlan(new GroupByPlan(
                    plan, List.of(), List.of()), List.of()), List.of()));
            PlanTreePanel panel = new PlanTreePanel();
            panel.setPlan(plan);
            JPanel canvas = canvas(panel);
            assertEquals(1004 * 90 + 120, canvas.getPreferredSize().height);
            click(canvas, 105, 1004 * 90 + 40);
            assertEquals("Scan\nTable: deep", properties(panel).getText());
        });
    }

    @Test void nodePopupChangesTheExecutedImplementationAndResetRestoresTheOriginalPlan() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Database db = editableDatabase();
            Plan original = new SimplePlanner().plan(new JSqlParserAdapter().parse(
                    "SELECT * FROM a JOIN b ON a.id = b.id"), db);
            AtomicReference<Plan> executed = new AtomicReference<>();
            PlanTreePanel panel = new PlanTreePanel();
            panel.configure(db, executed::set);
            panel.setPlan(original);
            click(canvas(panel), 190, 130); // Project -> Join
            assertTrue(properties(panel).getText().contains("Implementation: NESTED_LOOP"));
            assertTrue(menuItem(canvas(panel), "Nested loop, read left input first (current)").isSelected());
            menuItem(canvas(panel), "Hash join, build right input first").doClick();
            button(panel, "Run edited plan").doClick();
            JoinPlan changed = (JoinPlan) ((ProjectPlan) executed.get()).input();
            assertEquals(JoinMethod.HASH, changed.method());
            assertFalse(changed.readLeftFirst());
            assertEquals(new SimpleEvaluator().evaluate(original, db), new SimpleEvaluator().evaluate(executed.get(), db));
            button(panel, "Reset plan").doClick();
            button(panel, "Run edited plan").doClick();
            assertSame(original, executed.get());

            panel.setPlan(new SimplePlanner().plan(new JSqlParserAdapter().parse("DELETE FROM a"), db));
            assertFalse(button(panel, "Run edited plan").isEnabled());
            panel.setPlan(null);
            assertFalse(button(panel, "Reset plan").isEnabled());
        });
    }

    @Test void unavailablePopupChoicesExplainWhyAndDraggingUpdatesTheExecutedPlanAndCost() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Database db = editableDatabase();
            JoinPlan join = (JoinPlan) ((ProjectPlan) new SimplePlanner().plan(new JSqlParserAdapter().parse(
                    "SELECT * FROM a JOIN b ON a.id = b.id"), db)).input();
            FilterPlan original = new FilterPlan(join, new BinaryExpressionAst(new ColumnAst("a", "id"),
                    BinaryOperator.GREATER_THAN, new LiteralAst(1L)));
            AtomicReference<Plan> executed = new AtomicReference<>();
            PlanTreePanel panel = new PlanTreePanel();
            panel.configure(db, executed::set);
            panel.setPlan(original);
            click(canvas(panel), 190, 130);
            JMenuItem unavailable = menuItem(canvas(panel), "Index nested loop, read left input first");
            assertFalse(unavailable.isEnabled());
            assertTrue(unavailable.getToolTipText().contains("index on the inner"));
            assertTrue(components(panel, JTextArea.class).stream().anyMatch(a -> a.getText().contains("index on the inner")));
            unavailable.doClick();
            button(panel, "Run edited plan").doClick();
            assertSame(original, executed.get());

            double before = new PlanEditor().estimate(original, db);
            BufferedImage preview = drag(canvas(panel), 190, 40, 105, 220);
            assertEquals(new Color(35, 145, 75).getRGB(), preview.getRGB(105, 200));
            button(panel, "Run edited plan").doClick();
            JoinPlan changed = (JoinPlan) executed.get();
            assertInstanceOf(FilterPlan.class, changed.left());
            assertNotEquals(before, new PlanEditor().estimate(changed, db));
            assertEquals(new SimpleEvaluator().evaluate(original, db), new SimpleEvaluator().evaluate(changed, db));
            assertTrue(components(panel, JLabel.class).stream().anyMatch(l -> l.getText() != null && l.getText().startsWith("Estimated work:")));
        });
    }

    @Test void draggingNeighboringNodesSwapsThemAndDraggingBackRestoresResults() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Database db = editableDatabase();
            Plan original = new SimplePlanner().plan(new JSqlParserAdapter().parse(
                    "SELECT id FROM a WHERE id > 1"), db);
            AtomicReference<Plan> executed = new AtomicReference<>();
            PlanTreePanel panel = new PlanTreePanel();
            panel.configure(db, executed::set);
            panel.setPlan(original);
            drag(canvas(panel), 105, 40, 105, 130); // Project onto Filter
            button(panel, "Run edited plan").doClick();
            FilterPlan changed = assertInstanceOf(FilterPlan.class, executed.get());
            assertInstanceOf(ProjectPlan.class, changed.input());
            assertEquals(new SimpleEvaluator().evaluate(original, db), new SimpleEvaluator().evaluate(changed, db));
            assertEquals(0, canvas(panel).getComponentPopupMenu().getComponentCount());
            drag(canvas(panel), 105, 130, 105, 40); // Project back above Filter
            button(panel, "Run edited plan").doClick();
            assertEquals(original, executed.get());
            click(canvas(panel), 105, 220); // A click after a drag still opens a popup.
            assertTrue(canvas(panel).getComponentPopupMenu().getComponentCount() > 0);
        });
    }

    @Test void invalidAndOffCanvasDropsKeepThePlanAndExplainTheRejection() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Database db = editableDatabase();
            Plan original = new SimplePlanner().plan(new JSqlParserAdapter().parse(
                    "SELECT id FROM a ORDER BY id LIMIT 1"), db);
            AtomicReference<Plan> executed = new AtomicReference<>();
            PlanTreePanel panel = new PlanTreePanel();
            panel.configure(db, executed::set);
            panel.setPlan(original);
            BufferedImage preview = drag(canvas(panel), 105, 40, 105, 130); // LIMIT onto Project
            assertEquals(new Color(200, 55, 55).getRGB(), preview.getRGB(105, 110));
            assertTrue(components(panel, JTextArea.class).stream().anyMatch(a -> a.getText().contains("Drop rejected:")));
            button(panel, "Run edited plan").doClick();
            assertSame(original, executed.get());
            drag(canvas(panel), 105, 40, 5, 5);
            button(panel, "Run edited plan").doClick();
            assertSame(original, executed.get());
            assertTrue(components(panel, JTextArea.class).stream().anyMatch(a -> a.getText().contains("Drop onto a different operation")));
        });
    }

    @Test void draggingAFilterFromAJoinInputOntoTheJoinLiftsIt() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            Database db = editableDatabase();
            JoinPlan join = (JoinPlan) ((ProjectPlan) new SimplePlanner().plan(new JSqlParserAdapter().parse(
                    "SELECT * FROM a JOIN b ON a.id = b.id"), db)).input();
            FilterPlan filter = new FilterPlan(join.left(), new BinaryExpressionAst(new ColumnAst("id"),
                    BinaryOperator.GREATER_THAN, new LiteralAst(1L)));
            JoinPlan original = new JoinPlan(filter, join.right(), join.condition(), join.type());
            AtomicReference<Plan> executed = new AtomicReference<>();
            PlanTreePanel panel = new PlanTreePanel();
            panel.configure(db, executed::set);
            panel.setPlan(original);
            drag(canvas(panel), 105, 130, 190, 40);
            button(panel, "Run edited plan").doClick();
            FilterPlan changed = assertInstanceOf(FilterPlan.class, executed.get());
            assertInstanceOf(JoinPlan.class, changed.input());
            assertEquals(new SimpleEvaluator().evaluate(original, db), new SimpleEvaluator().evaluate(changed, db));
        });
    }

    private static Database editableDatabase() {
        Database db = new Database();
        Table data = new Table(List.of(new Column("id", ColumnType.INTEGER)),
                List.of(new Row(List.of(1L)), new Row(List.of(2L))));
        db.addTable("a", data);
        db.addTable("b", data);
        return db;
    }

    private static JMenuItem menuItem(JPanel canvas, String label) {
        for (Component component : canvas.getComponentPopupMenu().getComponents()) {
            if (component instanceof JMenuItem item && item.getText().equals(label)) return item;
        }
        throw new AssertionError("Missing popup choice: " + label);
    }

    private static JButton button(PlanTreePanel panel, String text) {
        return components(panel, JButton.class).stream().filter(b -> b.getText().equals(text)).findFirst().orElseThrow();
    }

    private static <T> List<T> components(Container root, Class<T> type) {
        List<T> result = new ArrayList<>();
        for (Component component : root.getComponents()) {
            if (type.isInstance(component)) result.add(type.cast(component));
            if (component instanceof Container container) result.addAll(components(container, type));
        }
        return result;
    }

    private static JPanel canvas(PlanTreePanel panel) {
        JSplitPane split = (JSplitPane) panel.getComponent(0);
        return (JPanel) ((JScrollPane) split.getTopComponent()).getViewport().getView();
    }

    private static JTextArea properties(PlanTreePanel panel) {
        JSplitPane split = (JSplitPane) panel.getComponent(0);
        return (JTextArea) ((JScrollPane) split.getBottomComponent()).getViewport().getView();
    }

    private static void click(JPanel canvas, int x, int y) {
        canvas.dispatchEvent(new MouseEvent(canvas, MouseEvent.MOUSE_PRESSED,
                0, MouseEvent.BUTTON1_DOWN_MASK, x, y, 1, false, MouseEvent.BUTTON1));
        canvas.dispatchEvent(new MouseEvent(canvas, MouseEvent.MOUSE_RELEASED,
                0, 0, x, y, 1, false, MouseEvent.BUTTON1));
        canvas.dispatchEvent(new MouseEvent(canvas, MouseEvent.MOUSE_CLICKED,
                0, 0, x, y, 1, false, MouseEvent.BUTTON1));
    }

    private static BufferedImage drag(JPanel canvas, int fromX, int fromY, int toX, int toY) {
        canvas.dispatchEvent(new MouseEvent(canvas, MouseEvent.MOUSE_PRESSED,
                0, MouseEvent.BUTTON1_DOWN_MASK, fromX, fromY, 1, false, MouseEvent.BUTTON1));
        canvas.dispatchEvent(new MouseEvent(canvas, MouseEvent.MOUSE_DRAGGED,
                0, MouseEvent.BUTTON1_DOWN_MASK, toX, toY, 0, false, MouseEvent.NOBUTTON));
        BufferedImage preview = render(canvas);
        canvas.dispatchEvent(new MouseEvent(canvas, MouseEvent.MOUSE_RELEASED,
                0, 0, toX, toY, 1, false, MouseEvent.BUTTON1));
        canvas.dispatchEvent(new MouseEvent(canvas, MouseEvent.MOUSE_CLICKED,
                0, 0, toX, toY, 1, false, MouseEvent.BUTTON1));
        return preview;
    }

    private static BufferedImage render(JPanel canvas) {
        canvas.setSize(canvas.getPreferredSize());
        BufferedImage image = new BufferedImage(canvas.getWidth(), canvas.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        canvas.paint(graphics);
        graphics.dispose();
        return image;
    }
}
