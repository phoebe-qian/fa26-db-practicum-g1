package dbms.data;

import java.util.List;

/** One committed transaction in the log: its id and a description of each change it made. */
public record CommitRecord(long transactionId, List<String> changes) {
    public CommitRecord { changes = List.copyOf(changes); }
}
