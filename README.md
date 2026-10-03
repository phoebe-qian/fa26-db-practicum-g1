# fa26-db-practicum-g1

CS 4321 Group 1 database practicum.

## Workflows

### Feature Development, Branches, and Code Review

Name your branch `GitHubUsername/feature-short-name` when working on your issue (ex: `PeterFavero/boolean-where`).

Start your pr with `Closes #x` and leave the issue open. Do not close it yourself when you open the pr. Close it manually only if it is dropped from scope. An issue counts as closed only after its pr is merged, which GitHub does automatically.

Once your pr is ready, ping Slack so people can review and merge it. You should not merge your own feature-scoped pr. All pr's should be merged and all issues closed before the Friday class meeting at 11:15 AM.

Capability changes and progress should be called out and demonstrated in the pr. A capability pr is complete only when it shows the behavior the issue describes, and `mvn test` asserts that behavior. At minimum:

- For a new clause, show a query that uses it and the rows it returns. A test that only checks the parser does not finish the issue.
- For a change to stored data, show the statement and a later query that shows what was stored.
- For a performance change, show the wall-clock time before and after on a real query. The test checks the rows, not the time.
- For `EXPLAIN`, show the plan.
- For a cost change, show which plan was chosen, not only a number.
- For a transaction, show the committed record, and no committed record after `ROLLBACK`.

Unless the issue says otherwise, "support this" means the database does it, not that one layer stores it while the rest ignores it or rejects it.

### Test

```
mvn test
```

### Run

```
mvn -q exec:java -Dexec.args="--csv data/sample.csv"
```

## Features

### Currently supported

- Load one CSV as table data
- SELECT columns or *
- SELECT DISTINCT columns or *
- FROM one table
- WHERE with a single comparison (= != > >= < <=)
- Boolean WHERE (AND/OR/NOT, BETWEEN)
- Line-oriented REPL
- Unsupported clauses below error instead of running wrong

### To-be supported

- ORDER BY
- LIMIT/OFFSET
- CSV end-to-end test

### Out of scope for now

- Joins, subqueries, GROUP BY/aggregates, windows
- UNION, arithmetic, LIKE/IN, SQL nulls
- INSERT/UPDATE/DELETE, DDL
- Persistence, optimizer
