package dbms;

import dbms.planner.plan.Plan;
import dbms.planner.plan.ScanPlan;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HistorySelectionTest {
    @Test void latestStatementStaysShownUntilAnOlderOneIsClicked() {
        HistoryView history = new HistoryView();
        List<Plan> shown = new ArrayList<>();
        history.onSelect(shown::add);
        Plan first = new ScanPlan("people");
        Plan second = new ScanPlan("orders");

        history.addQuery("SELECT 1", "+", first);
        history.addQuery("SELECT 2", "+", second);

        assertEquals(List.of(first, second), shown);
        assertTrue(statement(history, "SELECT 2;").isOpaque());
        assertFalse(statement(history, "SELECT 1;").isOpaque());

        JTextArea older = statement(history, "SELECT 1;");
        older.dispatchEvent(new MouseEvent(older, MouseEvent.MOUSE_CLICKED, 0, 0, 1, 1, 1, false));

        assertEquals(first, shown.get(shown.size() - 1));
        assertTrue(statement(history, "SELECT 1;").isOpaque());
        assertFalse(statement(history, "SELECT 2;").isOpaque());

        history.addError("SELECT missing", "no such table");
        assertNull(shown.get(shown.size() - 1));
        assertTrue(statement(history, "SELECT missing;").isOpaque());
        assertFalse(statement(history, "SELECT 1;").isOpaque());
    }

    private static JTextArea statement(HistoryView history, String text) {
        for (Component component : history.getComponents()) {
            if (component instanceof JPanel cell && cell.getComponentCount() > 0
                    && cell.getComponent(0) instanceof JTextArea area && area.getText().equals(text)) {
                return area;
            }
        }
        throw new AssertionError(text);
    }
}
