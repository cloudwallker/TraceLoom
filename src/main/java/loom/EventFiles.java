package loom;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Strict headerless UTF-8 TSV. Validation errors never include the source log. */
public final class EventFiles {
    private static final int MAX_ROWS = 1_000_000;
    private static final int MAX_CHARS = 16_384;
    private static final long MAX_BYTES = 256L * 1024 * 1024;
    private static final long MAX_ID = 9_007_199_254_740_991L;
    private static final long MAX_TIME = 4_102_444_799_999L;
    private static final Pattern SERVICE = Pattern.compile("[\\p{L}\\p{Nd}][\\p{L}\\p{Nd}._-]{0,63}");
    private static final Pattern TRACE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}");
    private static final Set<String> LEVELS = Set.of("INFO", "WARN", "DEBUG", "ERROR");

    private EventFiles() {}

    public static List<Event> read(Path file) throws IOException {
        if (Files.size(file) > MAX_BYTES) throw invalid(1, "文件超过 256 MiB");
        List<Event> events = new ArrayList<>();
        Set<Long> ids = new HashSet<>();
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder();
        // Frame bytes before decoding: bound unbroken lines and report malformed
        // UTF-8 on the offending physical line, not a buffered reader's next line.
        byte[] block = new byte[64 * 1024];
        byte[] line = new byte[MAX_CHARS * 4 + 4]; // UTF-8 + optional BOM and CR
        int used = 0;
        long total = 0;
        try (var stream = Files.newInputStream(file)) {
            int n;
            while ((n = stream.read(block)) != -1) {
                total += n;
                if (total > MAX_BYTES) throw invalid(events.size() + 1, "文件超过 256 MiB");
                for (int i = 0; i < n; i++) {
                    if (block[i] == '\n') {
                        if (used > 0 && line[used - 1] == '\r') used--;
                        parse(line, used, decoder, events, ids);
                        used = 0;
                    } else {
                        if (used == line.length) throw invalid(events.size() + 1, "行超过 16384 个字符");
                        line[used++] = block[i];
                    }
                }
            }
            if (used > 0) parse(line, used, decoder, events, ids);
        }
        if (events.isEmpty()) throw invalid(1, "文件为空");
        events.sort(Comparator.comparingLong(Event::timestamp).thenComparingLong(Event::id));
        return List.copyOf(events);
    }

    private static void parse(byte[] line, int size, CharsetDecoder decoder,
                              List<Event> events, Set<Long> ids) throws IOException {
        int number = events.size() + 1;
        if (number > MAX_ROWS) throw invalid(number, "文件超过 100 万行");
        String text;
        try {
            text = decoder.decode(ByteBuffer.wrap(line, 0, size)).toString();
        } catch (CharacterCodingException ex) {
            throw invalid(number, "UTF-8 编码无效");
        }
        if (number == 1 && text.startsWith("\uFEFF")) text = text.substring(1);
        checkLength(text, number);
        String[] fields = text.split("\t", 7);
        if (fields.length != 6) throw invalid(number, "需要 6 个制表符分隔的字段");
        long id = number(fields[0], MAX_ID, "id", number);
        long timestamp = number(fields[1], MAX_TIME, "timestamp", number);
        Event event = new Event(id, timestamp, fields[2], fields[3], fields[4], fields[5]);
        validate(event, number, ids);
        events.add(event);
    }

    private static long number(String text, long max, String field, int line) throws IOException {
        if (text.isEmpty()) throw invalid(line, field + " 不能为空");
        long value = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') throw invalid(line, field + " 需要十进制非负整数");
            value = value * 10 + (c - '0');
            if (value > max) throw invalid(line, field + " 超出允许范围");
        }
        return value;
    }

    private static void checkLength(String text, int line) throws IOException {
        if (text.codePointCount(0, text.length()) > MAX_CHARS) {
            throw invalid(line, "行超过 16384 个字符");
        }
    }

    private static void validate(Event event, int line, Set<Long> ids) throws IOException {
        if (event == null) throw invalid(line, "事件不能为空");
        if (event.id() < 0 || event.id() > MAX_ID) throw invalid(line, "id 超出允许范围");
        if (!ids.add(event.id())) throw invalid(line, "id 重复");
        if (event.timestamp() < 0 || event.timestamp() > MAX_TIME) {
            throw invalid(line, "timestamp 超出允许范围");
        }
        if (!SERVICE.matcher(event.service()).matches()) throw invalid(line, "service 名称无效");
        if (!LEVELS.contains(event.level())) throw invalid(line, "level 仅支持 INFO/WARN/DEBUG/ERROR");
        if (!TRACE.matcher(event.traceId()).matches()) throw invalid(line, "traceId 无效");
        if (event.message().isBlank()) throw invalid(line, "message 不能为空");
        if (event.message().codePoints().anyMatch(c -> Character.isISOControl(c) ||
                c == 0xFEFF || Character.getType(c) == Character.SURROGATE)) {
            throw invalid(line, "message 含控制字符、额外 BOM 或无效码点");
        }
    }

    /** Preserve supplied row order. Validate everything before creating the destination. */
    public static void write(Path file, List<Event> events) throws IOException {
        if (events.isEmpty()) throw invalid(1, "文件为空");
        if (events.size() > MAX_ROWS) throw invalid(MAX_ROWS + 1, "文件超过 100 万行");
        Event[] rows = events.toArray(Event[]::new);
        Set<Long> ids = new HashSet<>();
        long bytes = 0;
        for (int i = 0; i < rows.length; i++) {
            validate(rows[i], i + 1, ids);
            String text = format(rows[i]);
            checkLength(text, i + 1);
            bytes += text.getBytes(StandardCharsets.UTF_8).length + 1L;
            if (bytes > MAX_BYTES) throw invalid(i + 1, "文件超过 256 MiB");
        }
        try (var output = new BufferedOutputStream(Files.newOutputStream(file,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
            for (Event event : rows) {
                output.write(format(event).getBytes(StandardCharsets.UTF_8));
                output.write('\n');
            }
        }
    }

    private static String format(Event event) {
        return event.id() + "\t" + event.timestamp() + "\t" + event.service() + "\t" +
                event.level() + "\t" + event.traceId() + "\t" + event.message();
    }

    private static IOException invalid(int line, String reason) {
        return new IOException("第 " + line + " 行：" + reason);
    }
}
