# Project Progress

## Entry Point and CLI

`src/main/java/Main.java` remains in its original location and default package. It:

- accepts a CSV path with `--csv <path>`;
- loads that file once as the in-memory table `data`;
- runs a line-oriented SQL REPL;
- passes each query through parser, planner, and evaluator;
- prints results and supports `exit` and `quit`.

The REPL currently expects one complete SQL statement per line.

## Data

Location: `src/main/java/edu/cornell/cs4321/dbms/data`

- `Database` stores named in-memory tables and performs case-insensitive table lookup.
- `Table` is an immutable schema-and-rows record and validates row widths.
- `Row` is an immutable record of values.
- `Column` is an immutable record containing a column name.
- `CsvLoader` isolates CSV parsing through Apache Commons CSV. The header becomes the schema, and values are inferred as `Long`, `Double`, or `String`.

There is no persistence, schema type metadata, explicit null handling, or configurable CSV dialect yet.

## Parser and AST

Location: `src/main/java/edu/cornell/cs4321/dbms/parser`

- `SqlParser` defines the parser boundary with `AstNode parse(String sql)`.
- `JSqlParserAdapter` converts JSqlParser objects into project-owned AST objects.
- No JSqlParser types are exposed to the planner or evaluator.

Location: `src/main/java/edu/cornell/cs4321/dbms/parser/ast`

- `AstNode` and `ExpressionAst` are sealed interfaces.
- `SelectAst` represents a table, selected expressions, and an optional predicate.
- `ColumnAst`, `LiteralAst`, and `BinaryExpressionAst` form the initial expression hierarchy.
- `BinaryOperator` contains equality and ordering comparisons.
- `SELECT`, one named `FROM` table, column or wildcard projection, and a single comparison expression are supported.

Joins, logical operators, arithmetic, aggregation, grouping, subqueries, and other SQL statement types are not supported.

## Planner and Plans

Location: `src/main/java/edu/cornell/cs4321/dbms/planner`

- `Planner` defines `Plan plan(AstNode ast)`.
- `SimplePlanner` builds a direct, unoptimized execution tree.

Location: `src/main/java/edu/cornell/cs4321/dbms/planner/plan`

- `Plan` is a sealed interface.
- `ScanPlan` identifies the source table.
- `FilterPlan` wraps an input plan and predicate.
- `ProjectPlan` wraps an input plan and selected expressions.

For example, `SELECT * FROM data WHERE age > 21` becomes `ProjectPlan(FilterPlan(ScanPlan))`.

There is no validation against the database schema, cost model, or optimizer.

## Evaluator

Location: `src/main/java/edu/cornell/cs4321/dbms/evaluator`

- `Evaluator` defines `Table evaluate(Plan plan, Database database)`.
- `SimpleEvaluator` recursively executes scan, filter, and project plans.
- `ExpressionEvaluator` resolves columns and literals and evaluates the six comparison operators.
- Numeric comparison works across numeric value types; string comparison is lexicographic.
- `SELECT * FROM data WHERE age > 21` executes end-to-end.

Projection currently supports columns or `*`. SQL null semantics, boolean composition, aliases, expression output names, and richer coercion are not implemented.

## Tests

Location: `src/test/java/edu/cornell/cs4321/dbms`

- `ParserPlannerTest` verifies the AST and plan shape for `SELECT * FROM data WHERE age > 21;`.
- `EvaluatorTest` verifies that the same query filters an in-memory table correctly.

The current test suite passes with `mvn test`.

## Build

The project uses Maven and Java 17. `pom.xml` includes:

- JSqlParser for SQL parsing;
- Apache Commons CSV for CSV loading;
- JUnit Jupiter and Maven Surefire for tests.

## Next Small Steps

The initial target query already runs end-to-end. The next smallest hardening step is to add a temporary-file integration test that loads an actual CSV through `CsvLoader`, runs the full parser-planner-evaluator pipeline, and verifies the printed table. After that, parser validation should explicitly reject every unsupported `SELECT` feature such as ordering, limits, aliases, and distinct projection.
