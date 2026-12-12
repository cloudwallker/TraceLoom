package loom;

import java.util.Objects;

/** Empty strings omit filters. Time bounds are inclusive from, exclusive to. */
public record Query(String text, String service, String level, long from, long to, int limit) {
    public Query {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(level, "level");
        if (limit < 1 || limit > 200) throw new IllegalArgumentException("limit must be 1..200");
    }
}
