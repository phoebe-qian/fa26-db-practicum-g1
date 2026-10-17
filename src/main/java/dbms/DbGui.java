package dbms;

import dbms.data.CsvLoader;
import dbms.data.Database;
import dbms.data.Table;
import dbms.evaluator.Evaluator;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.parser.SqlParser;
import dbms.planner.Planner;
import dbms.planner.SimplePlanner;

import javax.swing.*;
import javax.swing.table.DefaultTableModel;
import java.awt.*;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

public final class DbGui extends JFrame {
    private final Database database = new Database();
    private final SqlParser parser = new JSqlParserAdapter();
    private final Planner planner = new SimplePlanner();
    private final Evaluator evaluator = new SimpleEvaluator();

    private final JTextArea sqlArea = new JTextArea(12, 60);
    private final JTable outputTable = new JTable();
    private final JTextArea statusArea = new JTextArea(8, 60);

    public DbGui() throws IOException {
        super("Mini DB Demo");
        setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
        setSize(1000, 700);
        setLocationRelativeTo(null);

        loadSampleCsv();
        buildUi();
        setStatus("Loaded sample database from data/sample-5-ppl.csv");
    }

    private void buildUi() {
        JButton runButton = new JButton("Run SQL");
        JButton resetButton = new JButton("Clear");
        JButton uploadCsvButton = new JButton("Upload CSV");

        runButton.addActionListener(e -> runSql());
        resetButton.addActionListener(e -> {
            sqlArea.setText("");
            statusArea.setText("");
            outputTable.setModel(new DefaultTableModel());
        });
        uploadCsvButton.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser();
            chooser.setDialogTitle("Select CSV file");
            chooser.setFileSelectionMode(JFileChooser.FILES_ONLY);
            chooser.setAcceptAllFileFilterUsed(true);
            int result = chooser.showOpenDialog(this);
            if (result != JFileChooser.APPROVE_OPTION) {
                setStatus("No CSV file selected.");
                return;
            }

            Path csvPath = chooser.getSelectedFile().toPath();
            String tableName = JOptionPane.showInputDialog(this,
                    "Enter the table name to load the CSV into:",
                    "data");
            if (tableName == null || tableName.trim().isEmpty()) {
                setStatus("CSV upload cancelled: no table name supplied.");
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
                    setStatus("CSV upload cancelled: existing table was kept.");
                    return;
                }
            }

            try {
                Table loaded = new CsvLoader().load(csvPath);
                if (replace) {
                    database.replaceTable(tableName, loaded);
                } else {
                    database.addTable(tableName, loaded);
                }
                setStatus("Loaded CSV from " + csvPath + " into table '" + tableName + "'.");
            } catch (IOException ex) {
                setStatus("Error: " + ex.getMessage());
            }
        });

        JPanel top = new JPanel(new BorderLayout(8, 8));
        top.setBorder(BorderFactory.createEmptyBorder(12, 12, 12, 12));

        sqlArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 14));
        sqlArea.setText(String.join(System.lineSeparator(),
                "SELECT * FROM data;",
                "SELECT * FROM data WHERE age > 21;",
                "EXPLAIN SELECT name FROM data WHERE age > 21;"));

        JScrollPane sqlScroll = new JScrollPane(sqlArea);
        top.add(new JLabel("SQL:"), BorderLayout.NORTH);
        top.add(sqlScroll, BorderLayout.CENTER);

        JPanel buttonRow = new JPanel(new FlowLayout(FlowLayout.LEFT));
        buttonRow.add(runButton);
        buttonRow.add(resetButton);
        buttonRow.add(uploadCsvButton);
        top.add(buttonRow, BorderLayout.SOUTH);

        JScrollPane tableScroll = new JScrollPane(outputTable);
        tableScroll.setBorder(BorderFactory.createTitledBorder("Result"));

        statusArea.setEditable(false);
        statusArea.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        JScrollPane statusScroll = new JScrollPane(statusArea);
        statusScroll.setBorder(BorderFactory.createTitledBorder("Status / errors"));

        JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, tableScroll, statusScroll);
        split.setResizeWeight(0.75);

        Container content = getContentPane();
        content.setLayout(new BorderLayout(10, 10));
        content.add(top, BorderLayout.NORTH);
        content.add(split, BorderLayout.CENTER);
    }

    private void loadSampleCsv() throws IOException {
        database.addTable("data", new CsvLoader().load(Path.of("data", "sample-5-ppl.csv")));
    }

    private void runSql() {
        String sql = sqlArea.getText().trim();
        if (sql.isEmpty()) {
            setStatus("Enter a SQL statement first.");
            return;
        }

        String[] statements = sql.split(";\\s*");
        for (String statement : statements) {
            String trimmed = statement.trim();
            if (trimmed.isEmpty()) continue;
            try {
                Table result = evaluator.evaluate(planner.plan(parser.parse(trimmed), database), database);
                renderTable(result);
                setStatus("Executed: " + trimmed);
            } catch (RuntimeException e) {
                setStatus("Error: " + e.getMessage());
                return;
            }
        }
    }

    private void renderTable(Table table) {
        DefaultTableModel model = new DefaultTableModel();
        List<String> columnNames = table.schema().stream().map(column -> column.name()).toList();
        for (String name : columnNames) {
            model.addColumn(name);
        }
        for (dbms.data.Row row : table.rows()) {
            Object[] values = row.values().stream().map(value -> value == dbms.data.NullValue.INSTANCE ? "NULL" : value).toArray();
            model.addRow(values);
        }
        outputTable.setModel(model);
    }

    private void setStatus(String message) {
        statusArea.append(message + System.lineSeparator());
        statusArea.setCaretPosition(statusArea.getDocument().getLength());
    }
}
