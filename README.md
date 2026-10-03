# fa26-db-practicum-g1

CS 4321 Group 1 database practicum.

## Workflows

### Branches & Feature Development

Name your branch `GitHubUsername/feature-short-name` when working on your issue. 

Close your issue only when your branch's pr is merged.

Once your pr is ready, ping the slack so people can review and merge it.

All pr's should be merged and all issues closed before the Friday class meeting at 11:15 AM.

Pr's should start with `Closes #x`. 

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
