# fa26-db-practicum-g1

CS 4321 Group 1 database practicum.

## Test and run

```
mvn test
```

Terminal:

```
mvn -q exec:java
mvn -q exec:java -Dexec.args="--csv data/sample-5-ppl.csv"
```

Window:

```
mvn -q exec:java -Dexec.args="--gui"
mvn -q exec:java -Dexec.args="--gui --csv data/sample-5-ppl.csv"
```

Leave off `--csv` and nothing is loaded: there is no `data` table. **Run next** runs the first statement and removes it from the box. **Run all** runs every statement, and after an error leaves only the statements that had not run yet. **Clear** erases the history and puts the database back to the tables loaded at startup. In the terminal, quote paths that contain spaces:

```
IMPORT "data/sample-5-ppl.csv" TO people
EXPORT people TO "data/export.csv"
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

- Load a CSV as table `data` with `--csv`, or into a named table with `IMPORT <csv-path> TO <table>` in the terminal and **Upload CSV** in the window. The terminal leaves an existing table in place; the window asks before replacing it
- Export a table to CSV from the window or with `EXPORT <table> TO <csv-path>`
- `CREATE TABLE name (col type, ...)` registers a new empty table. Types are INTEGER/INT/BIGINT, DOUBLE/FLOAT/REAL, and TEXT/VARCHAR. INSERT and UPDATE reject a value that does not match the column type
- `CREATE INDEX name ON table (column)` stores the name and builds the ordered index immediately. `CREATE UNIQUE INDEX` is the same and rejects a second non-null value of that key. NULL does not match NULL, so several NULL keys are allowed. One column per index. A second index on the same column is an error, and an index name is unique in the database. `DROP INDEX name` removes it. Loading a CSV creates no indexes. A column with mixed types or a non-finite number such as NaN cannot be indexed
- INSERT one or more rows with VALUES, UPDATE matching rows, and DELETE matching rows. INSERT adds the new key to each index. UPDATE moves a key only when that indexed value changed, in the same slot. DELETE leaves the slot in place and skips it, so scans, joins, aggregates, costs, export, and the window no longer return it. A write that puts a mixed value or a non-finite number into an indexed column fails with the same error as CREATE INDEX and keeps the previous rows
- Transactions: BEGIN, then INSERT/UPDATE/DELETE/CREATE TABLE/CREATE INDEX/DROP INDEX, then COMMIT appends a committed record to an in-memory log, or ROLLBACK undoes the changes and logs nothing. ROLLBACK restores the saved slots, index definitions, and index entries. Changes outside a transaction are not logged. A second BEGIN, savepoints, and other transaction forms error

**Queries**

- SELECT columns or `*`, and SELECT DISTINCT
- FROM one table, or an inner join of two named tables on one comparison: `SELECT ... FROM a JOIN b ON a.x = b.y`. The comparison can be `=`, `!=`, `<`, `<=`, `>`, or `>=`. Other joins are rejected
- WHERE with one comparison (`= != > >= < <=`) or a boolean expression (AND/OR/NOT, BETWEEN). NULL makes a comparison unknown and the row is dropped
- Unknown table and column names error before the query runs
- ORDER BY with multiple keys and ASC/DESC
- GROUP BY with COUNT, SUM, AVG, MIN, and MAX, including DISTINCT arguments such as COUNT(DISTINCT city). NULL values are ignored. HAVING filters groups
- LIMIT n (the first n rows)
- A clause this list does not name is an error

**Plans**

- A single-table WHERE uses an index only when that column has one. It can serve `=`, a range, or BETWEEN. AND uses the cheapest such clause and filters the rest. OR, NOT, and `<>` scan
- The planner prices a full scan against an index lookup and runs the cheaper plan. The weights are PostgreSQL's, rescaled so a row costs 1
- EXPLAIN SELECT returns the plan without running the query. A single-table plan is one step per line, with that step's estimated cost
- An equality join is priced as a nested loop and an index nested loop in both read orders, a merge join, and a hash join that builds on the smaller side. A merge reads both sides once. A side is sorted, at `0.25 * rows * log2(rows)`, unless that side has an index on the join key. The hash and merge estimates use the rows after a single-table filter. The estimate shrinks only when the filtered column has an index (`table rows / distinct values`); otherwise it stays at the table size. The cheapest plan runs. A tie between merge and hash runs the merge
- Index nested loop is legal only when the inner join column has an index. `<`, `>`, `<=`, `>=`, and `!=` are nested loop only
- A WHERE predicate that names one table runs on that table before the join. A predicate that names both tables, including an OR across both, stays on the joined rows
- EXPLAIN lists the cheaper nested loop, the cheaper index nested loop, and each other legal join, cheapest first. A tie lists the order that runs. The steps under a join show the cost of one pass and, when a step runs more than once, how many times. The one that runs is marked. The window opens that plan and leaves the others closed. EXPLAIN does not run the candidates
- Join result columns follow the written table order, including when the other table is read first

**REPL**

- Line-oriented REPL

### To-be supported

- OFFSET

### Out of scope for now

- Subqueries, grouping sets/ROLLUP, windows
- UNION, arithmetic, LIKE/IN
- DDL other than CREATE TABLE, CREATE INDEX, and DROP INDEX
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
