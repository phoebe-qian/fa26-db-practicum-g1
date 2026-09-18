package edu.cornell.cs4321.dbms.data;

import java.util.List;

public record Row(List<Object> values) {
    public Row { values = List.copyOf(values); }
    public Object valueAt(int index) { return values.get(index); }
}
