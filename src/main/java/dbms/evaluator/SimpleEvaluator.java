package dbms.evaluator;

import dbms.data.*;
import dbms.parser.ast.AliasAst;
import dbms.parser.ast.AssignmentAst;
import dbms.parser.ast.BinaryExpressionAst;
import dbms.parser.ast.ColumnAst;
import dbms.parser.ast.ExpressionAst;
import dbms.parser.ast.JoinType;
import dbms.planner.PlanPrinter;
import dbms.planner.plan.*;
import dbms.storage.TablePages;
import dbms.parser.ast.OrderByAst;
import dbms.parser.ast.AggregateAst;
import dbms.parser.ast.AggregateFunction;
import dbms.parser.ast.LiteralAst;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.HashSet;
import java.util.Set;

public final class SimpleEvaluator implements Evaluator {
    private record Frame(Row row, Table shape) { }
    private final List<Frame> outer;
    private final Map<dbms.parser.ast.SelectAst, Plan> subqueries;
    private Database currentDatabase;
    private final ExpressionEvaluator expressions;

    public SimpleEvaluator() { this(List.of(), Map.of()); }

    private SimpleEvaluator(List<Frame> outer, Map<dbms.parser.ast.SelectAst, Plan> subqueries) {
        this.outer = outer;
        this.subqueries = subqueries;
        expressions = new ExpressionEvaluator(new ExpressionEvaluator.Subqueries() {
            public Object outer(dbms.parser.ast.OuterColumnAst column) {
                return SimpleEvaluator.this.outer.get(column.depth() - 1).row().valueAt(column.index());
            }
            public Table run(dbms.parser.ast.SubqueryAst sub, Row row, Table input) {
                List<Frame> frames = new ArrayList<>();
                frames.add(new Frame(row, input));
                frames.addAll(SimpleEvaluator.this.outer);
                return new SimpleEvaluator(frames, SimpleEvaluator.this.subqueries)
                        .evaluate(SimpleEvaluator.this.subqueries.get(sub.query()), currentDatabase);
            }
        });
    }

    @Override public Table evaluate(Plan plan, Database database) {
        currentDatabase = database;
        if (plan instanceof SubqueriesPlan nested) {
            return new SimpleEvaluator(outer, nested.queries()).evaluate(nested.input(), database);
        }
        if (streams(plan)) return stream(plan, database);
        return run(plan, database);
    }

    /** Sort, group, distinct, join, index scan, and writes. A scan here is {@link Database#table}. */
    private Table run(Plan plan, Database database) {
        if (plan instanceof ExplainPlan explain) {
            return new Table(List.of(new Column("plan", ColumnType.TEXT)),
                    PlanPrinter.lines(explain.input(), database).stream().map(line -> new Row(List.of(line))).toList());
        }
        if (plan instanceof ScanPlan scan) return database.table(scan.tableName());
        if (plan instanceof IndexScanPlan scan) return indexScan(scan, database);
        if (plan instanceof JoinPlan join) return join(join, database);
        if (plan instanceof FilterPlan filter) return filter(filter, database);
        if (plan instanceof GroupByPlan groupBy) return groupBy(groupBy, database);
        if (plan instanceof SortPlan sort) return sort(sort, database);
        if (plan instanceof ProjectPlan project) return project(project, database);
        if (plan instanceof DistinctPlan distinct) return distinct(distinct, database);
        if (plan instanceof LimitPlan limit) return limit(limit, database);
        if (plan instanceof TransactionPlan transaction) return transaction(transaction, database);
        // These plans are the changes a transaction logs.
        if (plan instanceof CreateTablePlan || plan instanceof CreateIndexPlan || plan instanceof DropIndexPlan
                || plan instanceof InsertPlan || plan instanceof UpdatePlan || plan instanceof DeletePlan) {
            Table changed = change(plan, database);
            database.recordChange(plan.toString());
            return changed;
        }
        throw new UnsupportedOperationException("Unsupported plan: " + plan);
    }

    private Table change(Plan plan, Database database) {
        if (plan instanceof CreateTablePlan create) return createTable(create, database);
        if (plan instanceof CreateIndexPlan create) return createIndex(create, database);
        if (plan instanceof DropIndexPlan drop) return dropIndex(drop, database);
        if (plan instanceof InsertPlan insert) return insert(insert, database);
        if (plan instanceof UpdatePlan update) return update(update, database);
        return delete((DeletePlan) plan, database);
    }

    private Table transaction(TransactionPlan plan, Database database) {
        switch (plan.command()) {
            case BEGIN -> database.begin();
            case COMMIT -> database.commit();
            case ROLLBACK -> database.rollback();
        }
        return log(database);
    }

    /** The transaction log as a table, one row per committed record. */
    private Table log(Database database) {
        List<Row> rows = database.log().stream()
                .map(record -> new Row(List.of(record.transactionId(), String.join("; ", record.changes()))))
                .toList();
        return new Table(List.of(new Column("transaction_id", ColumnType.INTEGER),
                new Column("changes", ColumnType.TEXT)), rows);
    }

    private Table insert(InsertPlan plan, Database database) {
        Table input = database.table(plan.tableName());
        List<String> columns = plan.columns().isEmpty()
                ? input.schema().stream().map(Column::name).toList() : plan.columns();
        List<Row> rows = new ArrayList<>(input.rows());
        for (List<ExpressionAst> row : plan.rows()) {
            if (columns.size() != row.size()) {
                throw new IllegalArgumentException("INSERT column and value counts do not match");
            }
            List<Object> values = new ArrayList<>(Collections.nCopies(input.schema().size(), NullValue.INSTANCE));
            for (int i = 0; i < columns.size(); i++) {
                int columnIndex = input.columnIndex(columns.get(i));
                if (!(row.get(i) instanceof dbms.parser.ast.LiteralAst literal)) {
                    throw new IllegalArgumentException("INSERT values must be literals");
                }
                checkType(input.schema().get(columnIndex), literal.value());
                values.set(columnIndex, literal.value());
            }
            rows.add(new Row(values));
        }
        Table updated = new Table(input.schema(), rows);
        database.replaceTable(plan.tableName(), updated);
        return updated;
    }

    private Table update(UpdatePlan plan, Database database) {
        Table input = database.table(plan.tableName());
        List<Row> rows = input.rows().stream().map(row -> {
            if (!matches(plan.where(), row, input)) return row;
            List<Object> values = new ArrayList<>(row.values());
            for (AssignmentAst assignment : plan.assignments()) {
                int columnIndex = input.columnIndex(assignment.columnName());
                Object value = expressions.evaluate(assignment.value(), row, input);
                checkType(input.schema().get(columnIndex), value);
                values.set(columnIndex, value);
            }
            return new Row(values);
        }).toList();
        Table updated = new Table(input.schema(), rows);
        database.replaceTable(plan.tableName(), updated);
        return updated;
    }

    private Table delete(DeletePlan plan, Database database) {
        Table input = database.table(plan.tableName());
        List<Row> rows = input.rows().stream()
                .filter(row -> !matches(plan.where(), row, input)).toList();
        Table updated = new Table(input.schema(), rows);
        database.replaceTable(plan.tableName(), updated);
        return updated;
    }

    /** NULL fits any column type; schema constraints are checked separately. INTEGER takes whole numbers, DOUBLE takes numbers, TEXT takes strings. */
    private void checkType(Column column, Object value) {
        if (NullValue.isNull(value)) return;
        boolean matches = switch (column.type()) {
            case INTEGER -> value instanceof Long;
            case DOUBLE -> value instanceof Double || value instanceof Long;
            case TEXT -> value instanceof String;
        };
        if (!matches) {
            throw new IllegalArgumentException(
                    "Value '" + value + "' does not match " + column.type() + " column " + column.name());
        }
    }

    private boolean matches(java.util.Optional<ExpressionAst> where, Row row, Table input) {
        if (where.isEmpty()) return true;
        Object value = expressions.evaluate(where.get(), row, input);
        if (NullValue.isNull(value)) return false;
        if (!(value instanceof Boolean result)) {
            throw new IllegalArgumentException("WHERE expression must evaluate to boolean");
        }
        return result;
    }

    /** Reads only the rows the index names, one page and slot at a time. */
    private Table indexScan(IndexScanPlan plan, Database database) {
        List<Row> rows = database.index(plan.tableName(), plan.column()).orElseThrow()
                .range(plan.low(), plan.lowInclusive(), plan.high(), plan.highInclusive())
                .stream().map(address -> database.row(plan.tableName(), address)).toList();
        return new Table(database.schema(plan.tableName()), rows);
    }

    private Table filter(FilterPlan plan, Database database) {
        Table input = run(plan.input(), database);
        return new Table(input.schema(), keep(plan.predicate(), input));
    }

    private List<Row> keep(ExpressionAst predicate, Table input) {
        List<Row> rows = new ArrayList<>();
        for (Row row : input.rows()) {
            if (passes(predicate, row, input)) rows.add(row);
        }
        return rows;
    }

    /** TRUE keeps the row; "unknown" (NULL) and FALSE drop it. */
    private boolean passes(ExpressionAst predicate, Row row, Table input) {
        Object value = expressions.evaluate(predicate, row, input);
        if (NullValue.isNull(value)) return false;
        if (!(value instanceof Boolean result)) {
            throw new IllegalArgumentException("WHERE expression must evaluate to boolean");
        }
        return result;
    }

    private Table groupBy(GroupByPlan plan, Database database) {
        Table input = run(plan.input(), database);
        Map<List<Object>, List<Row>> groups = new LinkedHashMap<>();

        for (Row row : input.rows()) {
            List<Object> key = plan.groupBy().stream()
                    .map(expression -> expressions.evaluate(expression, row, input)).toList();
            groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(row);
        }

        // An aggregate query without GROUP BY still returns one row when the input is empty.
        if (plan.groupBy().isEmpty() && groups.isEmpty()) {
            groups.put(List.of(), new ArrayList<>());
        }

        List<Column> schema = new ArrayList<>();
        for (ExpressionAst expression : plan.groupBy()) {
            ColumnAst column = (ColumnAst) expression;
            // Use the qualifier too, so a self-join can group by e.id or m.id.
            Column sourceColumn = input.schema().get(input.columnIndex(column.table(), column.name()));
            schema.add(new Column(column.name(), sourceColumn.type()));
        }
        for (AggregateAst aggregate : plan.aggregates()) {
            schema.add(new Column(aggregate.columnName()));
        }

        List<Row> rows = new ArrayList<>();
        for (Map.Entry<List<Object>, List<Row>> group : groups.entrySet()) {
            List<Object> values = new ArrayList<>(group.getKey());
            for (AggregateAst aggregate : plan.aggregates()) {
                values.add(aggregate(aggregate, group.getValue(), input));
            }
            rows.add(new Row(values));
        }

        return new Table(schema, rows);
    }

    private Object aggregate(AggregateAst aggregate, List<Row> rows, Table input) {
        if (aggregate.function() == AggregateFunction.COUNT
                && aggregate.argument() instanceof ColumnAst column && column.name().equals("*")) {
            return (long) rows.size();
        }

        List<Object> values = new ArrayList<>();
        Set<Object> seen = new HashSet<>();
        for (Row row : rows) {
            Object value = expressions.evaluate(aggregate.argument(), row, input);
            if (NullValue.isNull(value)) continue;
            if (aggregate.distinct()) {
                // Match SQL numeric equality, including mixed integer and decimal values.
                Object key = value instanceof Number number
                        ? new BigDecimal(number.toString()).stripTrailingZeros() : value;
                if (!seen.add(key)) continue;
            }
            values.add(value);
        }

        return switch (aggregate.function()) {
            case COUNT -> (long) values.size();
            case SUM -> sum(values);
            case AVG -> average(values);
            case MIN -> extreme(values, true);
            case MAX -> extreme(values, false);
        };
    }

    private Object sum(List<Object> values) {
        if (values.isEmpty()) return NullValue.INSTANCE;

        BigDecimal total = BigDecimal.ZERO;
        for (Object value : values) {
            if (!(value instanceof Number number)) {
                throw new IllegalArgumentException("SUM requires numeric values");
            }
            total = total.add(new BigDecimal(number.toString()));
        }

        try {
            return total.longValueExact();
        } catch (ArithmeticException e) {
            if (total.stripTrailingZeros().scale() <= 0) return total;
            return total.doubleValue();
        }
    }

    private Object average(List<Object> values) {
        if (values.isEmpty()) return NullValue.INSTANCE;

        BigDecimal total = BigDecimal.ZERO;
        for (Object value : values) {
            if (!(value instanceof Number number)) {
                throw new IllegalArgumentException("AVG requires numeric values");
            }
            total = total.add(new BigDecimal(number.toString()));
        }

        return total.divide(BigDecimal.valueOf(values.size()), MathContext.DECIMAL64).doubleValue();
    }

    private Object extreme(List<Object> values, boolean minimum) {
        if (values.isEmpty()) return NullValue.INSTANCE;

        Object result = values.get(0);
        for (int i = 1; i < values.size(); i++) {
            Object value = values.get(i);
            int comparison = expressions.compare(value, result);
            if ((minimum && comparison < 0) || (!minimum && comparison > 0)) {
                result = value;
            }
        }

        return result;
    }

    private Table sort(SortPlan plan, Database database) {
        if (database.bufferStatistics().isEmpty()) {
            Table input = run(plan.input(), database);
            return sortRows(input, plan, input.rows());
        }
        if (scanOnlyChain(plan.input())) return externalSort(plan, database);
        Table input = run(plan.input(), database);
        return sortRows(input, plan, input.rows());
    }

    private Table sortRows(Table input, SortPlan plan, List<Row> rows) {
        List<Row> sorted = new ArrayList<>(rows);
        sorted.sort((left, right) -> compareRows(left, right, input, plan));
        return new Table(input.schema(), sorted);
    }

    private int compareRows(Row left, Row right, Table input, SortPlan plan) {
        for (OrderByAst orderBy : plan.orderBy()) {
            Object leftValue = expressions.evaluate(orderBy.expression(), left, input);
            Object rightValue = expressions.evaluate(orderBy.expression(), right, input);
            int comparison;
            if (NullValue.isNull(leftValue) || NullValue.isNull(rightValue)) {
                if (NullValue.isNull(leftValue) && NullValue.isNull(rightValue)) comparison = 0;
                else comparison = NullValue.isNull(leftValue) ? -1 : 1;
            } else {
                comparison = expressions.compare(leftValue, rightValue);
            }
            if (comparison != 0) return orderBy.ascending() ? comparison : -comparison;
        }
        return 0;
    }

    private static boolean scanOnlyChain(Plan plan) {
        while (child(plan) != null) plan = child(plan);
        return plan instanceof ScanPlan;
    }

    private Table externalSort(SortPlan plan, Database database) {
        List<Plan> steps = new ArrayList<>();
        Plan node = plan.input();
        while (child(node) != null) {
            steps.add(node);
            node = child(node);
        }
        Collections.reverse(steps);
        Source source = openScan((ScanPlan) node, database);
        List<TablePages.Reference> runs = new ArrayList<>();
        try {
            for (Plan step : steps) source = wrap(step, source);
            Table shape = source.shape();
            List<Row> runRows = new ArrayList<>();
            for (Row row = source.next(); row != null; row = source.next()) {
                runRows.add(row);
                Table candidate = new Table(shape.schema(), runRows);
                if (database.heapPages(candidate) > database.bufferCapacity()) {
                    Row overflow = runRows.remove(runRows.size() - 1);
                    source.release();
                    if (!runRows.isEmpty()) runs.add(writeRun(shape, runRows, plan, database));
                    runRows.clear();
                    runRows.add(overflow);
                }
            }
            if (!runRows.isEmpty()) runs.add(writeRun(shape, runRows, plan, database));
            return mergeRuns(shape, runs, plan, database);
        } finally {
            source.close();
            database.retainTemporary(List.of());
        }
    }

    private TablePages.Reference writeRun(Table shape, List<Row> rows, SortPlan plan, Database database) {
        Table sorted = sortRows(shape, plan, rows);
        return database.writeTemporary(sorted);
    }

    private Table mergeRuns(Table shape, List<TablePages.Reference> runs, SortPlan plan, Database database) {
        try {
            List<Row> rows = new ArrayList<>();
            for (TablePages.Reference run : runs) {
                try (TablePages.Cursor cursor = database.cursor(run)) {
                    boolean hasRight = cursor.advance();
                    int leftIndex = 0;
                    List<Row> merged = new ArrayList<>(rows.size());
                    while (leftIndex < rows.size() && hasRight) {
                        if (compareRows(rows.get(leftIndex), cursor.row(), shape, plan) <= 0) {
                            merged.add(rows.get(leftIndex++));
                        } else {
                            merged.add(cursor.row());
                            hasRight = cursor.advance();
                        }
                    }
                    while (leftIndex < rows.size()) merged.add(rows.get(leftIndex++));
                    while (hasRight) {
                        merged.add(cursor.row());
                        hasRight = cursor.advance();
                    }
                    rows = merged;
                }
            }
            return new Table(shape.schema(), rows);
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to merge temporary sort runs", e);
        }
    }

    private Table project(ProjectPlan plan, Database database) {
        Table input = run(plan.input(), database);
        if (plan.expressions().size() == 1 && plan.expressions().get(0) instanceof ColumnAst column
                && column.name().equals("*")) return input;

        List<Column> schema = plan.expressions().stream().map(e -> projectedColumn(e, input)).toList();
        List<Row> rows = input.rows().stream().map(row -> {
            List<Object> values = plan.expressions().stream()
                    .map(expression -> expressions.evaluate(expression, row, input)).toList();
            return new Row(values);
        }).toList();
        return new Table(schema, rows);
    }

    private Table distinct(DistinctPlan plan, Database database) {
        Table input = run(plan.input(), database);
        List<Row> rows = input.rows().stream().distinct().toList();
        return new Table(input.schema(), rows);
    }

    /** Keeps the first {@code count} rows of the input, in input order. */
    private Table limit(LimitPlan plan, Database database) {
        Table input = run(plan.input(), database);
        List<Row> rows = input.rows().stream().limit(plan.count()).toList();
        return new Table(input.schema(), rows);
    }

    /** Filter, project, and limit directly on a scan. Anything else still goes through {@link #run}. */
    private static boolean streams(Plan plan) {
        if (child(plan) == null) return false;
        while (child(plan) != null) plan = child(plan);
        return plan instanceof ScanPlan;
    }

    private static Plan child(Plan plan) {
        if (plan instanceof FilterPlan filter) return filter.input();
        if (plan instanceof ProjectPlan project) return project.input();
        if (plan instanceof LimitPlan limit) return limit.input();
        return null;
    }

    /** Pulls rows until a limit is met. The result table is built here, for the client. */
    private Table stream(Plan plan, Database database) {
        List<Plan> steps = new ArrayList<>();
        Plan node = plan;
        while (child(node) != null) {
            steps.add(node);
            node = child(node);
        }
        Collections.reverse(steps);
        Source source = openScan((ScanPlan) node, database);
        try {
            for (Plan step : steps) source = wrap(step, source);
            Table shape = source.shape();
            List<Row> rows = new ArrayList<>();
            for (Row row = source.next(); row != null; row = source.next()) rows.add(row);
            return new Table(shape.schema(), rows);
        } finally {
            source.close();
        }
    }

    private Source openScan(ScanPlan scan, Database database) {
        if (database.bufferStatistics().isEmpty()) return new MemorySource(database.table(scan.tableName()));
        return new PageSource(database.cursor(scan.tableName()));
    }

    private Source wrap(Plan step, Source input) {
        if (step instanceof FilterPlan filter) return new FilterSource(input, filter.predicate());
        if (step instanceof ProjectPlan project) return new ProjectSource(input, project);
        return new LimitSource(input, ((LimitPlan) step).count());
    }

    private interface Source extends AutoCloseable {
        Table shape();
        /** The next row, or null when the input is exhausted. */
        Row next();
        default void release() { }
        @Override void close();
    }

    private static final class MemorySource implements Source {
        private final Table table;
        private final Table shape;
        private int index;

        private MemorySource(Table table) {
            this.table = table;
            shape = new Table(table.schema(), List.of());
        }

        @Override public Table shape() { return shape; }

        @Override public Row next() {
            if (index >= table.rows().size()) return null;
            return table.rows().get(index++);
        }

        @Override public void close() { }
    }

    private static final class PageSource implements Source {
        private final TablePages.Cursor cursor;
        private final Table shape;
        private boolean closed;

        private PageSource(TablePages.Cursor cursor) {
            this.cursor = cursor;
            shape = new Table(cursor.schema(), List.of());
        }

        @Override public Table shape() { return shape; }

        @Override public Row next() {
            try {
                return cursor.advance() ? cursor.row() : null;
            } catch (IOException e) {
                throw new UncheckedIOException("Unable to read table pages", e);
            }
        }

        @Override public void close() {
            if (closed) return;
            closed = true;
            cursor.close();
        }

        @Override public void release() { cursor.releaseHeap(); }
    }

    private final class FilterSource implements Source {
        private final Source input;
        private final ExpressionAst predicate;

        private FilterSource(Source input, ExpressionAst predicate) {
            this.input = input;
            this.predicate = predicate;
        }

        @Override public Table shape() { return input.shape(); }

        @Override public Row next() {
            while (true) {
                Row row = input.next();
                if (row == null) return null;
                if (passes(predicate, row, input.shape())) return row;
            }
        }

        @Override public void close() { input.close(); }

        @Override public void release() { input.release(); }
    }

    private final class ProjectSource implements Source {
        private final Source input;
        private final ProjectPlan plan;
        private final boolean identity;
        private final Table shape;

        private ProjectSource(Source input, ProjectPlan plan) {
            this.input = input;
            this.plan = plan;
            identity = plan.expressions().size() == 1 && plan.expressions().get(0) instanceof ColumnAst column
                    && column.name().equals("*");
            if (identity) {
                shape = input.shape();
            } else {
                List<Column> schema = plan.expressions().stream()
                        .map(expression -> projectedColumn(expression, input.shape())).toList();
                shape = new Table(schema, List.of());
            }
        }

        @Override public Table shape() { return shape; }

        @Override public Row next() {
            Row row = input.next();
            if (row == null || identity) return row;
            List<Object> values = plan.expressions().stream()
                    .map(expression -> expressions.evaluate(expression, row, input.shape())).toList();
            return new Row(values);
        }

        @Override public void close() { input.close(); }

        @Override public void release() { input.release(); }
    }

    private static final class LimitSource implements Source {
        private final Source input;
        private long remaining;

        private LimitSource(Source input, long count) {
            this.input = input;
            remaining = count;
        }

        @Override public Table shape() { return input.shape(); }

        @Override public Row next() {
            if (remaining == 0) return null;
            Row row = input.next();
            if (row == null) return null;
            remaining--;
            return row;
        }

        @Override public void close() { input.close(); }
    }

    /** The output column for one select item. An alias names the column and keeps the type of what it wraps. */
    private Column projectedColumn(ExpressionAst expression, Table input) {
        if (expression instanceof dbms.parser.ast.OuterColumnAst column) {
            return outer.get(column.depth() - 1).shape().schema().get(column.index());
        }
        if (expression instanceof AliasAst alias) {
            return new Column(alias.alias(), projectedColumn(alias.expression(), input).type());
        }
        if (expression instanceof ColumnAst column) {
            int index = input.columnIndex(column.table(), column.name());
            return new Column(column.name(), input.schema().get(index).type());
        }
        if (expression instanceof AggregateAst aggregate) return new Column(aggregate.displayName());
        if (expression instanceof LiteralAst literal) return new Column(String.valueOf(literal.value()));

        throw new UnsupportedOperationException("Only columns, literals, and aggregate functions can be projected");
    }

    private Table createIndex(CreateIndexPlan plan, Database database) {
        database.createIndex(plan.name(), plan.tableName(), plan.column(), plan.unique());
        return indexStatus(plan.name(), plan.column());
    }

    private Table dropIndex(DropIndexPlan plan, Database database) {
        return indexStatus(plan.name(), database.dropIndex(plan.name()));
    }

    /** One row naming the index and the column, so the REPL does not print the data table. */
    private Table indexStatus(String name, String column) {
        return new Table(List.of(new Column("index", ColumnType.TEXT), new Column("column", ColumnType.TEXT)),
                List.of(new Row(List.of(name, column))));
    }

    private Table createTable(CreateTablePlan plan, Database database) {
        if (database.hasTable(plan.tableName())) {
            throw new IllegalArgumentException("Table already exists: " + plan.tableName());
        }
        List<Column> schema = plan.columns().stream()
                .map(column -> new Column(column.name(), column.type())).toList();
        Table table = new Table(schema, List.of());
        database.addTable(plan.tableName(), table, plan.constraints());
        return table;
    }

    private Table join(JoinPlan plan, Database database) {
        return switch (plan.method()) {
            case HASH -> hashJoin(plan, database);
            case MERGE -> mergeJoin(plan, database);
            case INDEX_NESTED_LOOP -> indexNestedLoop(plan, database);
            case NESTED_LOOP -> nestedLoop(plan, database);
        };
    }

    private Table nestedLoop(JoinPlan plan, Database database) {
        Table left = qualify(plan.left(), database);
        Table right = qualify(plan.right(), database);
        Table shape = joinedShape(left.schema(), right.schema());
        resolve(plan.condition(), shape);
        Table outer = plan.readLeftFirst() ? left : right;
        Table inner = plan.readLeftFirst() ? right : left;
        boolean keepOuter = preserves(plan.type(), plan.readLeftFirst());
        boolean keepInner = preserves(plan.type(), !plan.readLeftFirst());
        boolean[] innerMatched = new boolean[inner.rows().size()];
        List<Row> rows = new ArrayList<>();
        for (Row outerRow : outer.rows()) {
            boolean outerMatched = false;
            for (int i = 0; i < inner.rows().size(); i++) {
                Row combined = written(plan.readLeftFirst(), outerRow, inner.rows().get(i));
                if (matched(plan.condition(), combined, shape)) {
                    rows.add(combined);
                    outerMatched = true;
                    innerMatched[i] = true;
                }
            }
            if (keepOuter && !outerMatched) rows.add(written(plan.readLeftFirst(), outerRow, nulls(inner)));
        }
        if (keepInner) {
            for (int i = 0; i < innerMatched.length; i++) {
                if (!innerMatched[i]) rows.add(written(plan.readLeftFirst(), nulls(outer), inner.rows().get(i)));
            }
        }
        return new Table(shape.schema(), rows);
    }

    /** True when the written left (or right) input keeps its unmatched rows. */
    private static boolean preserves(JoinType type, boolean leftSide) {
        return leftSide ? type.preservesLeft() : type.preservesRight();
    }

    private static Row nulls(Table table) {
        return new Row(Collections.nCopies(table.schema().size(), NullValue.INSTANCE));
    }

    private Table hashJoin(JoinPlan plan, Database database) {
        Table left = qualify(plan.left(), database);
        Table right = qualify(plan.right(), database);
        Table shape = joinedShape(left.schema(), right.schema());
        resolve(plan.condition(), shape);
        Table build = plan.readLeftFirst() ? left : right;
        Table probe = plan.readLeftFirst() ? right : left;
        boolean keepBuild = preserves(plan.type(), plan.readLeftFirst());
        boolean keepProbe = preserves(plan.type(), !plan.readLeftFirst());
        int buildKey = keyColumn(build, plan.condition());
        int probeKey = keyColumn(probe, plan.condition());
        Map<JoinKey, List<Integer>> buckets = new LinkedHashMap<>();
        for (int i = 0; i < build.rows().size(); i++) {
            Object key = build.rows().get(i).valueAt(buildKey);
            if (NullValue.isNull(key)) continue; // NULL never shares a bucket
            buckets.computeIfAbsent(new JoinKey(key), ignored -> new ArrayList<>()).add(i);
        }
        boolean[] buildMatched = new boolean[build.rows().size()];
        List<Row> rows = new ArrayList<>();
        for (Row row : probe.rows()) {
            boolean probeMatched = false;
            Object key = row.valueAt(probeKey);
            if (!NullValue.isNull(key)) {
                for (int i : buckets.getOrDefault(new JoinKey(key), List.of())) {
                    Row combined = written(plan.readLeftFirst(), build.rows().get(i), row);
                    if (matched(plan.condition(), combined, shape)) {
                        rows.add(combined);
                        probeMatched = true;
                        buildMatched[i] = true;
                    }
                }
            }
            if (keepProbe && !probeMatched) rows.add(written(plan.readLeftFirst(), nulls(build), row));
        }
        if (keepBuild) {
            for (int i = 0; i < buildMatched.length; i++) {
                if (!buildMatched[i]) rows.add(written(plan.readLeftFirst(), build.rows().get(i), nulls(probe)));
            }
        }
        return new Table(shape.schema(), rows);
    }

    private Table mergeJoin(JoinPlan plan, Database database) {
        // Stored table names find the data and indexes. Aliases qualify the columns.
        String leftName = scannedTable(plan.left());
        String rightName = scannedTable(plan.right());
        String leftAlias = scannedAlias(plan.left());
        String rightAlias = scannedAlias(plan.right());

        Table leftRaw = database.table(leftName);
        Table rightRaw = database.table(rightName);

        Table left = new Table(qualifiedNames(leftRaw, leftAlias),
                mergeInput(plan.left(), leftName, leftAlias, leftRaw, rightRaw, plan.condition(), database));
        Table right = new Table(qualifiedNames(rightRaw, rightAlias),
                mergeInput(plan.right(), rightName, rightAlias, rightRaw, leftRaw, plan.condition(), database));

        Table shape = joinedShape(left.schema(), right.schema());
        resolve(plan.condition(), shape);

        int leftKey = keyColumn(left, plan.condition());
        int rightKey = keyColumn(right, plan.condition());

        boolean keepLeft = plan.type().preservesLeft();
        boolean keepRight = plan.type().preservesRight();

        List<Row> rows = new ArrayList<>();
        List<Row> leftRows = left.rows();
        List<Row> rightRows = right.rows();

        int i = 0;
        int j = 0;

        while (i < leftRows.size() && j < rightRows.size()) {
            Object leftValue = leftRows.get(i).valueAt(leftKey);
            Object rightValue = rightRows.get(j).valueAt(rightKey);

            // NULL never matches. Since NULLs sort last, preserve these rows
            // and all remaining rows on that side.
            if (NullValue.isNull(leftValue)) {
                if (keepLeft) {
                    rows.add(written(true, leftRows.get(i), nulls(right)));
                }
                i++;
                continue;
            }

            if (NullValue.isNull(rightValue)) {
                if (keepRight) {
                    rows.add(written(true, nulls(left), rightRows.get(j)));
                }
                j++;
                continue;
            }

            int compared = Values.compare(leftValue, rightValue);

            if (compared < 0) {
                // This left key has no matching right key.
                if (keepLeft) {
                    rows.add(written(true, leftRows.get(i), nulls(right)));
                }
                i++;
            } else if (compared > 0) {
                // This right key has no matching left key.
                if (keepRight) {
                    rows.add(written(true, nulls(left), rightRows.get(j)));
                }
                j++;
            } else {
                // Equal keys: process the entire duplicate-key groups.
                int leftEnd = runEnd(leftRows, leftKey, i);
                int rightEnd = runEnd(rightRows, rightKey, j);

                boolean[] leftMatched = new boolean[leftEnd - i];
                boolean[] rightMatched = new boolean[rightEnd - j];

                for (int leftAt = i; leftAt < leftEnd; leftAt++) {
                    for (int rightAt = j; rightAt < rightEnd; rightAt++) {
                        Row combined = written(true, leftRows.get(leftAt), rightRows.get(rightAt));

                        if (matched(plan.condition(), combined, shape)) {
                            rows.add(combined);
                            leftMatched[leftAt - i] = true;
                            rightMatched[rightAt - j] = true;
                        }
                    }
                }

                // Preserve any rows in the matching-key groups that did not
                // actually satisfy the complete join condition.
                if (keepLeft) {
                    for (int leftAt = i; leftAt < leftEnd; leftAt++) {
                        if (!leftMatched[leftAt - i]) {
                            rows.add(written(true, leftRows.get(leftAt), nulls(right)));
                        }
                    }
                }

                if (keepRight) {
                    for (int rightAt = j; rightAt < rightEnd; rightAt++) {
                        if (!rightMatched[rightAt - j]) {
                            rows.add(written(true, nulls(left), rightRows.get(rightAt)));
                        }
                    }
                }

                i = leftEnd;
                j = rightEnd;
            }
        }

        // Remaining left rows have no possible matches.
        if (keepLeft) {
            while (i < leftRows.size()) {
                rows.add(written(true, leftRows.get(i), nulls(right)));
                i++;
            }
        }

        // Remaining right rows have no possible matches.
        if (keepRight) {
            while (j < rightRows.size()) {
                rows.add(written(true, nulls(left), rightRows.get(j)));
                j++;
            }
        }

        return new Table(shape.schema(), rows);
    }

    /**
     * Rows of one side in join-key order. An index supplies that order. Null keys sort last.
     * {@code tableName} is the stored table (data and index); {@code alias} is its binding in the query.
     */
    private List<Row> mergeInput(Plan side, String tableName, String alias, Table raw, Table other,
                             ExpressionAst condition, Database database) {
        String column = columnFor(alias, raw, other, condition).name();
        List<Row> rows = new ArrayList<>();

        if (database.index(tableName, column).isPresent()) {
            ColumnIndex index = database.index(tableName, column).orElseThrow();
            boolean[] included = new boolean[raw.rows().size()];

            for (RowAddress address : index.addressesInKeyOrder()) {
                rows.add(database.row(tableName, address));
                included[index.rowNumber(address)] = true;
            }

            // Some indexes omit NULL keys. Add any rows not returned by the index.
            // Nulls sort last, so they stay at the end. A non-null row is out of key order.
            int key = raw.columnIndex(column);
            boolean appendedNonNull = false;
            for (int i = 0; i < included.length; i++) {
                if (!included[i]) {
                    Row missing = raw.rows().get(i);
                    rows.add(missing);
                    if (!NullValue.isNull(missing.valueAt(key))) appendedNonNull = true;
                }
            }
            if (appendedNonNull) {
                rows.sort((left, right) -> compareKeys(left.valueAt(key), right.valueAt(key)));
            }
        } else {
            rows.addAll(raw.rows());
            int key = raw.columnIndex(column);
            rows.sort((left, right) -> compareKeys(left.valueAt(key), right.valueAt(key)));
        }

        Table ordered = new Table(raw.schema(), rows);
        if (side instanceof FilterPlan filter) {
            ordered = new Table(ordered.schema(), keep(filter.predicate(), ordered));
        }

        return ordered.qualifiedBy(alias).rows();
    }

    private static int compareKeys(Object left, Object right) {
        boolean leftNull = NullValue.isNull(left);
        boolean rightNull = NullValue.isNull(right);
        if (leftNull || rightNull) return Boolean.compare(leftNull, rightNull);
        return Values.compare(left, right);
    }

    private static int runEnd(List<Row> rows, int key, int start) {
        Object value = rows.get(start).valueAt(key);
        int end = start + 1;
        while (end < rows.size()) {
            Object next = rows.get(end).valueAt(key);
            if (NullValue.isNull(next) || Values.compare(next, value) != 0) break;
            end++;
        }
        return end;
    }

    private Table indexNestedLoop(JoinPlan plan, Database database) {
        Plan outerPlan = plan.readLeftFirst() ? plan.left() : plan.right();
        Plan innerPlan = plan.readLeftFirst() ? plan.right() : plan.left();
        Table outer = qualify(outerPlan, database);
        String innerTable = scannedTable(innerPlan);   // stored table: data and index
        String innerAlias = scannedAlias(innerPlan);   // binding: qualifier in the join condition
        Table innerRaw = database.table(innerTable);
        Table outerRaw = database.table(scannedTable(outerPlan));
        String column = columnFor(innerAlias, innerRaw, outerRaw, plan.condition()).name();
        ColumnIndex index = database.index(innerTable, column).orElseThrow();
        int outerKey = keyColumn(outer, plan.condition());
        List<Column> innerSchema = qualifiedNames(innerRaw, innerAlias);
        List<Column> leftSchema = plan.readLeftFirst() ? outer.schema() : innerSchema;
        List<Column> rightSchema = plan.readLeftFirst() ? innerSchema : outer.schema();
        Table shape = joinedShape(leftSchema, rightSchema);
        resolve(plan.condition(), shape);
        ExpressionAst residual = innerPlan instanceof FilterPlan filter ? filter.predicate() : null;
        boolean keepOuter = preserves(plan.type(), plan.readLeftFirst());
        boolean keepInner = preserves(plan.type(), !plan.readLeftFirst());
        boolean[] innerMatched = new boolean[innerRaw.rows().size()];
        List<Row> rows = new ArrayList<>();
        for (Row outerRow : outer.rows()) {
            boolean outerMatched = false;
            Object key = outerRow.valueAt(outerKey);
            if (!NullValue.isNull(key)) {
                for (RowAddress address : index.range(key, true, key, true)) {
                    Row innerRow = database.row(innerTable, address);
                    if (residual != null && !passes(residual, innerRow, innerRaw)) continue;
                    Row combined = written(plan.readLeftFirst(), outerRow, innerRow);
                    if (matched(plan.condition(), combined, shape)) {
                        rows.add(combined);
                        outerMatched = true;
                        innerMatched[index.rowNumber(address)] = true;
                    }
                }
            }
            if (keepOuter && !outerMatched) rows.add(written(plan.readLeftFirst(), outerRow, nulls(innerRaw)));
        }
        if (keepInner) {
            for (int i = 0; i < innerMatched.length; i++) {
                Row innerRow = innerRaw.rows().get(i);
                if (innerMatched[i] || (residual != null && !passes(residual, innerRow, innerRaw))) continue;
                rows.add(written(plan.readLeftFirst(), nulls(outer), innerRow));
            }
        }
        return new Table(shape.schema(), rows);
    }

    /** Same rename as {@link Table#qualifiedBy}, without copying the rows. */
    private static List<Column> qualifiedNames(Table table, String qualifier) {
        return table.schema().stream()
                .map(column -> new Column(qualifier + "." + column.name(), column.type())).toList();
    }

    private static Table joinedShape(List<Column> left, List<Column> right) {
        List<Column> schema = new ArrayList<>(left);
        schema.addAll(right);
        return new Table(schema, List.of());
    }

    /** A bad ON name fails even when a table is empty. */
    private void resolve(ExpressionAst condition, Table shape) {
        expressions.evaluate(condition, new Row(Collections.nCopies(shape.schema().size(), NullValue.INSTANCE)), shape);
    }

    private boolean matched(ExpressionAst condition, Row row, Table shape) {
        return Boolean.TRUE.equals(expressions.evaluate(condition, row, shape));
    }

    /** Written order is left then right, whichever input was read first. */
    private static Row written(boolean readLeftFirst, Row first, Row second) {
        List<Object> values = new ArrayList<>();
        if (readLeftFirst) {
            values.addAll(first.values());
            values.addAll(second.values());
        } else {
            values.addAll(second.values());
            values.addAll(first.values());
        }
        return new Row(values);
    }

    private int keyColumn(Table qualifiedSide, ExpressionAst condition) {
        BinaryExpressionAst comparison = (BinaryExpressionAst) condition;
        Integer left = columnOn(qualifiedSide, comparison.left());
        Integer right = columnOn(qualifiedSide, comparison.right());
        if (left != null && right == null) return left;
        if (right != null && left == null) return right;
        throw new IllegalArgumentException("Join condition must name one column from each table");
    }

    private Integer columnOn(Table table, ExpressionAst expression) {
        if (!(expression instanceof ColumnAst column)) return null;
        try {
            return table.columnIndex(column.table(), column.name());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** The condition's column that belongs to the binding {@code bindingName} (an alias, or the table name). */
    private ColumnAst columnFor(String bindingName, Table table, Table other, ExpressionAst condition) {
        BinaryExpressionAst comparison = (BinaryExpressionAst) condition;
        if (comparison.left() instanceof ColumnAst left && binds(left, bindingName, table, other)) return left;
        if (comparison.right() instanceof ColumnAst right && binds(right, bindingName, table, other)) return right;
        throw new IllegalArgumentException("Join column is not in table \"" + bindingName + "\"");
    }

    private boolean binds(ColumnAst column, String bindingName, Table table, Table other) {
        if (column.table() != null) return column.table().equalsIgnoreCase(bindingName);
        return hasColumn(table, column.name()) && !hasColumn(other, column.name());
    }

    private boolean hasColumn(Table table, String name) {
        try {
            table.columnIndex(name);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** Runs one join input and qualifies its columns with its alias (or table name when it has none). */
    private Table qualify(Plan side, Database database) {
        Table table = run(side, database);
        String name = scannedAlias(side);
        return name == null ? table : table.qualifiedBy(name);
    }

    /** Scan, index lookup, or a filter over either: the stored table, for data and index lookups. */
    private static String scannedTable(Plan plan) {
        if (plan instanceof ScanPlan scan) return scan.tableName();
        if (plan instanceof IndexScanPlan scan) return scan.tableName();
        if (plan instanceof FilterPlan filter) return scannedTable(filter.input());
        return null;
    }

    /** The same input's binding: its alias, or the table name when it has none. This qualifies its columns. */
    private static String scannedAlias(Plan plan) {
        if (plan instanceof ScanPlan scan) return scan.alias();
        if (plan instanceof IndexScanPlan scan) return scan.tableName();
        if (plan instanceof FilterPlan filter) return scannedAlias(filter.input());
        return null;
    }

    /** Same equality WHERE uses, so 30 and 30.0 share a bucket. NULL is never a key. */
    private static final class JoinKey {
        private final Object value;

        private JoinKey(Object value) { this.value = value; }

        @Override public boolean equals(Object other) {
            return other instanceof JoinKey key && Values.compare(value, key.value) == 0;
        }

        @Override public int hashCode() {
            if (value instanceof Number) return new BigDecimal(value.toString()).stripTrailingZeros().hashCode();
            return value.hashCode();
        }
    }
}
