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
mvn -q exec:java -Dexec.args="--recovery-log db.log"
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

The terminal and window use a temporary page file and a 64-page buffer pool (256 KB of cached page data).
Use `--buffer-pages <positive count>` to change its capacity, for example:

```
mvn -q exec:java -Dexec.args="--buffer-pages 2 --csv data/sample-5-ppl.csv"
```

The file is deleted on normal session close. Tables do not survive a restart; use EXPORT to save them.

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
- INSERT one or more rows with VALUES, UPDATE matching rows, and DELETE matching rows. A write keeps the index definition and rebuilds the tree. A write that leaves an indexed column unordered fails and keeps the previous rows
- Transactions: BEGIN, then INSERT/UPDATE/DELETE/CREATE TABLE/CREATE INDEX/DROP INDEX, then COMMIT appends a committed record to an in-memory log, or ROLLBACK undoes the changes and logs nothing. ROLLBACK restores index definitions as well as rows. Changes outside a transaction add no committed record. A second BEGIN, savepoints, and other transaction forms error
- Crash recovery in the terminal with `--recovery-log <path>`: each COMMIT, and each change outside a transaction, is forced to that file before it takes effect. Starting again with the same path brings back those tables, rows, indexes, and committed records. A transaction not committed by the crash is gone, a torn last entry is ignored, and damage earlier in the file is an error. A recovered `data` table is kept over `--csv`. Each entry stores whole copies of the tables it changed, and the file is never compacted. One process at a time can use a log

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
- An equality join is priced as a nested loop and an index nested loop in both read orders, plus a hash join that builds on the smaller side. That side is the estimated rows after a single-table filter. The estimate shrinks only when the filtered column has an index (`table rows / distinct values`); otherwise it stays at the table size. The cheapest plan runs
- Index nested loop is legal only when the inner join column has an index. `<`, `>`, `<=`, `>=`, and `!=` are nested loop only (for example, `SELECT a.x, b.y FROM a JOIN b ON a.x < b.y`). Nested loops return every matching pair, including duplicate values; unmatched rows and comparisons involving NULL produce no rows
- A WHERE predicate that names one table runs on that table before the join. A predicate that names both tables, including an OR across both, stays on the joined rows
- EXPLAIN lists the cheaper nested loop, the cheaper index nested loop, and each other legal join, cheapest first. A tie lists the order that runs. The steps under a join show the cost of one pass and, when a step runs more than once, how many times. The one that runs is marked. The window opens that plan and leaves the others closed. EXPLAIN does not run the candidates
- Join result columns follow the written table order, including when the other table is read first

**REPL**

- Line-oriented REPL

**Storage and buffer pool**

- `dbms.storage.FilePageStore` allocates zero-filled 4 KB pages and reads/writes them by page number in one file. Files can be reopened; incomplete page files are rejected
- `BufferPool` caches a configurable number of pages from one `PageStore`, using LRU eviction among unpinned pages. `fetchPage` returns an `AutoCloseable` handle; close every handle to unpin its page. `read()` returns a read-only buffer, and `write()` marks the page dirty and returns a writable buffer. Buffer views are valid only while their handle is open
- Dirty pages are written before eviction. `flushAll()` and pool close write dirty pages and force the store; both require all handles to be closed. A full pool with every page pinned fails without eviction. The caller owns the store and closes it after the pool. Access is single-threaded; all existing-page reads/writes must go through the pool while it is active
- The terminal and window store table rows through `TablePages`, which encodes NULLs, numbers, and UTF-8 text across pages, including values larger than one page. SQL reads fetch those pages through the pool, then materialize a `Table` for the existing evaluator. Index trees, schemas, query results, and the GUI's startup snapshot remain in memory; pool capacity limits cached page bytes, not total process memory
- Writes create new table versions. BEGIN retains the previous page references; ROLLBACK restores them and rebuilds indexes. Pages from versions no longer needed by the catalog or transaction are recycled. COMMIT keeps the new version and the existing in-memory commit record. The page file is deleted on close; crash recovery is `--recovery-log`, which stores table copies rather than pages
- Java callers can use `Database.temporary(capacity)` or `new Database(pageStore, capacity)` for page-backed queries. The database owns and closes that store. The no-argument `Database()` retains the original in-memory mode. `bufferStatistics()` reports hits, misses, evictions, writes, and occupancy for buffered databases

For example, this writes a page that can be read after reopening the file:

```java
try (var store = new FilePageStore(Path.of("pages.db"));
     var pool = new BufferPool(store, 16)) {
    long id = store.allocatePage();
    try (var page = pool.fetchPage(id)) {
        page.write().putInt(0, 42);
    }
    pool.flushAll();
}
```

SQL uses the same storage path in a session with `--buffer-pages 1`:

```sql
CREATE TABLE people (id INTEGER, name TEXT);
INSERT INTO people VALUES (1, 'Ada'), (2, 'Lin');
BEGIN;
UPDATE people SET name = 'Bea' WHERE id = 2;
ROLLBACK;
SELECT name FROM people ORDER BY id;
-- Ada
-- Lin
```

### To-be supported

- OFFSET

### Out of scope for now

- Subqueries, grouping sets/ROLLUP, windows
- UNION, arithmetic, LIKE/IN
- DDL other than CREATE TABLE, CREATE INDEX, and DROP INDEX
- CREATE TABLE extras: constraints, type lengths like VARCHAR(20), IF NOT EXISTS, AS SELECT
- Persistence other than `--recovery-log`, and `--recovery-log` in the window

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
