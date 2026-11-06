package dbms;

import dbms.planner.plan.Plan;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The window's history: a vertical stack of statements and results inside one scroll pane.
 * A join EXPLAIN uses the same monospace grid, and each plan row opens or closes its steps.
 */
final class HistoryView extends JPanel implements Scrollable {
    private static final Color ERROR_BACKGROUND = new Color(255, 214, 214);
    private static final Color SELECTED = new Color(210, 230, 255);
    private static final Color DOTS = new Color(120, 120, 120);
    private final Font plain = new Font(Font.MONOSPACED, Font.PLAIN, 13);
    private final Font bold = new Font(Font.MONOSPACED, Font.BOLD, 13);
    private Consumer<Plan> onSelect = plan -> {};
    private JTextArea selected;

    HistoryView() {
        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        setBackground(Color.WHITE);
        setOpaque(true);
    }

    /** The tree follows the statement the user clicks. A new statement selects itself. */
    void onSelect(Consumer<Plan> listener) {
        onSelect = listener;
    }

    void showStartup(String line) {
        if (line == null) return;
        addFitted(text(line, plain, null));
        add(blank());
    }

    void clear() {
        selected = null;
        removeAll();
        revalidate();
        repaint();
    }

    /** A dotted line before this click, when the history already has something. Returns where to scroll. */
    int beginBlock() {
        int start = getComponentCount();
        if (start == 0) return 0;
        if (!endsWithBlank()) add(blank());
        JLabel dots = new JLabel("· ".repeat(28));
        dots.setFont(plain);
        dots.setForeground(DOTS);
        addFitted(dots);
        add(blank());
        revalidate();
        return start;
    }

    void gap() {
        add(blank());
    }

    void addQuery(String statement, String grid, Plan plan) {
        JTextArea statementText = text(statement + ";", bold, null);
        JTextArea result = text(grid, plain, null);
        addFitted(cell(statementText, result));
        watch(statementText, statementText, plan);
        watch(result, statementText, plan);
        select(statementText, plan);
    }

    void addError(String statement, String message) {
        JTextArea statementText = text(statement + ";", bold, null);
        JTextArea error = text("Error: " + message, plain, ERROR_BACKGROUND);
        addFitted(cell(statementText, error));
        watch(statementText, statementText, null);
        watch(error, statementText, null);
        select(statementText, null);
    }

    void addFailure(String message) {
        addFitted(text(message, plain, ERROR_BACKGROUND));
    }

    void addExplain(String statement, List<String> lines, Plan plan) {
        List<Option> options = options(lines);
        boolean[] open = new boolean[options.size()];
        for (int i = 0; i < options.size(); i++) open[i] = options.get(i).chosen();
        JTextArea statementText = text(statement + ";", bold, null);
        JTextArea grid = text(render(options, open), plain, null);
        grid.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        grid.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent event) {
                int hit = optionAt(grid, event.getPoint(), options);
                if (hit >= 0) {
                    open[hit] = !open[hit];
                    grid.setText(render(options, open));
                    fit(grid);
                    if (grid.getParent() instanceof JComponent cell) {
                        Dimension preferred = cell.getPreferredSize();
                        cell.setMaximumSize(new Dimension(Integer.MAX_VALUE, preferred.height));
                    }
                    revalidate();
                    repaint();
                }
                select(statementText, plan);
            }
        });
        addFitted(cell(statementText, grid));
        watch(statementText, statementText, plan);
        select(statementText, plan);
    }

    void addNote(String note) {
        addFitted(text(note, plain, null));
        revalidate();
        SwingUtilities.invokeLater(() -> scrollRectToVisible(new Rectangle(0, Math.max(0, getHeight() - 1), 1, 1)));
    }

    void reveal(int index) {
        revalidate();
        SwingUtilities.invokeLater(() -> {
            if (index < 0 || index >= getComponentCount()) return;
            scrollRectToVisible(getComponent(index).getBounds());
        });
    }

    /** Join plans listed cheapest first. Empty when this result is an ordinary grid. */
    static List<Option> options(List<String> lines) {
        if (lines.isEmpty() || !lines.get(0).equals("plan | est. cost (equiv. row reads)")) return List.of();
        List<Option> options = new ArrayList<>();
        Option current = null;
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            int bar = line.lastIndexOf(" | ");
            if (bar > 0 && isPlan(line)) {
                String title = line.substring(0, bar);
                current = new Option(title, line.substring(bar + 3), title.contains("(chosen)"));
                options.add(current);
            } else if (current != null) {
                current.steps().add(line);
            }
        }
        return options;
    }

    private static boolean isPlan(String line) {
        return line.startsWith("Nested loop join, ") || line.startsWith("Index nested loop join, ")
                || line.startsWith("Hash join, ") || line.startsWith("Merge join, ");
    }

    private static int optionAt(JTextArea grid, Point point, List<Option> options) {
        try {
            int offset = grid.viewToModel2D(point);
            int lineNumber = grid.getLineOfOffset(offset);
            int start = grid.getLineStartOffset(lineNumber);
            int end = grid.getLineEndOffset(lineNumber);
            String line = grid.getText(start, end - start);
            for (int i = 0; i < options.size(); i++) {
                if (line.contains(options.get(i).title())) return i;
            }
        } catch (Exception ignored) {
            return -1;
        }
        return -1;
    }

    private static String render(List<Option> options, boolean[] open) {
        List<List<String>> rows = new ArrayList<>();
        rows.add(List.of("plan", "est. cost (equiv. row reads)"));
        for (int i = 0; i < options.size(); i++) {
            Option option = options.get(i);
            rows.add(List.of((open[i] ? "▾ " : "▸ ") + option.title(), option.cost()));
            if (!open[i]) continue;
            for (String step : option.steps()) rows.add(List.of("  " + step, ""));
        }
        return grid(rows);
    }

    private static String grid(List<List<String>> rows) {
        int columns = rows.get(0).size();
        int[] widths = new int[columns];
        for (List<String> row : rows) {
            for (int column = 0; column < columns; column++) {
                widths[column] = Math.max(widths[column], row.get(column).length());
            }
        }
        StringBuilder text = new StringBuilder();
        String rule = rule(widths);
        text.append(rule);
        for (int i = 0; i < rows.size(); i++) {
            text.append('\n').append(row(rows.get(i), widths));
            if (i == 0) text.append('\n').append(rule);
        }
        text.append('\n').append(rule);
        return text.toString();
    }

    private static String rule(int[] widths) {
        StringBuilder rule = new StringBuilder("+");
        for (int width : widths) rule.append("-").append("-".repeat(width + 1)).append("+");
        return rule.toString();
    }

    private static String row(List<String> values, int[] widths) {
        StringBuilder row = new StringBuilder("| ");
        for (int i = 0; i < values.size(); i++) {
            if (i > 0) row.append(" | ");
            row.append(String.format("%-" + widths[i] + "s", values.get(i)));
        }
        return row.append(" |").toString();
    }

    private void watch(JComponent target, JTextArea statement, Plan plan) {
        target.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent event) { select(statement, plan); }
        });
    }

    private void select(JTextArea statement, Plan plan) {
        if (selected != null && selected != statement) {
            selected.setOpaque(false);
            selected.setBackground(null);
        }
        selected = statement;
        statement.setOpaque(true);
        statement.setBackground(SELECTED);
        onSelect.accept(plan);
        repaint();
    }

    private JPanel cell(JComponent statement, JComponent result) {
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setOpaque(false);
        panel.setAlignmentX(Component.LEFT_ALIGNMENT);
        statement.setAlignmentX(Component.LEFT_ALIGNMENT);
        result.setAlignmentX(Component.LEFT_ALIGNMENT);
        panel.add(statement);
        panel.add(result);
        Dimension preferred = panel.getPreferredSize();
        panel.setMaximumSize(new Dimension(Integer.MAX_VALUE, preferred.height));
        return panel;
    }

    private JTextArea text(String content, Font font, Color background) {
        JTextArea area = new JTextArea(content);
        area.setFont(font);
        area.setEditable(false);
        area.setFocusable(false);
        area.setLineWrap(false);
        area.setMargin(new Insets(0, 0, 0, 0));
        area.setBorder(null);
        if (background == null) {
            area.setOpaque(false);
        } else {
            area.setOpaque(true);
            area.setBackground(background);
        }
        fit(area);
        return area;
    }

    private void fit(JTextArea area) {
        FontMetrics metrics = area.getFontMetrics(area.getFont());
        int width = 1;
        String content = area.getText();
        int lines = content.isEmpty() ? 1 : content.split("\n", -1).length;
        for (String line : content.split("\n", -1)) width = Math.max(width, metrics.stringWidth(line));
        Dimension size = new Dimension(width + 2, metrics.getHeight() * lines);
        area.setPreferredSize(size);
        area.setMaximumSize(new Dimension(Integer.MAX_VALUE, size.height));
    }

    private void addFitted(JComponent component) {
        component.setAlignmentX(Component.LEFT_ALIGNMENT);
        Dimension preferred = component.getPreferredSize();
        component.setMaximumSize(new Dimension(Integer.MAX_VALUE, preferred.height));
        add(component);
    }

    private Component blank() {
        JComponent filler = (JComponent) Box.createVerticalStrut(line());
        filler.putClientProperty("blank", true);
        filler.setAlignmentX(Component.LEFT_ALIGNMENT);
        return filler;
    }

    private boolean endsWithBlank() {
        if (getComponentCount() == 0) return false;
        Component last = getComponent(getComponentCount() - 1);
        return last instanceof JComponent component && Boolean.TRUE.equals(component.getClientProperty("blank"));
    }

    private int line() {
        return getFontMetrics(plain).getHeight();
    }

    @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }

    @Override public int getScrollableUnitIncrement(Rectangle visible, int orientation, int direction) { return line(); }

    @Override public int getScrollableBlockIncrement(Rectangle visible, int orientation, int direction) {
        if (!(getParent() instanceof JViewport view)) return line() * 8;
        return Math.max(line(), view.getExtentSize().height - line());
    }

    @Override public boolean getScrollableTracksViewportWidth() {
        return getParent() instanceof JViewport view && getPreferredSize().width <= view.getExtentSize().width;
    }

    @Override public boolean getScrollableTracksViewportHeight() { return false; }

    record Option(String title, String cost, boolean chosen, List<String> steps) {
        Option(String title, String cost, boolean chosen) { this(title, cost, chosen, new ArrayList<>()); }
    }
}
