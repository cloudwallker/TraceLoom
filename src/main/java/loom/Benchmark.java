package loom;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.StringJoiner;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

/** In-process, read-only comparison against the same snapshot and a pre-tokenized scan. */
public final class Benchmark {
    private static final int WARMUP = 4;
    private static final int ROUNDS = 50;

    private record Request(String type, Query query) {}
    private record Case(Request request, Result expected) {}

    private static List<Request> workload(List<Event> data) {
        int n = data.size();
        long start = data.get(0).timestamp();
        long end = data.get(n - 1).timestamp() + 1;
        long width = end - start;
        return List.of(
                new Request("rare", new Query("deadlock", "", "", start, end, 20)),
                new Request("rare", new Query("refund", "", "", start, end, 20)),
                new Request("frequent", new Query("checkout", "", "", start, end, 20)),
                new Request("frequent", new Query("cache", "", "", start, end, 20)),
                new Request("noMatch", new Query("missingterm", "", "", start, end, 20)),
                new Request("noMatch", new Query("timeout", "auth", "", start, end, 20)),
                new Request("all", new Query("", "", "", start, end, 20)),
                new Request("all", new Query("", "", "", start, end, 200)),
                new Request("window", new Query("timeout", "", "", start + width * 9 / 10, end, 20)),
                new Request("window", new Query("database", "", "", start + width / 2,
                        start + width / 2 + Math.max(1, width / 100), 20)),
                new Request("structured", new Query("", "gateway", "INFO", start, end, 20)),
                new Request("structured", new Query("retry", "payments", "WARN", start, end, 20)),
                new Request("and", new Query("cache hit", "", "", start, end, 20)),
                new Request("and", new Query("connection timeout", "", "", start, end, 20)),
                new Request("trace", new Query("trace:" + data.get(n / 4).traceId(), "", "", start, end, 20)),
                new Request("trace", new Query("trace:" + data.get(n * 3 / 4).traceId(), "", "", start, end, 20)));
    }

    private static void check(Case c, Result result) {
        Result expected = c.expected();
        if (result.total() != expected.total() || result.hits().size() != expected.hits().size()) {
            throw new AssertionError("Count mismatch: " + c.request());
        }
        for (int i = 0; i < expected.hits().size(); i++) {
            if (result.hits().get(i).id() != expected.hits().get(i).id()) {
                throw new AssertionError("Hit mismatch at " + i + ": " + c.request());
            }
        }
    }

    private static final class Samples {
        final List<Long> nanos = new ArrayList<>();
        long examined;

        void record(long elapsed, int rows) {
            nanos.add(elapsed);
            examined += rows;
        }

        double percentile(int p) {
            return nanos.get((p * nanos.size() + 99) / 100 - 1) / 1000.0;
        }

        Map<String, Object> report() {
            Collections.sort(nanos);
            return object("samples", nanos.size(), "p50Us", percentile(50), "p95Us", percentile(95),
                    "p99Us", percentile(99), "avgExamined", (double) examined / nanos.size());
        }
    }

    private static final class Pair {
        final Samples index = new Samples();
        final Samples scan = new Samples();

        Samples forEngine(boolean indexed) { return indexed ? index : scan; }

        Map<String, Object> report() {
            return object("index", index.report(), "scan", scan.report());
        }
    }

    private static Result run(LogIndex logs, Case c, boolean indexed) {
        Query query = c.request().query();
        return indexed ? logs.search(query) : logs.scan(query);
    }

    // Every query gets exactly as many index-first as scan-first trials. The
    // compared rows are consumed outside the latency clock, including warmup.
    private static void latency(LogIndex logs, List<Case> cases, long seed, Map<String, Object> report) {
        var random = new Random(seed);
        var order = new ArrayList<>(cases);
        Pair overall = new Pair();
        var types = new LinkedHashMap<String, Pair>();
        for (Case c : cases) types.putIfAbsent(c.request().type(), new Pair());
        for (int round = -WARMUP; round < ROUNDS; round++) {
            Collections.shuffle(order, random);
            for (Case c : order) {
                for (int turn = 0; turn < 2; turn++) {
                    boolean indexed = ((round + turn) & 1) == 0;
                    long start = System.nanoTime();
                    Result result = run(logs, c, indexed);
                    long elapsed = System.nanoTime() - start;
                    check(c, result);
                    if (round >= 0) {
                        overall.forEngine(indexed).record(elapsed, result.examined());
                        types.get(c.request().type()).forEngine(indexed).record(elapsed, result.examined());
                    }
                }
            }
        }
        var byType = new LinkedHashMap<String, Object>();
        types.forEach((name, pair) -> byType.put(name, pair.report()));
        report.put("latency", overall.report());
        report.put("byType", byType);
    }

    private record Trial(long queries, long nanos) {
        Trial plus(Trial other) { return new Trial(queries + other.queries, nanos + other.nanos); }

        Map<String, Object> report() {
            return object("queries", queries, "elapsedMs", nanos / 1e6, "qps", queries * 1e9 / nanos);
        }
    }

    // Closed-loop workers start together and finish whole mixes. Actual wall
    // time includes the final partial window and correctness checks on each hit.
    private static Trial trial(ExecutorService pool, LogIndex logs, List<Case> cases,
                               int threads, int millis, boolean indexed) throws Exception {
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicLong deadline = new AtomicLong();
        List<Future<Long>> tasks = new ArrayList<>();
        for (int worker = 0; worker < threads; worker++) {
            int offset = worker * cases.size() / threads;
            tasks.add(pool.submit(() -> {
                ready.countDown();
                start.await();
                long completed = 0;
                do {
                    for (int i = 0; i < cases.size(); i++) {
                        Case c = cases.get((i + offset) % cases.size());
                        check(c, run(logs, c, indexed));
                        completed++;
                    }
                } while (System.nanoTime() - deadline.get() < 0);
                return completed;
            }));
        }
        ready.await();
        long begin = System.nanoTime();
        deadline.set(begin + millis * 1_000_000L);
        start.countDown();
        long completed = 0;
        for (Future<Long> task : tasks) completed += task.get();
        return new Trial(completed, System.nanoTime() - begin);
    }

    private static Map<String, Object> throughput(LogIndex logs, List<Case> cases,
                                                   int threads, int millis) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            trial(pool, logs, cases, threads, 200, true);
            trial(pool, logs, cases, threads, 200, false);
            Trial index = trial(pool, logs, cases, threads, millis, true);
            Trial scan = trial(pool, logs, cases, threads, millis, false);
            scan = scan.plus(trial(pool, logs, cases, threads, millis, false));
            index = index.plus(trial(pool, logs, cases, threads, millis, true));
            return object("index", index.report(), "scan", scan.report());
        } finally {
            pool.shutdownNow();
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 3) throw new IllegalArgumentException("Usage: loom.Benchmark <count> <seed> <report.json>");
        int count = Integer.parseInt(args[0]);
        if (count < 1 || count > 500_000) throw new IllegalArgumentException("count must be 1..500000");
        long seed = Long.parseLong(args[1]);
        Runtime runtime = Runtime.getRuntime();
        int threads = Math.min(4, runtime.availableProcessors());
        int millis = Math.max(250, count / 100);
        long begin = System.nanoTime();
        List<Event> data = Dataset.generate(count, seed);
        long generated = System.nanoTime();
        LogIndex logs = new LogIndex(data);
        long built = System.nanoTime();
        if (logs.size() != count) throw new AssertionError("Index size mismatch");

        var cases = new ArrayList<Case>();
        var queries = new ArrayList<Map<String, Object>>();
        for (Request request : workload(data)) {
            Query q = request.query();
            Case c = new Case(request, logs.scan(q));
            check(c, logs.search(q));
            cases.add(c);
            queries.add(object("type", request.type(), "text", q.text(), "service", q.service(),
                    "level", q.level(), "from", q.from(), "to", q.to(), "limit", q.limit(),
                    "total", c.expected().total(), "returned", c.expected().hits().size()));
        }
        var report = object(
                "environment", object("javaVersion", System.getProperty("java.version"),
                        "vm", System.getProperty("java.vm.name"), "os", System.getProperty("os.name"),
                        "arch", System.getProperty("os.arch"), "processors", runtime.availableProcessors(),
                        "maxHeapBytes", runtime.maxMemory()),
                "parameters", object("count", count, "seed", seed, "from", data.get(0).timestamp(),
                        "to", data.get(count - 1).timestamp() + 1, "queryCount", cases.size(),
                        "warmupRounds", WARMUP, "measurementRounds", ROUNDS, "threads", threads,
                        "windowMs", millis, "windowOrder", "index,scan,scan,index",
                        "baseline", "pre-tokenized linear scan", "percentile", "nearest rank"),
                "generationMs", (generated - begin) / 1e6, "buildMs", (built - generated) / 1e6,
                "indexBytes", logs.indexBytes(), "queries", queries);
        latency(logs, cases, seed, report);
        report.put("throughput", throughput(logs, cases, threads, millis));
        report.put("accuracy", object("distinctCasesChecked", cases.size(),
                "measuredPairsChecked", ROUNDS * cases.size(), "mismatches", 0,
                "criteria", "exact total and ordered returned IDs, including concurrent calls"));
        Path target = Path.of(args[2]);
        if (target.getParent() != null) Files.createDirectories(target.getParent());
        Files.writeString(target, json(report) + "\n");
        System.out.println("Verified " + cases.size() + " cases, " + ROUNDS * cases.size()
                + " latency pairs, " + count + " events.");
    }

    private static Map<String, Object> object(Object... fields) {
        var result = new LinkedHashMap<String, Object>();
        for (int i = 0; i < fields.length; i += 2) result.put((String) fields[i], fields[i + 1]);
        return result;
    }

    private static String json(Object value) {
        if (value instanceof Map<?, ?> map) {
            var fields = new StringJoiner(",\n", "{", "}");
            map.forEach((key, item) -> fields.add(json(key) + ":" + json(item)));
            return fields.toString();
        }
        if (value instanceof List<?> list) {
            var items = new StringJoiner(",\n", "[", "]");
            list.forEach(item -> items.add(json(item)));
            return items.toString();
        }
        if (value instanceof Number) return value.toString();
        var out = new StringBuilder("\"");
        for (char ch : value.toString().toCharArray()) {
            if (ch == '"' || ch == '\\') out.append('\\');
            if (ch < 32) out.append(String.format("\\u%04x", (int) ch));
            else out.append(ch);
        }
        return out.append('"').toString();
    }
}
