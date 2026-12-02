package dbms;

import dbms.planner.plan.*;
import dbms.parser.ast.JoinType;
import dbms.planner.PlanEditor;
import dbms.data.Database;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Ellipse2D;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.Locale;

/** Plan inspection and validated edits of the executable plan behind each vertex. */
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
    private final PlanEditor editor = new PlanEditor();
    private final JPopupMenu implementationPopup = new JPopupMenu();
    private final JButton reset = new JButton("Reset plan");
    private final JButton run = new JButton("Run edited plan");
    private final JLabel estimate = new JLabel(" ");
    private final JTextArea explanation = new JTextArea(3, 20);
    private Database database;
    private Consumer<Plan> onRun;
    private Plan original;
    private Plan current;
    private Vertex dragged;
    private Vertex dropTarget;
    private Point pressedAt;
    private Point dragPoint;
    private boolean draggedDuringGesture;
    private PlanEditor.Choice dropPreview;

    PlanTreePanel() {
        super(new BorderLayout());
        setBorder(BorderFactory.createTitledBorder("Query plan"));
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
        JPanel controls = new JPanel();
        controls.setLayout(new BoxLayout(controls, BoxLayout.Y_AXIS));
        explanation.setEditable(false);
        explanation.setLineWrap(true);
        explanation.setWrapStyleWord(true);
        explanation.setOpaque(false);
        controls.add(explanation);
        controls.add(estimate);
        JPanel actions = new JPanel(new FlowLayout(FlowLayout.LEFT));
        actions.add(reset);
        actions.add(run);
        controls.add(actions);
        add(controls, BorderLayout.SOUTH);
        reset.addActionListener(e -> showPlan(original));
        run.addActionListener(e -> {
            try {
                editor.validate(current, database);
                Plan resetTo = original;
                onRun.accept(current);
                original = resetTo;
            } catch (RuntimeException exception) { explanation.setText(exception.getMessage()); }
        });
        canvas.setComponentPopupMenu(implementationPopup);
        canvas.setAutoscrolls(true);
        MouseAdapter gestures = new MouseAdapter() {
            @Override public void mousePressed(MouseEvent event) {
                implementationPopup.setVisible(false);
                draggedDuringGesture = false;
                Vertex vertex = vertexAt(event.getPoint());
                if (vertex != null) select(vertex);
                if (SwingUtilities.isLeftMouseButton(event) && database != null && PlanEditor.editable(current)) {
                    dragged = vertex;
                    pressedAt = event.getPoint();
                }
                if (SwingUtilities.isRightMouseButton(event)) {
                    if (vertex != null) populateImplementations();
                    else implementationPopup.removeAll();
                }
            }

            @Override public void mouseDragged(MouseEvent event) {
                if (dragged == null || (!draggedDuringGesture && pressedAt.distance(event.getPoint()) < 5)) return;
                draggedDuringGesture = true;
                implementationPopup.setVisible(false);
                dragPoint = event.getPoint();
                dropTarget = vertexAt(dragPoint);
                dropPreview = previewDrop(dropTarget);
                canvas.setCursor(Cursor.getPredefinedCursor(dropPreview.available() ? Cursor.MOVE_CURSOR : Cursor.DEFAULT_CURSOR));
                explanation.setText(dropPreview.available() ? "Release to " + dropPreview.label().toLowerCase(Locale.ROOT)
                        : dropPreview.reason());
                canvas.scrollRectToVisible(new Rectangle(dragPoint.x - 20, dragPoint.y - 20, 40, 40));
                canvas.repaint();
            }

            @Override public void mouseReleased(MouseEvent event) {
                if (dragged != null && draggedDuringGesture) {
                    Vertex target = vertexAt(event.getPoint());
                    try {
                        showPlan(editor.drop(current, dragged.plan, target == null ? null : target.plan, database));
                    } catch (RuntimeException exception) { explanation.setText("Drop rejected: " + exception.getMessage()); }
                }
                clearDrag();
            }

            @Override public void mouseClicked(MouseEvent event) {
                if (!SwingUtilities.isLeftMouseButton(event) || draggedDuringGesture) return;
                Vertex vertex = vertexAt(event.getPoint());
                if (vertex == null) return;
                select(vertex);
                populateImplementations();
                if (implementationPopup.getComponentCount() > 0 && canvas.isShowing()) {
                    implementationPopup.show(canvas, event.getX(), event.getY());
                }
            }
        };
        canvas.addMouseListener(gestures);
        canvas.addMouseMotionListener(gestures);
        setPlan(null);
    }

    void setPlan(Plan plan) {
        if (plan instanceof ExplainPlan explain) plan = explain.input();
        original = plan;
        showPlan(plan);
    }

    void configure(Database database, Consumer<Plan> onRun) {
        this.database = database;
        this.onRun = onRun;
        updateControls();
    }

    private void showPlan(Plan plan) {
        implementationPopup.setVisible(false);
        implementationPopup.removeAll();
        clearDrag();
        current = plan;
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
                int width = isScan(vertex.plan) ? RELATION_DIAMETER : NODE_WIDTH;
                int height = isScan(vertex.plan) ? RELATION_DIAMETER : NODE_HEIGHT;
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
        updateControls();
    }

    private void updateControls() {
        boolean enabled = database != null && PlanEditor.editable(current);
        run.setEnabled(enabled && onRun != null);
        reset.setEnabled(enabled);
        estimate.setText(" ");
        explanation.setText(enabled ? "Click a node to choose its implementation. Drag onto a neighboring operation to swap, or drag a filter onto its join input."
                : "Select a SELECT query to edit its plan.");
        if (!enabled) return;
        try {
            estimate.setText(String.format(Locale.ROOT, "Estimated work: %.2f equivalent row reads", editor.estimate(current, database)));
        } catch (RuntimeException exception) {
            run.setEnabled(false);
            explanation.setText(exception.getMessage());
        }
    }

    private Vertex vertexAt(Point point) {
        return vertices.stream().filter(v -> v.shape().contains(point)).findFirst().orElse(null);
    }

    private void select(Vertex vertex) {
        selected = vertex;
        properties.setText(describe(vertex.plan));
        properties.setCaretPosition(0);
        canvas.repaint();
        updateControls();
    }

    private void populateImplementations() {
        implementationPopup.removeAll();
        if (database == null || selected == null || !PlanEditor.editable(current)) return;
        Plan root = current;
        Plan node = selected.plan;
        try {
            ButtonGroup group = new ButtonGroup();
            for (PlanEditor.Choice choice : editor.implementations(root, node, database)) {
                JRadioButtonMenuItem item = new JRadioButtonMenuItem(choice.label(), choice.label().endsWith("(current)"));
                item.setEnabled(choice.available());
                String detail = choice.available()
                        ? String.format(Locale.ROOT, "Estimated work after edit: %.2f equivalent row reads", choice.cost()) : choice.reason();
                item.setToolTipText(detail);
                if (!choice.available()) properties.append("\n\n" + choice.label() + ": " + choice.reason());
                item.addChangeListener(e -> { if (item.isArmed()) explanation.setText(detail); });
                item.addActionListener(e -> {
                    if (current != root) return;
                    try { showPlan(editor.apply(root, node, choice.label(), database)); }
                    catch (RuntimeException exception) { explanation.setText(exception.getMessage()); }
                });
                group.add(item);
                implementationPopup.add(item);
            }
        } catch (RuntimeException exception) { explanation.setText(exception.getMessage()); }
    }

    private PlanEditor.Choice previewDrop(Vertex target) {
        try { return editor.dropChoice(current, dragged.plan, target == null ? null : target.plan, database); }
        catch (RuntimeException exception) { return new PlanEditor.Choice("Swap operations", null, Double.NaN, exception.getMessage()); }
    }

    private void clearDrag() {
        dragged = null;
        dropTarget = null;
        dropPreview = null;
        pressedAt = null;
        dragPoint = null;
        canvas.setCursor(Cursor.getDefaultCursor());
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
        if (plan instanceof IndexScanPlan scan) return scan.tableName();

        if (plan instanceof ScanPlan scan) {
            return scan.alias().equalsIgnoreCase(scan.tableName())
                    ? scan.tableName() : scan.tableName() + " " + scan.alias();
        }

        if (plan instanceof JoinPlan join) {
            String method = switch (join.method()) {
                case HASH -> "Hash join";
                case NESTED_LOOP -> "Nested loop";
                case INDEX_NESTED_LOOP -> "Index nested loop";
                case MERGE -> "Merge join";
         };

         return join.type() == JoinType.INNER
                 ? method
                 : method + " (" + join.type() + ")";
        }

        return plan.getClass().getSimpleName().replaceFirst("Plan$", "");
    }

    private static boolean isScan(Plan plan) { return plan instanceof ScanPlan || plan instanceof IndexScanPlan; }

    private static String describe(Plan plan) {
        String detail;
        if (plan instanceof ScanPlan p) detail = "Table: " + p.tableName()
            + (p.alias().equalsIgnoreCase(p.tableName()) ? "" : "\nAlias: " + p.alias());
        else if (plan instanceof JoinPlan p) detail = "Type: " + p.type()
                + "\nCondition: " + p.condition()
                + "\nImplementation: " + p.method()
                + "\nFirst input: " + (p.readLeftFirst() ? "left" : "right");
        else if (plan instanceof IndexScanPlan p) detail = "Table: " + p.tableName()
                + "\nIndex column: " + p.column()
                + "\nLower bound: " + p.low() + " (inclusive: " + p.lowInclusive() + ")"
                + "\nUpper bound: " + p.high() + " (inclusive: " + p.highInclusive() + ")";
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
            if (isScan(plan)) {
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
                if (dragged != null && dragPoint != null) {
                    if (dropTarget != null && dropTarget != dragged) {
                        g.setColor(dropPreview.available() ? new Color(35, 145, 75) : new Color(200, 55, 55));
                        g.setStroke(new BasicStroke(3));
                        g.draw(dropTarget.shape());
                    }
                    g.setColor(new Color(180, 215, 255, 210));
                    g.fillRoundRect(dragPoint.x + 12, dragPoint.y + 12, NODE_WIDTH, NODE_HEIGHT, 12, 12);
                    g.setColor(Color.DARK_GRAY);
                    g.drawString(label(dragged.plan), dragPoint.x + 20, dragPoint.y + 38);
                }
            } finally {
                g.dispose();
            }
        }
    }
}
