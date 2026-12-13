package io.github.ralfbattenfeld.test.bootable.library.kafkatoxiproxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Asserts what {@link KafkaToxiproxyTestBootableExtension} does with its lifecycle calls and its configuration, in this
 * JVM and without the ToxiProxy server: the happy path runs against a fake of the few HTTP endpoints of the ToxiProxy
 * server API the extension calls - {@code GET /version}, {@code GET /proxies}, {@code POST /proxies} and {@code
 * DELETE /proxies/<name>} - and the failure paths against the API address nothing answers on. The real server and the
 * real broker behind the proxy are what the IT of this module asserts; this test is the surefire-phase half of the
 * module.
 * <p>
 * The extension instance is per test method here, unlike the sequence-style unit tests of the other libraries: every
 * test of this class configures its own proxy and its own marker file, and the fake server keeps the proxies of the
 * test that created them, so a test never depends on the state another test left behind.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("KafkaToxiproxyTestBootableExtension puts a ToxiProxy in front of a broker and takes it away again")
class KafkaToxiproxyTestBootableExtensionTest {

    /** Marker file of this test, relative to the module base directory, as the other libraries do it. */
    private static final Path MARKER_FILE = Path.of("target", "kafka-toxiproxy-unit-markers.txt");

    /** An upstream of the fake proxy: no broker is behind it in this test, the fake does not connect upstream. */
    private static final String UPSTREAM = "127.0.0.1:19092";

    @Test
    @Order(1)
    @DisplayName("stop() without a start() reports the no-op instead of failing")
    void stopWithoutStartReports() throws Exception {
        Files.deleteIfExists(MARKER_FILE);
        final var extension = new KafkaToxiproxyTestBootableExtension();
        // The contract of the API: stop() tolerates a call without a preceding successful start().
        extension.stop();
        assertFalse(extension.isStarted(), "stop() left the extension in the started state");
        assertEquals("not-started", extension.bootstrapServers(), "the endpoint of a never-started proxy");
        // A stop() that never started reports to the log only: the marker file is the configuration of a start(),
        // and this extension never had one.
        assertFalse(Files.isRegularFile(MARKER_FILE),
                "the no-op stop() wrote a marker file although it had no configuration: " + MARKER_FILE);
    }

    @Test
    @Order(2)
    @DisplayName("the accessors of a proxy that is not running refuse to hand one out")
    void accessorsBeforeStartThrow() {
        final var extension = new KafkaToxiproxyTestBootableExtension();
        assertThrows(IllegalStateException.class, extension::client, "client() of a never-started proxy");
        assertThrows(IllegalStateException.class, extension::proxy, "proxy() of a never-started proxy");
        assertThrows(IllegalStateException.class, extension::clientProperties,
                "clientProperties() of a never-started proxy");
    }

    @Test
    @Order(3)
    @DisplayName("start() fails when no ToxiProxy server answers and no binary is named")
    void startWithoutServerFails() throws Exception {
        Files.deleteIfExists(MARKER_FILE);
        final var extension = new KafkaToxiproxyTestBootableExtension();
        final var properties = configuration(closedPort());
        // No server on the API address and no toxiproxy.executable: the start cannot bring a proxy up, and the API
        // says so instead of leaving a half-started extension behind.
        final var failure = assertThrows(IllegalStateException.class, () -> extension.start(properties));
        assertTrue(String.valueOf(failure.getCause()).contains("no ToxiProxy server answers"),
                "the failure of " + failure);
        assertFalse(extension.isStarted(), "a failed start() left the extension in the started state");
        assertEquals("not-started", extension.bootstrapServers(), "the endpoint after a failed start()");
        assertEquals(1, extension.getStartCount(), "the failed start() was not counted");
        assertTrue(Files.readString(MARKER_FILE).contains(KafkaToxiproxyTestBootableExtension.START_MARKER),
                "the failed start() wrote no FAILED marker: " + Files.readString(MARKER_FILE));
        // The contract of the API: start() twice, and a failed start() counts as a call.
        assertThrows(IllegalStateException.class, () -> extension.start(properties));
        assertEquals(2, extension.getStartCount(), "the second failed start() was not counted");
    }

    @Test
    @Order(4)
    @DisplayName("start() rejects a malformed upstream before it touches any server")
    void startRejectsMalformedUpstream() throws Exception {
        Files.deleteIfExists(MARKER_FILE);
        final var extension = new KafkaToxiproxyTestBootableExtension();
        final var properties = configuration(closedPort());
        properties.setProperty(KafkaToxiproxyTestBootableExtension.UPSTREAM_PROPERTY, "not-an-endpoint");
        // The configuration is resolved before the server is contacted: a broken upstream must not put a server
        // process on the machine first. The rejection surfaces as the start failure of the API, with the
        // IllegalArgumentException of the configuration as its cause.
        final var failure = assertThrows(IllegalStateException.class, () -> extension.start(properties));
        assertTrue(String.valueOf(failure.getCause()).contains(KafkaToxiproxyTestBootableExtension.UPSTREAM_PROPERTY),
                "the failure of " + failure);
        assertFalse(extension.isStarted(), "the rejected start() left the extension in the started state");
    }

    @Test
    @Order(5)
    @DisplayName("start() creates the proxy on the server, stop() deletes the proxy it created")
    void startCreatesAndStopDeletesTheProxy() throws Exception {
        Files.deleteIfExists(MARKER_FILE);
        try (final var server = new FakeToxiProxyServer()) {
            final var extension = new KafkaToxiproxyTestBootableExtension();
            final var properties = configuration(server.port());
            extension.start(properties);
            assertTrue(extension.isStarted(), "start() did not leave the extension in the started state");
            assertEquals(1, extension.getStartCount(), "start() was not the first call");
            assertEquals("kafka", extension.getProxyName(), "the name of the proxy of the configuration");
            assertEquals("http://127.0.0.1:" + server.port(), extension.apiUrl(), "the API address in effect");
            assertEquals(UPSTREAM, extension.upstream(), "the upstream of the proxy");
            assertTrue(extension.bootstrapServers().startsWith("127.0.0.1:"),
                    () -> "the proxy reports no listen endpoint: " + extension.bootstrapServers());
            assertFalse(extension.bootstrapServers().endsWith(":0"),
                    "the listen port of the proxy was not resolved by the server: " + extension.bootstrapServers());
            assertNotNull(extension.client().version(), "the client of the running proxy cannot reach its server");
            assertEquals(1, server.proxyCount(), "the proxy of the extension is not on the server");
            assertEquals(UPSTREAM, server.upstreamOf("kafka"), "the proxy on the server forwards to the upstream");

            extension.stop();
            assertFalse(extension.isStarted(), "stop() left the extension in the started state");
            assertEquals(0, server.proxyCount(),
                    "the proxy this extension created is still on the server after stop()");
            // The markers of the whole lifecycle, in the file the configuration named.
            final var markers = Files.readString(MARKER_FILE);
            assertTrue(markers.contains(KafkaToxiproxyTestBootableExtension.START_MARKER),
                    "no STARTED marker: " + markers);
            assertTrue(markers.contains(KafkaToxiproxyTestBootableExtension.STOP_MARKER),
                    "no STOPPED marker: " + markers);
        }
    }

    @Test
    @Order(6)
    @DisplayName("start() twice is idempotent, and stop() leaves a proxy the extension did not create alone")
    void secondStartReusesAndStopLeavesForeignProxyAlone() throws Exception {
        Files.deleteIfExists(MARKER_FILE);
        try (final var server = new FakeToxiProxyServer()) {
            // A proxy of the name the extension uses, already on the server: it belongs to whoever created it.
            server.createProxy("kafka", "127.0.0.1:0", UPSTREAM);
            final var extension = new KafkaToxiproxyTestBootableExtension();
            final var properties = configuration(server.port());
            extension.start(properties);
            assertTrue(extension.isStarted(), "start() did not reuse the proxy of the server");
            assertEquals(1, server.proxyCount(), "the second start() put another proxy on the server");
            // The second call reports the running proxy instead of putting a second one on the port.
            extension.start(properties);
            assertEquals(2, extension.getStartCount(), "the second start() was not counted");
            assertEquals(1, server.proxyCount(), "the repeated start() put another proxy on the server");
            assertTrue(Files.readString(MARKER_FILE).contains("already running"),
                    "the repeated start() did not report the running proxy: " + Files.readString(MARKER_FILE));

            extension.stop();
            assertEquals(1, server.proxyCount(),
                    "stop() deleted a proxy the extension did not create: it is not its to delete");
        }
    }

    /** The configuration of a start() against the API address {@code port}: loopback, explicit upstream, markers. */
    private static Properties configuration(final int port) {
        final var properties = new Properties();
        properties.setProperty(KafkaToxiproxyTestBootableExtension.HOST_PROPERTY, "127.0.0.1");
        properties.setProperty(KafkaToxiproxyTestBootableExtension.PORT_PROPERTY, Integer.toString(port));
        properties.setProperty(KafkaToxiproxyTestBootableExtension.UPSTREAM_PROPERTY, UPSTREAM);
        properties.setProperty(KafkaToxiproxyTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        return properties;
    }

    /**
     * A port nothing listens on: bound and released again, so the operating system hands out one that is free at the
     * moment of the test - the connect of the test then fails with connection refused, the failure the extension has to
     * report.
     */
    private static int closedPort() throws IOException {
        try (final var socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /**
     * The fake of the ToxiProxy server API the extension calls: {@code GET /version}, {@code GET /proxies} (the list
     * the extension searches for a proxy of its name), {@code POST /proxies} and {@code DELETE /proxies/<name>}. A
     * listen port of {@code :0} is resolved to a free port by the fake, as the real server does.
     */
    private static final class FakeToxiProxyServer implements AutoCloseable {

        private final HttpServer _server;

        /** The proxies of the server, by name: {@code name -> listen -> upstream}. */
        private final Map<String, String[]> _proxies = new LinkedHashMap<>();

        private final AtomicInteger _portSequence = new AtomicInteger(20_000);

        FakeToxiProxyServer() throws IOException {
            _server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            _server.createContext("/", this::handle);
            _server.start();
        }

        int port() {
            return _server.getAddress().getPort();
        }

        int proxyCount() {
            synchronized (_proxies) {
                return _proxies.size();
            }
        }

        String upstreamOf(final String name) {
            synchronized (_proxies) {
                final var proxy = _proxies.get(name);
                return proxy == null ? null : proxy[1];
            }
        }

        /** Puts a proxy on the server the way {@code POST /proxies} would, for the foreign-proxy test. */
        void createProxy(final String name, final String listen, final String upstream) {
            synchronized (_proxies) {
                _proxies.put(name, new String[] { resolve(listen), upstream });
            }
        }

        @Override
        public void close() {
            _server.stop(0);
        }

        private void handle(final HttpExchange exchange) throws IOException {
            final var path = exchange.getRequestURI().getPath();
            final var method = exchange.getRequestMethod();
            try {
                if ("GET".equals(method) && "/version".equals(path)) {
                    respond(exchange, 200, "{\"version\":\"fake-1.0\"}");
                } else if ("POST".equals(method) && "/proxies".equals(path)) {
                    create(exchange);
                } else if ("GET".equals(method) && "/proxies".equals(path)) {
                    list(exchange);
                } else if ("GET".equals(method) && path.startsWith("/proxies/")) {
                    read(exchange, path.substring("/proxies/".length()));
                } else if ("DELETE".equals(method) && path.startsWith("/proxies/")) {
                    delete(exchange, path.substring("/proxies/".length()));
                } else {
                    respond(exchange, 404, "{\"error\":\"not found\",\"status\":404}");
                }
            } finally {
                exchange.close();
            }
        }

        private void create(final HttpExchange exchange) throws IOException {
            final var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            final var name = field(body, "name");
            final var listen = resolve(field(body, "listen"));
            final var upstream = field(body, "upstream");
            if (name == null || listen == null || upstream == null) {
                respond(exchange, 400, "{\"message\":\"name, listen and upstream are required\"}");
                return;
            }
            synchronized (_proxies) {
                if (_proxies.containsKey(name)) {
                    respond(exchange, 409, "{\"error\":\"proxy already exists\",\"status\":409}");
                    return;
                }
                _proxies.put(name, new String[] { listen, upstream });
            }
            respond(exchange, 201, proxyJson(name, listen, upstream));
        }

        /**
         * The proxies of the server as the JSON object the real server answers {@code GET /proxies} with: keyed by the
         * name of every proxy, the shape the client of toxiproxy-java parses.
         */
        private void list(final HttpExchange exchange) throws IOException {
            synchronized (_proxies) {
                final var proxies = _proxies.entrySet().stream()
                        .map(entry -> "\"" + entry.getKey() + "\":"
                                + proxyJson(entry.getKey(), entry.getValue()[0], entry.getValue()[1]))
                        .reduce((first, second) -> first + "," + second).orElse("");
                respond(exchange, 200, "{" + proxies + "}");
            }
        }

        private void read(final HttpExchange exchange, final String name) throws IOException {
            synchronized (_proxies) {
                final var proxy = _proxies.get(name);
                if (proxy == null) {
                    // The "error" key is what the client of toxiproxy-java recognises as its error shape.
                    respond(exchange, 404, "{\"error\":\"proxy not found\",\"status\":404}");
                    return;
                }
                respond(exchange, 200, proxyJson(name, proxy[0], proxy[1]));
            }
        }

        private void delete(final HttpExchange exchange, final String name) throws IOException {
            synchronized (_proxies) {
                if (_proxies.remove(name) == null) {
                    respond(exchange, 404, "{\"error\":\"proxy not found\",\"status\":404}");
                    return;
                }
            }
            exchange.sendResponseHeaders(204, -1);
        }

        /** The proxy JSON the real server answers with, the shape the client of toxiproxy-java parses. */
        private static String proxyJson(final String name, final String listen, final String upstream) {
            return "{\"name\":\"" + name + "\",\"listen\":\"" + listen + "\",\"upstream\":\"" + upstream
                    + "\",\"enabled\":true}";
        }

        /** Resolves a listen endpoint of port {@code 0} to a port of the fake's own sequence. */
        private String resolve(final String listen) {
            final var colon = listen.lastIndexOf(':');
            if (colon < 0 || !"0".equals(listen.substring(colon + 1))) {
                return listen;
            }
            return listen.substring(0, colon + 1) + _portSequence.incrementAndGet();
        }

        /** The value of a {@code "key":"value"} pair of the request body of the fake; good enough for its JSON. */
        private static String field(final String body, final String key) {
            final var quoted = '"' + key + "\":\"";
            final var start = body.indexOf(quoted);
            if (start < 0) {
                return null;
            }
            final var from = start + quoted.length();
            final var end = body.indexOf('"', from);
            return end < 0 ? null : body.substring(from, end);
        }

        private static void respond(final HttpExchange exchange, final int status, final String body)
                throws IOException {
            final var bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (final OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }
    }
}
