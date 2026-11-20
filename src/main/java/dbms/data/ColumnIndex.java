package dbms.data;

import dbms.storage.TablePages;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Ordered index from one column's values to the rows holding them.
 * An in-memory database stores a row number. A page-backed database stores the heap page id and the slot,
 * built by walking a {@link TablePages.Cursor}. It orders keys the way WHERE compares them, so 30 and 30.0
 * are the same key. NULLs are not indexed. Mixed types or a non-finite number such as NaN cannot be indexed.
 */
public final class ColumnIndex {
    /** One indexed row. {@code pageId} is -1 when {@code slot} is a row number in an in-memory table. */
    record Slot(long pageId, int slot) {}

    private final TreeMap<Object, List<Slot>> entries = new TreeMap<>(Values::compare);
    private final boolean paged;
    private Class<?> kind; // Number or String; null when the column has no non-null values

    ColumnIndex(Table table, int column, boolean unique) {
        paged = false;
        String name = table.schema().get(column).name();
        for (int i = 0; i < table.rows().size(); i++) {
            add(name, table.rows().get(i).valueAt(column), new Slot(-1, i), unique);
        }
    }

    /** Walks the cursor once. Each entry is the key plus the heap page and slot the cursor is on. */
    ColumnIndex(TablePages.Cursor cursor, int column, boolean unique) {
        paged = true;
        try (cursor) {
            String name = cursor.schema().get(column).name();
            while (cursor.advance()) {
                add(name, cursor.row().valueAt(column), new Slot(cursor.pageId(), cursor.slotNumber()), unique);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Unable to read table pages", e);
        }
    }

    /** True when looking up this literal returns exactly the rows that {@code column = literal} would keep. */
    public boolean supports(Object literal) {
        Class<?> literalKind = kindOf(literal);
        return literalKind != null && (kind == null || kind == literalKind);
    }

    /** Positions of the rows with a value between the bounds, in table order. A null bound is open. */
    public List<Integer> range(Object low, boolean lowInclusive, Object high, boolean highInclusive) {
        if (paged) throw new IllegalStateException("A page-backed index entry is a page and a slot");
        List<Integer> rows = new ArrayList<>();
        for (Slot slot : matching(low, lowInclusive, high, highInclusive)) rows.add(slot.slot());
        Collections.sort(rows);
        return rows;
    }

    /** Positions in join-key order. The positions of one key stay in table order. */
    public List<Integer> positionsInKeyOrder() {
        if (paged) throw new IllegalStateException("A page-backed index entry is a page and a slot");
        List<Integer> rows = new ArrayList<>();
        entries.values().forEach(list -> list.forEach(slot -> rows.add(slot.slot())));
        return rows;
    }

    /** Page and slot of each match, in key order. Slots of one key stay in table order. */
    List<Slot> matching(Object low, boolean lowInclusive, Object high, boolean highInclusive) {
        List<Slot> found = new ArrayList<>();
        bounded(low, lowInclusive, high, highInclusive).values().forEach(found::addAll);
        return found;
    }

    /** Every indexed slot in join-key order. The slots of one key stay in table order. */
    List<Slot> slotsInKeyOrder() {
        List<Slot> found = new ArrayList<>();
        entries.values().forEach(found::addAll);
        return found;
    }

    public int distinctValues() { return entries.size(); }

    private NavigableMap<Object, List<Slot>> bounded(Object low, boolean lowInclusive, Object high, boolean highInclusive) {
        if (low != null && high != null && Values.compare(low, high) > 0) return Collections.emptyNavigableMap();
        if (low != null && high != null) return entries.subMap(low, lowInclusive, high, highInclusive);
        if (low != null) return entries.tailMap(low, lowInclusive);
        if (high != null) return entries.headMap(high, highInclusive);
        return entries;
    }

    private void add(String name, Object value, Slot slot, boolean unique) {
        if (NullValue.isNull(value)) return;
        Class<?> valueKind = kindOf(value);
        if (valueKind == null) {
            throw new IllegalArgumentException("Column \"" + name + "\" contains a non-finite number");
        }
        if (kind != null && kind != valueKind) {
            throw new IllegalArgumentException("Column \"" + name + "\" contains mixed types");
        }
        kind = valueKind;
        List<Slot> rows = entries.computeIfAbsent(value, key -> new ArrayList<>());
        rows.add(slot);
        if (unique && rows.size() > 1) {
            throw new IllegalArgumentException("Column \"" + name + "\" contains duplicate values");
        }
    }

    private static Class<?> kindOf(Object value) {
        if (value instanceof Number number) return Double.isFinite(number.doubleValue()) ? Number.class : null;
        if (value instanceof String) return String.class;
        return null;
    }
}
