package io.github.ralfbattenfeld.test.bootable.library.mockwebserver;

import mockwebserver3.MockResponse;
import okhttp3.Headers;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Asserts what {@link MockWebServerTestBootableExtension} does with its two lifecycle calls, in this JVM: the stub it
 * starts is a library server, so no bootable JAR is needed to exercise it and the test runs in the surefire phase. One
 * extension instance is shared by the methods, in the order below, because they assert on a sequence: the start, the
 * URL it opens, the refusal of a request that has no queued response, the response that is served and the request the
 * stub records, the repeated start that must not disturb it, the stop that closes the port again, and the markers the
 * two calls left in the marker file - the same channel the integration tests of the CDI module read, for the same
 * reason (the log of a stopped server is gone with it).
 * <p>
 * Every HTTP assertion goes over the wire, not through the API of the library: the point of the module is that a
 * deployment gets a real HTTP endpoint on a real port, so the test talks to it the way a deployment does - a GET of the
 * URL the extension reports - and uses no API of the stub beyond what {@link MockWebServerTestBootableExtension} itself
 * uses. The requests the deployment made are read back through
 * {@link MockWebServerTestBootableExtension#takeRequest()}, which is what a test of a deployment does with the calls
 * its server made.
 * <p>
 * The port is configured as {@value MockWebServerTestBootableExtension#DEFAULT_PORT}, so the operating system picks a
 * free one and this test cannot collide with a port another module of the build uses.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("MockWebServerTestBootableExtension starts a mock HTTP server and shuts it down again")
class MockWebServerTestBootableExtensionTest {

    private static final MockWebServerTestBootableExtension EXTENSION = new MockWebServerTestBootableExtension();

    /** Marker file of this test, relative to the module base directory, as the ITs of the CDI module do it. */
    private static final Path MARKER_FILE = Path.of("target", "mockwebserver-library-markers.txt");

    /**
     * Every request carries a timeout: the stub answers a request whose response is queued, and the assertion of the
     * unstubbed request is exactly the one that would hang forever if the dispatcher did not fail fast - a timeout
     * turns that bug into a failing test instead of a build that never finishes.
     */
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    /** The timeout of every request: see the comment on {@link #HTTP}. */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(20);

    @BeforeAll
    static void deleteMarkerFile() throws Exception {
        // Not a race the extension has to survive: this JVM is the only writer here, and the file is read after stop().
        Files.deleteIfExists(MARKER_FILE);
    }

    @Test
    @Order(1)
    @DisplayName("start() launches the stub and reports the URL in effect")
    void startLaunchesTheStub() {
        // What an extension that never started reports: no URL, and no server to hand out.
        final var neverStarted = new MockWebServerTestBootableExtension();
        assertEquals(MockWebServerTestBootableExtension.NOT_STARTED, neverStarted.baseUrl(),
                "an extension that never started reports a URL");
        assertFalse(neverStarted.isStarted(), "an extension that never started is started");
        assertThrows(IllegalStateException.class, neverStarted::mockWebServer,
                "an extension that never started hands out a server");
        assertThrows(IllegalStateException.class, () -> neverStarted.enqueue(response(200, "no")),
                "an extension that never started queues a response");

        EXTENSION.start(configuration());
        assertTrue(EXTENSION.isStarted(), "start() did not leave the extension in the started state");
        assertEquals(1, EXTENSION.getStartCount(), "start() was not the first call");
        assertTrue(EXTENSION.getListenPort() > 0,
                () -> "the stub does not report a port: " + EXTENSION.baseUrl() + " configured "
                        + MockWebServerTestBootableExtension.PORT_PROPERTY + '='
                        + MockWebServerTestBootableExtension.DEFAULT_PORT);
        assertEquals("http://" + MockWebServerTestBootableExtension.LISTEN_ADDRESS + ':' + EXTENSION.getListenPort(),
                EXTENSION.baseUrl(), "unexpected base URL");
        assertEquals(EXTENSION.baseUrl() + "/v1/things", EXTENSION.url("/v1/things"),
                "url() does not put the path below the base URL");
        assertEquals(EXTENSION.baseUrl() + "/v1/things", EXTENSION.url("v1/things"),
                "url() doubles the separator of a path that carries one");
    }

    @Test
    @Order(2)
    @DisplayName("a request with no queued response is answered, not left waiting")
    void unstubbedRequestIsAnswered() throws Exception {
        // The dispatcher of MockWebServer blocks on an empty queue; a stub that lives as long as a deployment answers
        // with UNSTUBBED_STATUS instead, which is what this asserts - with the timeout of the client behind it.
        final var response = send(get(EXTENSION.url("/not-stubbed")));
        assertEquals(MockWebServerTestBootableExtension.UNSTUBBED_STATUS, response.statusCode(),
                "the stub did not answer the request that has no queued response");
        // The refusal is a served request: it is recorded, and counted.
        assertEquals(1, EXTENSION.getRequestCount(), "the refused request is not counted");
        assertEquals("/not-stubbed", EXTENSION.takeRequest().getTarget(), "the refused request is not recorded");
    }

    @Test
    @Order(3)
    @DisplayName("a queued response is served over HTTP and the request is recorded")
    void queuedResponseIsServed() throws Exception {
        EXTENSION.enqueue(response(201, "{\"id\":\"thing-1\"}"));
        final var request = HttpRequest.newBuilder(URI.create(EXTENSION.url("/v1/things")))
                .header("Content-Type", "application/json").header("X-Test", "bootable-test")
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"first\"}")).timeout(REQUEST_TIMEOUT);
        final var response = send(request);
        assertEquals(201, response.statusCode(), () -> "the queued response is not served: " + response.body());
        assertEquals("{\"id\":\"thing-1\"}", response.body(), "the body of the queued response is changed");
        assertEquals("application/json", response.headers().firstValue("Content-Type").orElse(""),
                "the headers of the queued response are not sent");

        // The request the deployment made, as it arrived: this is what a test of a deployment reads back.
        final var recorded = EXTENSION.takeRequest();
        assertEquals("POST", recorded.getMethod(), "the recorded method is not the one that was sent");
        assertEquals("/v1/things", recorded.getTarget(), "the recorded target is not the one that was requested");
        assertEquals("bootable-test", recorded.getHeaders().get("X-Test"),
                () -> "the recorded headers lost the header of the request: " + recorded.getHeaders());
        assertEquals("{\"name\":\"first\"}", recorded.getBody().utf8(),
                "the recorded body is not the one that was sent");
    }

    @Test
    @Order(4)
    @DisplayName("a second start() keeps the single stub, its queued responses and its recorded requests")
    void repeatedStartKeepsTheSingleStub() throws Exception {
        final var port = EXTENSION.getListenPort();
        final var baseUrl = EXTENSION.baseUrl();
        EXTENSION.enqueue(response(200, "still the same server"));
        EXTENSION.start(configuration());
        assertEquals(2, EXTENSION.getStartCount(), "start() did not count the repeated call");
        assertEquals(port, EXTENSION.getListenPort(), "the repeated start() moved the listener off port " + port);
        assertEquals(baseUrl, EXTENSION.baseUrl(), "the repeated start() changed the base URL of the running stub");
        // The response queued before the repeated start is still the one that is served: the queue survived.
        final var response = send(get(EXTENSION.url("/v1/things")));
        assertEquals(200, response.statusCode(), "the repeated start() dropped the queued response");
        assertEquals("still the same server", response.body(), "the repeated start() changed what the stub serves");
        assertEquals(3, EXTENSION.getRequestCount(), "the repeated start() reset the record of served requests");
    }

    @Test
    @Order(5)
    @DisplayName("stop() closes the listen port and releases the stub")
    void stopClosesTheListenPort() {
        final var baseUrl = EXTENSION.baseUrl();
        EXTENSION.stop();
        assertFalse(EXTENSION.isStarted(), "stop() did not leave the extension in the stopped state");
        assertThrows(IOException.class, () -> send(get(baseUrl + "/v1/things")),
                () -> "the stub is still answering HTTP on " + baseUrl);
        assertThrows(IllegalStateException.class, EXTENSION::mockWebServer,
                "the extension hands out the stub after stop()");
        // the URL stays readable: the marker of the shutdown has to name the stub that ran
        assertEquals(baseUrl, EXTENSION.baseUrl(), "stop() erased the URL report of the extension");
        assertNotEquals(MockWebServerTestBootableExtension.NOT_STARTED, baseUrl,
                "the stopped extension reports no URL");
    }

    @Test
    @Order(6)
    @DisplayName("start() and stop() leave their markers in the marker file of the configuration")
    void markersAreAppendedToTheMarkerFile() throws Exception {
        assertTrue(Files.isRegularFile(MARKER_FILE), "no marker file at " + MARKER_FILE);
        final var markers = Files.readString(MARKER_FILE);
        final var name = MockWebServerTestBootableExtension.class.getName();
        assertTrue(markers.contains(MockWebServerTestBootableExtension.START_MARKER + ' ' + name),
                () -> "no start marker in " + MARKER_FILE + ": " + markers);
        assertTrue(markers.contains("port=" + EXTENSION.getListenPort()),
                () -> "the start marker does not report the port: " + markers);
        assertTrue(markers.contains("url=" + EXTENSION.baseUrl()),
                () -> "the start marker does not report the base URL: " + markers);
        assertTrue(markers.contains(MockWebServerTestBootableExtension.STOP_MARKER + ' ' + name),
                () -> "no stop marker in " + MARKER_FILE + ": " + markers);
    }

    @Test
    @Order(7)
    @DisplayName("a stub that cannot listen fails start() and stays stopped")
    void startFailsWhenThePortIsTaken() throws Exception {
        // Another extension instance: the failure of a port that is taken must not disturb the counters of the
        // instance the sequence above ran on.
        final var other = new MockWebServerTestBootableExtension();
        final var taken = new ServerSocket(0);
        final var properties = new Properties();
        properties.setProperty(MockWebServerTestBootableExtension.PORT_PROPERTY, String.valueOf(taken.getLocalPort()));
        try {
            final var failure = assertThrows(IllegalStateException.class, () -> other.start(properties),
                    "start() accepted a port another listener holds");
            assertTrue(failure.getMessage().contains(String.valueOf(taken.getLocalPort())),
                    () -> "the failure does not name the port: " + failure.getMessage());
            assertFalse(other.isStarted(), "a failed start() left the extension started");
            assertEquals(MockWebServerTestBootableExtension.NOT_STARTED, other.baseUrl(),
                    "a failed start() reports a URL");
        } finally {
            taken.close();
        }
    }

    @AfterAll
    static void ensureStubIsShutDown() {
        // Idempotent: a second stop() only reports that no stub was listening.
        EXTENSION.stop();
    }

    /** A stubbed response: the code and the headers of a real answer, with the given body. */
    private static MockResponse response(final int code, final String body) {
        return new MockResponse(code, Headers.of("Content-Type", "application/json"), body);
    }

    /** A GET of the stub, as a deployment would make it, with the request timeout behind it. */
    private static HttpRequest.Builder get(final String url) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(REQUEST_TIMEOUT);
    }

    /** Sends the request of a test and reports status, headers and body, as an HTTP call of a deployment does. */
    private static HttpResponse<String> send(final HttpRequest.Builder request)
            throws IOException, InterruptedException {
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * The configuration a test would pass as {@code @BootableExtension(jvmArgs = ...)}: a free port, the marker file.
     */
    private static Properties configuration() {
        final var properties = new Properties();
        properties.setProperty(MockWebServerTestBootableExtension.PORT_PROPERTY,
                String.valueOf(MockWebServerTestBootableExtension.DEFAULT_PORT));
        properties.setProperty(MockWebServerTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        return properties;
    }
}
