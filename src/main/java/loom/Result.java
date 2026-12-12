package loom;

import java.util.List;

/** Exact count, candidate rows inspected, and the newest matching events. */
public record Result(long total, int examined, List<Event> hits) {
    public Result {
        hits = List.copyOf(hits);
    }
}
