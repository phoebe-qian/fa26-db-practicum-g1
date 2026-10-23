package dbms;

import dbms.planner.plan.*;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Ellipse2D;
import java.util.ArrayList;
import java.util.List;

/** A replaceable logical plan view; each vertex retains its actual Plan for future editing. */
final class PlanTreePanel extends JPanel {
    private static final int NODE_WIDTH = 140;
    private static final int NODE_HEIGHT = 42;
    private static final int RELATION_DIAMETER = 80;
    private static final int LEVEL_HEIGHT = 90;
    private static final int SLOT_WIDTH = 170;
    private final Canvas canvas = new Canvas();
    private final JTextArea properties = new JTextArea(6, 20);
    private final List<Vertex> vertices = new ArrayList<>();
    private Vertex selected;

    PlanTreePanel() {
        super(new BorderLayout());
        setBorder(BorderFactory.createTitledBorder("Logical query plan"));
        properties.setEditable(false);
        properties.setLineWrap(true);
        properties.setWrapStyleWord(true);
        properties.setBorder(BorderFactory.createTitledBorder("Operator properties"));
        JScrollPane canvasScroll = new JScrollPane(canvas);
        JScrollPane propertyScroll = new JScrollPane(properties);
        canvasScroll.setMinimumSize(new Dimension(0, 0));
        propertyScroll.setMinimumSize(new Dimension(0, 0));
        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, canvasScroll, propertyScroll);
        split.setResizeWeight(0.75);
        split.setOneTouchExpandable(true);
        add(split, BorderLayout.CENTER);
        canvas.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent event) {
                for (Vertex vertex : vertices) {
                    if (vertex.shape().contains(event.getPoint())) {
                        selected = vertex;
                        properties.setText(describe(vertex.plan));
                        properties.setCaretPosition(0);
                        canvas.repaint();
                        return;
                    }
                }
            }
        });
        setPlan(null);
    }

    void setPlan(Plan plan) {
        vertices.clear();
        selected = null;
        properties.setText("Click an operator to inspect its properties.");
        // EXPLAIN is a command wrapper, not a relational operator.
        if (plan instanceof ExplainPlan explain) plan = explain.input();
        if (plan != null) {
            vertices.add(new Vertex(plan, 0));
            // Iterative traversal and layout avoid a fixed depth limit or recursive stack growth.
            for (int i = 0; i < vertices.size(); i++) {
                Vertex vertex = vertices.get(i);
                for (Plan child : children(vertex.plan)) {
                    Vertex input = new Vertex(child, vertex.depth + 1);
                    vertex.inputs.add(input);
                    vertices.add(input);
                }
            }
            for (int i = vertices.size() - 1; i >= 0; i--) {
                Vertex vertex = vertices.get(i);
                vertex.width = Math.max(SLOT_WIDTH,
                        vertex.inputs.stream().mapToInt(input -> input.width).sum());
            }
            vertices.get(0).left = 20;
            for (Vertex vertex : vertices) {
                int width = vertex.plan instanceof ScanPlan ? RELATION_DIAMETER : NODE_WIDTH;
                int height = vertex.plan instanceof ScanPlan ? RELATION_DIAMETER : NODE_HEIGHT;
                vertex.bounds.setBounds(vertex.left + (vertex.width - width) / 2,
                        20 + vertex.depth * LEVEL_HEIGHT, width, height);
                int left = vertex.left;
                for (Vertex input : vertex.inputs) {
                    input.left = left;
                    left += input.width;
                }
            }
        }
        int width = vertices.isEmpty() ? 360 : vertices.get(0).width + 40;
        int height = vertices.stream().mapToInt(vertex -> vertex.bounds.y + vertex.bounds.height + 20)
                .max().orElse(180);
        canvas.setPreferredSize(new Dimension(width, height));
        canvas.revalidate();
        canvas.repaint();
    }

    private static List<Plan> children(Plan plan) {
        if (plan instanceof JoinPlan p) return List.of(p.left(), p.right());
        if (plan instanceof FilterPlan p) return List.of(p.input());
        if (plan instanceof ProjectPlan p) return List.of(p.input());
        if (plan instanceof DistinctPlan p) return List.of(p.input());
        if (plan instanceof SortPlan p) return List.of(p.input());
        if (plan instanceof LimitPlan p) return List.of(p.input());
        if (plan instanceof GroupByPlan p) return List.of(p.input());
        if (plan instanceof ExplainPlan p) return List.of(p.input());
        return List.of();
    }

    static String label(Plan plan) {
        if (plan instanceof ScanPlan scan) return scan.tableName();
        if (plan instanceof JoinPlan join && join.method() == JoinMethod.MERGE) return "Merge join";
        return plan.getClass().getSimpleName().replaceFirst("Plan$", "");
    }

    private static String describe(Plan plan) {
        String detail;
        if (plan instanceof ScanPlan p) detail = "Table: " + p.tableName();
        else if (plan instanceof JoinPlan p) {
            detail = "Condition: " + p.condition();
            String name = p.method() == JoinMethod.MERGE ? "Merge join" : "Join";
            return name + "\n" + detail;
        }
        else if (plan instanceof FilterPlan p) detail = "Predicate: " + p.predicate();
        else if (plan instanceof ProjectPlan p) detail = "Expressions: " + p.expressions();
        else if (plan instanceof SortPlan p) detail = "Order by: " + p.orderBy();
        else if (plan instanceof LimitPlan p) detail = "Count: " + p.count();
        else if (plan instanceof GroupByPlan p) detail = "Group by: " + p.groupBy() + "\nAggregates: " + p.aggregates();
        else if (plan instanceof DistinctPlan) detail = "Remove duplicate rows";
        else detail = plan.toString();
        return plan.getClass().getSimpleName().replaceFirst("Plan$", "") + "\n" + detail;
    }

    private static final class Vertex {
        final Plan plan;
        final int depth;
        final List<Vertex> inputs = new ArrayList<>();
        final Rectangle bounds = new Rectangle();
        int width;
        int left;

        Vertex(Plan plan, int depth) {
            this.plan = plan;
            this.depth = depth;
        }

        Shape shape() {
            if (plan instanceof ScanPlan) {
                return new Ellipse2D.Double(bounds.x, bounds.y, bounds.width, bounds.height);
            }
            return new java.awt.geom.RoundRectangle2D.Double(
                    bounds.x, bounds.y, bounds.width, bounds.height, 12, 12);
        }
    }

    private final class Canvas extends JPanel {
        Canvas() {
            setBackground(Color.WHITE);
        }

        @Override protected void paintComponent(Graphics graphics) {
            super.paintComponent(graphics);
            Graphics2D g = (Graphics2D) graphics.create();
            try {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                if (vertices.isEmpty()) {
                    g.setColor(Color.DARK_GRAY);
                    g.drawString("Run SQL to display its logical plan.", 20, 35);
                }
                g.setColor(Color.GRAY);
                for (Vertex parent : vertices) {
                    for (Vertex child : parent.inputs) {
                        int x = parent.bounds.x + parent.bounds.width / 2;
                        int y = parent.bounds.y + NODE_HEIGHT;
                        int childX = child.bounds.x + child.bounds.width / 2;
                        int middleY = y + (LEVEL_HEIGHT - NODE_HEIGHT) / 2;
                        g.drawLine(childX, child.bounds.y, childX, middleY);
                        g.drawLine(childX, middleY, x, middleY);
                        g.drawLine(x, middleY, x, y);
                        g.fillPolygon(new int[]{x, x - 5, x + 5}, new int[]{y, y + 8, y + 8}, 3);
                    }
                }
                for (Vertex vertex : vertices) {
                    Rectangle box = vertex.bounds;
                    g.setColor(vertex == selected ? new Color(180, 215, 255) : new Color(235, 242, 250));
                    g.fill(vertex.shape());
                    g.setColor(Color.DARK_GRAY);
                    g.draw(vertex.shape());
                    String text = label(vertex.plan);
                    FontMetrics metrics = g.getFontMetrics();
                    if (metrics.stringWidth(text) > box.width - 12) {
                        while (metrics.stringWidth(text + "…") > box.width - 12) {
                            text = text.substring(0, text.length() - 1);
                        }
                        text += "…";
                    }
                    g.drawString(text, box.x + (box.width - metrics.stringWidth(text)) / 2,
                            box.y + (box.height + metrics.getAscent() - metrics.getDescent()) / 2);
                }
            } finally {
                g.dispose();
            }
        }
    }
}
