# fa26-db-practicum-g1

CS 4321 Group 1 database practicum.

## Test and run

```
mvn test
```

Terminal:

```
mvn -q exec:java -Dexec.args="--csv data/sample-5-ppl.csv"
```

Window:

```
mvn -q exec:java -Dexec.args="--gui --csv data/sample-5-ppl.csv"
```

`--index lazy` is the default: a column's index is built on its first lookup. `--index all` builds every index when the table is loaded. `--index none` always scans.

In the GUI, select **Export table to CSV** and choose the table and destination file. In the terminal REPL, use `EXPORT <table> TO <csv-path>`; quote paths containing spaces:

```
EXPORT data TO "data/export.csv"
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

**Tables**

- Load one CSV as table `data`
- Export a table to CSV from the GUI or with the `EXPORT` REPL command
- `CREATE TABLE name (col type, ...)` registers a new empty table. Types are INTEGER/INT/BIGINT, DOUBLE/FLOAT/REAL, and TEXT/VARCHAR. INSERT and UPDATE reject a value that does not match the column type
- INSERT one or more rows with VALUES, UPDATE matching rows, and DELETE matching rows
- Transactions: BEGIN, then INSERT/UPDATE/DELETE/CREATE TABLE, then COMMIT appends a committed record to an in-memory log, or ROLLBACK undoes the changes and logs nothing. Changes outside a transaction are not logged. A second BEGIN, savepoints, and other transaction forms error

**Queries**

- SELECT columns or `*`, and SELECT DISTINCT
- FROM one table, or an inner equi-join of two named tables: `SELECT ... FROM a JOIN b ON a.x = b.y`. Other joins are rejected
- WHERE with one comparison (`= != > >= < <=`) or a boolean expression (AND/OR/NOT, BETWEEN). NULL makes a comparison unknown and the row is dropped
- Unknown table and column names error before the query runs
- ORDER BY with multiple keys and ASC/DESC
- GROUP BY with COUNT, SUM, AVG, MIN, and MAX, including DISTINCT arguments such as COUNT(DISTINCT city). NULL values are ignored. HAVING filters groups
- LIMIT n (the first n rows)
- A clause this list does not name is an error

**Plans**

- One ordered index per column. It can serve one WHERE clause that is `=`, a range, or BETWEEN. AND uses the cheapest such clause and filters the rest. OR, NOT, and `<>` scan
- The planner prices a full scan against an index lookup and runs the cheaper plan. The weights are PostgreSQL's, rescaled so a row costs 1. `--index none` forces the scan
- EXPLAIN SELECT returns the plan without running the query, one step per line, with that estimated cost

**REPL**

- Line-oriented REPL

### To-be supported

- OFFSET

### Out of scope for now

- Subqueries, grouping sets/ROLLUP, windows
- UNION, arithmetic, LIKE/IN
- DDL other than CREATE TABLE
- CREATE TABLE extras: constraints, type lengths like VARCHAR(20), IF NOT EXISTS, AS SELECT
- Persistence

## Sample datasets

Two CSV files in the `data` directory can be loaded as the `data` table. 
Use the small one (`data/sample-5-ppl.csv`) to try a query. 
Use the large one (`data/sample-300k-evs.csv`) when the query should read hundreds of thousands of rows.

### Small one: Five people

`data/sample-5-ppl.csv` is in git.

```
mvn -q exec:java -Dexec.args="--csv data/sample-5-ppl.csv"
```

### 300,000 electric vehicles

`data/sample-300k-evs.csv` needs to be downloaded locally from the web via `sh scripts/download-sample-300k-evs.sh`.

```
mvn -q exec:java -Dexec.args="--csv data/sample-300k-evs.csv"
```
