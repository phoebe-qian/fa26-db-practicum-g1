package dbms.planner;

import dbms.data.ColumnIndex;
import dbms.data.Database;
import dbms.parser.ast.AstNode;
import dbms.parser.ast.BetweenExpressionAst;
import dbms.parser.ast.BinaryExpressionAst;
import dbms.parser.ast.BinaryOperator;
import dbms.parser.ast.BooleanExpressionAst;
import dbms.parser.ast.BooleanOperator;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.ExplainAst;
import dbms.parser.ast.ExpressionAst;
import dbms.parser.ast.LiteralAst;
import dbms.parser.ast.SelectAst;
import dbms.planner.plan.ExplainPlan;
import dbms.planner.plan.FilterPlan;
import dbms.planner.plan.IndexScanPlan;
import dbms.planner.plan.Plan;
import dbms.planner.plan.ScanPlan;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/**
 * Prices a full scan against an index lookup and keeps the cheaper one, then sorts, projects, and limits
 * the way {@link SimplePlanner} does. The weights mirror PostgreSQL, rescaled so a row costs 1.
 * An index can serve one AND-ed clause (equality, a range, or BETWEEN); the other clauses filter the
 * fetched rows. An equality returns rows / distinct values. An index probe is one comparison per tree level.
 */
public final class CostBasedPlanner implements Planner {
    // PostgreSQL cpu_tuple_cost is 0.01. Rescaled to 1 so a scan of N rows costs N.
    private static final double CPU_TUPLE_COST = 1;
    // PostgreSQL cpu_operator_cost is 0.0025, a quarter of cpu_tuple_cost.
    private static final double CPU_OPERATOR_COST = 0.25;
    // PostgreSQL's no-histogram guesses: DEFAULT_INEQ_SEL and DEFAULT_RANGE_INEQ_SEL.
    private static final double DEFAULT_INEQ_SEL = 1.0 / 3;
    private static final double DEFAULT_RANGE_INEQ_SEL = 0.005;

    private final SimplePlanner scans = new SimplePlanner();

    public CostBasedPlanner() {}

    @Override public Plan plan(AstNode ast, Database database) {
        if (ast instanceof ExplainAst explain) return new ExplainPlan(plan(explain.query(), database));
        if (!(ast instanceof SelectAst select) || database == null) return scans.plan(ast, database);
        // A join's WHERE can name both tables, so the single-table index choice does not apply.
        if (select.join().isPresent()) return scans.plan(select, database);
        scans.validateNames(select, database);
        return scans.finish(select, cheapest(accessPaths(select, database), database));
    }

    /** Estimated cost of reading rows with a scan, an index scan, or a filter over either. */
    public double cost(Plan plan, Database database) {
        if (plan instanceof ScanPlan scan) return rows(scan, database) * CPU_TUPLE_COST;
        if (plan instanceof IndexScanPlan scan) {
            double tableRows = database.table(scan.tableName()).rows().size();
            return indexProbe(tableRows) + rows(scan, database) * CPU_TUPLE_COST;
        }
        if (plan instanceof FilterPlan filter
                && (filter.input() instanceof ScanPlan || filter.input() instanceof IndexScanPlan)) {
            return cost(filter.input(), database) + rows(filter.input(), database) * CPU_OPERATOR_COST;
        }
        throw new IllegalArgumentException("Cannot estimate cost of " + plan.getClass().getSimpleName());
    }

    /** Estimated rows a scan or index scan returns. */
    private double rows(Plan plan, Database database) {
        if (plan instanceof ScanPlan scan) return database.table(scan.tableName()).rows().size();
        IndexScanPlan scan = (IndexScanPlan) plan;
        double tableRows = database.table(scan.tableName()).rows().size();
        int distinct = database.index(scan.tableName(), scan.column()).orElseThrow().distinctValues();
        if (distinct == 0) return 0;
        if (scan.isEquality()) return tableRows / distinct;
        return tableRows * (scan.low() != null && scan.high() != null ? DEFAULT_RANGE_INEQ_SEL : DEFAULT_INEQ_SEL);
    }

    /** One comparison per btree level. A table of one row has no descent. */
    private static double indexProbe(double tableRows) {
        if (tableRows <= 1) return 0;
        return (Math.log(tableRows) / Math.log(2)) * CPU_OPERATOR_COST;
    }

    /** Every legal way to read the rows the query needs; all of them return the same rows. */
    private List<Plan> accessPaths(SelectAst select, Database database) {
        Plan scan = new ScanPlan(select.tableName());
        if (select.where().isEmpty()) return List.of(scan);
        List<Plan> paths = new ArrayList<>();
        paths.add(new FilterPlan(scan, select.where().get()));
        List<ExpressionAst> clauses = clauses(select.where().get());
        for (int i = 0; i < clauses.size(); i++) {
            Optional<IndexScanPlan> index = indexScan(select.tableName(), clauses.get(i), database);
            if (index.isEmpty()) continue;
            List<ExpressionAst> rest = new ArrayList<>(clauses);
            rest.remove(i);
            paths.add(rest.isEmpty() ? index.get() : new FilterPlan(index.get(), and(rest)));
        }
        return paths;
    }

    /** The AND-ed parts of a WHERE: a row is kept only when every one of them is true. */
    private List<ExpressionAst> clauses(ExpressionAst where) {
        if (!(where instanceof BooleanExpressionAst bool) || bool.operator() != BooleanOperator.AND) return List.of(where);
        List<ExpressionAst> clauses = new ArrayList<>(clauses(bool.left()));
        clauses.addAll(clauses(bool.right()));
        return clauses;
    }

    private ExpressionAst and(List<ExpressionAst> clauses) {
        ExpressionAst result = clauses.get(0);
        for (ExpressionAst clause : clauses.subList(1, clauses.size())) {
            result = new BooleanExpressionAst(result, BooleanOperator.AND, clause);
        }
        return result;
    }

    /**
     * An index serves {@code column op literal} (op is = < <= > >=, either side) and {@code column BETWEEN literal AND
     * literal}, where the index orders the values like WHERE does.
     */
    private Optional<IndexScanPlan> indexScan(String tableName, ExpressionAst clause, Database database) {
        ColumnAst column;
        Object low = null;
        Object high = null;
        boolean lowInclusive = true;
        boolean highInclusive = true;
        if (clause instanceof BinaryExpressionAst comparison && comparison.operator() != BinaryOperator.NOT_EQUAL) {
            BinaryOperator operator = comparison.operator();
            Object value;
            if (comparison.left() instanceof ColumnAst c && comparison.right() instanceof LiteralAst l) {
                column = c;
                value = l.value();
            } else if (comparison.left() instanceof LiteralAst l && comparison.right() instanceof ColumnAst c) {
                column = c;
                value = l.value();
                operator = flip(operator); // 5 < age is age > 5
            } else {
                return Optional.empty();
            }
            switch (operator) {
                case EQUAL -> { low = value; high = value; }
                case GREATER_THAN -> { low = value; lowInclusive = false; }
                case GREATER_THAN_OR_EQUAL -> low = value;
                case LESS_THAN -> { high = value; highInclusive = false; }
                default -> high = value; // LESS_THAN_OR_EQUAL
            }
        } else if (clause instanceof BetweenExpressionAst between && between.value() instanceof ColumnAst c
                && between.low() instanceof LiteralAst l && between.high() instanceof LiteralAst h) {
            column = c;
            low = l.value();
            high = h.value();
        } else {
            return Optional.empty();
        }
        Optional<ColumnIndex> index = database.index(tableName, column.name());
        if (index.isEmpty()) return Optional.empty();
        if ((low != null && !index.get().supports(low)) || (high != null && !index.get().supports(high))) {
            return Optional.empty();
        }
        return Optional.of(new IndexScanPlan(tableName, column.name(), low, lowInclusive, high, highInclusive));
    }

    private BinaryOperator flip(BinaryOperator operator) {
        return switch (operator) {
            case GREATER_THAN -> BinaryOperator.LESS_THAN;
            case GREATER_THAN_OR_EQUAL -> BinaryOperator.LESS_THAN_OR_EQUAL;
            case LESS_THAN -> BinaryOperator.GREATER_THAN;
            case LESS_THAN_OR_EQUAL -> BinaryOperator.GREATER_THAN_OR_EQUAL;
            default -> operator;
        };
    }

    // On a tie min() keeps the earlier path, and the filtered scan is listed first.
    private Plan cheapest(List<Plan> paths, Database database) {
        if (paths.size() == 1) return paths.get(0);
        return paths.stream().min(Comparator.comparingDouble(path -> cost(path, database))).orElseThrow();
    }
}
