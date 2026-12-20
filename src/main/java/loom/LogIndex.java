package loom;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Immutable, time-ordered snapshot. Internal row numbers are dense, regardless
 * of event IDs. All moving cursors belong to a single call, never the index.
 */
public final class LogIndex {
    private final Event[] events;
    private final long[] times;
    private final Map<String, Integer> words = new HashMap<>();
    private final Map<String, Integer> services = new HashMap<>();
    private final Map<String, Integer> levels = new HashMap<>();
    // Term k occupies postings[offsets[k] .. offsets[k + 1]) in ascending row order.
    private final int[] offsets;
    private final int[] postings;
    // Forward representation retained for the independent pre-tokenized scan.
    private final int[][] forward;

    public LogIndex(List<Event> input) {
        events = input.toArray(Event[]::new);
        times = new long[events.length];
        forward = new int[events.length][];
        for (int row = 0; row < events.length; row++) {
            Event e = events[row];
            if (row > 0 && (e.timestamp() < times[row - 1] ||
                    (e.timestamp() == times[row - 1] && e.id() <= events[row - 1].id()))) {
                throw new IllegalArgumentException("Expected ascending (timestamp, id) at row " + row);
            }
            times[row] = e.timestamp();
            List<String> tokens = Tokens.split(e.message());
            tokens.addAll(Tokens.split(e.traceId()));
            // A colon cannot occur in a tokenizer-produced word. This namespace
            // preserves case and delimiters for exact trace drill-down.
            tokens.add(":" + e.traceId());
            int[] keys = new int[tokens.size() + 2];
            keys[0] = intern(services, e.service());
            keys[1] = intern(levels, e.level());
            for (int i = 0; i < tokens.size(); i++) keys[i + 2] = intern(words, tokens.get(i));
            forward[row] = unique(keys);
        }

        // Two passes avoid one growable list per term, including rare trace IDs.
        offsets = new int[services.size() + levels.size() + words.size() + 1];
        for (int[] keys : forward) {
            for (int key : keys) offsets[key + 1]++;
        }
        for (int i = 1; i < offsets.length; i++) {
            offsets[i] = Math.addExact(offsets[i], offsets[i - 1]);
        }
        postings = new int[offsets[offsets.length - 1]];
        int[] write = offsets.clone();
        for (int row = 0; row < forward.length; row++) {
            for (int key : forward[row]) postings[write[key]++] = row;
        }
    }

    // Separate namespaces prevent e.g. a message containing "error" from
    // satisfying a level filter. Used only during construction.
    private int intern(Map<String, Integer> dictionary, String token) {
        Integer key = dictionary.get(token);
        if (key != null) return key;
        int next = words.size() + services.size() + levels.size();
        dictionary.put(token, next);
        return next;
    }

    private static int[] unique(int[] keys) {
        Arrays.sort(keys);
        int n = 0;
        for (int key : keys) {
            if (n == 0 || key != keys[n - 1]) keys[n++] = key;
        }
        return n == keys.length ? keys : Arrays.copyOf(keys, n);
    }

    public int size() {
        return events.length;
    }

    /**
     * Payload bytes of the three core primitive arrays only. Excludes dictionary
     * objects, array headers, source events, and the scan-only forward lists.
     * This is not a heap-size estimate.
     */
    public long indexBytes() {
        return Long.BYTES * (long) times.length +
                Integer.BYTES * ((long) offsets.length + postings.length);
    }

    public Result search(Query q) {
        return search(q, null);
    }

    /**
     * Invokes onMatch once for every match, newest first, even beyond limit.
     * Examined counts candidate rows visited, not binary-search comparisons:
     * for zero/one posting the span gives the exact total without enumeration.
     */
    public Result search(Query q, Consumer<Event> onMatch) {
        if (q.from() >= q.to()) return empty();
        int lo = lowerTime(q.from()), hi = lowerTime(q.to());
        if (lo == hi) return empty();
        Query.Terms terms = q.terms();
        List<String> tokens = Tokens.split(terms.keywords());
        if (terms.traceId() != null) tokens.add(":" + terms.traceId());
        int[] keys = new int[tokens.size() + (q.service().isEmpty() ? 0 : 1)
                + (q.level().isEmpty() ? 0 : 1)];
        int n = 0;
        if (!q.service().isEmpty()) keys[n++] = services.getOrDefault(q.service(), -1);
        if (!q.level().isEmpty()) keys[n++] = levels.getOrDefault(q.level(), -1);
        for (String token : tokens) keys[n++] = words.getOrDefault(token, -1);
        if (n == 0) return span(lo, hi, false, q.limit(), onMatch);
        keys = unique(keys);
        if (keys[0] < 0) return empty();

        Cursor[] cursors = new Cursor[keys.length];
        for (int i = 0; i < keys.length; i++) {
            int key = keys[i];
            int start = lowerRow(offsets[key], offsets[key + 1], lo);
            int end = lowerRow(start, offsets[key + 1], hi);
            if (start == end) return empty();
            cursors[i] = new Cursor(start, end);
        }
        if (cursors.length == 1) {
            return span(cursors[0].start, cursors[0].end, true, q.limit(), onMatch);
        }
        Arrays.sort(cursors, Comparator.comparingInt(Cursor::remaining));
        Cursor driver = cursors[0];
        int examined = 0, total = 0;
        List<Event> hits = new ArrayList<>(q.limit());
        candidates:
        while (driver.end > driver.start) {
            int candidate = postings[--driver.end];
            examined++;
            for (int i = 1; i < cursors.length; i++) {
                Cursor other = cursors[i];
                seek(other, candidate);
                if (other.end == other.start) break candidates;
                int found = postings[other.end - 1];
                if (found < candidate) {
                    // No row in (found, candidate] can satisfy this filter.
                    seek(driver, found);
                    continue candidates;
                }
                other.end--;
            }
            total++;
            if (hits.size() < q.limit()) hits.add(events[candidate]);
            if (onMatch != null) onMatch.accept(events[candidate]);
        }
        return new Result(total, examined, hits);
    }

    private static Result empty() {
        return new Result(0, 0, List.of());
    }

    private Result span(int start, int end, boolean indirect, int limit, Consumer<Event> onMatch) {
        int count = end - start;
        int examined = onMatch == null ? Math.min(limit, count) : count;
        List<Event> hits = new ArrayList<>(Math.min(limit, count));
        for (int i = 0; i < examined; i++) {
            int pos = end - 1 - i;
            Event event = events[indirect ? postings[pos] : pos];
            if (i < limit) hits.add(event);
            if (onMatch != null) onMatch.accept(event);
        }
        return new Result(count, examined, hits);
    }

    /** Full linear baseline. It never consults postings, time bounds or cursors to skip rows. */
    public Result scan(Query q) {
        Query.Terms terms = q.terms();
        String trace = terms.traceId();
        List<String> tokens = Tokens.split(terms.keywords());
        int[] ids = new int[tokens.size()];
        for (int i = 0; i < ids.length; i++) ids[i] = words.getOrDefault(tokens.get(i), -1);
        ids = unique(ids);
        int total = 0;
        List<Event> hits = new ArrayList<>(q.limit());
        rows:
        for (int row = events.length - 1; row >= 0; row--) {
            if (times[row] < q.from() || times[row] >= q.to()) continue;
            Event event = events[row];
            if (trace != null && !event.traceId().equals(trace)) continue;
            if (!q.service().isEmpty() && !event.service().equals(q.service())) continue;
            if (!q.level().isEmpty() && !event.level().equals(q.level())) continue;
            for (int id : ids) {
                if (Arrays.binarySearch(forward[row], id) < 0) continue rows;
            }
            total++;
            if (hits.size() < q.limit()) hits.add(event);
        }
        return new Result(total, events.length, hits);
    }

    private int lowerTime(long timestamp) {
        int lo = 0, hi = times.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (times[mid] < timestamp) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    private int lowerRow(int lo, int hi, int row) {
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (postings[mid] < row) lo = mid + 1;
            else hi = mid;
        }
        return lo;
    }

    // Descending exponential search then binary refinement. Neighbouring
    // candidates cost O(1); a gap of g rows costs O(log(g + 1)).
    private void seek(Cursor cursor, int target) {
        int hi = cursor.end - 1;
        if (hi < cursor.start || postings[hi] <= target) return;
        int step = 1;
        while (hi - cursor.start >= step && postings[hi - step] > target) {
            hi -= step;
            step <<= 1;
        }
        cursor.end = lowerRow(Math.max(cursor.start, hi - step + 1), hi, target + 1);
    }

    private static final class Cursor {
        final int start;
        int end;

        Cursor(int start, int end) {
            this.start = start;
            this.end = end;
        }

        int remaining() {
            return end - start;
        }
    }
}
