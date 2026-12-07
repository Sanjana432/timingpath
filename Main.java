import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.stream.Collectors;

public final class Main {
    static final String SAMPLE = """
            # A frame reaches the output through either the arithmetic or verification branch.
            node,source,0
            node,decode,28
            node,alu,34
            node,verify,24
            node,output,5
            edge,source,decode,2
            edge,decode,alu,3
            edge,alu,output,0
            edge,source,verify,3
            edge,verify,output,35
            """;
    static final long SAMPLE_CLOCK = 75;
    static final String SAMPLE_GATE = "verify";
    static final long SAMPLE_DELAY = 35;
    static final int MAX_BYTES = 40_000;
    static final long MAX_PS = 1_000_000_000L;

    record Edge(String from, String to, long delay) {}
    record Graph(Map<String, Long> delays, Map<String, List<Edge>> outgoing, List<Edge> edges, List<String> order) {}
    record Node(String id, long delay, long arrival, long required, int depth) {
        long slack() { return required - arrival; }
    }
    record Timing(long criticalDelay, long worstSlack, List<String> path, List<Node> nodes) {}

    static long parseTime(String text, String name, long minimum) {
        if (text == null || !text.matches("[0-9]{1,10}")) {
            throw new IllegalArgumentException(name + " must be an integer in picoseconds.");
        }
        long value = Long.parseLong(text);
        if (value < minimum || value > MAX_PS) {
            throw new IllegalArgumentException(name + " must be from " + minimum + " to " + MAX_PS + " ps.");
        }
        return value;
    }

    static String identifier(String name) {
        if (!name.matches("[a-z][a-z0-9_]{0,23}")) {
            throw new IllegalArgumentException("Use node IDs with a lowercase letter followed by at most 23 lowercase letters, digits or underscores.");
        }
        return name;
    }

    static Graph parse(String circuit) {
        if (circuit.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) {
            throw new IllegalArgumentException("The circuit must fit in 40 KB.");
        }
        var delays = new TreeMap<String, Long>();
        var edges = new ArrayList<Edge>();
        var seen = new HashSet<String>();
        if (circuit.startsWith("\uFEFF")) circuit = circuit.substring(1);
        int lineNumber = 0;
        for (String raw : circuit.split("\\R")) {
            lineNumber++;
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] row = line.split(",", -1);
            for (int i = 0; i < row.length; i++) row[i] = row[i].strip();
            try {
                if (row[0].equals("node") && row.length == 3) {
                    String id = identifier(row[1]);
                    if (delays.putIfAbsent(id, parseTime(row[2], "Gate delay", 0)) != null) {
                        throw new IllegalArgumentException("Duplicate node " + id + ".");
                    }
                } else if (row[0].equals("edge") && row.length == 4) {
                    String from = identifier(row[1]);
                    String to = identifier(row[2]);
                    if (!seen.add(from + ":" + to)) throw new IllegalArgumentException("Duplicate edge.");
                    edges.add(new Edge(from, to, parseTime(row[3], "Interconnect delay", 0)));
                } else {
                    throw new IllegalArgumentException("Use node,ID,delay or edge,FROM,TO,delay.");
                }
            } catch (IllegalArgumentException error) {
                throw new IllegalArgumentException("Line " + lineNumber + ": " + error.getMessage());
            }
            if (delays.size() > 128 || edges.size() > 512) {
                throw new IllegalArgumentException("Use at most 128 nodes and 512 edges.");
            }
        }
        if (delays.isEmpty()) throw new IllegalArgumentException("Add at least one node.");
        var outgoing = new HashMap<String, List<Edge>>();
        var degrees = new HashMap<String, Integer>();
        for (String id : delays.keySet()) {
            outgoing.put(id, new ArrayList<>());
            degrees.put(id, 0);
        }
        for (Edge edge : edges) {
            if (!delays.containsKey(edge.from()) || !delays.containsKey(edge.to())) {
                throw new IllegalArgumentException("Unknown endpoint on edge " + edge.from() + " → " + edge.to() + ".");
            }
            outgoing.get(edge.from()).add(edge);
            degrees.merge(edge.to(), 1, Integer::sum);
        }
        var ready = new PriorityQueue<String>();
        degrees.forEach((node, count) -> { if (count == 0) ready.add(node); });
        var order = new ArrayList<String>();
        while (!ready.isEmpty()) {
            String id = ready.remove();
            order.add(id);
            for (Edge edge : outgoing.get(id)) {
                if (degrees.merge(edge.to(), -1, Integer::sum) == 0) ready.add(edge.to());
            }
        }
        if (order.size() != delays.size()) throw new IllegalArgumentException("The circuit contains a cycle.");
        return new Graph(delays, outgoing, edges, order);
    }

    static Timing solve(Graph graph, long clock, String gate, Long delay) {
        var gateDelay = new HashMap<>(graph.delays());
        if (gate != null) gateDelay.put(gate, delay);
        var arrival = new HashMap<String, Long>();
        var predecessor = new HashMap<String, String>();
        var depth = new HashMap<String, Integer>();
        String criticalSink = null;
        long criticalDelay = -1;
        for (String id : graph.order()) {
            long output = arrival.getOrDefault(id, 0L) + gateDelay.get(id);
            arrival.put(id, output);
            int nextDepth = depth.getOrDefault(id, 0) + 1;
            List<Edge> edges = graph.outgoing().get(id);
            if (edges.isEmpty() && (output > criticalDelay || output == criticalDelay && id.compareTo(criticalSink) < 0)) {
                criticalSink = id;
                criticalDelay = output;
            }
            for (Edge edge : edges) {
                String to = edge.to();
                long next = output + edge.delay();
                Long previous = arrival.get(to);
                if (previous == null || next > previous || next == previous && id.compareTo(predecessor.get(to)) < 0) {
                    arrival.put(to, next);
                    predecessor.put(to, id);
                }
                depth.merge(to, nextDepth, Math::max);
            }
        }
        var required = new HashMap<String, Long>();
        for (String id : graph.order().reversed()) {
            List<Edge> edges = graph.outgoing().get(id);
            long deadline = clock;
            for (Edge edge : edges) {
                long limit = required.get(edge.to()) - edge.delay() - gateDelay.get(edge.to());
                deadline = Math.min(deadline, limit);
            }
            required.put(id, deadline);
        }
        var path = new ArrayList<String>();
        for (String id = criticalSink; id != null; id = predecessor.get(id)) path.add(id);
        List<Node> nodes = graph.order().stream().map(id -> new Node(
                id, gateDelay.get(id), arrival.get(id), required.get(id), depth.getOrDefault(id, 0))).toList();
        return new Timing(criticalDelay, clock - criticalDelay, path.reversed(), nodes);
    }

    private static String quote(String input) {
        var escaped = new StringBuilder("\"");
        for (char symbol : input.toCharArray()) {
            switch (symbol) {
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                default -> {
                    if (symbol < 32) escaped.append(String.format("\\u%04x", (int) symbol));
                    else escaped.append(symbol);
                }
            }
        }
        return escaped.append('"').toString();
    }

    private static String timingJson(Timing timing) {
        String path = timing.path().stream().map(Main::quote).collect(Collectors.joining(","));
        String nodes = timing.nodes().stream().map(n -> """
                {"id":%s,"delay":%s,"arrival":%s,"required":%s,"slack":%s,"depth":%s}"""
                .formatted(quote(n.id()), n.delay(), n.arrival(), n.required(), n.slack(), n.depth()))
                .collect(Collectors.joining(","));
        return """
                {"criticalDelay":%s,"worstSlack":%s,"criticalPath":[%s],"nodes":[%s]}"""
                .formatted(timing.criticalDelay(), timing.worstSlack(), path, nodes);
    }

    static String analyze(String circuit, long clock, String gate, Long delay) {
        if (clock < 1 || clock > MAX_PS) throw new IllegalArgumentException("Clock period is out of range.");
        if ((gate == null) != (delay == null)) {
            throw new IllegalArgumentException("Supply both a gate and its candidate delay.");
        }
        Graph graph = parse(circuit);
        if (gate != null && (!graph.delays().containsKey(gate) || delay < 0 || delay > MAX_PS)) {
            throw new IllegalArgumentException("Select an existing gate and a delay within range.");
        }
        Timing baseline = solve(graph, clock, null, null);
        Timing candidate = gate == null ? baseline : solve(graph, clock, gate, delay);
        String edges = graph.edges().stream().map(e -> """
                {"from":%s,"to":%s,"delay":%s}""".formatted(quote(e.from()), quote(e.to()), e.delay()))
                .collect(Collectors.joining(","));
        return """
                {"clock":%s,"gate":%s,"delay":%s,"baseline":%s,"candidate":%s,"edges":[%s]}"""
                .formatted(clock, gate == null ? "null" : quote(gate), delay, timingJson(baseline),
                        timingJson(candidate), edges);
    }

    private static String sampleJson() {
        return """
                {"circuit":%s,"clock":%s,"gate":%s,"delay":%s,"format":%s}"""
                .formatted(quote(SAMPLE), SAMPLE_CLOCK, quote(SAMPLE_GATE), SAMPLE_DELAY,
                        quote("Use node,ID,delay and edge,FROM,TO,delay rows. Lines starting with # are comments."));
    }

    static HttpServer startServer(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 16);
        server.createContext("/", Main::handle);
        server.start();
        return server;
    }

    private static Map<String, String> query(String raw) {
        var values = new HashMap<String, String>();
        if (raw == null) return values;
        if (raw.length() > 160) throw new IllegalArgumentException("The request query is too long.");
        for (String field : raw.split("&", -1)) {
            String[] pair = field.split("=", 2);
            String name = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            if (pair.length != 2 || !List.of("clock", "override", "delay").contains(name)
                    || values.putIfAbsent(name, URLDecoder.decode(pair[1], StandardCharsets.UTF_8)) != null) {
                throw new IllegalArgumentException("Use clock with optional override and delay query fields.");
            }
        }
        return values;
    }

    private static void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            if (path.equals("/api/analyze") && method.equals("POST")) {
                try {
                    byte[] body = exchange.getRequestBody().readNBytes(MAX_BYTES + 1);
                    if (body.length > MAX_BYTES) {
                        json(exchange, 413, error("The circuit must fit in 40 KB."));
                        return;
                    }
                    var q = query(exchange.getRequestURI().getRawQuery());
                    long clock = parseTime(q.get("clock"), "Clock period", 1);
                    String gate = q.get("override");
                    Long delay = q.containsKey("delay") ? parseTime(q.get("delay"), "Candidate gate delay", 0) : null;
                    json(exchange, 200, analyze(utf8(body), clock, gate, delay));
                } catch (IllegalArgumentException | java.nio.charset.CharacterCodingException failure) {
                    json(exchange, 400, error(failure instanceof IllegalArgumentException
                            ? failure.getMessage() : "The circuit must be UTF-8."));
                }
                return;
            }
            if (path.equals("/api/sample") && method.equals("GET")) {
                json(exchange, 200, sampleJson());
                return;
            }
            if (method.equals("GET")) {
                switch (path) {
                    case "/" -> page(exchange, "index.html", "text/html; charset=utf-8");
                    case "/style.css" -> page(exchange, "style.css", "text/css; charset=utf-8");
                    case "/app.js" -> page(exchange, "app.js", "text/javascript; charset=utf-8");
                    default -> json(exchange, 404, error("Resource not found."));
                }
            } else {
                json(exchange, 405, error("Method unavailable."));
            }
        }
    }

    private static String utf8(byte[] body) throws java.nio.charset.CharacterCodingException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
    }

    private static String error(String message) {
        return "{\"error\":" + quote(message) + "}";
    }

    private static void json(HttpExchange exchange, int status, String body) throws IOException {
        respond(exchange, status, "application/json; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    private static void page(HttpExchange exchange, String name, String mime) throws IOException {
        respond(exchange, 200, mime, Files.readAllBytes(Path.of("web", name)));
    }

    private static void respond(HttpExchange exchange, int status, String mime, byte[] bytes) throws IOException {
        var headers = exchange.getResponseHeaders();
        headers.set("Content-Type", mime);
        headers.set("Cache-Control", "no-store");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    public static void main(String[] args) {
        try {
            if (args.length == 1 && args[0].equals("demo")) {
                System.out.println(analyze(SAMPLE, SAMPLE_CLOCK, SAMPLE_GATE, SAMPLE_DELAY));
            } else if ((args.length == 1 || args.length == 2) && args[0].equals("serve")) {
                int port = args.length == 2 ? Integer.parseInt(args[1]) : 8198;
                if (port < 1 || port > 65535) throw new IllegalArgumentException("Port must be from 1 to 65535.");
                if (!Files.isRegularFile(Path.of("web", "index.html"))) {
                    throw new IllegalArgumentException("Start the server from the TimingPath project directory.");
                }
                startServer(port);
                System.out.printf("TimingPath is available at http://127.0.0.1:%d/%n", port);
            } else if ((args.length == 3 || args.length == 5) && args[0].equals("analyze")) {
                try (var input = Files.newInputStream(Path.of(args[1]))) {
                    byte[] raw = input.readNBytes(MAX_BYTES + 1);
                    if (raw.length > MAX_BYTES) throw new IllegalArgumentException("The circuit must fit in 40 KB.");
                    long clock = parseTime(args[2], "Clock period", 1);
                    String gate = args.length == 5 ? args[3] : null;
                    Long delay = args.length == 5 ? parseTime(args[4], "Candidate gate delay", 0) : null;
                    System.out.println(analyze(utf8(raw), clock, gate, delay));
                }
            } else {
                throw new IllegalArgumentException("Use: demo | serve [port] | analyze FILE CLOCK [GATE DELAY]");
            }
        } catch (IllegalArgumentException | IOException failure) {
            System.err.println("TimingPath: " + failure.getMessage());
            System.exit(1);
        }
    }
}
