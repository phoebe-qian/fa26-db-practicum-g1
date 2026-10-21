package dbms.data;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Ordered in-memory index from one column's values to the positions of the rows holding them.
 * It orders keys the way WHERE compares them, so 30 and 30.0 are the same key. NULLs are not indexed.
 * A column the index cannot order consistently (mixed numbers and strings, NaN) is left unindexed.
 */
public final class ColumnIndex {
    /** Stands in for a column that is not indexed; it supports no lookup. */
    static final ColumnIndex DISABLED = new ColumnIndex();

    private final TreeMap<Object, List<Integer>> positions = new TreeMap<>(Values::compare);
    private Class<?> kind; // Number or String; null when the column has no non-null values
    private boolean usable;

    private ColumnIndex() { }

    ColumnIndex(Table table, int column) {
        usable = true;
        for (int i = 0; i < table.rows().size(); i++) {
            Object value = table.rows().get(i).valueAt(column);
            if (NullValue.isNull(value)) continue;
            Class<?> valueKind = kindOf(value);
            if (valueKind == null || (kind != null && kind != valueKind)) {
                usable = false;
                positions.clear();
                return;
            }
            kind = valueKind;
            positions.computeIfAbsent(value, key -> new ArrayList<>()).add(i);
        }
    }

    /** True when looking up this literal returns exactly the rows that {@code column = literal} would keep. */
    public boolean supports(Object literal) {
        Class<?> literalKind = kindOf(literal);
        return usable && literalKind != null && (kind == null || kind == literalKind);
    }

    /** Positions of the rows with a value between the bounds, in table order. A null bound is open. */
    public List<Integer> range(Object low, boolean lowInclusive, Object high, boolean highInclusive) {
        if (low != null && high != null && Values.compare(low, high) > 0) return List.of();
        NavigableMap<Object, List<Integer>> keys = positions;
        if (low != null && high != null) keys = positions.subMap(low, lowInclusive, high, highInclusive);
        else if (low != null) keys = positions.tailMap(low, lowInclusive);
        else if (high != null) keys = positions.headMap(high, highInclusive);
        List<Integer> rows = new ArrayList<>();
        keys.values().forEach(rows::addAll);
        Collections.sort(rows);
        return rows;
    }

    public int distinctValues() { return positions.size(); }

    private static Class<?> kindOf(Object value) {
        if (value instanceof Number number) return Double.isFinite(number.doubleValue()) ? Number.class : null;
        if (value instanceof String) return String.class;
        return null;
    }
}
