package loom;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Dependency-free checks. No -ea flag required. */
public final class IndexTest {
    private static final String[] SERVICES = {"cart", "api", "checkout", "通知"};
    private static final String[] LEVELS = {"DEBUG", "INFO", "WARN", "ERROR"};
    private static final String[] WORDS = {
        "Payment", "cache", "cache", "用户", "失败", "login", "db", "42", "api", "slow", "Ångström"
    };

    private IndexTest() {}

    public static void main(String[] args) throws Exception {
        boundaries();
        intersections();
        LogIndex index = randomIndex(3_000);
        differential(index, 0x5EEDL, 4_000);
        concurrentReads(index);
        System.out.println("IndexTest OK: boundary cases, skip-ahead, 4000 differential, " +
                "3000 concurrent queries across 6 readers");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void rejects(Class<? extends RuntimeException> expected, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            if (expected.isInstance(ex)) return;
            throw ex;
        }
        throw new AssertionError("Expected " + expected.getName());
    }

    private static Query all(String text) {
        return new Query(text, "", "", Long.MIN_VALUE, Long.MAX_VALUE, 200);
    }

    private static List<Long> ids(List<Event> events) {
        return events.stream().map(Event::id).toList();
    }

    private static void expect(LogIndex index, Query query, Long... expected) {
        List<Event> callback = new ArrayList<>();
        Result counted = index.search(query, callback::add);
        Result result = index.search(query);
        Result scan = index.scan(query);
        List<Long> all = List.of(expected);
        List<Long> top = all.subList(0, Math.min(all.size(), query.limit()));
        check(ids(callback).equals(all), "Unexpected callbacks: " + query + " -> " + ids(callback));
        check(counted.total() == all.size() && result.total() == all.size() && scan.total() == all.size(),
                "Wrong total for " + query);
        check(ids(result.hits()).equals(top) && counted.hits().equals(result.hits()) &&
                scan.hits().equals(result.hits()), "Wrong order/limit for " + query);
        check(scan.examined() == index.size(), "Scan did not inspect the snapshot");
    }

    private static void boundaries() {
        LogIndex empty = new LogIndex(List.of());
        expect(empty, all(""));
        check(empty.search(all("a")).examined() == 0, "Empty snapshot");
        rejects(IllegalArgumentException.class, () -> new Query("", "", "", 0, 9, 0));
        rejects(IllegalArgumentException.class, () -> new Query("", "", "", 0, 9, 201));
        rejects(NullPointerException.class, () -> new Event(0, 0, "", "", "", null));
        Event first = new Event(-8, Long.MIN_VALUE, "shop", "ERROR", "t-01", "slow Cache hit");
        Event a = new Event(7, 50, "shop", "INFO", "t-02", "CACHE cache miss，用户超时");
        Event b = new Event(8, 50, "SHOP", "ERROR", "rt_03", "CACHE2 hit miss 𠀀");
        Event last = new Event(2, 51, "pay", "WARN", "a-b", "SHOP error 失败 Ångström");
        Event excluded = new Event(4, Long.MAX_VALUE, "", "", "", "");
        rejects(IllegalArgumentException.class, () -> new LogIndex(List.of(b, a)));
        rejects(IllegalArgumentException.class, () -> new LogIndex(List.of(last, b)));
        rejects(IllegalArgumentException.class, () -> new LogIndex(List.of(a, a)));

        List<Event> input = new ArrayList<>(List.of(first, a, b, last, excluded));
        LogIndex index = new LogIndex(input);
        input.clear();
        check(index.size() == 5, "Snapshot depends on caller list");
        rejects(UnsupportedOperationException.class, () -> index.search(all("")).hits().clear());
        expect(index, all(""), 2L, 8L, 7L, -8L);
        expect(index, all(" !; "), 2L, 8L, 7L, -8L);
        expect(index, all("CacHe Cache"), 7L, -8L);
        expect(index, all("cache2"), 8L);
        expect(index, all("CACHE t-02"), 7L);
        expect(index, all("trace:t-02"), 7L);
        expect(index, all("trace:T-02"));
        expect(index, all("trace:t_02"));
        expect(index, all("trace:cache"));
        expect(index, all("trace:t-02   Cache 用户 超时"), 7L);
        expect(index, all("trace:T-02 Cache"));
        expect(index, all("trace:t-02 CACHE hit"));
        expect(index, all("trace:rt_03 miss 𠀀"), 8L);
        expect(index, all("Rt_03 miss 𠀀"), 8L);
        expect(index, all("用户 时 超"), 7L);
        expect(index, all("失败 åNGSTRÖM"), 2L);
        expect(index, all("shop error"), 2L);
        expect(index, all("not-present"));
        expect(index, new Query("shop", "shop", "ERROR", 0, 100, 2));
        expect(index, new Query("", "SHOP", "ERROR", 50, 51, 1), 8L);
        expect(index, new Query("", "shop", "INFO", 50, 51, 1), 7L);
        expect(index, new Query("", "", "error", 50, 51, 1));
        expect(index, new Query("", "", "", 50, 51, 1), 8L, 7L);
        expect(index, new Query("miss", "", "", 50, 51, 1), 8L, 7L);
        expect(index, new Query("miss", "", "", 51, 51, 1));
        expect(index, new Query("miss", "", "", 51, -1, 1));
        expect(index, new Query("", "", "", Long.MIN_VALUE, Long.MIN_VALUE + 1, 1), -8L);
        check(index.search(new Query("miss", "", "", 50, 51, 1)).examined() == 1,
                "Single posting should use the span length for total");

        LogIndex single = new LogIndex(List.of(new Event(1, 2, "s", "INFO", "x", "x X y")));
        // Five keys (including the exact trace), one sentinel, five references.
        check(single.indexBytes() == 8L + 4L * (6 + 5), "Index payload accounting");
        expect(single, all("x y"), 1L);
        expect(single, all("xy"));
    }

    private static void intersections() {
        List<Event> input = new ArrayList<>();
        for (int i = 0; i < 4096; i++) {
            String message = i < 1900 ? "red" : i < 2300 ? "red blue" : "blue";
            input.add(new Event(i, i, "gateway", "INFO", "id" + i, message));
        }
        LogIndex index = new LogIndex(input);
        Query q = new Query("red blue", "gateway", "INFO", 0, 4096, 3);
        List<Event> matches = new ArrayList<>();
        Result result = index.search(q, matches::add);
        check(result.total() == 400 && ids(result.hits()).equals(List.of(2299L, 2298L, 2297L)),
                "Incorrect intersection");
        check(result.examined() <= 401, "Disjoint tail was not skipped");
        check(matches.size() == 400, "Truncated callback");
        for (int i = 0; i < matches.size(); i++) {
            check(matches.get(i).id() == 2299 - i, "Callback order");
        }
        expect(index, all("blue red id1900"), 1900L);
        expect(index, all("red blue id1899"));
        expect(index, all("red blue id2300"));
        check(index.search(all("red blue id1900")).examined() == 1, "Rare posting not used");
        rejects(IllegalStateException.class, () -> index.search(q, event -> {
            throw new IllegalStateException("consumer interrupted");
        }));
        check(index.search(q).equals(result), "A failing consumer mutated the index");
    }

    private static String pick(Random random, String[] choices) {
        return choices[random.nextInt(choices.length)];
    }

    private static LogIndex randomIndex(int n) {
        Random random = new Random(12345);
        List<Event> events = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            StringBuilder message = new StringBuilder();
            int words = random.nextInt(9);
            for (int j = 0; j < words; j++) {
                message.append(pick(random, WORDS)).append(random.nextBoolean() ? '_' : ' ');
            }
            events.add(new Event(11L * i, i / 4 - 35, pick(random, SERVICES), pick(random, LEVELS),
                    "trace-" + random.nextInt(90), message.toString()));
        }
        return new LogIndex(events);
    }

    private static void differential(LogIndex index, long seed, int rounds) {
        Random random = new Random(seed);
        for (int i = 0; i < rounds; i++) {
            String text = switch (random.nextInt(8)) {
                case 0 -> "";
                case 1 -> "unknown";
                case 2 -> "Trace-" + random.nextInt(90);
                case 3 -> "trace " + pick(random, WORDS) + " " + pick(random, WORDS);
                case 4 -> "db-db API";
                case 5 -> pick(random, WORDS) + "." + pick(random, WORDS);
                case 6 -> "trace:trace-" + random.nextInt(90) + " " + pick(random, WORDS);
                default -> pick(random, WORDS);
            };
            long from = random.nextBoolean() ? -100 : random.nextInt(850) - 100;
            long to = random.nextBoolean() ? 900 : random.nextInt(850) - 100;
            Query q = new Query(text, random.nextBoolean() ? "" : pick(random, SERVICES),
                    random.nextBoolean() ? "" : pick(random, LEVELS), from, to, 1 + random.nextInt(200));
            Result expected = index.scan(q);
            Result actual = index.search(q);
            if (actual.total() != expected.total() || !actual.hits().equals(expected.hits()) ||
                    actual.examined() < actual.hits().size() || actual.examined() > index.size() ||
                    expected.examined() != index.size()) {
                throw new AssertionError("Mismatch seed=" + seed + " round=" + i + " " + q);
            }
            if (i % 7 == 0) {
                List<Event> seen = new ArrayList<>();
                Result all = index.search(q, seen::add);
                check(all.total() == seen.size() && all.total() == expected.total(), "Callback count");
                check(seen.subList(0, all.hits().size()).equals(expected.hits()), "Callback prefix");
                for (int j = 1; j < seen.size(); j++) {
                    check(seen.get(j - 1).id() > seen.get(j).id(), "Callback repeated or out of order");
                }
            }
        }
    }

    private static void concurrentReads(LogIndex index) throws Exception {
        var pool = Executors.newFixedThreadPool(6);
        var gate = new CountDownLatch(1);
        var tasks = new ArrayList<Future<?>>();
        try {
            for (int i = 0; i < 6; i++) {
                int seed = i + 300;
                tasks.add(pool.submit(() -> {
                    gate.await();
                    differential(index, seed, 500);
                    return null;
                }));
            }
            gate.countDown();
            for (var task : tasks) task.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
    }
}
