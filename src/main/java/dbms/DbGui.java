package dbms;

import dbms.data.CsvTables;
import dbms.data.Database;
import dbms.data.NullValue;
import dbms.data.Row;
import dbms.data.Table;
import dbms.evaluator.Evaluator;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.parser.SqlParser;
import dbms.planner.Planner;
import dbms.planner.CostBasedPlanner;
import dbms.planner.plan.Plan;

import javax.swing.*;
import java.awt.*;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public final class DbGui extends JFrame {
    private final Database database;
    private final Path launchedCsv;
    private final Path recoveryLog;
    private final Map<String, Table> launched;
    private final SqlParser parser = new JSqlParserAdapter();
    private final Planner planner = new CostBasedPlanner();
    private final Evaluator evaluator = new SimpleEvaluator();

    private final JTextArea sqlArea = new JTextArea(4, 60);
    private final HistoryView history = new HistoryView();
    private final PlanTreePanel planTree = new PlanTreePanel();

    public DbGui(Path csvPath, int bufferPages, Path recoveryLog) throws IOException {
        super("Mini DB Demo");
        this.recoveryLog = recoveryLog;
        database = Main.openSession(recoveryLog, bufferPages);
        setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        addWindowListener(new WindowAdapter() {
            @Override public void windowClosing(WindowEvent event) {
                try {
                    database.close();
                    dispose();
                } catch (IOException e) {
                    JOptionPane.showMessageDialog(DbGui.this, e.getMessage(), "Unable to close storage",
                            JOptionPane.ERROR_MESSAGE);
                }
            }
        });
        setSize(1000, 700);
        setLocationRelativeTo(null);

        launchedCsv = csvPath;
        boolean loadedCsv = false;
        try {
            if (csvPath != null && !database.hasTable("data")) {
                loadCsv(csvPath);
                loadedCsv = true;
            }
            launched = database.capture();
        } catch (IOException | RuntimeException e) {
            try { database.close(); } catch (IOException cleanup) { e.addSuppressed(cleanup); }
            dispose();
            throw e;
        }
        buildUi();
        showStartup(loadedCsv);
    }

    /** The same line shown at launch. Empty when the window started with no CSV and no recovery log. */
    private void showStartup(boolean loadedCsv) {
        if (recoveryLog != null) {
            String message = "Recovered tables " + database.tableNames() + " from " + recoveryLog
                    + ". Page file " + Database.pageFile(recoveryLog) + ".";
            if (loadedCsv) message += " Loaded 'data' from " + launchedCsv + ".";
            history.showStartup(message);
            return;
        }
        history.showStartup(loadedCsv ? "Loaded 'data' from " + launchedCsv : null);
    }

    private void buildUi() {
        JButton nextButton = new JButton("Run next");
        JButton allButton = new JButton("Run all");
        JButton clearButton = new JButton("Clear");
        JButton uploadCsvButton = new JButton("Upload CSV");
        JButton exportCsvButton = new JButton("Export table to CSV");

        nextButton.addActionListener(e -> runNext());
        allButton.addActionListener(e -> runAll());
        clearButton.addActionListener(e -> clearSession());
        uploadCsvButton.addActionListener(e -> uploadCsv());
        exportCsvButton.addActionListener(e -> exportCsv());

        JScrollPane historyScroll = new JScrollPane(history);
        historyScroll.setBorder(BorderFactory.createTitledBorder("History"));

        sqlArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 14));
        JScrollPane sqlScroll = new JScrollPane(sqlArea);

        JPanel input = new JPanel(new BorderLayout(8, 8));
        input.setBorder(BorderFactory.createEmptyBorder(0, 12, 12, 12));
        input.add(new JLabel("Next statements:"), BorderLayout.NORTH);
        input.add(sqlScroll, BorderLayout.CENTER);

        JPanel buttonRow = new JPanel(new FlowLayout(FlowLayout.LEFT));
        buttonRow.add(nextButton);
        buttonRow.add(allButton);
        buttonRow.add(clearButton);
        buttonRow.add(uploadCsvButton);
        buttonRow.add(exportCsvButton);
        input.add(buttonRow, BorderLayout.SOUTH);

        Container content = getContentPane();
        content.setLayout(new BorderLayout(10, 10));
        history.onSelect(planTree::setPlan);
        planTree.configure(database, plan -> {
            Table result = evaluator.evaluate(plan, database);
            int block = history.beginBlock();
            history.addQuery("Run edited plan", formatGrid(result), plan);
            history.reveal(block);
        });
        historyScroll.setMinimumSize(new Dimension(0, 0));
        planTree.setMinimumSize(new Dimension(0, 0));
        JSplitPane results = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, historyScroll, planTree);
        results.setResizeWeight(0.5);
        results.setOneTouchExpandable(true);
        content.add(results, BorderLayout.CENTER);
        content.add(input, BorderLayout.SOUTH);
    }

    private void loadCsv(Path csvPath) throws IOException {
        new CsvTables().importTable(database, "data", csvPath, false);
    }

    private void runNext() {
        StatementBox.Cut cut = StatementBox.cutFirst(sqlArea.getText());
        if (cut.statement().isEmpty()) {
            history.addNote("Enter a SQL statement first.");
            return;
        }
        int block = history.beginBlock();
        execute(cut.statement());
        sqlArea.setText(cut.rest());
        history.reveal(block);
    }

    private void runAll() {
        String remaining = sqlArea.getText();
        if (StatementBox.cutFirst(remaining).statement().isEmpty()) {
            history.addNote("Enter a SQL statement first.");
            return;
        }
        int block = history.beginBlock();
        boolean first = true;
        while (true) {
            StatementBox.Cut cut = StatementBox.cutFirst(remaining);
            if (cut.statement().isEmpty()) {
                sqlArea.setText("");
                history.reveal(block);
                return;
            }
            if (!first) history.gap();
            first = false;
            if (!execute(cut.statement())) {
                sqlArea.setText(cut.rest());
                history.reveal(block);
                return;
            }
            remaining = cut.rest();
        }
    }

    /** Runs one statement. A failure is kept in the history and stops a batch. */
    private boolean execute(String statement) {
        try {
            Plan plan = planner.plan(parser.parse(statement), database);
            Table result = evaluator.evaluate(plan, database);
            List<String> lines = planLines(result);
            if (HistoryView.options(lines).isEmpty()) history.addQuery(statement, formatGrid(result), plan);
            else history.addExplain(statement, lines, plan);
            return true;
        } catch (RuntimeException e) {
            history.addError(statement, e.getMessage());
            return false;
        }
    }

    private static List<String> planLines(Table result) {
        if (result.schema().size() != 1 || !result.schema().get(0).name().equals("plan")) return List.of();
        return result.rows().stream().map(row -> String.valueOf(row.valueAt(0))).toList();
    }

    private void clearSession() {
        try { database.restore(launched); }
        catch (RuntimeException e) {
            history.addFailure("Unable to restore session: " + e.getMessage());
            return;
        }
        history.clear();
        planTree.setPlan(null);
        if (recoveryLog != null) {
            history.showStartup("Cleared the history. Committed tables, rows, and indexes stay in " + recoveryLog
                    + " and " + Database.pageFile(recoveryLog) + ".");
            return;
        }
        showStartup(launchedCsv != null);
    }

    private void uploadCsv() {
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Select CSV file");
        chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
        chooser.setAcceptAllFileFilterUsed(true);
        int result = chooser.showOpenDialog(this);
        if (result != JFileChooser.APPROVE_OPTION) {
            history.addNote("No CSV file selected.");
            return;
        }

        Path csvPath = chooser.getSelectedFile().toPath();
        String tableName = JOptionPane.showInputDialog(this,
                "Enter the table name to load the CSV into:",
                "data");
        if (tableName == null || tableName.trim().isEmpty()) {
            history.addNote("CSV upload cancelled: no table name supplied.");
            return;
        }

        boolean replace = false;
        if (database.hasTable(tableName)) {
            int replaceChoice = JOptionPane.showConfirmDialog(this,
                    "Table '" + tableName + "' already exists. Replace it?",
                    "Replace existing table",
                    JOptionPane.YES_NO_OPTION,
                    JOptionPane.WARNING_MESSAGE);
            replace = replaceChoice == JOptionPane.YES_OPTION;
            if (!replace) {
                history.addNote("CSV upload cancelled: existing table was kept.");
                return;
            }
        }

        try {
            new CsvTables().importTable(database, tableName, csvPath, replace);
            history.addNote("Loaded CSV from " + csvPath + " into table '" + tableName + "'.");
        } catch (IOException | RuntimeException ex) {
            history.addFailure("Error: " + ex.getMessage());
        }
    }

    private void exportCsv() {
        if (database.tableNames().isEmpty()) {
            history.addNote("No tables are available to export.");
            return;
        }

        JComboBox<String> tablePicker = new JComboBox<>(database.tableNames().toArray(String[]::new));
        if (JOptionPane.showConfirmDialog(this, tablePicker, "Choose table to export",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) return;

        String tableName = (String) tablePicker.getSelectedItem();
        if (tableName == null) return;
        JFileChooser chooser = new JFileChooser();
        chooser.setDialogTitle("Save table as CSV");
        chooser.setSelectedFile(Path.of(tableName + ".csv").toFile());
        if (chooser.showSaveDialog(this) != JFileChooser.APPROVE_OPTION) return;

        Path csvPath = chooser.getSelectedFile().toPath();
        if (Files.exists(csvPath)
                && JOptionPane.showConfirmDialog(this, "Replace existing file?", "Confirm replacement",
                JOptionPane.YES_NO_OPTION) != JOptionPane.YES_OPTION) return;
        try {
            new CsvTables().exportTable(database, tableName, csvPath);
            history.addNote("Exported table '" + tableName + "' to " + csvPath + ".");
        } catch (IOException | RuntimeException exception) {
            history.addFailure("Error exporting CSV: " + exception.getMessage());
        }
    }

    private static String formatGrid(Table table) {
        List<List<String>> data = new ArrayList<>();
        data.add(table.schema().stream().map(column -> column.name()).toList());
        for (Row row : table.rows()) {
            data.add(row.values().stream().map(DbGui::formatCell).toList());
        }

        int columnCount = table.schema().size();
        int[] widths = new int[columnCount];
        for (int col = 0; col < columnCount; col++) {
            int maxWidth = table.schema().get(col).name().length();
            for (List<String> row : data) {
                maxWidth = Math.max(maxWidth, row.get(col).length());
            }
            widths[col] = maxWidth;
        }

        List<String> lines = new ArrayList<>();
        String separator = buildSeparator(widths);
        lines.add(separator);
        lines.add(formatRow(data.get(0), widths));
        lines.add(separator);
        for (int i = 1; i < data.size(); i++) {
            lines.add(formatRow(data.get(i), widths));
        }
        lines.add(separator);
        return String.join(System.lineSeparator(), lines);
    }

    private static String buildSeparator(int[] widths) {
        StringBuilder sb = new StringBuilder();
        sb.append("+");
        for (int width : widths) {
            sb.append("-").append("-".repeat(Math.max(0, width + 1))).append("+");
        }
        return sb.toString();
    }

    private static String formatRow(List<String> values, int[] widths) {
        List<String> padded = new ArrayList<>();
        for (int i = 0; i < values.size(); i++) {
            padded.add(String.format("%-" + widths[i] + "s", values.get(i)));
        }
        return "| " + String.join(" | ", padded) + " |";
    }

    private static String formatCell(Object value) {
        if (NullValue.isNull(value)) return "NULL";
        return String.valueOf(value);
    }
}
