package dbms;

import dbms.parser.JSqlParserAdapter;
import dbms.parser.ast.LiteralAst;
import dbms.parser.ast.JoinType;
import dbms.planner.SimplePlanner;
import dbms.planner.plan.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.util.List;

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

    private static JPanel canvas(PlanTreePanel panel) {
        JSplitPane split = (JSplitPane) panel.getComponent(0);
        return (JPanel) ((JScrollPane) split.getTopComponent()).getViewport().getView();
    }

    private static JTextArea properties(PlanTreePanel panel) {
        JSplitPane split = (JSplitPane) panel.getComponent(0);
        return (JTextArea) ((JScrollPane) split.getBottomComponent()).getViewport().getView();
    }

    private static void click(JPanel canvas, int x, int y) {
        canvas.dispatchEvent(new MouseEvent(canvas, MouseEvent.MOUSE_CLICKED,
                0, 0, x, y, 1, false));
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
