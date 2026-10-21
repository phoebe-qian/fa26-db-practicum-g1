# fa26-db-practicum-g1

CS 4321 Group 1 database practicum.

## Test and run

```
mvn test
```

Terminal:

```
mvn -q exec:java -Dexec.args="--csv data/sample.csv"
```

Window:

```
mvn -q exec:java -Dexec.args="--gui --csv data/sample.csv"
```

## Issues, branches, and PRs

Name your branch `GitHubUsername/feature-short-name` when working on your issue (ex: `PeterFavero/boolean-where`).

Start your PR with `Closes #x` and leave the issue open. 
- Do not close it yourself when you open the PR.
- Close it manually only if it is dropped from scope.
- An issue counts as closed only after its PR is merged, which GitHub does automatically.

Once your PR is ready, ping Slack so people can review and merge it. 
- You should not merge your own feature-scoped PR.
- Your PRs should be merged before the Friday class meeting at 11:15 AM.

Capability changes and progress should be called out and demonstrated in the PR. A capability PR is complete only when it shows the behavior the issue describes, and `mvn test` asserts that behavior. At minimum:
- For a new clause, show a query that uses it and the rows it returns. Check the behavior, not just the parser.
- For a change to stored data, show the statement and a later query that shows what was stored.
- For a performance change, show the stopwatch time before and after on a real query. `mvn test` should still only check the rows.
- For `EXPLAIN`, show the plan.
- For a cost change, show which plan was chosen, not only a number.
- For a transaction, show the committed record, and no committed record after `ROLLBACK`.

Unless the issue says otherwise, "support this" means the database does it, not that one layer stores it while the rest ignores it or rejects it.

## Features

### Currently supported

- Load one CSV as table data
- CREATE TABLE name (col type, ...) registers a new empty table that can be queried; types are INTEGER/INT/BIGINT, DOUBLE/FLOAT/REAL, TEXT/VARCHAR, and INSERT and UPDATE reject a value that does not match the column type
- SELECT columns or *
- SELECT DISTINCT columns or *
- FROM one table
- WHERE with a single comparison (= != > >= < <=); NULL makes the comparison unknown and the row is dropped
- Boolean WHERE (AND/OR/NOT, BETWEEN); NULL is unknown
- Unknown table and column names error before the query runs, on empty and non-empty tables
- LIMIT n (first n rows)
- EXPLAIN SELECT returns the plan without executing the query
- INSERT one or more rows with VALUES, UPDATE matching rows, and DELETE matching rows
- ORDER BY with multiple sort keys and ASC/DESC
- GROUP BY with COUNT, SUM, AVG, MIN, and MAX; HAVING filters groups
- Transaction logging: BEGIN, then INSERT/UPDATE/DELETE/CREATE TABLE changes, then COMMIT appends a committed record to an in-memory log, or ROLLBACK undoes the changes and logs nothing; changes outside a transaction are not logged; a second BEGIN, savepoints, and other transaction forms error
- DISTINCT arguments in COUNT, SUM, AVG, MIN, and MAX (for example, COUNT(DISTINCT city)); NULL values are ignored
- Line-oriented REPL
- Unsupported clauses below error instead of running wrong

### To-be supported

- EXPLAIN with cost estimates (after Planner cost estimates #27)
- OFFSET

### Out of scope for now

- Joins, subqueries, grouping sets/ROLLUP, windows
- UNION, arithmetic, LIKE/IN
- DDL other than CREATE TABLE
- CREATE TABLE extras: constraints, type lengths like VARCHAR(20), IF NOT EXISTS, AS SELECT
- Persistence
