package dbms;

import dbms.data.CsvLoader;
import dbms.data.CsvExporter;
import dbms.data.Database;
import dbms.data.IndexMode;
import dbms.data.NullValue;
import dbms.data.Row;
import dbms.data.Table;
import dbms.evaluator.Evaluator;
import dbms.evaluator.SimpleEvaluator;
import dbms.parser.JSqlParserAdapter;
import dbms.parser.SqlParser;
import dbms.planner.Planner;
import dbms.planner.CostBasedPlanner;

import javax.swing.SwingUtilities;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;

public final class Main {
    private Main() {}

    public static void main(String[] args) throws IOException {
        Launch launch = launch(args);
        if (launch.gui()) {
            SwingUtilities.invokeLater(() -> {
                try {
                    new DbGui(launch.csv(), launch.indexMode()).setVisible(true);
                } catch (IOException e) {
                    throw new RuntimeException("Unable to initialize database GUI", e);
                }
            });
            return;
        }

        Path csvPath = launch.csv();
        Database database = new Database(launch.indexMode());
        database.addTable("data", new CsvLoader().load(csvPath));

        SqlParser parser = new JSqlParserAdapter();
        Planner planner = new CostBasedPlanner();
        Evaluator evaluator = new SimpleEvaluator();

        System.out.println("Loaded 'data' from " + csvPath + ". Enter SQL, or exit/quit.");
        try (Scanner input = new Scanner(System.in)) {
            while (true) {
                System.out.print("db> ");
                if (!input.hasNextLine()) break;
                String sql = input.nextLine().trim();
                if (sql.equalsIgnoreCase("exit") || sql.equalsIgnoreCase("quit")) break;
                if (sql.isEmpty()) continue;
                try {
                    if (handleExportCommand(sql, database)) continue;
                    printResult(evaluator.evaluate(planner.plan(parser.parse(sql), database), database));
                } catch (IOException | RuntimeException e) {
                    System.err.println("Error: " + e.getMessage());
                }
            }
        }
    }

    static boolean handleExportCommand(String command, Database database) throws IOException {
        if (!command.regionMatches(true, 0, "EXPORT", 0, 6)
                || (command.length() > 6 && !Character.isWhitespace(command.charAt(6)))) {
            return false;
        }

        String arguments = command.substring(6).trim();
        if (arguments.endsWith(";")) arguments = arguments.substring(0, arguments.length() - 1).trim();
        int toIndex = arguments.toUpperCase(java.util.Locale.ROOT).indexOf(" TO ");
        if (toIndex < 0) throw new IllegalArgumentException("Usage: EXPORT <table> TO <csv-path>");

        String tableName = arguments.substring(0, toIndex).trim();
        String pathText = arguments.substring(toIndex + 4).trim();
        if (!tableName.matches("[A-Za-z_][A-Za-z0-9_]*") || pathText.isEmpty()) {
            throw new IllegalArgumentException("Usage: EXPORT <table> TO <csv-path>");
        }
        if (pathText.length() >= 2
                && ((pathText.startsWith("\"") && pathText.endsWith("\""))
                || (pathText.startsWith("'") && pathText.endsWith("'")))) {
            pathText = pathText.substring(1, pathText.length() - 1);
        } else if (pathText.startsWith("\"") || pathText.startsWith("'")
                || pathText.endsWith("\"") || pathText.endsWith("'")) {
            throw new IllegalArgumentException("Enclose paths containing spaces in matching quotes");
        }

        Path csvPath = Path.of(pathText);
        new CsvExporter().export(database.table(tableName), csvPath);
        System.out.println("Exported table '" + tableName + "' to " + csvPath + ".");
        return true;
    }

    private static void printResult(Table table) {
        if (table.rows().isEmpty()) {
            System.out.println(formatGrid(table, List.of()));
            return;
        }
        System.out.println(formatGrid(table, table.rows()));
    }

    private static String formatGrid(Table table, List<Row> rows) {
        List<List<String>> data = new ArrayList<>();
        data.add(table.schema().stream().map(column -> column.name()).toList());
        for (Row row : rows) {
            data.add(row.values().stream().map(Main::formatCell).toList());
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

    private record Launch(boolean gui, Path csv, IndexMode indexMode) {}

    /** Requires {@code --csv <path>}. {@code --gui} opens the window. {@code --index} is lazy, all, or none. */
    private static Launch launch(String[] args) {
        boolean gui = false;
        Path csv = null;
        IndexMode indexMode = IndexMode.LAZY;
        for (int i = 0; i < args.length; i++) {
            if ("--gui".equalsIgnoreCase(args[i])) {
                gui = true;
            } else if ("--csv".equals(args[i]) && i + 1 < args.length) {
                csv = Path.of(args[++i]);
            } else if ("--index".equals(args[i]) && i + 1 < args.length) {
                indexMode = IndexMode.fromFlag(args[++i]);
            } else {
                throw usage();
            }
        }
        if (csv == null) throw usage();
        return new Launch(gui, csv, indexMode);
    }

    private static IllegalArgumentException usage() {
        return new IllegalArgumentException(
                "Usage: java ... Main --csv <path> [--gui] [--index lazy|all|none]");
    }
}
