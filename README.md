# fa26-db-practicum-g1

CS 4321 Group 1 database practicum.

## Workflows

### Branches & feature Development

Name branches `GitHubUsername/feature-short-name` when working on tickets. 

Capability changes and progress should be called out in the PR.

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
- Line-oriented REPL
- Unsupported clauses below error instead of running wrong

### To-be supported

- Boolean WHERE (AND/OR/NOT, BETWEEN)
- ORDER BY
- LIMIT/OFFSET
- CSV end-to-end test

### Out of scope for now

- Joins, subqueries, GROUP BY/aggregates, windows
- UNION, arithmetic, LIKE/IN, SQL nulls
- INSERT/UPDATE/DELETE, DDL
- Persistence, optimizer
