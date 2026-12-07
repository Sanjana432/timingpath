import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class Smoke {
    private static final String BRANCHED = """
            node,src,5
            node,short,7
            node,verify,13
            node,sink,6
            edge,src,short,3
            edge,short,sink,2
            edge,src,verify,4
            edge,verify,sink,3
            """;

    public static void main(String[] args) throws Exception {
        detectsCriticalPathChange();
        computesSlackAcrossDisconnectedSinks();
        acceptsZeroDelayWithoutAnOverride();
        rejectsInvalidCircuits();
        servesDashboardAndTimingAnalysis();
        System.out.println("TimingPath passed 5 smoke checks.");
    }

    private static void detectsCriticalPathChange() throws Exception {
        String report = compact(Main.analyze(BRANCHED, 30, "verify", 4L));
        String baseline = object(report, "baseline");
        String candidate = object(report, "candidate");

        requireField(baseline, "criticalDelay", 31);
        requireField(baseline, "worstSlack", -1);
        requirePath(baseline, "[\"src\",\"verify\",\"sink\"]");
        requireField(candidate, "criticalDelay", 23);
        requireField(candidate, "worstSlack", 7);
        requirePath(candidate, "[\"src\",\"short\",\"sink\"]");

        String verifyBefore = node(baseline, "verify");
        requireField(verifyBefore, "arrival", 22);
        requireField(verifyBefore, "required", 21);
        requireField(verifyBefore, "slack", -1);

        String verifyAfter = node(candidate, "verify");
        requireField(verifyAfter, "delay", 4);
        requireField(verifyAfter, "arrival", 13);
        requireField(verifyAfter, "required", 21);
        requireField(verifyAfter, "slack", 8);

        String sourceAfter = node(candidate, "src");
        requireField(sourceAfter, "arrival", 5);
        requireField(sourceAfter, "required", 12);
        requireField(sourceAfter, "slack", 7);
    }

    private static void computesSlackAcrossDisconnectedSinks() throws Exception {
        String report = compact(Main.analyze(BRANCHED + "node,independent,33\n", 30, null, null));
        String baseline = object(report, "baseline");
        requirePath(baseline, "[\"independent\"]");
        requireField(baseline, "criticalDelay", 33);
        requireField(baseline, "worstSlack", -3);
        requireField(node(baseline, "independent"), "required", 30);
        requireField(node(baseline, "sink"), "slack", -1);
    }

    private static void acceptsZeroDelayWithoutAnOverride() throws Exception {
        String report = compact(Main.analyze("node,idle,0\n", 10, null, null));
        String baseline = object(report, "baseline");
        String candidate = object(report, "candidate");
        requireField(baseline, "criticalDelay", 0);
        requireField(candidate, "worstSlack", 10);
        requirePath(candidate, "[\"idle\"]");
    }

    private static void rejectsInvalidCircuits() throws Exception {
        reject("unknown endpoint", BRANCHED + "edge,missing,sink,0\n", 30, null, null);
        reject("duplicate gate", BRANCHED + "node,verify,2\n", 30, null, null);
        reject("duplicate edge", BRANCHED + "edge,src,verify,4\n", 30, null, null);
        reject("cycle", BRANCHED + "edge,sink,src,1\n", 30, null, null);
        reject("negative delay", "node,src,-1\n", 30, null, null);
        reject("unknown override", BRANCHED, 30, "missing", 4L);
        reject("zero clock", BRANCHED, 0, null, null);
    }

    private static void servesDashboardAndTimingAnalysis() throws Exception {
        var server = Main.startServer(0);
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var dashboard = get(client, base + "/");
            if (dashboard.statusCode() != 200 || !dashboard.body().contains("Static timing analysis")) {
                throw new AssertionError("The dashboard is not available over HTTP");
            }
            var sample = get(client, base + "/api/sample");
            if (sample.statusCode() != 200 || !sample.body().contains("\"circuit\":")) {
                throw new AssertionError("The example circuit is not available over HTTP");
            }
            String endpoint = base + "/api/analyze?clock=30&override=verify&delay=4";
            var response = post(client, endpoint, BRANCHED);
            if (response.statusCode() != 200) {
                throw new AssertionError("Expected a report, got " + response.statusCode() + ": " + response.body());
            }
            String report = compact(response.body());
            requireField(object(report, "baseline"), "worstSlack", -1);
            requireField(object(report, "candidate"), "worstSlack", 7);
            var invalid = post(client, endpoint, BRANCHED + "edge,sink,src,1\n");
            if (invalid.statusCode() != 400 || !invalid.body().contains("\"error\":")) {
                throw new AssertionError("Expected HTTP 400 with a validation message");
            }
            if (post(client, endpoint, " ".repeat(Main.MAX_BYTES + 1)).statusCode() != 413) {
                throw new AssertionError("Expected HTTP 413 for an oversized circuit");
            }
        } finally {
            server.stop(0);
        }
    }

    private static HttpResponse<String> get(HttpClient client, String url) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> post(HttpClient client, String url, String circuit) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "text/plain; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofString(circuit)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void reject(String problem, String circuit, long clock, String gate, Long delay) throws Exception {
        try {
            Main.analyze(circuit, clock, gate, delay);
        } catch (IllegalArgumentException expected) {
            if (expected.getMessage() == null || expected.getMessage().isBlank()) {
                throw new AssertionError(problem + " should return a useful validation message", expected);
            }
            return;
        }
        throw new AssertionError("Accepted " + problem);
    }

    private static String compact(String json) {
        return json.replaceAll("\\s+", "");
    }

    // The test fixtures contain numeric fields and ASCII identifiers only.
    private static String object(String json, String key) {
        String marker = "\"" + key + "\":{";
        int index = json.indexOf(marker);
        if (index < 0) {
            throw new AssertionError("Missing timing section " + key + " in " + json);
        }
        int start = index + marker.length() - 1;
        int depth = 0;
        for (int cursor = start; cursor < json.length(); cursor++) {
            char token = json.charAt(cursor);
            if (token == '{') {
                depth++;
            } else if (token == '}' && --depth == 0) {
                return json.substring(start, cursor + 1);
            }
        }
        throw new AssertionError("Unclosed timing section " + key);
    }

    private static String node(String section, String id) {
        Pattern descriptor = Pattern.compile("\\{[^{}]*\"id\":\"" + Pattern.quote(id) + "\"[^{}]*}");
        Matcher match = descriptor.matcher(section);
        if (!match.find()) {
            throw new AssertionError("Missing node " + id + " in " + section);
        }
        return match.group();
    }

    private static void requireField(String json, String name, long expected) {
        Pattern field = Pattern.compile("\"" + Pattern.quote(name) + "\":(-?\\d+)[,}]");
        Matcher found = field.matcher(json);
        if (!found.find() || Long.parseLong(found.group(1)) != expected) {
            throw new AssertionError("Expected " + name + "=" + expected + " in " + json);
        }
    }

    private static void requirePath(String section, String expected) {
        if (!section.contains("\"criticalPath\":" + expected)) {
            throw new AssertionError("Expected path " + expected + " in " + section);
        }
    }
}
