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

import javax.swing.SwingUtilities;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Scanner;

public final class Main {
    private Main() {}

    /** Opens the window, or recovers any log, loads any CSV, and runs the terminal loop. */
    public static void main(String[] args) throws IOException {
        Launch launch = launch(args);
        if (launch.gui()) {
            SwingUtilities.invokeLater(() -> {
                try {
                    new DbGui(launch.csv(), launch.bufferPages(), launch.recoveryLog()).setVisible(true);
                } catch (IOException e) {
                    throw new RuntimeException("Unable to initialize database GUI", e);
                }
            });
            return;
        }

        Database database;
        try {
            database = openSession(launch.recoveryLog(), launch.bufferPages());
        } catch (IOException failure) {
            System.err.println("Error: " + failure.getMessage());
            return;
        }
        try (Database open = database) {
            runTerminal(open, launch.csv(), launch.recoveryLog());
        }
    }

    /** The page-backed session both the terminal and the window open. */
    static Database openSession(Path recoveryLog, int bufferPages) throws IOException {
        if (recoveryLog == null) return Database.temporary(bufferPages);
        return Database.open(recoveryLog, bufferPages);
    }

    private static void runTerminal(Database database, Path csvPath, Path recoveryLog) throws IOException {
        if (recoveryLog != null) {
            System.out.println("Recovered tables " + database.tableNames() + " from " + recoveryLog
                    + ". Page file " + Database.pageFile(recoveryLog) + ".");
        }
        // A recovered 'data' table is newer than the CSV it first came from.
        boolean loadCsv = csvPath != null && !database.hasTable("data");
        if (loadCsv) new CsvTables().importTable(database, "data", csvPath, false);

        SqlParser parser = new JSqlParserAdapter();
        Planner planner = new CostBasedPlanner();
        Evaluator evaluator = new SimpleEvaluator();

        if (loadCsv) {
            System.out.println("Loaded 'data' from " + csvPath + ". Enter SQL, or exit/quit.");
        } else {
            System.out.println("Enter SQL, or exit/quit.");
        }
        try (Scanner input = new Scanner(System.in)) {
            while (true) {
                System.out.print("db> ");
                if (!input.hasNextLine()) break;
                String sql = input.nextLine().trim();
                if (sql.equalsIgnoreCase("exit") || sql.equalsIgnoreCase("quit")) break;
                if (sql.isEmpty()) continue;
                try {
                    if (handleCsvCommand(sql, database)) continue;
                    printResult(evaluator.evaluate(planner.plan(parser.parse(sql), database), database));
                } catch (IOException | RuntimeException e) {
                    System.err.println("Error: " + e.getMessage());
                }
            }
        }
    }

    /** {@code IMPORT <csv-path> TO <table>} or {@code EXPORT <table> TO <csv-path>}. Anything else is SQL. */
    static boolean handleCsvCommand(String command, Database database) throws IOException {
        String verb = csvVerb(command);
        if (verb == null) return false;

        String arguments = command.substring(verb.length()).trim();
        if (arguments.endsWith(";")) arguments = arguments.substring(0, arguments.length() - 1).trim();
        int toIndex = arguments.toUpperCase(java.util.Locale.ROOT).indexOf(" TO ");
        if (toIndex < 0) throw new IllegalArgumentException(csvUsage(verb));

        String left = arguments.substring(0, toIndex).trim();
        String right = arguments.substring(toIndex + 4).trim();
        boolean exporting = verb.equals("EXPORT");
        String tableName = exporting ? left : right;
        String pathText = exporting ? right : left;
        if (!tableName.matches("[A-Za-z_][A-Za-z0-9_]*") || pathText.isEmpty()) {
            throw new IllegalArgumentException(csvUsage(verb));
        }
        Path csvPath = csvPath(pathText);

        if (exporting) {
            new CsvTables().exportTable(database, tableName, csvPath);
            System.out.println("Exported table '" + tableName + "' to " + csvPath + ".");
        } else {
            new CsvTables().importTable(database, tableName, csvPath, false);
            System.out.println("Loaded CSV from " + csvPath + " into table '" + tableName + "'.");
        }
        return true;
    }

    private static String csvVerb(String command) {
        for (String verb : new String[] {"EXPORT", "IMPORT"}) {
            if (command.regionMatches(true, 0, verb, 0, verb.length())
                    && (command.length() == verb.length() || Character.isWhitespace(command.charAt(verb.length())))) {
                return verb;
            }
        }
        return null;
    }

    private static Path csvPath(String pathText) {
        if (pathText.length() >= 2
                && ((pathText.startsWith("\"") && pathText.endsWith("\""))
                || (pathText.startsWith("'") && pathText.endsWith("'")))) {
            pathText = pathText.substring(1, pathText.length() - 1);
        } else if (pathText.startsWith("\"") || pathText.startsWith("'")
                || pathText.endsWith("\"") || pathText.endsWith("'")) {
            throw new IllegalArgumentException("Enclose paths containing spaces in matching quotes");
        }
        return Path.of(pathText);
    }

    private static String csvUsage(String verb) {
        return verb.equals("EXPORT")
                ? "Usage: EXPORT <table> TO <csv-path>"
                : "Usage: IMPORT <csv-path> TO <table>";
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

    /** The parsed command line. A null path means that option was left off. */
    record Launch(boolean gui, Path csv, int bufferPages, Path recoveryLog) {}

    /**
     * {@code --csv} and {@code --recovery-log} are optional. Without them, the database uses a temporary page file.
     * With a recovery log, the terminal and the window open {@code <path>.pages} and restore committed work.
     */
    static Launch launch(String[] args) {
        boolean gui = false;
        Path csv = null;
        int bufferPages = 64;
        Path recoveryLog = null;
        for (int i = 0; i < args.length; i++) {
            if ("--gui".equalsIgnoreCase(args[i])) {
                gui = true;
            } else if ("--csv".equals(args[i]) && i + 1 < args.length) {
                csv = Path.of(args[++i]);
            } else if ("--buffer-pages".equals(args[i]) && i + 1 < args.length) {
                try { bufferPages = Integer.parseInt(args[++i]); }
                catch (NumberFormatException e) { throw usage(); }
                if (bufferPages <= 0) throw usage();
            } else if ("--recovery-log".equals(args[i]) && i + 1 < args.length) {
                recoveryLog = Path.of(args[++i]);
            } else {
                throw usage();
            }
        }
        return new Launch(gui, csv, bufferPages, recoveryLog);
    }

    /** The error for a command line this program does not understand. */
    private static IllegalArgumentException usage() {
        return new IllegalArgumentException(
                "Usage: java ... Main [--gui] [--csv <path>] [--buffer-pages <positive count>] [--recovery-log <path>]");
    }
}
