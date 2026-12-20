package loom;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.HashMap;
import java.util.PriorityQueue;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** Thread-safe view of one immutable index. No unbounded query or result cache. */
final class SearchApi {
    private static final List<String> LEVELS = List.of("INFO", "WARN", "ERROR", "DEBUG");
    private static final Set<String> PARAMETERS = Set.of(
            "q", "service", "level", "from", "to", "limit", "compare", "histogram", "topServices");
    private final LogIndex index;
    private final long first, end;
    final String stats;

    SearchApi(List<Event> rows, String source) {
        if (rows.isEmpty()) throw new IllegalArgumentException("Empty snapshot");
        long start = System.nanoTime();
        index = new LogIndex(rows);
        double buildMs = (System.nanoTime() - start) / 1e6;
        first = rows.get(0).timestamp();
        end = rows.get(rows.size() - 1).timestamp() + 1;
        Set<String> services = new TreeSet<>();
        for (Event row : rows) services.add(row.service());
        stats = "{\"count\":" + index.size() + ",\"minTime\":" + first +
                ",\"maxTime\":" + (end - 1) + ",\"indexBytes\":" + index.indexBytes() +
                ",\"buildMs\":" + buildMs + ",\"source\":" + quote(source) +
                ",\"services\":" + array(services) + ",\"levels\":" + array(LEVELS) + "}";
    }

    private static String array(java.util.Collection<String> values) {
        return values.stream().map(SearchApi::quote).collect(Collectors.joining(",", "[", "]"));
    }

    static String quote(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') out.append('\\');
            if (c < 32 || c == '<' || c == '>' || c == '&') {
                out.append(String.format("\\u%04x", (int) c));
            } else out.append(c);
        }
        return out.append('"').toString();
    }

    static String event(Event e) {
        return "{\"id\":" + e.id() + ",\"timestamp\":" + e.timestamp() +
                ",\"service\":" + quote(e.service()) + ",\"level\":" + quote(e.level()) +
                ",\"traceId\":" + quote(e.traceId()) + ",\"message\":" + quote(e.message()) + "}";
    }

    private static Map<String,String> parse(String query) {
        Map<String,String> p = new HashMap<>();
        if (query == null || query.isEmpty()) return p;
        if (query.length() > 8192) throw new IllegalArgumentException("查询过长");
        for (String item : query.split("&")) {
            int pos = item.indexOf('=');
            if (pos < 1 || !PARAMETERS.contains(item.substring(0, pos)))
                throw new IllegalArgumentException("未知的查询参数");
            String key = item.substring(0, pos);
            String value;
            try {
                value = URLDecoder.decode(item.substring(pos + 1), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("URL 编码无效");
            }
            if (value.indexOf('\uFFFD') >= 0 || value.codePoints().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("查询中包含无效字符");
            if (p.put(key, value.strip()) != null) throw new IllegalArgumentException("查询参数重复");
        }
        return p;
    }

    private static long number(Map<String,String> p, String key, long fallback, long min, long max) {
        if (!p.containsKey(key)) return fallback;
        try {
            long n = Long.parseLong(p.get(key));
            if (min <= n && n <= max) return n;
        } catch (NumberFormatException ignored) { /* report only the known field */ }
        throw new IllegalArgumentException(key + " 必须为 " + min + " 到 " + max + " 之间的整数");
    }

    private static boolean flag(Map<String,String> p, String key, boolean fallback) {
        return switch (p.getOrDefault(key, Boolean.toString(fallback))) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key + " 必须为 true 或 false");
        };
    }

    String search(String rawQuery) {
        Map<String,String> p = parse(rawQuery);
        String text = p.getOrDefault("q", "");
        if (text.codePointCount(0, text.length()) > 512) throw new IllegalArgumentException("最多输入 512 个字符");
        String level = p.getOrDefault("level", "");
        if (!level.isEmpty() && !LEVELS.contains(level)) throw new IllegalArgumentException("日志级别无效");
        long from = number(p, "from", first, 0, 4102444799999L);
        long to = number(p, "to", end, 1, 4102444800000L);
        if (from >= to) throw new IllegalArgumentException("结束时间必须晚于开始时间");
        int limit = (int) number(p, "limit", 50, 1, 200);
        Query q = new Query(text, p.getOrDefault("service",""), level, from, to, limit);
        Query.Terms terms = q.terms();
        if (terms.traceId() != null && !terms.traceId().matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}"))
            throw new IllegalArgumentException("请提供完整的 Trace ID");
        if (!terms.keywords().isEmpty() && Tokens.split(terms.keywords()).isEmpty())
            throw new IllegalArgumentException("请至少输入一个有效词项");
        boolean compare = flag(p, "compare", false);
        boolean histogram = flag(p, "histogram", true);
        int topServices = (int) number(p, "topServices", 0, 1, 20);

        long started = System.nanoTime();
        Result result = index.search(q);
        double elapsed = (System.nanoTime() - started) / 1000.0;
        StringBuilder out = new StringBuilder("{\"total\":").append(result.total())
                .append(",\"examined\":").append(result.examined()).append(",\"elapsedMicros\":").append(elapsed);
        if (compare) {
            started = System.nanoTime();
            Result scan = index.scan(q);
            double micros = (System.nanoTime() - started) / 1000.0;
            boolean equal = result.total() == scan.total() && result.hits().equals(scan.hits());
            out.append(",\"scan\":{\"examined\":").append(scan.examined())
                    .append(",\"total\":").append(scan.total()).append(",\"elapsedMicros\":")
                    .append(micros).append(",\"equal\":").append(equal).append("}");
        }
        if (histogram || topServices > 0) appendAggregates(q, out, histogram, topServices);
        out.append(",\"hits\":[");
        int i = 0;
        for (Event event : result.hits()) {
            if (i++ > 0) out.append(',');
            out.append(event(event));
        }
        return out.append("]}").toString();
    }

    // Keep aggregation separate: the exact count of a single posting list can be
    // computed in O(log n), while its chart visits all matching rows.
    private void appendAggregates(Query q, StringBuilder out, boolean histogram, int topServices) {
        long begin = System.nanoTime();
        long span = q.to() - q.from();
        int bins = histogram ? (int)Math.min(48L, span) : 0;
        Map<String, ServiceCounts> services = new HashMap<>();
        int[][] counts = new int[bins][LEVELS.size()];
        index.search(q, event -> {
            if (histogram) {
                int i = (int) ((event.timestamp() - q.from()) * bins / span);
                counts[i][LEVELS.indexOf(event.level())]++;
            }
            if (topServices > 0) {
                ServiceCounts service = services.computeIfAbsent(event.service(), ServiceCounts::new);
                service.total++;
                if (event.level().equals("ERROR")) service.errors++;
            }
        });
        if (topServices > 0) appendServices(out, services, topServices);
        double micros = (System.nanoTime() - begin) / 1000.0;
        if (topServices > 0) out.append(",\"aggregationMicros\":").append(micros);
        if (!histogram) return;
        out.append(",\"histogramMicros\":").append(micros);
        out.append(",\"histogram\":[");
        for (int i = 0; i < bins; i++) {
            if (i > 0) out.append(',');
            // Inverse of floor(offset * bins / span), including short windows.
            out.append("{\"start\":").append(q.from() + (span * i + bins - 1) / bins);
            for (int j = 0; j < LEVELS.size(); j++)
                out.append(",\"").append(LEVELS.get(j)).append("\":").append(counts[i][j]);
            out.append('}');
        }
        out.append(']');
    }

    private static final class ServiceCounts {
        final String name;
        int total, errors;
        ServiceCounts(String name) { this.name = name; }
    }

    private static void appendServices(StringBuilder out, Map<String, ServiceCounts> services, int limit) {
        Comparator<ServiceCounts> bestFirst = Comparator.comparingInt((ServiceCounts s) -> s.total)
                .reversed().thenComparing(s -> s.name);
        // Keep only the requested leaders in the heap, with the weakest at its head.
        var leaders = new PriorityQueue<>(limit, bestFirst.reversed());
        for (ServiceCounts service : services.values()) {
            if (leaders.size() == limit && bestFirst.compare(service, leaders.element()) >= 0) continue;
            if (leaders.size() == limit) leaders.remove();
            leaders.add(service);
        }
        out.append(",\"topServices\":").append(leaders.stream().sorted(bestFirst)
                .map(s -> "{\"service\":" + quote(s.name) + ",\"total\":" + s.total + ",\"errors\":" + s.errors + "}")
                .collect(Collectors.joining(",", "[", "]")));
    }
}
