package loom;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public final class DatasetTest {
    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        long seed = 20260608;
        require(Dataset.generate(0, seed).isEmpty(), "zero count");
        try {
            Dataset.generate(-1, seed);
            throw new AssertionError("negative count accepted");
        } catch (IllegalArgumentException expected) {
            // Expected.
        }

        List<Event> data = Dataset.generate(20_000, seed);
        require(data.size() == 20_000, "exact count");
        require(data.equals(Dataset.generate(data.size(), seed)), "same seed changed data");
        require(data.subList(0, 51).equals(Dataset.generate(51, seed)), "prefix changed with count");
        require(!data.subList(0, 51).equals(Dataset.generate(51, seed + 1)), "seed ignored");
        require(Dataset.generate(1, Long.MIN_VALUE).get(0).message().contains("timeout"),
                "default keyword missing from smallest valid sample");

        var levels = new HashSet<String>();
        var services = new HashSet<String>();
        var traces = new HashMap<String, Set<String>>();
        var orders = new HashMap<String, String>();
        var keywords = new HashSet<>(Set.of("timeout", "retry", "database", "cache", "connection",
                "refund", "deadlock"));
        Pattern trace = Pattern.compile("[a-f0-9]{16}");
        Pattern fields = Pattern.compile(" order=(O[0-9]+) instance=([a-z]+)-[1-8] duration_ms=[0-9]+$");
        long start = Instant.parse("2026-06-08T00:00:00Z").toEpochMilli();
        require(data.get(0).timestamp() == start, "start timestamp");
        long previous = start;
        int errorCount = 0;
        boolean overlap = false;
        for (int i = 0; i < data.size(); i++) {
            Event event = data.get(i);
            require(event.id() == i + 1L && event.timestamp() >= previous, "ordering at " + i);
            previous = event.timestamp();
            levels.add(event.level());
            services.add(event.service());
            if (event.level().equals("ERROR")) errorCount++;
            keywords.removeIf(word -> event.message().contains(word));
            require(trace.matcher(event.traceId()).matches(), "trace ID format");
            var match = fields.matcher(event.message());
            require(match.find() && match.group(2).equals(event.service()), "missing fields at " + i);
            String order = match.group(1);
            orders.putIfAbsent(event.traceId(), order);
            require(order.equals(orders.get(event.traceId())), "order changed within a trace");
            if (i > 0 && traces.containsKey(event.traceId()) &&
                    !data.get(i - 1).traceId().equals(event.traceId())) overlap = true;
            traces.computeIfAbsent(event.traceId(), key -> new HashSet<>()).add(event.service());
        }
        require(previous > start, "timestamps did not progress");
        require(services.equals(Set.of("gateway", "auth", "orders", "inventory", "payments", "shipping")),
                "unexpected services");
        require(levels.equals(Set.of("DEBUG", "INFO", "WARN", "ERROR")), "unexpected levels");
        require(errorCount > 0 && errorCount < data.size() / 10, "unrealistic failure frequency");
        require(keywords.isEmpty(), "missing keywords: " + keywords);
        require(overlap && traces.containsValue(services), "missing interleaved end-to-end trace");
        System.out.println("DatasetTest passed: " + data.size() + " events, " + traces.size() + " traces.");
    }
}
