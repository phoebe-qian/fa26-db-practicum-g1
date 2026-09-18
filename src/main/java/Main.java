import edu.cornell.cs4321.dbms.data.CsvLoader;
import edu.cornell.cs4321.dbms.data.Database;
import edu.cornell.cs4321.dbms.evaluator.Evaluator;
import edu.cornell.cs4321.dbms.evaluator.SimpleEvaluator;
import edu.cornell.cs4321.dbms.parser.JSqlParserAdapter;
import edu.cornell.cs4321.dbms.parser.SqlParser;
import edu.cornell.cs4321.dbms.planner.Planner;
import edu.cornell.cs4321.dbms.planner.SimplePlanner;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Scanner;

public final class Main {
    private Main() {}

    public static void main(String[] args) throws IOException {
        Path csvPath = csvPath(args);
        Database database = new Database();
        database.addTable("data", new CsvLoader().load(csvPath));

        SqlParser parser = new JSqlParserAdapter();
        Planner planner = new SimplePlanner();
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
                    System.out.println(evaluator.evaluate(planner.plan(parser.parse(sql)), database));
                } catch (RuntimeException e) {
                    System.err.println("Error: " + e.getMessage());
                }
            }
        }
    }

    private static Path csvPath(String[] args) {
        for (int i = 0; i < args.length; i++) {
            if ("--csv".equals(args[i]) && i + 1 < args.length) return Path.of(args[i + 1]);
        }
        throw new IllegalArgumentException("Usage: java ... Main --csv <path>");
    }
}
