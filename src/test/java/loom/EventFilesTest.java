package loom;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.List;

/** Small I/O fixtures only. Pass examples/demo.tsv to also verify the demo trace. */
public final class EventFilesTest {
    private static final String GOOD = "0\t0\t网关.api-2\tINFO\tt1\t中文日志";
    private static final String PREFIX = "1\t1\torders\tDEBUG\tt2\t";

    private EventFilesTest() {}

    public static void main(String[] args) throws IOException {
        Path dir = Files.createTempDirectory("traceloom-tsv-");
        Path input = dir.resolve("input.tsv");
        Path output = dir.resolve("export.tsv");
        try {
            roundTrip(input, output);
            invalidInputs(input);
            invalidExports(dir.resolve("refused.tsv"));
            if (args.length == 1) demo(Path.of(args[0]));
        } finally {
            Files.deleteIfExists(input);
            Files.deleteIfExists(output);
            Files.deleteIfExists(dir.resolve("refused.tsv"));
            Files.deleteIfExists(dir);
        }
        System.out.println("EventFilesTest OK: UTF-8, sorting, export, no overwrite, validation");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    @FunctionalInterface
    private interface IoCall {
        void run() throws IOException;
    }

    private static void expectError(int line, String reason, IoCall action) throws IOException {
        try {
            action.run();
        } catch (IOException ex) {
            String message = ex.getMessage();
            check(message.contains("第 " + line + " 行") && message.contains(reason), "Bad diagnostic: " + message);
            check(!message.contains("private-fixture") && !message.contains("\t"), "Row contents disclosed");
            return;
        }
        throw new AssertionError("Accepted invalid " + reason);
    }

    private static void roundTrip(Path input, Path output) throws IOException {
        String max = "9007199254740991\t4102444799999\tpayments\tWARN\tx_1:3.9-a\t终点";
        String tie = "2\t1\tapi\tERROR\tt2\t同毫秒的较大 id";
        Files.writeString(input, "\uFEFF" + max + "\r\n" + tie + "\n" + GOOD + "\r\n" + PREFIX + "😀");
        List<Event> rows = EventFiles.read(input);
        check(rows.stream().map(Event::id).toList().equals(List.of(0L, 1L, 2L, 9007199254740991L)),
                "Timestamp/id ordering or numeric boundary");
        check(rows.get(1).message().equals("😀"), "Supplementary character");
        EventFiles.write(output, rows);
        check(Files.readString(output).startsWith(GOOD + "\n"), "Expected UTF-8 LF with no BOM");
        check(EventFiles.read(output).equals(rows), "TSV round trip");
        try {
            EventFiles.write(output, rows.subList(0, 1));
            throw new AssertionError("Overwrote existing file");
        } catch (FileAlreadyExistsException expected) {
            check(EventFiles.read(output).equals(rows), "Existing file changed");
        }
        String longest = PREFIX + "😀".repeat(16_384 - PREFIX.length());
        Files.writeString(input, GOOD + "\n" + longest + "\r\n" + max);
        check(EventFiles.read(input).size() == 3, "Code-point limit across input block boundary");
        Files.writeString(input, longest + "x");
        expectError(1, "16384", () -> EventFiles.read(input));
    }

    private static void invalidInputs(Path input) throws IOException {
        Files.writeString(input, "");
        expectError(1, "空", () -> EventFiles.read(input));
        String secret = "private-fixture";
        String ok = PREFIX + secret;
        String[][] invalid = {
            { "", "6" }, { ok + "\tmore", "6" }, { "00" + ok.substring(1), "重复" },
            { "9007199254740992" + ok.substring(1), "id" }, { "-" + ok, "id" },
            { "1\t4102444800000" + ok.substring(3), "timestamp" },
            { "1\t-1" + ok.substring(3), "timestamp" },
            { ok.replace("orders", "bad name"), "service" },
            { ok.replace("orders", "x".repeat(65)), "service" },
            { ok.replace("DEBUG", "debug"), "level" },
            { ok.replace("t2", ""), "traceId" },
            { ok.replace("t2", "x".repeat(129)), "traceId" },
            { PREFIX + "   ", "message" }, { ok + "\u0000", "message" },
            { "\uFEFF" + ok, "id" }
        };
        for (String[] test : invalid) {
            Files.writeString(input, GOOD + "\n" + test[0] + "\n");
            expectError(2, test[1], () -> EventFiles.read(input));
        }
        Files.writeString(input, GOOD + "\n" + ok + "\n");
        Files.write(input, new byte[]{(byte) 0xC3, 0x28}, StandardOpenOption.APPEND);
        expectError(3, "UTF-8", () -> EventFiles.read(input));
    }

    private static void invalidExports(Path file) throws IOException {
        Event event = new Event(1, 0, "api", "INFO", "trace", "one");
        expectError(1, "空", () -> EventFiles.write(file, List.of()));
        expectError(2, "重复", () -> EventFiles.write(file, List.of(event, event)));
        expectError(1_000_001, "100 万", () -> EventFiles.write(file, Collections.nCopies(1_000_001, event)));
        for (String text : List.of("bad\tcolumn", "bad\nline", "bad\rline", "\uD800")) {
            var invalid = new Event(2, 0, "api", "INFO", "trace", text);
            expectError(2, "message", () -> EventFiles.write(file, List.of(event, invalid)));
        }
        check(Files.notExists(file), "Invalid data left a partial export");
    }

    private static void demo(Path path) throws IOException {
        List<Event> events = EventFiles.read(path);
        check(events.size() == 21, "Demo size");
        LogIndex index = new LogIndex(events);
        Result chain = index.search(new Query("a420cafe01", "", "", 0, Long.MAX_VALUE, 200));
        check(chain.total() == 9 && chain.hits().stream().map(Event::service).distinct().count() == 5,
                "Expected a nine-event, five-service trace");
        Result timeout = index.search(new Query("支付 超时", "payments", "ERROR", 0, Long.MAX_VALUE, 200));
        check(timeout.total() == 2, "Demo Chinese search");
        System.out.println("Demo OK: 21 events, 9-event trace across 5 services, 2 payment timeouts");
    }
}
