# fa26-db-practicum-g1

CS 4321 Group 1 database practicum.

## Quickstart

Install Java 17 (JDK) and Maven, then open a terminal in the repository root (the directory containing pom.xml).

Launch the GUI with the bundled five-person dataset:

```sh
mvn -q compile exec:java '-Dexec.args=--gui --csv data/sample-5-ppl.csv'
```

The CSV loads as a table named data. Paste this query into the SQL box and click **Run next**:

```sql
SELECT name, age FROM data ORDER BY name;
```

The result shows five people, sorted by name.

Run the test suite from the same directory:

```sh
mvn test
```

## Other ways to run

Terminal:

```
mvn -q exec:java
mvn -q exec:java -Dexec.args="--csv data/sample-5-ppl.csv"
mvn -q exec:java -Dexec.args="--recovery-log db.log"
```

`db.log.pages` is the page file for that log. Both survive the process. Window:

```
mvn -q exec:java -Dexec.args="--gui"
mvn -q exec:java -Dexec.args="--gui --csv data/sample-5-ppl.csv"
mvn -q exec:java -Dexec.args="--gui --recovery-log db.log"
```

Leave off `--csv` and nothing is loaded: there is no `data` table. **Run next** runs the first statement and removes it from the box. **Run all** runs every statement, and after an error leaves only the statements that had not run yet. Without a recovery log, **Clear** erases the history and puts the database back to the tables loaded at startup. With a recovery log, **Clear** erases the history and rolls back an open transaction. Committed tables, rows, and indexes stay in `db.log` and `db.log.pages`. In the terminal, quote paths that contain spaces:

```
IMPORT "data/sample-5-ppl.csv" TO people
EXPORT people TO "data/export.csv"
```

Without `--recovery-log`, the terminal and window use a temporary page file and a 64-page buffer pool (256 KB of cached page data).
Use `--buffer-pages <positive count>` to change its capacity, for example:

```
mvn -q exec:java -Dexec.args="--buffer-pages 2 --csv data/sample-5-ppl.csv"
```

Without `--recovery-log`, the page file is deleted on normal session close and tables do not survive a restart; use EXPORT to save them. With `--recovery-log <path>`, the page file is `<path>.pages`. A clean exit compacts the log and leaves both files in place.

## Features

**Tables.** `CREATE TABLE` takes `INTEGER`, `DOUBLE`, and `TEXT`. Columns are nullable unless marked `NOT NULL`. `PRIMARY KEY` and `FOREIGN KEY` are enforced, including composite and self-referencing keys. A rejected insert, update, or delete leaves the previous rows in place. `CREATE INDEX` and `DROP INDEX` maintain an ordered index. CSV import and export work from the terminal and the window.

**Queries.** `SELECT` can filter, project, aggregate, and sort. `WHERE` supports comparisons, `AND`/`OR`/`NOT`, `BETWEEN`, `IS NULL`, and `IN` / `EXISTS` subqueries, including a reference to the outer row. A join is one `INNER`, `LEFT`, `RIGHT`, or `FULL` join of two tables. `GROUP BY`, `HAVING`, `DISTINCT`, `ORDER BY`, and `LIMIT` work. Tables and columns can be aliased. `ORDER BY` spills to disk when the rows do not fit in the buffer.

**Plans.** The planner prices a scan against an index lookup and prices nested-loop, hash, merge, and index-nested-loop joins, then runs the cheaper plan. `EXPLAIN` prints that plan without running it. In the window, another legal plan can be chosen and run.

**Storage.** Pages are 4 KB, cached in a buffer pool. A filter, a projection, a limit, an index lookup, and an `ORDER BY` read one heap page at a time. Grouping, `DISTINCT`, joins, and writes still read the whole table. `--recovery-log <path>` keeps `<path>.pages` and restores committed tables, rows, and indexes after a restart. A page file written with the older type-tag slot format will not open. Without the flag, the page file is deleted when the session ends.

## Out of scope for now

- Scalar subqueries, subqueries outside WHERE, subqueries in FROM, CTEs, grouping sets/ROLLUP, windows
- UNION, arithmetic, LIKE, IN with a literal list
- DDL other than CREATE TABLE, CREATE INDEX, and DROP INDEX
- CREATE TABLE extras other than NOT NULL, PRIMARY KEY, and FOREIGN KEY: type lengths like VARCHAR(20), IF NOT EXISTS, AS SELECT
- OFFSET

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
