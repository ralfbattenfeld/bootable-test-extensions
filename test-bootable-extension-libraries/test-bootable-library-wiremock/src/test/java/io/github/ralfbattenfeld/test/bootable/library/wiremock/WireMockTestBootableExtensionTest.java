package io.github.ralfbattenfeld.test.bootable.library.wiremock;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.Properties;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Asserts what {@link WireMockTestBootableExtension} does with its two lifecycle calls, in this JVM: the stub server it
 * starts is a library server, so no bootable JAR is needed to exercise it and the test runs in the surefire phase. One
 * extension instance is shared by the methods, in the order below, because they assert on a sequence: the start, the
 * endpoint it opens, an unstubbed call that the server refuses with 404, a stubbed call that answers the way the stub
 * says, the POST the server records for {@code findRequested(...)}, the repeated start that must not disturb the
 * server, the stop that closes the port again, and the markers the two calls left in the marker file - the same channel
 * the integration tests of the CDI module read, for the same reason (the log of a stopped server is gone with it).
 * <p>
 * The HTTP assertions go through {@link HttpClient}, not through the WireMock client: the point of the module is that a
 * deployment gets a real HTTP stub on a real port, so the test talks to it the way a deployment does - GET the stubbed
 * URL, read the status and the body - and uses no API of the server beyond what {@link WireMockTestBootableExtension}
 * itself uses.
 * <p>
 * The port is configured as {@value WireMockTestBootableExtension#DEFAULT_PORT}, so the operating system picks a free
 * one and this test cannot collide with a port another module of the build uses.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("WireMockTestBootableExtension starts an HTTP stub server and shuts it down again")
class WireMockTestBootableExtensionTest {

    private static final WireMockTestBootableExtension EXTENSION = new WireMockTestBootableExtension();

    /** Marker file of this test, relative to the module base directory, as the ITs of the CDI module do it. */
    private static final Path MARKER_FILE = Path.of("target", "wiremock-library-markers.txt");

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @BeforeAll
    static void deleteMarkerFile() throws Exception {
        // Not a race the extension has to survive: this JVM is the only writer here, and the file is read after stop().
        Files.deleteIfExists(MARKER_FILE);
    }

    @Test
    @Order(1)
    @DisplayName("start() launches the stub server and reports the endpoint in effect")
    void startLaunchesTheStubServer() {
        EXTENSION.start(configuration());
        assertTrue(EXTENSION.isStarted(), "start() did not leave the extension in the started state");
        assertEquals(1, EXTENSION.getStartCount(), "start() was not the first call");
        assertTrue(EXTENSION.getListenPort() > 0,
                () -> "the stub does not report a port: " + EXTENSION.baseUrl() + " configured "
                        + WireMockTestBootableExtension.PORT_PROPERTY + '='
                        + WireMockTestBootableExtension.DEFAULT_PORT);
        assertEquals("http://" + WireMockTestBootableExtension.LISTEN_ADDRESS + ':' + EXTENSION.getListenPort(),
                EXTENSION.url(), "unexpected stub URL");
        assertEquals(EXTENSION.url(), EXTENSION.baseUrl(), "the base URL is not the URL of the server");
        assertEquals(0, EXTENSION.wireMockServer().getStubMappings().size(),
                "the stub server of the extension starts with stubs");
    }

    @Test
    @Order(2)
    @DisplayName("the running server answers a call nobody stubbed with 404")
    void unstubbedCallIsRefused() throws Exception {
        final var response = send(
                HttpRequest.newBuilder(URI.create(EXTENSION.baseUrl() + "/not-stubbed")).GET().build());
        assertEquals(404, response.statusCode(), () -> "an unstubbed call did not get 404: " + response.body());
    }

    @Test
    @Order(3)
    @DisplayName("a stub the test registers answers the way the stub says")
    void stubbedCallIsAnsweredAsStubbed() throws Exception {
        // urlPathEqualTo, not urlEqualTo: the call below carries a query string, and urlEqualTo matches the query too
        EXTENSION.wireMockServer().stubFor(get(urlPathEqualTo("/hello")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "text/plain").withBody("hello from the stub of the deployment")));
        final var response = send(
                HttpRequest.newBuilder(URI.create(EXTENSION.baseUrl() + "/hello?name=bootable")).GET().build());
        assertEquals(200, response.statusCode(), () -> "the stub did not answer: " + response.body());
        assertEquals("text/plain", response.header("Content-Type").orElse(null), "the stub lost its response header");
        assertEquals("hello from the stub of the deployment", response.body(),
                "the stub answered another body than the one it was told to");
    }

    @Test
    @Order(4)
    @DisplayName("the server records the requests it answered")
    void requestsAreRecorded() throws Exception {
        EXTENSION.wireMockServer().stubFor(post(urlEqualTo("/orders"))
                .willReturn(aResponse().withStatus(201).withHeader("Location", "/orders/42").withBody("{\"id\":42}")));
        final var response = send(HttpRequest.newBuilder(URI.create(EXTENSION.baseUrl() + "/orders"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{\"sku\":\"X\"}"))
                .build());
        assertEquals(201, response.statusCode(), () -> "the POST stub did not answer: " + response.body());

        // the request the server recorded, matched the way WireMock matches: URL, method and header
        final var recorded = EXTENSION.wireMockServer().findAll(
                postRequestedFor(urlEqualTo("/orders")).withHeader("Content-Type", equalTo("application/json")));
        assertEquals(1, recorded.size(),
                () -> "the POST /orders is not recorded as sent: " + EXTENSION.wireMockServer().getAllServeEvents());
    }

    @Test
    @Order(5)
    @DisplayName("a second start() keeps the single server and its stubs")
    void repeatedStartKeepsTheSingleServer() {
        final var port = EXTENSION.getListenPort();
        final var baseUrl = EXTENSION.baseUrl();
        final var stubs = EXTENSION.wireMockServer().getStubMappings().size();
        EXTENSION.start(configuration());
        assertEquals(2, EXTENSION.getStartCount(), "start() did not count the repeated call");
        assertEquals(port, EXTENSION.getListenPort(), "the repeated start() moved the listener off port " + port);
        assertEquals(baseUrl, EXTENSION.baseUrl(), "the repeated start() changed the endpoint of the running server");
        assertEquals(stubs, EXTENSION.wireMockServer().getStubMappings().size(),
                "the repeated start() dropped the stubs of the running server");
    }

    @Test
    @Order(6)
    @DisplayName("stop() closes the listen port and releases the server")
    void stopClosesTheListenPort() {
        final var baseUrl = EXTENSION.baseUrl();
        EXTENSION.stop();
        assertFalse(EXTENSION.isStarted(), "stop() did not leave the extension in the stopped state");
        assertThrows(IOException.class,
                () -> send(HttpRequest.newBuilder(URI.create(baseUrl + "/hello")).GET().build()),
                () -> "the stub is still answering HTTP on " + baseUrl);
        assertThrows(IllegalStateException.class, EXTENSION::wireMockServer,
                "the extension hands out the server object after stop()");
        // the endpoint stays readable: the marker of the shutdown has to name the server that ran
        assertEquals(baseUrl, EXTENSION.baseUrl(), "stop() erased the endpoint report of the extension");
        assertNotEquals(WireMockTestBootableExtension.NOT_STARTED, EXTENSION.baseUrl(),
                "the stopped extension reports no endpoint");
    }

    @Test
    @Order(7)
    @DisplayName("start() and stop() leave their markers in the marker file of the configuration")
    void markersAreAppendedToTheMarkerFile() throws Exception {
        assertTrue(Files.isRegularFile(MARKER_FILE), "no marker file at " + MARKER_FILE);
        final var markers = Files.readString(MARKER_FILE);
        final var name = WireMockTestBootableExtension.class.getName();
        assertTrue(markers.contains(WireMockTestBootableExtension.START_MARKER + ' ' + name),
                () -> "no start marker in " + MARKER_FILE + ": " + markers);
        assertTrue(markers.contains("baseUrl=" + EXTENSION.baseUrl()),
                () -> "the start marker does not report the endpoint: " + markers);
        assertTrue(markers.contains(WireMockTestBootableExtension.STOP_MARKER + ' ' + name),
                () -> "no stop marker in " + MARKER_FILE + ": " + markers);
    }

    @AfterAll
    static void ensureServerIsShutDown() {
        // Idempotent: a second stop() only reports that no server was listening.
        EXTENSION.stop();
    }

    /** A call of an absolute URL, as a deployment would do it against the stub of its own deployment. */
    private static Response send(final HttpRequest request) throws IOException, InterruptedException {
        final var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        return new Response(response.statusCode(), response.body(), response);
    }

    private record Response(int statusCode, String body, HttpResponse<String> raw) {

        Optional<String> header(final String name) {
            return raw.headers().firstValue(name);
        }
    }

    /**
     * The configuration a test would pass as {@code @BootableExtension(jvmArgs = ...)}: a free port, the marker file.
     */
    private static Properties configuration() {
        final var properties = new Properties();
        properties.setProperty(WireMockTestBootableExtension.PORT_PROPERTY,
                String.valueOf(WireMockTestBootableExtension.DEFAULT_PORT));
        properties.setProperty(WireMockTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        return properties;
    }
}
