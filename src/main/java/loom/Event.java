package loom;

import java.util.Objects;

/** Immutable log entry. Timestamps are epoch milliseconds. */
public record Event(long id, long timestamp, String service, String level,
                    String traceId, String message) {
    public Event {
        Objects.requireNonNull(service, "service");
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(traceId, "traceId");
        Objects.requireNonNull(message, "message");
    }
}
