package dbms.planner;

import dbms.data.Column;
import dbms.data.ColumnIndex;
import dbms.data.Database;
import dbms.data.Table;
import dbms.parser.ast.AstNode;
import dbms.parser.ast.BetweenExpressionAst;
import dbms.parser.ast.BinaryExpressionAst;
import dbms.parser.ast.BinaryOperator;
import dbms.parser.ast.BooleanExpressionAst;
import dbms.parser.ast.BooleanOperator;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.ExplainAst;
import dbms.parser.ast.ExpressionAst;
import dbms.parser.ast.IsNullAst;
import dbms.parser.ast.JoinAst;
import dbms.parser.ast.JoinType;
import dbms.parser.ast.LiteralAst;
import dbms.parser.ast.NotExpressionAst;
import dbms.parser.ast.SelectAst;
import dbms.planner.plan.ExplainPlan;
import dbms.planner.plan.FilterPlan;
import dbms.planner.plan.IndexScanPlan;
import dbms.planner.plan.JoinCandidate;
import dbms.planner.plan.JoinMethod;
import dbms.planner.plan.JoinPlan;
import dbms.planner.plan.Plan;
import dbms.planner.plan.ScanPlan;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Prices a full scan against an index lookup and keeps the cheaper one, then sorts, projects, and limits
 * the way {@link SimplePlanner} does. An equality join is priced as a nested loop, an index nested loop,
 * and a hash join. The weights mirror PostgreSQL, rescaled so a row costs 1.
 * An index can serve one AND-ed clause (equality, a range, or BETWEEN); the other clauses filter the
 * fetched rows. An equality returns rows / distinct values. An index probe is one comparison per tree level.
 *
 * Two names matter for a join input: the table name (storage and index lookups) and the binding, which is
 * the alias or, with no alias, the table name (qualifiers and plan labels).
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
        SelectAst resolved = scans.resolveAliases(select, database);
        if (SubqueryPlanner.needed(resolved)) return SubqueryPlanner.plan(resolved, database);
        scans.validateNames(resolved, database);
        if (resolved.join().isPresent()) return scans.finish(resolved, planJoin(resolved, database));
        return scans.finish(resolved, cheapest(accessPaths(resolved, database), database));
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

    /** The scan under a join input: the input itself, or the scan a filter sits on. */
    private ScanPlan scanOf(Plan side) {
        if (side instanceof ScanPlan scan) return scan;
        if (side instanceof FilterPlan f && f.input() instanceof ScanPlan scan) return scan;
        throw new IllegalArgumentException("Join inputs must be table scans or filters over table scans");
    }

    /** The stored table's name. Use for {@code database.table} and {@code database.index}. */
    private String tableName(Plan side) { return scanOf(side).tableName(); }

    /** The alias, or the table name when there is none. Use for qualifiers and plan labels. */
    private String binding(Plan side) { return scanOf(side).alias(); }

    /** One comparison per btree level. A table of one row has no descent. */
    private static double indexProbe(double tableRows) {
        if (tableRows <= 1) return 0;
        return (Math.log(tableRows) / Math.log(2)) * CPU_OPERATOR_COST;
    }

    /** Every legal way to read the rows the query needs; all of them return the same rows. */
    private List<Plan> accessPaths(SelectAst select, Database database) {
        if (select.where().isEmpty()) return List.of(new ScanPlan(select.tableName()));
        return accessPaths(select.tableName(), select.where().get(), database);
    }

    List<Plan> accessPaths(String tableName, ExpressionAst predicate, Database database) {
        Plan scan = new ScanPlan(tableName);
        List<Plan> paths = new ArrayList<>();
        paths.add(new FilterPlan(scan, predicate));
        List<ExpressionAst> clauses = clauses(predicate);
        for (int i = 0; i < clauses.size(); i++) {
            Optional<IndexScanPlan> index = indexScan(tableName, clauses.get(i), database);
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

    /**
     * Pushes predicates that name one table onto that scan, then prices nested loop, index nested loop,
     * and hash join. A predicate that names both tables stays above the join.
     */
    private Plan planJoin(SelectAst select, Database database) {
        JoinAst joinAst = select.join().orElseThrow();
        // Bindings: what qualifiers and labels use.
        String leftName = select.tableAlias().orElse(select.tableName());
        String rightName = joinAst.alias().orElse(joinAst.tableName());
        // Real tables: what the database stores.
        Table leftTable = database.table(select.tableName());
        Table rightTable = database.table(joinAst.tableName());
        List<ExpressionAst> leftClauses = new ArrayList<>();
        List<ExpressionAst> rightClauses = new ArrayList<>();
        List<ExpressionAst> above = new ArrayList<>();

        JoinType type = joinAst.joinType();
        // Push onto a side only when the other side is not preserved.
        boolean pushLeft = !type.preservesRight();
        boolean pushRight = !type.preservesLeft();

        if (select.where().isPresent()) {
            for (ExpressionAst clause : clauses(select.where().get())) {
                String side = clauseSide(clause, leftName, leftTable, rightName, rightTable);
                if (leftName.equals(side) && pushLeft) leftClauses.add(clause);
                else if (rightName.equals(side) && pushRight) rightClauses.add(clause);
                else above.add(clause);
            }
        }
        Plan left = sidePlan(select.tableName(), select.tableAlias().orElse(null), leftClauses);
        Plan right = sidePlan(joinAst.tableName(), joinAst.alias().orElse(null), rightClauses);
        ExpressionAst condition = joinAst.condition();
        List<Priced> priced = pricedJoins(left, right, condition, type, database);
        Priced winner = cheapestJoin(priced);
        List<JoinCandidate> candidates = listed(priced).stream()
                .map(candidate -> new JoinCandidate(candidate.label(), candidate.cost(), candidate == winner))
                .toList();
        Plan join = new JoinPlan(left, right, condition, type, winner.method(), winner.readLeftFirst(), candidates);
        return above.isEmpty() ? join : new FilterPlan(join, and(above));
    }

    /** All executable join implementations, including both read/build orders, for manual selection. */
    public List<JoinPlan> joinAlternatives(JoinPlan join, Database database) {
        List<Priced> priced = pricedJoins(join.left(), join.right(), join.condition(), join.type(), database);
        Priced hash = cheaper(priced, JoinMethod.HASH);
        if (hash != null) {
            String first = binding(hash.readLeftFirst() ? join.right() : join.left());
            String second = binding(hash.readLeftFirst() ? join.left() : join.right());
            priced.add(new Priced(JoinMethod.HASH, !hash.readLeftFirst(),
                    "Hash join, build " + first + " then read " + second, hash.cost()));
        }
        return priced.stream().map(p -> new JoinPlan(join.left(), join.right(), join.condition(), join.type(),
                p.method(), p.readLeftFirst(), List.of(new JoinCandidate(p.label(), p.cost(), true)))).toList();
    }

    private List<Priced> pricedJoins(Plan left, Plan right, ExpressionAst condition, JoinType type, Database database) {
        String leftName = binding(left);
        String rightName = binding(right);
        String leftStored = tableName(left);
        String rightStored = tableName(right);
        Table leftTable = database.table(leftStored);
        Table rightTable = database.table(rightStored);
        BinaryExpressionAst comparison = (BinaryExpressionAst) condition;
        ColumnAst leftKey = keyFor(leftName, leftTable, rightTable, comparison);
        ColumnAst rightKey = keyFor(rightName, rightTable, leftTable, comparison);
        boolean equality = comparison.operator() == BinaryOperator.EQUAL && leftKey != null && rightKey != null;

        List<Priced> priced = new ArrayList<>();
        priced.add(nestedLoop(left, right, true, type, database));
        priced.add(nestedLoop(left, right, false, type, database));
        if (equality) {
            if (database.index(rightStored, rightKey.name()).isPresent()) {
                priced.add(indexLoop(left, right, true, rightKey.name(), type, database));
            }
            if (database.index(leftStored, leftKey.name()).isPresent()) {
                priced.add(indexLoop(left, right, false, leftKey.name(), type, database));
            }
            priced.add(mergeJoin(left, right, leftKey.name(), rightKey.name(), type, database));
            priced.add(hashJoin(left, right, type, database));
        }
        return priced;
    }

    private Plan sidePlan(String tableName, String alias, List<ExpressionAst> pushed) {
        Plan scan = new ScanPlan(tableName, alias);
        return pushed.isEmpty() ? scan : new FilterPlan(scan, and(pushed));
    }

    /** The binding a clause belongs to, when every column it names is from that one table. */
    private String clauseSide(ExpressionAst clause, String leftName, Table left, String rightName, Table right) {
        Set<String> sides = new LinkedHashSet<>();
        for (ColumnAst column : columnsIn(clause)) {
            String side = columnSide(column, leftName, left, rightName, right);
            if (side == null) return null;
            sides.add(side);
        }
        if (sides.size() != 1) return null;
        return sides.iterator().next();
    }

    private String columnSide(ColumnAst column, String leftName, Table left, String rightName, Table right) {
        if (column.table() != null) {
            if (column.table().equalsIgnoreCase(leftName)) return leftName;
            if (column.table().equalsIgnoreCase(rightName)) return rightName;
            return null;
        }
        boolean inLeft = hasColumn(left, column.name());
        boolean inRight = hasColumn(right, column.name());
        if (inLeft && !inRight) return leftName;
        if (inRight && !inLeft) return rightName;
        return null;
    }

    private boolean hasColumn(Table table, String name) {
        for (Column column : table.schema()) {
            if (column.name().equalsIgnoreCase(name)) return true;
        }
        return false;
    }

    private List<ColumnAst> columnsIn(ExpressionAst expression) {
        List<ColumnAst> columns = new ArrayList<>();
        collectColumns(expression, columns);
        return columns;
    }

    private void collectColumns(ExpressionAst expression, List<ColumnAst> columns) {
        if (expression instanceof ColumnAst column) columns.add(column);
        else if (expression instanceof BinaryExpressionAst binary) {
            collectColumns(binary.left(), columns);
            collectColumns(binary.right(), columns);
        } else if (expression instanceof BooleanExpressionAst bool) {
            collectColumns(bool.left(), columns);
            collectColumns(bool.right(), columns);
        } else if (expression instanceof NotExpressionAst not) collectColumns(not.expression(), columns);
        else if (expression instanceof IsNullAst isNull) collectColumns(isNull.operand(), columns);
        else if (expression instanceof BetweenExpressionAst between) {
            collectColumns(between.value(), columns);
            collectColumns(between.low(), columns);
            collectColumns(between.high(), columns);
        }
    }

    /** The comparison's column that belongs to the binding {@code bindingName}, when the other column belongs to the other table. */
    private ColumnAst keyFor(String bindingName, Table table, Table other, BinaryExpressionAst comparison) {
        boolean leftBinds = comparison.left() instanceof ColumnAst left && binds(left, bindingName, table, other);
        boolean rightBinds = comparison.right() instanceof ColumnAst right && binds(right, bindingName, table, other);
        if (leftBinds && !rightBinds) return (ColumnAst) comparison.left();
        if (rightBinds && !leftBinds) return (ColumnAst) comparison.right();
        return null;
    }

    private boolean binds(ColumnAst column, String bindingName, Table table, Table other) {
        if (column.table() != null) return column.table().equalsIgnoreCase(bindingName);
        return hasColumn(table, column.name()) && !hasColumn(other, column.name());
    }

    private Priced nestedLoop(Plan left, Plan right, boolean readLeftFirst, JoinType type, Database database) {
        Plan outer = readLeftFirst ? left : right;
        Plan inner = readLeftFirst ? right : left;
        String outerName = binding(outer);
        String innerName = binding(inner);
        double cost = cost(outer, database) + card(outer, database) * cost(inner, database);
        if (type.preservesLeft()) cost += database.table(tableName(left)).rows().size() * CPU_OPERATOR_COST;
        if (type.preservesRight()) cost += database.table(tableName(right)).rows().size() * CPU_OPERATOR_COST;
        return new Priced(JoinMethod.NESTED_LOOP, readLeftFirst,
                "Nested loop, read " + outerName + " then " + innerName, cost);
    }

    /** Inner side is the indexed table. {@code readLeftFirst} means the written left table is the outer. */
    private Priced indexLoop(Plan left, Plan right, boolean readLeftFirst, String innerColumn, JoinType type,
                             Database database) {
        Plan outer = readLeftFirst ? left : right;
        Plan inner = readLeftFirst ? right : left;
        String outerName = binding(outer);
        String innerName = binding(inner);
        String innerStored = tableName(inner);
        double tableRows = database.table(innerStored).rows().size();
        int distinct = database.index(innerStored, innerColumn).orElseThrow().distinctValues();
        double matches = distinct == 0 ? 0 : card(inner, database) / distinct;
        double perOuter = indexProbe(tableRows) + matches;
        if (inner instanceof FilterPlan) perOuter += matches * CPU_OPERATOR_COST;
        double cost = cost(outer, database) + card(outer, database) * perOuter;
        boolean innerPreserved = readLeftFirst ? type.preservesRight() : type.preservesLeft();
        if (innerPreserved) cost += tableRows * CPU_OPERATOR_COST; // final pass emits unmatched inner rows
        return new Priced(JoinMethod.INDEX_NESTED_LOOP, readLeftFirst,
                "Index nested loop, read " + outerName + " then " + innerName, cost);
    }

    /**
     * Both sides are read once, in join-key order. A side with an index on the key is already ordered.
     * Otherwise it is sorted, at {@code 0.25 * rows * log2(rows)}. Listed before hash, so a tie runs this.
     */
    private Priced mergeJoin(Plan left, Plan right, String leftColumn, String rightColumn, JoinType type,
                             Database database) {
        double cost = cost(left, database) + cost(right, database)
                + sortCost(left, leftColumn, database)
                + sortCost(right, rightColumn, database)
                + CPU_OPERATOR_COST * (card(left, database) + card(right, database));
        if (type.preservesLeft()) cost += database.table(tableName(left)).rows().size() * CPU_OPERATOR_COST;
        if (type.preservesRight()) cost += database.table(tableName(right)).rows().size() * CPU_OPERATOR_COST;
        return new Priced(JoinMethod.MERGE, true,
                "Merge join, " + binding(left) + " then " + binding(right), cost);
    }

    private double sortCost(Plan side, String column, Database database) {
        if (database.index(tableName(side), column).isPresent()) return 0;
        return sortCost(card(side, database));
    }

    /** Comparisons to order {@code rows} values. One row or none is already ordered. */
    static double sortCost(double rows) {
        if (!(rows > 1)) return 0;
        return CPU_OPERATOR_COST * rows * (Math.log(rows) / Math.log(2));
    }

    /** Builds on the smaller post-filter estimate. A tie builds the written left table. */
    private Priced hashJoin(Plan left, Plan right, JoinType type, Database database) {
        boolean buildLeft = card(left, database) <= card(right, database);
        Plan build = buildLeft ? left : right;
        Plan probe = buildLeft ? right : left;
        double cost = cost(build, database) + cost(probe, database)
                + CPU_OPERATOR_COST * (card(build, database) + card(probe, database));
        if (type.preservesLeft()) cost += database.table(tableName(left)).rows().size() * CPU_OPERATOR_COST;
        if (type.preservesRight()) cost += database.table(tableName(right)).rows().size() * CPU_OPERATOR_COST;
        return new Priced(JoinMethod.HASH, buildLeft,
                "Hash join, build " + binding(build) + " then read " + binding(probe), cost);
    }

    /** Estimated rows after a single-table filter. An index supplies distinct or range selectivity; otherwise the table size. */
    private double card(Plan side, Database database) {
        ScanPlan scan = scanOf(side);
        double rows = database.table(scan.tableName()).rows().size();
        if (!(side instanceof FilterPlan filter)) return rows;
        return rows * selectivity(scan, filter.predicate(), database);
    }

    private double selectivity(ScanPlan scan, ExpressionAst predicate, Database database) {
        double selectivity = 1;
        for (ExpressionAst clause : clauses(predicate)) {
            selectivity *= clauseSelectivity(scan, clause, database);
        }
        return selectivity;
    }

    private double clauseSelectivity(ScanPlan scan, ExpressionAst clause, Database database) {
        if (clause instanceof BetweenExpressionAst between && between.value() instanceof ColumnAst column
                && between.low() instanceof LiteralAst low && between.high() instanceof LiteralAst high) {
            Optional<ColumnIndex> index = indexed(scan, column, database);
            if (index.isPresent() && index.get().supports(low.value()) && index.get().supports(high.value())) {
                return DEFAULT_RANGE_INEQ_SEL;
            }
            return 1;
        }
        if (!(clause instanceof BinaryExpressionAst comparison)) return 1;
        ColumnAst column;
        Object literal;
        BinaryOperator operator = comparison.operator();
        if (comparison.left() instanceof ColumnAst left && comparison.right() instanceof LiteralAst right) {
            column = left;
            literal = right.value();
        } else if (comparison.left() instanceof LiteralAst left && comparison.right() instanceof ColumnAst right) {
            column = right;
            literal = left.value();
            operator = flip(operator);
        } else {
            return 1;
        }
        Optional<ColumnIndex> index = indexed(scan, column, database);
        if (index.isEmpty() || !index.get().supports(literal)) return 1;
        if (operator == BinaryOperator.EQUAL) {
            int distinct = index.get().distinctValues();
            return distinct == 0 ? 0 : 1.0 / distinct;
        }
        if (operator == BinaryOperator.NOT_EQUAL) return 1;
        return DEFAULT_INEQ_SEL;
    }

    /** A qualified column must use the scan's alias; the index is found by the real table name. */
    private Optional<ColumnIndex> indexed(ScanPlan scan, ColumnAst column, Database database) {
        if (column.table() != null && !column.table().equalsIgnoreCase(scan.alias())) return Optional.empty();
        return database.index(scan.tableName(), column.name());
    }

    /** Estimated rows a join input produces. Package-visible for the plan printer. */
    double cardinality(Plan side, Database database) { return card(side, database); }

    static double perRowCost() { return CPU_OPERATOR_COST; }

    static double descentCost(double tableRows) { return indexProbe(tableRows); }

    /** Both orders are priced. EXPLAIN lists the cheaper one, or the one that runs when they tie. */
    private List<Priced> listed(List<Priced> priced) {
        Priced nested = cheaper(priced, JoinMethod.NESTED_LOOP);
        Priced indexed = cheaper(priced, JoinMethod.INDEX_NESTED_LOOP);
        List<Priced> shown = new ArrayList<>();
        for (Priced candidate : priced) {
            if (candidate.method() == JoinMethod.NESTED_LOOP && candidate != nested) continue;
            if (candidate.method() == JoinMethod.INDEX_NESTED_LOOP && candidate != indexed) continue;
            shown.add(candidate);
        }
        return shown;
    }

    /** The earlier candidate wins a tie, which is the order {@link #cheapestJoin} runs. */
    private Priced cheaper(List<Priced> priced, JoinMethod method) {
        Priced best = null;
        for (Priced candidate : priced) {
            if (candidate.method() != method) continue;
            if (best == null || candidate.cost() < best.cost()) best = candidate;
        }
        return best;
    }

    private Priced cheapestJoin(List<Priced> priced) {
        Priced best = priced.get(0);
        for (Priced candidate : priced) {
            if (candidate.cost() < best.cost()) best = candidate;
        }
        return best;
    }

    private record Priced(JoinMethod method, boolean readLeftFirst, String label, double cost) { }

    // On a tie min() keeps the earlier path, and the filtered scan is listed first.
    private Plan cheapest(List<Plan> paths, Database database) {
        if (paths.size() == 1) return paths.get(0);
        return paths.stream().min(Comparator.comparingDouble(path -> cost(path, database))).orElseThrow();
    }
}
