# Repository Guidelines

## Make Surgical Changes

Keep changes narrowly scoped to the requested task. Avoid unrelated refactoring, renaming, formatting, dependency changes, or architectural expansion. Preserve existing behavior unless the task explicitly requires changing it.

Inspect the affected code before editing it. Change the smallest reasonable set of files and lines, and do not overwrite work that is unrelated to the task.

Do not add a constructor, method, or parameter that nothing calls.

## Follow Existing Patterns

Use the repository's established package structure, naming conventions, Java version, build system, and coding style. Prefer extending existing interfaces and abstractions over introducing parallel ones.

Keep the architecture boundaries intact:

```text
CLI -> Parser -> AST -> Planner -> Plan -> Evaluator -> Result
```

JSqlParser types must remain inside the parser package. Do not couple the planner or evaluator to JSqlParser.

Before finishing, compile the project and run the relevant tests. Add focused tests when behavior changes.

Follow **Issues, branches, and PRs** in README.md. Do not restate those rules here. If a request conflicts with them, say so and cite that section before proceeding.

A capability PR updates the **Features** section of README.md in the same PR. List a feature as supported only when the database does it.
