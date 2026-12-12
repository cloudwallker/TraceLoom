package loom;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** A fixed read-only route table. Only bind to IPv4 loopback. */
final class LocalServer implements AutoCloseable {
    private final HttpServer server;
    private final SearchApi api;
    private final Map<String,Asset> staticFiles;
    private final ThreadPoolExecutor workers;

    private record Asset(String type, byte[] bytes) {
        static Asset resource(String name, String type) throws IOException {
            try (InputStream in = LocalServer.class.getResourceAsStream("/web/" + name)) {
                if (in == null) throw new IOException("Missing application resource " + name);
                return new Asset(type, in.readAllBytes());
            }
        }

        static Asset json(String data) {
            return new Asset("application/json", data.getBytes(StandardCharsets.UTF_8));
        }
    }

    LocalServer(SearchApi api, int port) throws IOException {
        this.api = api;
        Asset home = Asset.resource("index.html", "text/html");
        staticFiles = Map.of("/", home, "/index.html", home,
                "/app.js", Asset.resource("app.js", "text/javascript"),
                "/style.css", Asset.resource("style.css", "text/css"),
                "/api/stats", Asset.json(api.stats),
                "/health", Asset.json("{\"status\":\"ready\"}"));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 64);
        int count = Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()));
        workers = new ThreadPoolExecutor(count, count, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(64), new ThreadPoolExecutor.CallerRunsPolicy());
        server.setExecutor(workers);
        server.createContext("/", this::handle);
    }

    String start() {
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            var request = exchange.getRequestHeaders();
            String host = request.getFirst("Host");
            int port = server.getAddress().getPort();
            String path = exchange.getRequestURI().getPath();
            if (!("127.0.0.1:" + port).equals(host) && !("localhost:" + port).equals(host)) {
                error(exchange, 403, "仅允许本机访问");
                return;
            }
            if (!exchange.getRequestMethod().equals("GET")) {
                exchange.getResponseHeaders().set("Allow", "GET");
                error(exchange, 405, "仅支持 GET");
                return;
            }
            if (path.startsWith("/api/") && ("cross-site".equals(request.getFirst("Sec-Fetch-Site"))
                    || (request.containsKey("Origin") && !("http://" + host).equals(request.getFirst("Origin"))))) {
                error(exchange, 403, "仅允许同源访问");
                return;
            }
            Asset body = staticFiles.get(path);
            if ("/api/search".equals(path)) {
                try {
                    body = Asset.json(api.search(exchange.getRequestURI().getRawQuery()));
                } catch (IllegalArgumentException invalid) {
                    error(exchange, 400, invalid.getMessage());
                    return;
                } catch (RuntimeException unexpected) {
                    error(exchange, 500, "查询失败");
                    return;
                }
            }
            if (body == null) error(exchange, 404, "资源不存在");
            else send(exchange, 200, body);
        }
    }

    private static void error(HttpExchange exchange, int status, String message) throws IOException {
        send(exchange, status, Asset.json("{\"error\":" + SearchApi.quote(message) + "}"));
    }

    private static void send(HttpExchange exchange, int status, Asset body) throws IOException {
        var h = exchange.getResponseHeaders();
        h.set("Content-Type", body.type() + "; charset=utf-8");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("Cache-Control", "no-store");
        h.set("Referrer-Policy", "no-referrer");
        h.set("Content-Security-Policy", "default-src 'self'; style-src 'self' 'unsafe-inline'; " +
                "object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'");
        exchange.sendResponseHeaders(status, body.bytes().length);
        exchange.getResponseBody().write(body.bytes());
    }

    @Override
    public void close() {
        server.stop(0);
        workers.shutdownNow();
    }
}
