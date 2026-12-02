package dbms.planner;

import dbms.data.*;
import dbms.parser.ast.*;
import dbms.planner.plan.*;
import java.util.*;
import java.util.function.UnaryOperator;

/** Resolves lexical scopes and compiles nested SELECTs without parser-library dependencies. */
final class SubqueryPlanner {
    private final Database database;
    private final Map<SelectAst, Plan> queries = new HashMap<>();

    private SubqueryPlanner(Database database) { this.database = database; }

    static boolean contains(ExpressionAst e) {
        if (e instanceof SubqueryAst) return true;
        final boolean[] found = {false};
        children(e, child -> { found[0] |= contains(child); return child; });
        return found[0];
    }

    static boolean needed(SelectAst s) {
        return s.where().map(SubqueryPlanner::contains).orElse(false)
                || s.selections().stream().anyMatch(SubqueryPlanner::contains)
                || s.having().map(SubqueryPlanner::contains).orElse(false)
                || s.groupBy().stream().anyMatch(SubqueryPlanner::contains)
                || s.orderBy().stream().anyMatch(o -> contains(o.expression()));
    }

    static Plan plan(SelectAst s, Database db) {
        if (db == null) throw new IllegalArgumentException("Subqueries require a database for scope validation");
        SubqueryPlanner compiler = new SubqueryPlanner(db);
        SelectAst bound = compiler.query(s, List.of());
        return new SubqueriesPlan(compiler.compile(bound), compiler.queries);
    }

    private Plan compile(SelectAst s) {
        Plan plan = new ScanPlan(s.tableName(), s.tableAlias().orElse(null));
        if (s.join().isPresent()) {
            JoinAst j = s.join().get();
            plan = new JoinPlan(plan, new ScanPlan(j.tableName(), j.alias().orElse(null)), j.condition(), j.joinType());
        }
        if (s.where().isPresent()) plan = new FilterPlan(plan, s.where().get());
        return new SimplePlanner().finish(s, plan);
    }

    private SelectAst query(SelectAst s, List<Table> outer) {
        s = new SimplePlanner().resolveAliases(s, database);
        String left = s.tableAlias().orElse(s.tableName());
        List<Column> columns = new ArrayList<>(database.table(s.tableName()).qualifiedBy(left).schema());
        s.join().ifPresent(j -> columns.addAll(database.table(j.tableName())
                .qualifiedBy(j.alias().orElse(j.tableName())).schema()));
        Table local = new Table(columns, List.of());
        List<Table> scopes = new ArrayList<>();
        scopes.add(local);
        scopes.addAll(outer);
        UnaryOperator<ExpressionAst> ordinary = e -> bind(e, scopes, false);
        return new SelectAst(s.tableName(), s.selections().stream().map(ordinary).toList(),
                s.join().map(j -> new JoinAst(j.tableName(), ordinary.apply(j.condition()), j.joinType(), j.alias())),
                s.where().map(e -> bind(e, scopes, true)),
                s.orderBy().stream().map(o -> new OrderByAst(ordinary.apply(o.expression()), o.ascending())).toList(),
                s.limit(), s.distinct(), s.groupBy().stream().map(ordinary).toList(), s.having().map(ordinary),
                s.tableAlias());
    }

    private ExpressionAst bind(ExpressionAst e, List<Table> scopes, boolean where) {
        if (e instanceof ColumnAst c && !c.name().equals("*")) {
            for (int depth = 0; depth < scopes.size(); depth++) {
                Table scope = scopes.get(depth);
                boolean ownsTable = c.table() != null && scope.schema().stream()
                        .anyMatch(col -> col.name().toLowerCase(Locale.ROOT).startsWith(c.table().toLowerCase(Locale.ROOT) + "."));
                try {
                    int index = scope.columnIndex(c.table(), c.name());
                    return depth == 0 ? c : new OuterColumnAst(depth, index);
                } catch (IllegalArgumentException ex) {
                    if (ownsTable || ex.getMessage().startsWith("Ambiguous")) throw ex;
                }
            }
            throw new IllegalArgumentException("Unknown column: " + c);
        }
        if (e instanceof SubqueryAst sub) {
            if (!where) throw new IllegalArgumentException("Subqueries are supported only in WHERE");
            SelectAst query = query(sub.query(), scopes);
            if (sub.operand() != null) {
                int width = 0;
                for (ExpressionAst selection : query.selections()) {
                    width += selection instanceof ColumnAst c && c.name().equals("*")
                            ? database.table(query.tableName()).schema().size()
                                + query.join().map(j -> database.table(j.tableName()).schema().size()).orElse(0) : 1;
                }
                if (width != 1) throw new IllegalArgumentException("IN subquery must return exactly one column");
            }
            queries.put(query, compile(query));
            return new SubqueryAst(sub.operand() == null ? null : bind(sub.operand(), scopes, true), query, sub.negated());
        }
        return children(e, child -> bind(child, scopes, where));
    }

    private static ExpressionAst children(ExpressionAst e, UnaryOperator<ExpressionAst> f) {
        if (e instanceof BinaryExpressionAst b) return new BinaryExpressionAst(f.apply(b.left()), b.operator(), f.apply(b.right()));
        if (e instanceof BooleanExpressionAst b) return new BooleanExpressionAst(f.apply(b.left()), b.operator(), f.apply(b.right()));
        if (e instanceof NotExpressionAst n) return new NotExpressionAst(f.apply(n.expression()));
        if (e instanceof IsNullAst n) return new IsNullAst(f.apply(n.operand()), n.negated());
        if (e instanceof BetweenExpressionAst b) return new BetweenExpressionAst(f.apply(b.value()), f.apply(b.low()), f.apply(b.high()));
        if (e instanceof AggregateAst a) return new AggregateAst(a.function(), f.apply(a.argument()), a.distinct());
        return e;
    }
}
