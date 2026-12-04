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

- Load a CSV as table `data` with `--csv`, or into a named table with `IMPORT <csv-path> TO <table>` in the terminal and **Upload CSV** in the window
- The terminal leaves an existing table in place. The window asks before replacing it
- Export a table to CSV from the window or with `EXPORT <table> TO <csv-path>`
- `CREATE TABLE name (col type, ...)` registers a new empty table
- Columns are nullable by default. Declare a required column with `NOT NULL`, such as `CREATE TABLE people (id INT NOT NULL, name TEXT)`
- INSERT rejects explicit NULL or omitted values for NOT NULL columns. UPDATE rejects setting a NOT NULL column to NULL. Omitted nullable columns receive NULL
- `PRIMARY KEY` rejects duplicate keys and NULL in any key column. Declare it inline (`id INT PRIMARY KEY`) or at table level (`PRIMARY KEY (a, b)`); one primary key per table
- `FOREIGN KEY (pid) REFERENCES parents(id)` and inline `pid INT REFERENCES parents(id)` require a matching parent row. Composite and self-referencing keys and named table constraints are supported
- Foreign keys must name all parent primary-key columns in their declared order, with matching column types; the parent table must already exist (or be the table being created). Referenced column lists are required
- A foreign key with NULL in any component is allowed unless another constraint prohibits NULL. Parent updates and deletes that would leave a missing reference fail
- Constraints check the complete result of each statement immediately. A rejected statement keeps the previous rows; ROLLBACK restores rows and constraint definitions. Recovery logs preserve constraints
- Cascading actions, explicit ON UPDATE/ON DELETE actions, deferred checks, standalone UNIQUE/CHECK constraints, and ALTER TABLE constraints are not supported. Keys do not automatically create query indexes
- Types are INTEGER/INT/BIGINT, DOUBLE/FLOAT/REAL, and TEXT/VARCHAR
- INSERT and UPDATE reject a value that does not match the column type
- `CREATE INDEX name ON table (column)` stores the name and builds the ordered index immediately
- `CREATE UNIQUE INDEX` is the same and rejects a second non-null value of that key
- NULL does not match NULL, so several NULL keys are allowed
- One column per index
- A second index on the same column is an error
- An index name is unique in the database
- `DROP INDEX name` removes it
- Loading a CSV creates no indexes
- A column with mixed types or a non-finite number such as NaN cannot be indexed
- INSERT one or more rows with VALUES, UPDATE matching rows, and DELETE matching rows
- A write keeps the index definition and rebuilds the tree
- A write that leaves an indexed column unordered fails and keeps the previous rows
- A transaction is BEGIN, then INSERT/UPDATE/DELETE/CREATE TABLE/CREATE INDEX/DROP INDEX, then COMMIT or ROLLBACK
- COMMIT appends a committed record to an in-memory log
- ROLLBACK undoes the changes and logs nothing
- ROLLBACK restores index definitions as well as rows
- Changes outside a transaction add no committed record
- A second BEGIN, savepoints, and other transaction forms error
- `--recovery-log <path>` in the terminal and the window opens `<path>.pages` and forces each COMMIT, and each change outside a transaction, to that log after the changed pages are flushed and before the change is installed
- Starting again with the same path brings back those tables, rows, indexes, and committed records from `<path>.pages`, without loading the CSV again
- A transaction not committed by the crash is gone
- A torn last entry is ignored
- Damage earlier in the file is an error
- A bad checksum on a page in the latest committed page list fails recovery. A bad checksum on any other page is left unused
- A recovered `data` table is kept over `--csv` in the terminal and the window
- Each recovery entry stores, for every table it changed, the name, the schema, the row count, and the page list. It does not store the rows
- Closing the terminal or the window, or an explicit checkpoint, replaces the log with one checkpoint of the committed tables, rows, indexes, and commit records. The previous log stays until that replacement is complete, and the log is smaller afterwards
- A crash during a page write, a checkpoint, or the log replacement keeps every commit the log had already acknowledged
- One process at a time can open a log. A second open is rejected
- With a recovery log, **Clear** rolls back an open transaction and does not remove committed tables, rows, indexes, or either file. Without one, **Clear** returns to the tables loaded at startup

**Queries**

- SELECT columns or `*`, and SELECT DISTINCT
- FROM one table, or a join of two named tables on one comparison: `SELECT ... FROM a JOIN b ON a.x = b.y`. The join can be `[INNER] JOIN`, `LEFT [OUTER] JOIN`, `RIGHT [OUTER] JOIN`, or `FULL [OUTER] JOIN`. The comparison can be `=`, `!=`, `<`, `<=`, `>`, or `>=`. Other joins (CROSS, NATURAL, comma, USING, more than one join) are rejected
- An outer join keeps the unmatched rows of its preserved side: the left table for LEFT, the right table for RIGHT, both for FULL. Each unmatched row appears once, with NULL in every column of the other table. A row whose join key is NULL never matches, so it is kept as unmatched. Matched rows are returned as in an inner join, including duplicate matches. For example, `SELECT people.name, orders.item FROM people LEFT JOIN orders ON people.id = orders.person_id` lists a person with no orders once, with a NULL item
- WHERE with one comparison (`= != > >= < <=`) or a boolean expression (AND/OR/NOT, BETWEEN)
- Comparisons involving NULL evaluate to unknown, including `= NULL` and `!= NULL`. WHERE keeps only rows for which the predicate is true
- `IS NULL` and `IS NOT NULL` test whether a value is missing and return true or false, never unknown. Use these instead of comparing a value directly to NULL
- WHERE supports single-column `IN (SELECT ...)` and `NOT IN (SELECT ...)`, plus `EXISTS (SELECT ...)` and `NOT EXISTS (SELECT ...)`. Subqueries can nest and reference columns in enclosing queries; the nearest matching scope wins and ambiguous references error
- Empty IN results are false (NOT IN is true), including for a NULL operand. Duplicate values do not duplicate outer rows. A match wins over NULL values; otherwise a NULL operand or a NULL in a nonempty subquery makes IN and NOT IN unknown. EXISTS tests whether any rows were returned, including rows containing NULL
- Subqueries use nested evaluation for each outer row, without index or join cost optimization. A subquery can use the table aliases above
- Unknown table and column names error before the query runs
- ORDER BY with multiple keys and ASC/DESC
- GROUP BY with COUNT, SUM, AVG, MIN, and MAX
- Aggregate DISTINCT arguments are allowed, such as COUNT(DISTINCT city)
- NULL values are ignored by those aggregates
- HAVING filters groups
- LIMIT n (the first n rows)
- A clause this list does not name is an error
- Column aliases: `expr [AS] alias` on columns, literals, and aggregates, such as `COUNT(*) AS total`. The alias is the result column name
- ORDER BY and HAVING can reference a column alias, including an aggregate alias. GROUP BY can reference a non-aggregate alias; an aggregate alias there is an error
- An alias reference is an error when two select items share that alias, or when the name is also a column and the alias stands for a different expression
- Aliases are not visible in WHERE, join ON conditions, or aggregate arguments, and a qualified name such as `p.name` never refers to an alias
- Table aliases: `FROM people [AS] p` and `JOIN orders [AS] o`. A qualified reference such as `p.name` uses the alias. Once a table has an alias, its original name is no longer a valid qualifier
- A self-join works with distinct aliases: `FROM people employee JOIN people manager ON employee.manager_id = manager.id`. Duplicate aliases, a self-join without aliases, and unknown or ambiguous column references are errors
- Aliases apply to SELECT only. INSERT, UPDATE, and DELETE still ignore a table alias. In the window, a filter cannot be swapped across a projection that renames columns

**Plans**

- A single-table WHERE uses an index only when that column has one. It can serve `=`, a range, or BETWEEN. AND uses the cheapest such clause and filters the rest. OR, NOT, and `<>` scan
- The planner prices a full scan against an index lookup and runs the cheaper plan. The weights are PostgreSQL's, rescaled so a row costs 1
- EXPLAIN SELECT returns the plan without running the query. A single-table plan is one step per line, with that step's estimated cost
- An equality inner join is priced as a nested loop and an index nested loop in both read orders, a merge join, and a hash join that builds on the smaller side
- A merge join reads both sides once. A side is sorted, at `0.25 * rows * log2(rows)`, unless that side has an index on the join key
- The hash and merge estimates use the rows after a single-table filter. The hash join builds on the smaller side, based on the estimated rows after filtering
- The estimate shrinks only when the filtered column has an index (`table rows / distinct values`); otherwise it stays at the table size
- The cheapest plan runs. A tie between merge and hash runs the merge
- Index nested loop is legal only when the inner join column has an index
- `<`, `>`, `<=`, `>=`, and `!=` are nested loop only (for example, `SELECT a.x, b.y FROM a JOIN b ON a.x < b.y`)
- Nested loops return every matching pair, including duplicate values. In an inner join, unmatched rows and comparisons involving NULL produce no rows; in an outer join they produce the padded rows described above
- In an inner join, a WHERE predicate that names one table runs on that table before the join. In an outer join, such a predicate is pushed below the join only onto a preserved side (LEFT: the left table, RIGHT: the right table). A predicate on the other side, and every predicate in a FULL join, runs on the joined rows, so `LEFT JOIN ... WHERE orders.item IS NULL` finds the unmatched left rows
- A predicate that names both tables, including an OR across both, always stays on the joined rows
- EXPLAIN lists the cheaper nested loop, the cheaper index nested loop, and each other legal join, cheapest first. A tie lists the order that runs. The steps under a join show the cost of one pass and, when a step runs more than once, how many times. The one that runs is marked. The window opens that plan and leaves the others closed. EXPLAIN does not run the candidates
- An equality outer join is priced and run using nested loop, index nested loop in both read orders, and hash join. Every method pads unmatched preserved rows, so all of them return the same rows. An index nested loop that preserves its inner table also reads that table once at the end to emit the rows that never matched, and EXPLAIN shows and prices that step as `Emit unmatched <table> rows`
- EXPLAIN shows the join type on the match, probe, and lookup steps of an outer join (for example `Match people.id = orders.person_id (LEFT join keeps unmatched rows)`)
- Join result columns follow the written table order, including when the other table is read first
- In the window, click a query in history and then a node in its plan to open its implementation popup and inspect its properties. Select a popup option to apply it: joins offer nested loop, hash, merge, and index nested loop when legal, including read/build order; a single-table filter offers sequential or eligible index scans. The current implementation is marked; unavailable options are disabled, with reasons in their tooltips and the properties panel
- Drag a node onto a neighboring operation to swap them, drag a filter onto a join input to push it down, or onto its parent join to lift it above the join. Drop targets turn green for valid moves and red for invalid ones. Valid swaps include a filter with another filter, sort, or DISTINCT, and a column projection with a filter or sort when column bindings stay the same. Invalid drops keep the plan and explain why. Other moves, including across grouping or LIMIT, are blocked. Implementation changes beneath LIMIT are also blocked because a different row order could change the selected rows
- The plan tree, properties, and estimated work update after edits. **Run edited plan** executes the displayed plan and adds its results to history; **Reset plan** restores the original plan. Edits do not change the SQL or stored data

**REPL**

- Line-oriented REPL

**Storage and buffer pool**

- `FilePageStore` allocates 4 KB pages and reads and writes them by page number in one file. Each page starts with a header and a checksum of the payload, which is the page minus that header. A mismatch is rejected
- Page files can be reopened. An incomplete page file is rejected
- `BufferPool` caches a configurable number of pages from one `PageStore`, evicting the least recently used unpinned page
- `fetchPage` returns an `AutoCloseable` handle. Close it to unpin the page
- `read()` returns a read-only buffer. `write()` marks the page dirty and returns a writable buffer
- A buffer view is valid only while its handle is open
- A dirty page is written before it is evicted
- `flushAll()` and closing the pool write dirty pages and force the store, and both require every handle to be closed
- A full pool with every page pinned fails without eviction
- The caller owns the store and closes it after the pool
- Access is single-threaded. While the pool is active, page reads and writes go through it
- The terminal and window store table rows through `TablePages`
- A table may span pages. A heap page holds whole rows, and a text value that does not fit on an empty page is a pointer to overflow pages
- Each slot starts with a null bitmap of one bit per column, followed by the non-NULL values in schema order, without type tags. INTEGER and DOUBLE occupy eight bytes each; TEXT stores a four-byte length followed by UTF-8 bytes, or a length of -1 followed by an overflow pointer and total length
- Page-backed writes reject values that do not match their column types before replacing the previous table version
- Page files written using the previous type-tag slot format are not compatible with the schema-based slot format
- SQL reads those pages through the pool. A filter, a projection, and a limit directly on a scan pin one heap page at a time, follow an overflow pointer only while building that row, and build the result `Table` at the end. GROUP BY, DISTINCT, joins, and writes still read the whole table first
- ORDER BY can sort directly over a scan, filter, or projection. It uses the in-memory sort for memory-backed databases and sorted temporary runs for page-backed databases
- On a page-backed table, an index entry is the key plus the heap page and slot of its row, found by walking the table's pages. An index lookup pins that page, decodes that slot, and unpins it, so running it reads only the heap pages of the matching rows, plus the overflow pages of a long text. Planning still reads the table to count its rows. An in-memory index keeps row numbers
- A merge join that uses an index, and an index nested loop, fetch each row the index names by its page and slot
- Index trees, schemas, query results, and the window's startup snapshot stay in memory
- Pool capacity limits cached page bytes, not total process memory
- A write creates a new table version. BEGIN keeps the previous page references
- ROLLBACK restores those pages and rebuilds indexes from them, so each entry names the same page and slot as before BEGIN
- Pages no longer needed by the catalog or the open transaction are recycled
- COMMIT keeps the new version and the in-memory commit record
- Without `--recovery-log`, the page file is deleted when the session closes. With it, `<path>.pages` is kept and is the copy the log's page lists name
- `--recovery-log` stores page lists, not copies of the changed tables. A clean close compacts the log
- `Database.temporary(capacity)` and `new Database(pageStore, capacity)` are page-backed. The database owns and closes that store
- `new Database()` stays in memory
- `bufferStatistics()` reports hits, misses, evictions, writes, and occupancy for a page-backed database

For example, this writes a page that can be read after reopening the file:

```java
try (var store = new FilePageStore(Path.of("pages.db"));
     var pool = new BufferPool(store, 16)) {
    long id = store.allocatePage();
    try (var page = pool.fetchPage(id)) {
        var buffer = page.write();
        buffer.position(PageHeader.SIZE);
        buffer.putInt(42);
        PageHeader.stamp(buffer.array());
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

- Scalar subqueries, subqueries outside WHERE, subqueries in FROM, CTEs, grouping sets/ROLLUP, windows
- UNION, arithmetic, LIKE, IN with a literal list
- DDL other than CREATE TABLE, CREATE INDEX, and DROP INDEX
- CREATE TABLE extras other than the constraints above: type lengths like VARCHAR(20), IF NOT EXISTS, AS SELECT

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
