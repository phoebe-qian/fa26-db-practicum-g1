package edu.cornell.cs4321.dbms.data;

import java.util.Objects;

public record Column(String name) {
    public Column { Objects.requireNonNull(name, "name"); }
}
