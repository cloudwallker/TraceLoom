package loom;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;

/** Deterministic checkout traces. A small pending queue interleaves overlapping requests. */
public final class Dataset {
    public static final long START = Instant.parse("2026-06-08T00:00:00Z").toEpochMilli();

    private Dataset() {}

    public static List<Event> generate(int count, long seed) {
        if (count < 0) throw new IllegalArgumentException("count must be non-negative");
        Random random = new Random(seed);
        var events = new ArrayList<Event>(count);
        var queue = new PriorityQueue<Event>(Comparator.comparingLong(Event::timestamp)
                .thenComparingLong(Event::id));
        long arrival = START;
        for (long request = 1; events.size() < count; request++) {
            new Checkout(random, queue, arrival, request).run(request == 1);
            // Short bursts and occasional lulls in incoming traffic.
            arrival += 5 + random.nextInt(130) + (random.nextInt(100) == 0 ? 650 : 0);
            while (events.size() < count && !queue.isEmpty() && queue.peek().timestamp() < arrival) {
                Event e = queue.remove();
                events.add(new Event(events.size() + 1L, e.timestamp(), e.service(), e.level(),
                        e.traceId(), e.message()));
            }
        }
        return events;
    }

    private static final class Checkout {
        final Random random;
        final PriorityQueue<Event> queue;
        final String trace;
        final String order;
        long time;
        long sequence;

        Checkout(Random random, PriorityQueue<Event> queue, long time, long number) {
            this.random = random;
            this.queue = queue;
            this.time = time;
            this.sequence = number * 32; // Unique tie breaker before assigning chronological IDs.
            this.trace = HexFormat.of().toHexDigits(random.nextLong());
            this.order = " order=O" + (10_000_000 + number);
        }

        void log(String service, String level, int ms, String message) {
            time += ms;
            String details = order + " instance=" + service + "-" + (1 + random.nextInt(8))
                    + " duration_ms=" + ms;
            queue.add(new Event(sequence++, time, service, level, trace, message + details));
        }

        void run(boolean first) {
            if (first) log("gateway", "WARN", 0, "client retry after timeout attempt=2");
            else log("gateway", "INFO", 0, "checkout accepted source=" +
                    switch (random.nextInt(3)) { case 0 -> "web"; case 1 -> "mobile"; default -> "partner"; });

            if (random.nextInt(5) == 0) {
                log("auth", "DEBUG", 2, "session cache miss");
                log("auth", "INFO", 12 + random.nextInt(33), "session loaded from database");
            } else {
                log("auth", "DEBUG", 1 + random.nextInt(6), "session cache hit");
            }
            log("orders", "INFO", 7 + random.nextInt(29), "cart validated items=" + (1 + random.nextInt(9)));
            if (!first && random.nextInt(100) < 3) {
                log("inventory", "WARN", 5 + random.nextInt(8), "reservation rejected stock unavailable");
                log("gateway", "WARN", 2, "checkout conflict status=409");
                return;
            }
            if (random.nextInt(140) == 0) {
                log("inventory", "ERROR", 210, "database deadlock during reservation");
                log("inventory", "WARN", 50, "retry reservation after rollback");
            }
            log("inventory", "INFO", 8 + random.nextInt(50), "stock reserved warehouse=" + random.nextInt(32));
            if (first || random.nextInt(100) < 6) {
                log("payments", "ERROR", 1200, "provider connection timeout during charge");
                log("payments", "WARN", 100 + random.nextInt(200), "retry charge with idempotency key");
                if (random.nextInt(4) == 0) {
                    log("payments", "ERROR", 1200, "charge timeout retry exhausted");
                    log("inventory", "INFO", 17, "stock reservation released");
                    log("gateway", "ERROR", 3, "provider unavailable status=503");
                    return;
                }
            }
            log("payments", "INFO", 60 + random.nextInt(160), "charge approved method=" +
                    (random.nextBoolean() ? "wallet" : "card"));
            log("orders", "DEBUG", 5 + random.nextInt(35), "database transaction committed");
            if (random.nextInt(100) < 2) {
                log("shipping", "ERROR", 570, "carrier connection reset");
                log("orders", "WARN", 35, "shipment failed refund requested");
                log("payments", "INFO", 60 + random.nextInt(90), "refund issued");
                log("gateway", "ERROR", 4, "checkout failed status=502");
            } else {
                log("shipping", "INFO", 30 + random.nextInt(100), "shipment queued route=" + random.nextInt(96));
                log("gateway", "INFO", 1 + random.nextInt(9), "checkout completed status=201");
            }
        }
    }
}
