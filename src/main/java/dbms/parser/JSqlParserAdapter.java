package dbms.parser;

import dbms.parser.ast.*;
import dbms.data.ColumnType;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.BooleanValue;
import net.sf.jsqlparser.expression.DoubleValue;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.NotExpression;
import net.sf.jsqlparser.expression.NullValue;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.Alias;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.*;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.Commit;
import net.sf.jsqlparser.statement.RollbackStatement;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.create.table.ColDataType;
import net.sf.jsqlparser.statement.create.table.ColumnDefinition;
import net.sf.jsqlparser.statement.create.index.CreateIndex;
import net.sf.jsqlparser.statement.create.table.CreateTable;
import net.sf.jsqlparser.statement.create.table.ForeignKeyIndex;
import dbms.data.TableConstraints;
import net.sf.jsqlparser.statement.create.table.Index;
import net.sf.jsqlparser.statement.drop.Drop;
import net.sf.jsqlparser.statement.ExplainStatement;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.Join;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.update.Update;
import net.sf.jsqlparser.statement.update.UpdateSet;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Locale;

public final class JSqlParserAdapter implements SqlParser {
    private static final Map<Class<? extends Expression>, BinaryOperator> COMPARISONS = Map.of(
            EqualsTo.class, BinaryOperator.EQUAL,
            NotEqualsTo.class, BinaryOperator.NOT_EQUAL,
            GreaterThan.class, BinaryOperator.GREATER_THAN,
            GreaterThanEquals.class, BinaryOperator.GREATER_THAN_OR_EQUAL,
            MinorThan.class, BinaryOperator.LESS_THAN,
            MinorThanEquals.class, BinaryOperator.LESS_THAN_OR_EQUAL);

    @Override public AstNode parse(String sql) {
        // JSqlParser cannot parse BEGIN, so a plain BEGIN is matched before parsing.
        if (sql.strip().matches("(?i)BEGIN\\s*;?")) return new TransactionAst(TransactionCommand.BEGIN);
        try {
            Statement statement = CCJSqlParserUtil.parse(sql);
            if (statement instanceof Commit) return new TransactionAst(TransactionCommand.COMMIT);
            if (statement instanceof RollbackStatement rollback) return rollback(rollback);
            if (statement instanceof CreateTable create) return createTable(create);
            if (statement instanceof CreateIndex create) return createIndex(create);
            if (statement instanceof Drop drop) return dropIndex(drop);

          
            boolean explain = statement instanceof ExplainStatement;

            if (statement instanceof ExplainStatement explanation) {
                if (explanation.getStatement() == null
                        || (explanation.getOptions() != null
                            && !explanation.getOptions().isEmpty())) {
                    throw unsupported("Only EXPLAIN SELECT without options is supported");
                }

                statement = explanation.getStatement();

                if (!(statement instanceof Select)) {
                    throw unsupported("Only EXPLAIN SELECT is supported");
                }
            }

            if (statement instanceof Insert insert) return insert(insert);
            if (statement instanceof Update update) return update(update);
            if (statement instanceof Delete delete) return delete(delete);
            if (!(statement instanceof Select select)) {
                throw unsupported("Unsupported statement: " + statement.getClass().getSimpleName());
            }
            SelectAst query = select(select, explain);
            return explain ? new ExplainAst(query) : query;
        } catch (JSQLParserException e) {
            throw new IllegalArgumentException("Invalid SQL: " + e.getMessage(), e);
        }
    }

    private SelectAst select(Select select, boolean explain) {
            reject(present(select.getWithItemsList()), "WITH");
            PlainSelect plain;
            try {
                plain = select.getPlainSelect();
            } catch (ClassCastException e) {
                throw unsupported("Only simple SELECT statements are supported");
            }
            if (plain == null || !(plain.getFromItem() instanceof Table table)) {
                throw unsupported("SELECT must read from one named table");
            }
            if (plain.getGroupBy() != null && (plain.getGroupBy().isMysqlWithRollup()
                    || (plain.getGroupBy().getGroupingSets() != null
                    && !plain.getGroupBy().getGroupingSets().isEmpty()))) {
                throw unsupported("GROUPING SETS and ROLLUP are not supported");
            }
            Optional<JoinAst> join = plain.getJoins() == null
                    ? Optional.empty() : Optional.of(joinOf(table, plain.getJoins()));
            if (explain && (plain.getOrderByElements() != null || plain.getLimit() != null)) {
                throw unsupported("Only EXPLAIN SELECT without ORDER BY or LIMIT is supported");
            }
            if (plain.getDistinct() != null && plain.getDistinct().getOnSelectItems() != null) {
                throw unsupported("DISTINCT ON is not supported");
            }
            if (plain.getOffset() != null || plain.getFetch() != null) {
                throw unsupported("OFFSET and FETCH are not supported");
            }
            List<ExpressionAst> selections = new ArrayList<>();
            for (SelectItem<?> item : plain.getSelectItems()) {
                Expression expression = item.getExpression();
                if (join.isPresent() && expression instanceof AllTableColumns) {
                    throw unsupported("table.* is not supported in joins");
                }
                ExpressionAst selection = expression instanceof AllColumns ? new ColumnAst("*") : expression(expression);
                if (item.getAlias() != null) selection = new AliasAst(selection, item.getAlias().getName());
                selections.add(selection);
            }
            List<ExpressionAst> groupBy = new ArrayList<>();
            if (plain.getGroupBy() != null && plain.getGroupBy().getGroupByExpressionList() != null) {
                for (Object item : plain.getGroupBy().getGroupByExpressionList()) {
                    if (!(item instanceof Expression groupExpression)) {
                        throw unsupported("Unsupported GROUP BY expression");
                    }
                    groupBy.add(expression(groupExpression));
                }
            }

            Optional<ExpressionAst> where = Optional.ofNullable(plain.getWhere()).map(this::expression);
            if (where.isPresent() && containsAggregate(where.get())) {
                throw unsupported("Aggregate functions are not allowed in WHERE");
            }
            if (groupBy.stream().anyMatch(this::containsAggregate)) {
                throw unsupported("Aggregate functions are not allowed in GROUP BY");
            }
            List<OrderByAst> orderBy = new ArrayList<>();
            if (plain.getOrderByElements() != null) {
                for (OrderByElement item : plain.getOrderByElements()) {
                    orderBy.add(new OrderByAst(
                            expression(item.getExpression()),
                            item.isAsc()
                    ));
                }
            }
            Optional<ExpressionAst> having = Optional.ofNullable(plain.getHaving()).map(this::expression);
            SelectAst query = new SelectAst(table.getName(), selections, join, 
                    where, orderBy,
                    Optional.ofNullable(plain.getLimit()).map(this::limit),
                    plain.getDistinct() != null, groupBy, having,
                    Optional.ofNullable(table.getAlias()).map(Alias::getName));
            return query;
    }

    private ExpressionAst expression(Expression expression) {
        if (expression instanceof ParenthesedExpressionList<?> list && list.size() == 1) {
            return expression(list.get(0));
        }
        if (expression instanceof InExpression in) {
            if (!(in.getRightExpression() instanceof Select query)) {
                throw unsupported("IN requires a SELECT subquery");
            }
            return new SubqueryAst(expression(in.getLeftExpression()), select(query, false), in.isNot());
        }
        if (expression instanceof ExistsExpression exists) {
            if (!(exists.getRightExpression() instanceof Select query)) {
                throw unsupported("EXISTS requires a SELECT subquery");
            }
            return new SubqueryAst(null, select(query, false), exists.isNot());
        }
        if (expression instanceof Column column) {
            String table = column.getTable() == null ? null : column.getTable().getName();
            return new ColumnAst(table, column.getColumnName());
        }
        if (expression instanceof LongValue value) return new LiteralAst(value.getValue());
        if (expression instanceof DoubleValue value) return new LiteralAst(value.getValue());
        if (expression instanceof StringValue value) return new LiteralAst(value.getValue());
        if (expression instanceof Function function) return aggregate(function);
        if (expression instanceof BooleanValue value) return new LiteralAst(value.getValue());
        if (expression instanceof NullValue) return new LiteralAst(dbms.data.NullValue.INSTANCE);
        if (expression instanceof NotExpression not) return new NotExpressionAst(expression(not.getExpression()));
        if (expression instanceof Between between) return between(between);
        BinaryOperator comparison = COMPARISONS.get(expression.getClass());
        if (comparison != null) return binary((BinaryExpression) expression, comparison);
        if (expression instanceof AndExpression and) return booleanExpression(and, BooleanOperator.AND);
        if (expression instanceof OrExpression or) return booleanExpression(or, BooleanOperator.OR);
        if (expression instanceof IsNullExpression isNull) return new IsNullAst(expression(isNull.getLeftExpression()), isNull.isNot());
        throw unsupported("Unsupported expression: " + expression);
    }

    private InsertAst insert(Insert insert) {
        if (insert.getTable() == null
                || !(insert.getSelect() instanceof net.sf.jsqlparser.statement.select.Values valuesClause)) {
            throw unsupported("Only INSERT INTO ... VALUES is supported");
        }
        reject(insert.isOnlyDefaultValues(), "DEFAULT VALUES");
        reject(insert.isModifierIgnore(), "INSERT IGNORE");
        reject(insert.isOverwrite(), "INSERT OVERWRITE");
        reject(insert.getConflictAction() != null || insert.getConflictTarget() != null, "ON CONFLICT");
        reject(insert.getReturningClause() != null, "RETURNING");
        reject(insert.getOutputClause() != null, "OUTPUT");
        reject(insert.getOracleHint() != null, "an Oracle hint");
        reject(present(insert.getPartitions()), "PARTITION");
        reject(present(insert.getWithItemsList()), "WITH");
        reject(present(insert.getDuplicateUpdateSets()), "ON DUPLICATE KEY UPDATE");
        reject(present(insert.getSetUpdateSets()), "INSERT SET");
        List<?> parsedValues = valuesClause.getExpressions();
        List<List<?>> parsedRows = new ArrayList<>();
        if (parsedValues.stream().allMatch(ParenthesedExpressionList.class::isInstance)) {
            for (Object parsedValue : parsedValues) {
                parsedRows.add((ParenthesedExpressionList<?>) parsedValue);
            }
        } else {
            parsedRows.add(parsedValues);
        }
        if (parsedRows.isEmpty()) throw unsupported("INSERT requires at least one VALUES row");
        List<List<ExpressionAst>> rows = parsedRows.stream().map(parsedRow -> parsedRow.stream().map(value -> {
            if (!(value instanceof Expression sqlExpression)) {
                throw unsupported("Unsupported INSERT value: " + value);
            }
            ExpressionAst parsed = expression(sqlExpression);
            if (!(parsed instanceof LiteralAst)) throw unsupported("INSERT values must be literals");
            return parsed;
        }).toList()).toList();
        List<String> columns = insert.getColumns() == null ? List.of()
                : insert.getColumns().stream().map(net.sf.jsqlparser.schema.Column::getColumnName).toList();
        return new InsertAst(insert.getTable().getName(), columns, rows);
    }

    private UpdateAst update(Update update) {
        if (update.getTable() == null) {
            throw unsupported("Only UPDATE table SET assignments with an optional WHERE is supported");
        }
        reject(update.getFromItem() != null, "UPDATE FROM");
        reject(present(update.getJoins()) || present(update.getStartJoins()), "JOIN");
        reject(update.getLimit() != null, "LIMIT");
        reject(present(update.getOrderByElements()), "ORDER BY");
        reject(update.getReturningClause() != null, "RETURNING");
        reject(update.getOutputClause() != null, "OUTPUT");
        reject(present(update.getWithItemsList()), "WITH");
        reject(update.getPreferringClause() != null, "PREFERRING");
        reject(update.getOracleHint() != null, "an Oracle hint");
        List<AssignmentAst> assignments = new ArrayList<>();
        for (UpdateSet set : update.getUpdateSets()) {
            if (set.getColumns().size() != set.getValues().size()) {
                throw unsupported("UPDATE assignment counts do not match");
            }
            for (int i = 0; i < set.getColumns().size(); i++) {
                assignments.add(new AssignmentAst(set.getColumn(i).getColumnName(),
                        expression(set.getValue(i))));
            }
        }
        if (assignments.isEmpty()) throw unsupported("UPDATE requires at least one assignment");
        return new UpdateAst(update.getTable().getName(), assignments,
                Optional.ofNullable(update.getWhere()).map(this::expression));
    }

    private DeleteAst delete(Delete delete) {
        if (delete.getTable() == null) {
            throw unsupported("Only DELETE FROM table with an optional WHERE is supported");
        }
        reject(delete.getTables() != null && delete.getTables().size() > 1, "DELETE from multiple tables");
        reject(present(delete.getUsingList()), "USING");
        reject(present(delete.getJoins()), "JOIN");
        reject(delete.getLimit() != null, "LIMIT");
        reject(present(delete.getOrderByElements()), "ORDER BY");
        reject(delete.getReturningClause() != null, "RETURNING");
        reject(delete.getOutputClause() != null, "OUTPUT");
        reject(present(delete.getWithItemsList()), "WITH");
        reject(delete.getPreferringClause() != null, "PREFERRING");
        reject(delete.getOracleHint() != null, "an Oracle hint");
        return new DeleteAst(delete.getTable().getName(),
                Optional.ofNullable(delete.getWhere()).map(this::expression));
    }

    /** Accepts only a plain {@code ROLLBACK}; the other forms JSqlParser reads as a rollback are rejected. */
    private TransactionAst rollback(RollbackStatement rollback) {
        reject(rollback.isUsingWorkKeyword(), "ROLLBACK WORK");
        reject(rollback.getSavepointName() != null, "ROLLBACK TO SAVEPOINT");
        reject(rollback.getForceDistributedTransactionIdentifier() != null, "ROLLBACK FORCE");
        return new TransactionAst(TransactionCommand.ROLLBACK);
    }

    /** Returns the row count of a plain {@code LIMIT n}; rejects offsets, non-literals, and values beyond a long. */
    private long limit(Limit limit) {
        if (limit.getOffset() != null) { // MySQL-style LIMIT offset, count
            throw unsupported("OFFSET and FETCH are not supported");
        }
        if (limit.getByExpressions() != null || !(limit.getRowCount() instanceof LongValue value)) {
            throw unsupported("LIMIT must be a non-negative integer literal");
        }
        try {
            return value.getValue();
        } catch (NumberFormatException e) {
            throw unsupported("LIMIT is too large: " + value.getStringValue());
        }
    }

    private JoinAst joinOf(Table left, List<Join> joins) {
        if (joins.size() != 1) throw unsupported("Only a single join is supported");
        Join join = joins.get(0);
        if (join.isSimple()) throw unsupported("Comma joins are not supported; use JOIN ... ON");
        JoinType type = join.isLeft() ? JoinType.LEFT
                : join.isRight() ? JoinType.RIGHT
                : join.isFull() ? JoinType.FULL
                : JoinType.INNER;
        boolean plain = !join.isSemi() && !join.isStraight() && !join.isApply() && !join.isGlobal()
            && !join.isWindowJoin() && join.getJoinHint() == null
            && !join.isNatural() && !join.isCross();
        if (type == JoinType.INNER) plain = plain && join.isInnerJoin();
        if (!plain) {
            throw unsupported("Only [INNER], LEFT [OUTER], RIGHT [OUTER], FULL [OUTER] JOIN ... ON is supported, got: " + join);
        }
        reject(present(join.getUsingColumns()), "JOIN ... USING");
        if (!(join.getRightItem() instanceof Table right)) {
            throw unsupported("JOIN must read from a named table");
        }
        // reject(left.getAlias() != null || right.getAlias() != null, "Table aliases in joins");
        // reject(left.getName().equalsIgnoreCase(right.getName()), "Self-joins");
        String leftBinding = left.getAlias() != null ? left.getAlias().getName() : left.getName();
        String rightBinding = right.getAlias() != null ? right.getAlias().getName() : right.getName();
        if (leftBinding.equalsIgnoreCase(rightBinding)) {
            throw unsupported("Duplicate table name or alias \"" + rightBinding
                    + "\"; give each side of a join a distinct alias");
        }
        if (join.getOnExpressions().size() != 1) {
            throw unsupported("JOIN requires exactly one ON condition");
        }
        ExpressionAst condition = expression(join.getOnExpressions().iterator().next());
        if (!(condition instanceof BinaryExpressionAst comparison)
                || !(comparison.left() instanceof ColumnAst)
                || !(comparison.right() instanceof ColumnAst)) {
            throw unsupported("JOIN ON must be one comparison between two columns");
        }
        return new JoinAst(right.getName(), condition, type, Optional.ofNullable(right.getAlias()).map(Alias::getName));
    }

    private ExpressionAst aggregate(Function function) {
        AggregateFunction aggregateFunction;
        try {
            aggregateFunction = AggregateFunction.valueOf(
                    function.getName().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw unsupported("Unsupported function: " + function.getName());
        }
        ExpressionAst argument;
        boolean countStar = function.getParameters() != null
                && function.getParameters().size() == 1
                && function.getParameters().get(0) instanceof AllColumns;
        if (function.isAllColumns() || countStar) {
            if (function.isDistinct()) {
                throw unsupported("DISTINCT aggregate arguments cannot use *");
            }
            if (aggregateFunction != AggregateFunction.COUNT) {
                throw unsupported("Only COUNT(*) may use *");
            }
            argument = new ColumnAst("*");
        } else {
            if (function.getParameters() == null
                    || function.getParameters().size() != 1) {
                throw unsupported(aggregateFunction + " requires exactly one argument");
            }
            argument = expression(function.getParameters().get(0));
            if (containsAggregate(argument)) {
                throw unsupported("Nested aggregate functions are not supported");
            }

            if (argument instanceof ColumnAst column && column.name().equals("*")) {
                throw unsupported("Only COUNT(*) may use *");
            }
        }
        return new AggregateAst(aggregateFunction, argument, function.isDistinct());
    }

    private boolean containsAggregate(ExpressionAst expression) {
        if (expression instanceof SubqueryAst sub) {
            return sub.operand() != null && containsAggregate(sub.operand());
        }
        if (expression instanceof AggregateAst) return true;

        if (expression instanceof BinaryExpressionAst binary) {
            return containsAggregate(binary.left()) || containsAggregate(binary.right());
        }
        if (expression instanceof BooleanExpressionAst bool) {
            return containsAggregate(bool.left()) || containsAggregate(bool.right());
        }
        if (expression instanceof NotExpressionAst not) {
            return containsAggregate(not.expression());
        }
        if (expression instanceof IsNullAst isNull) {
            return containsAggregate(isNull.operand());
        }
        if (expression instanceof BetweenExpressionAst between) {
            return containsAggregate(between.value()) || containsAggregate(between.low())
                    || containsAggregate(between.high());
        }
        return false;
    }
  
    private AstNode createTable(CreateTable create) {
        if (create.isIfNotExists() || create.getSelect() != null || create.getColumnDefinitions() == null) {
            throw unsupported("Only CREATE TABLE name (column type, ...) is supported");
        }
        List<ColumnDefinitionAst> columns = new ArrayList<>();
        List<String> primary = new ArrayList<>();
        List<String> notNull = new ArrayList<>();
        List<TableConstraints.ForeignKey> foreign = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (ColumnDefinition definition : create.getColumnDefinitions()) {
            List<String> specs = definition.getColumnSpecs();
            if (specs != null) {
                specs = new ArrayList<>(specs);
                for (int i = 0; i + 1 < specs.size(); i++) {
                    if (specs.get(i).equalsIgnoreCase("NOT") && specs.get(i + 1).equalsIgnoreCase("NULL")) {
                        notNull.add(definition.getColumnName());
                        specs.subList(i, i + 2).clear();
                        break;
                    }
                }
            }
            if (specs != null && !specs.isEmpty()) {
                if (specs.size() == 2 && specs.get(0).equalsIgnoreCase("PRIMARY")
                        && specs.get(1).equalsIgnoreCase("KEY")) {
                    if (!primary.isEmpty()) throw unsupported("Only one primary key is allowed");
                    primary.add(definition.getColumnName());
                } else if (specs.get(0).equalsIgnoreCase("REFERENCES")) {
                    // Reuse the table-constraint parser for the inline REFERENCES clause.
                    String clause = String.join(" ", specs);
                    CreateTableAst parsed = (CreateTableAst) parse("CREATE TABLE inline_key ("
                            + definition.getColumnName() + " INT, FOREIGN KEY ("
                            + definition.getColumnName() + ") " + clause + ")");
                    foreign.addAll(parsed.constraints().foreignKeys());
                } else throw unsupported("Unsupported column constraint");
            }
            ColDataType type = definition.getColDataType();
            if (type.getArgumentsStringList() != null) {
                throw unsupported("Type parameters such as lengths are not supported");
            }
            String name = definition.getColumnName();
            if (!names.add(name.toLowerCase())) throw unsupported("Duplicate column: " + name);
            columns.add(new ColumnDefinitionAst(name, columnType(type.getDataType())));
        }
        if (create.getIndexes() != null) {
            for (Index index : create.getIndexes()) {
                if (present(index.getIndexSpec()) || index.getUsing() != null
                        || index.getColumns() == null || index.getColumns().stream()
                        .anyMatch(column -> present(column.getParams()))) {
                    throw unsupported("Unsupported key options");
                }
                if (index instanceof ForeignKeyIndex key) {
                    if (key.getOnDeleteReferenceOption() != null || key.getOnUpdateReferenceOption() != null
                            || key.getTable().getSchemaName() != null
                            || key.getReferencedColumnNames() == null || key.getReferencedColumnNames().isEmpty()) {
                        throw unsupported("Foreign key actions are not supported");
                    }
                    foreign.add(new TableConstraints.ForeignKey(key.getColumnsNames(),
                            key.getTable().getName(), key.getReferencedColumnNames()));
                } else if ("PRIMARY KEY".equalsIgnoreCase(index.getType())) {
                    if (!primary.isEmpty()) throw unsupported("Only one primary key is allowed");
                    primary.addAll(index.getColumnsNames());
                } else throw unsupported("Only PRIMARY KEY and FOREIGN KEY constraints are supported");
            }
        }
        return new CreateTableAst(create.getTable().getName(), columns, new TableConstraints(primary, foreign, notNull));
    }

    private AstNode createIndex(CreateIndex create) {
        Index index = create.getIndex();
        boolean unique = index != null && "UNIQUE".equalsIgnoreCase(index.getType());
        boolean plain = index != null
                && !create.isUsingIfNotExists()
                && (index.getType() == null || unique)
                && index.getUsing() == null
                && !present(create.getTailParameters())
                && !present(index.getIndexSpec())
                && create.getTable().getSchemaName() == null
                && index.getNameParts().size() == 1
                && index.getColumns() != null
                && index.getColumns().size() == 1
                && !present(index.getColumns().get(0).getParams());
        if (!plain) throw unsupported("Only CREATE INDEX name ON table (column) is supported");
        return new CreateIndexAst(index.getName(), create.getTable().getName(),
                index.getColumns().get(0).getColumnName(), unique);
    }

    private AstNode dropIndex(Drop drop) {
        boolean plain = "INDEX".equalsIgnoreCase(drop.getType())
                && !drop.isIfExists()
                && !drop.isMaterialized()
                && !drop.isUsingTemporary()
                && !present(drop.getParameters())
                && drop.getName() != null
                && drop.getName().getSchemaName() == null;
        if (!plain) throw unsupported("Only DROP INDEX name is supported");
        return new DropIndexAst(drop.getName().getName());
    }

    private ColumnType columnType(String dataType) {
        return switch (dataType.toUpperCase()) {
            case "INT", "INTEGER", "BIGINT" -> ColumnType.INTEGER;
            case "DOUBLE", "FLOAT", "REAL" -> ColumnType.DOUBLE;
            case "VARCHAR", "TEXT" -> ColumnType.TEXT;
            default -> throw unsupported("Unsupported column type: " + dataType);
        };
    }

    private ExpressionAst binary(BinaryExpression expression, BinaryOperator operator) {
        return new BinaryExpressionAst(expression(expression.getLeftExpression()), operator,
                expression(expression.getRightExpression()));
    }

    private ExpressionAst booleanExpression(BinaryExpression expression, BooleanOperator operator) {
        return new BooleanExpressionAst(expression(expression.getLeftExpression()), operator,
                expression(expression.getRightExpression()));
    }

    private ExpressionAst between(Between between) {
        BetweenExpressionAst range = new BetweenExpressionAst(expression(between.getLeftExpression()),
                expression(between.getBetweenExpressionStart()),
                expression(between.getBetweenExpressionEnd()));
        return between.isNot() ? new NotExpressionAst(range) : range;
    }

    private void reject(boolean present, String clause) {
        if (present) throw unsupported(clause + " is not supported");
    }

    private static boolean present(List<?> values) {
        return values != null && !values.isEmpty();
    }

    private IllegalArgumentException unsupported(String message) {
        return new IllegalArgumentException(message);
    }
}
