package loom;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.stream.IntStream;
import java.util.regex.Pattern;

public final class ApiTest {
    private ApiTest() {}
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static String get(HttpClient client, String endpoint, int status) throws Exception {
        HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(endpoint)).build(),
                HttpResponse.BodyHandlers.ofString());
        check(response.statusCode() == status, "HTTP status for " + endpoint);
        return response.body();
    }

    public static void main(String[] args) throws Exception {
        List<Event> rows = IntStream.range(0, 101)
                .mapToObj(i -> new Event(i, 1000 + i, "shop", "INFO", "Key-" + i, "测试 <b>日志</b> \"\\"))
                .toList();
        SearchApi api = new SearchApi(rows, "file");
        for (int span : new int[]{1, 2, 47, 48, 49, 100, 101}) {
            String result = api.search("from=1000&to=" + (1000+span) + "&limit=1&compare=true");
            check(result.contains("\"total\":" + span + ",") && result.contains("\"equal\":true"), "counts");
            var m = Pattern.compile("\"start\":(\\d+),\"INFO\":(\\d+)").matcher(result);
            int seen = 0, bins = 0;
            while (m.find()) {
                check(Integer.parseInt(m.group(1)) == 1000 + seen, "bucket boundaries");
                seen += Integer.parseInt(m.group(2));
                bins++;
            }
            check(seen == span && bins == Math.min(span,48), "accuracy past top-k");
        }
        SearchApi services = new SearchApi(List.of(
                new Event(1,1000,"zeta","ERROR","A","timeout"),
                new Event(2,1001,"beta","INFO","A","timeout"),
                new Event(3,1001,"alpha","ERROR","A","timeout"),
                new Event(4,1002,"zeta","WARN","A","timeout"),
                new Event(5,1003,"beta","ERROR","B","timeout"),
                new Event(6,1004,"alpha","ERROR","A","retry")), "file");
        String top = services.search("q=trace:A+timeout&limit=1&topServices=2&compare=true");
        check(top.contains("\"topServices\":[{\"service\":\"zeta\",\"total\":2,\"errors\":1}," +
                "{\"service\":\"alpha\",\"total\":1,\"errors\":1}]"), "count past limit and break ties by name");
        check(top.contains("\"histogram\":[") && top.contains("\"equal\":true"), "shared aggregation");
        String filteredTop = services.search("level=ERROR&from=1001&to=1003&topServices=3&histogram=false");
        check(filteredTop.contains("\"topServices\":[{\"service\":\"alpha\",\"total\":1,\"errors\":1}]") &&
                !filteredTop.contains("histogram"), "time and severity filtering without histogram");
        check(services.search("q=absent&topServices=1").contains("\"topServices\":[]"), "empty ranking");
        check(!services.search("").contains("topServices"), "aggregation is opt-in");
        try (LocalServer server = new LocalServer(api, 0)) {
            var client = HttpClient.newHttpClient();
            String base = server.start();
            check(get(client,base,200).contains("TraceLoom"),"UI");
            check(get(client,base+"api/stats",200).contains("\"count\":101"),"snapshot");
            String query = base + "api/search?";
            String data = get(client,query+"q=trace%3AKey-2&compare=true&histogram=false",200);
            check(data.contains("\"id\":2,") && !data.contains("<b>") &&
                    !data.contains("histogram") && data.contains("\"equal\":true"), "escaping or compare");
            String filtered = get(client,query+"q=trace%3AKey-2+%E6%B5%8B%E8%AF%95+b&compare=true",200);
            check(filtered.contains("\"total\":1,") && filtered.contains("\"id\":2,") &&
                    filtered.contains("\"equal\":true") && filtered.contains("\"INFO\":1,"),
                    "Trace plus terms must filter both hits and histogram");
            check(get(client,query+"q=trace:Key-2+absent",200).contains("\"total\":0,"),
                    "Trace without matching terms");
            check(get(client,query+"topServices=1&limit=1",200).contains("\"service\":\"shop\",\"total\":101,\"errors\":0"),
                    "HTTP service counts");
            for (String bad : List.of("topServices=0","topServices=21","topServices=bad","bad=value","limit=201","limit=0","from=4&to=2","compare=no",
                    "q=trace:+word","q=trace:bad%21+word","q=trace:Key-2+%21",
                    "from=a","q=a&q=b","q=%00","q=trace:","level=INVALID","q=" + "x".repeat(513)))
                check(get(client,query+bad,400).contains("\"error\""),"error response");
            get(client,base+"missing",404);
            var cross = HttpRequest.newBuilder(URI.create(query)).header("Origin","https://example.invalid").build();
            check(client.send(cross,HttpResponse.BodyHandlers.discarding()).statusCode()==403,"cross-origin");
            var post = HttpRequest.newBuilder(URI.create(query)).POST(HttpRequest.BodyPublishers.noBody()).build();
            check(client.send(post,HttpResponse.BodyHandlers.discarding()).statusCode()==405,"method");
        }
        System.out.println("ApiTest OK: loopback server, query validation, histogram and exact trace.");
    }
}
