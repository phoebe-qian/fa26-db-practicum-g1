# Washington EV scan

Downloaded on October 17, 2026 with `sh scripts/download-wa-ev.sh`.

The file has 300,142 rows. `dol_vehicle_id` is unique: 300,142 distinct values. One of them is 254622924.

`make` is the skewed column. The stored text is `TESLA`, and that value is on 122,291 rows. Comparison is case-sensitive, so the predicate is `make = 'TESLA'`.

## Scan

```
SELECT dol_vehicle_id FROM data WHERE dol_vehicle_id = 254622924
```

The `WHERE` reads every row and keeps the one match. `LIMIT` is not part of this query. A `LIMIT` would keep n rows after that scan. It would not stop the scan. The times below are `SimpleEvaluator.evaluate` only, measured before `printResult` builds the grid.

One warmup call, then seven calls. The median is 61 ms. The seven samples, in order, are 53, 57, 61, 61, 63, 65, and 72 ms.

An index lookup cannot be timed until issue #36. This branch does not add an index or a cost estimate.
