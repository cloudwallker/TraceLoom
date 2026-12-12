package loom;

import java.awt.Desktop;
import java.io.IOException;
import java.net.BindException;
import java.net.URI;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class Main {
    private Main() {}

    public static void main(String[] args) {
        try {
            run(args);
        } catch (BindException ex) {
            System.err.println("Port is in use. Try --port 0 for an available loopback port.");
            System.exit(2);
        } catch (IOException | IllegalArgumentException ex) {
            System.err.println("TraceLoom: " + ex.getMessage());
            System.exit(2);
        }
    }

    private static void run(String[] args) throws IOException {
        Map<String, String> flags = new HashMap<>();
        Set<String> values = Set.of("--port", "--count", "--seed", "--file", "--export");
        for (int i = 0; i < args.length; i++) {
            String key = args[i];
            if (key.equals("--help")) {
                System.out.println("java -jar TraceLoom.jar [--count 100000 --seed 20260608 | --file logs.tsv] " +
                        "[--port 0] [--open] [--export new-file.tsv]");
                return;
            }
            if (flags.containsKey(key)) throw new IllegalArgumentException("Repeated option " + key);
            if (key.equals("--open")) {
                flags.put(key, "true");
            } else if (values.contains(key) && i + 1 < args.length && !args[i + 1].startsWith("--")) {
                flags.put(key, args[++i]);
            } else {
                throw new IllegalArgumentException("Unknown or incomplete option. Try --help.");
            }
        }
        int port = Integer.parseInt(flags.getOrDefault("--port", "0"));
        if (port < 0 || port > 65535) throw new IllegalArgumentException("Port must be 0..65535");
        boolean fromFile = flags.containsKey("--file");
        if (fromFile && (flags.containsKey("--count") || flags.containsKey("--seed")))
            throw new IllegalArgumentException("Use --file or --count/--seed separately");
        int count = Integer.parseInt(flags.getOrDefault("--count", "100000"));
        if (count < 1 || count > 500_000) throw new IllegalArgumentException("Count must be 1..500000");
        long seed = Long.parseLong(flags.getOrDefault("--seed", "20260608"));
        List<Event> events = fromFile ? EventFiles.read(Path.of(flags.get("--file"))) : Dataset.generate(count, seed);
        if (flags.containsKey("--export")) {
            EventFiles.write(Path.of(flags.get("--export")), events);
            System.out.println("Exported " + events.size() + " rows.");
            return;
        }
        SearchApi api = new SearchApi(events, fromFile ? "file" : "synthetic");
        LocalServer server = new LocalServer(api, port);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close, "traceloom-stop"));
        String url = server.start();
        System.out.println("TraceLoom ready  " + url);
        System.out.println("Indexed " + events.size() + " events. Press Ctrl+C to stop.");
        if (flags.containsKey("--open")) {
            try {
                if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(URI.create(url));
            } catch (IOException | UnsupportedOperationException ex) {
                System.err.println("Please open the address above in your browser.");
            }
        }
    }
}
