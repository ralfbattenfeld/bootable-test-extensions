package io.github.ralfbattenfeld.test.bootable.library.mockwebserver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;

import org.apache.openejb.junit5.ExtensionMode;
import org.apache.openejb.junit5.RunWithApplicationComposer;
import org.apache.openejb.testing.CdiExtensions;
import org.apache.openejb.testing.Classes;
import org.apache.openejb.testing.Configuration;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import mockwebserver3.MockResponse;
import okhttp3.Headers;

import io.github.ralfbattenfeld.test.bootable.extension.cdi.TestBootableCdiExtension;
import jakarta.inject.Inject;

/**
 * The HTTP stub of this module, running as a bean of a real Jakarta EE deployment: the TomEE
 * {@link RunWithApplicationComposer ApplicationComposer} of JUnit 5 boots a container in the test JVM and composes an
 * application out of {@link MockWebServerTestBootableExtension}, with {@link TestBootableCdiExtension} of the CDI
 * module registered as a portable CDI extension of that application.
 * <p>
 * Nothing in this test calls {@link MockWebServerTestBootableExtension#start(Properties)}: the CDI extension observes
 * {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the deployment and starts
 * them, so by the first test line of this class the deployment already listens on the stub - with the configuration
 * this test passed as {@link #configuration()}. The test then injects the bean of the deployment and does real HTTP
 * against the port that bean listens on: a queued response is served, the request that was made is recorded by the
 * deployment's stub, and a request without a queued response is refused instead of waited for.
 * <p>
 * This is the same pair - the CDI extension and this library - that a bootable JAR runs, only without WildFly: the
 * composer boots the container in-process, which makes the port, the URL and the injected bean observable from the
 * test. Run it with {@code mvn verify} (it is an IT, the container boot costs a second).
 * <p>
 * {@code @TestInstance(PER_CLASS)} belongs to {@link ExtensionMode#PER_ALL} here: the composer boots one container for
 * the class and injects the deployment bean into the test instance, so it needs one test instance for the whole class.
 * With the default per-method lifecycle it refuses to start ("No test instances available for the given extension
 * context"), and per-each mode would restart the container - and the stub - for every test method.
 */
@RunWithApplicationComposer(mode = ExtensionMode.PER_ALL)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Classes(cdi = true, value = MockWebServerTestBootableExtension.class)
@CdiExtensions(TestBootableCdiExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
// public, not package-private: the composer invokes the @Configuration method of the test class reflectively, from its
// own package, and reflection refuses to invoke a member of a class that is not accessible to it
public class CdiExtensionMockWebServerIT {

    /** The marker file of this run; see {@link MockWebServerTestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "cdi-mockwebserver-markers.txt");

    /**
     * The client timeout of every request: the request that has no queued response is the one whose refusal is
     * asserted, and a timeout turns a stub that waits instead of answering into a failing test instead of a hanging
     * build.
     */
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    static {
        // The container boots in the beforeAll() of the composer extension, which runs BEFORE any @BeforeAll method of
        // this class, and the CDI extension reads the configuration of the extensions from the JVM system properties at
        // that point. So the configuration belongs into the initialisation of the test class, which the JVM guarantees
        // to have finished before the first callback of the extension, and the marker file of this run is deleted here
        // for the same reason. configuration() passes the very same properties again as the composer configuration.
        System.setProperty("test.bootable." + MockWebServerTestBootableExtension.PORT_PROPERTY, "0");
        System.setProperty(MockWebServerTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        deleteMarkerFile();
    }

    /**
     * The bean of the composed deployment, injected by the container: the same object the CDI extension started,
     * obtained the way a test in a deployment obtains it - which is what makes the HTTP assertions below assertions
     * about the stub of a deployment, not about a stub this test constructed.
     */
    @Inject
    MockWebServerTestBootableExtension mockWebServer;

    /**
     * The configuration of the composed application. The composer publishes these properties as the JVM system
     * properties of the running container, which is exactly where {@link TestBootableCdiExtension} reads its extension
     * configuration from: the {@code test.bootable.} prefix is stripped there, so
     * {@code test.bootable.mockwebserver.port} arrives at the extension as {@code mockwebserver.port}.
     */
    @Configuration
    public Properties configuration() {
        final var properties = new Properties();
        properties.setProperty("test.bootable." + MockWebServerTestBootableExtension.PORT_PROPERTY, "0");
        properties.setProperty(MockWebServerTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        return properties;
    }

    private static void deleteMarkerFile() {
        try {
            Files.deleteIfExists(MARKER_FILE);
        } catch (IOException ex) {
            throw new IllegalStateException("cannot delete " + MARKER_FILE + " before the deployment starts", ex);
        }
    }

    @Test
    @Order(1)
    void cdiExtensionOfTheDeploymentStartedTheStub() {
        assertNotNull(mockWebServer, "the deployment has no MockWebServerTestBootableExtension bean to inject");
        assertTrue(mockWebServer.isStarted(), "the CDI extension did not start the stub of the deployment");
        assertEquals(1, mockWebServer.getStartCount(), "the deployment started the stub more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(MockWebServerTestBootableExtension.class, mockWebServer.getClass(),
                "the injected stub extension is not a container-managed bean: " + mockWebServer.getClass().getName());
        assertTrue(mockWebServer.getListenPort() > 0,
                "the stub of the deployment listens on no port: " + mockWebServer.baseUrl());
        assertEquals(
                "http://" + MockWebServerTestBootableExtension.LISTEN_ADDRESS + ':' + mockWebServer.getListenPort(),
                mockWebServer.baseUrl(), "unexpected base URL of the deployment");
    }

    @Test
    @Order(2)
    void deploymentStubServesAQueuedResponseAndRecordsTheRequest() throws Exception {
        // A response queued before the call - the stub of a deployment outlives the test method that queues it
        mockWebServer.enqueue(
                new MockResponse(200, Headers.of("Content-Type", "application/json"), "{\"things\":[\"thing-1\"]}"));
        final var request = HttpRequest.newBuilder(URI.create(mockWebServer.url("/v1/things")))
                .header("X-Deployment", "bootable-test").GET().timeout(Duration.ofSeconds(20)).build();
        final var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), () -> "the stub of the deployment did not serve: " + response.body());
        assertEquals("{\"things\":[\"thing-1\"]}", response.body(), "the response of the deployment stub is changed");

        // The request the deployment-side call made, recorded by the stub of the deployment itself
        final var recorded = mockWebServer.takeRequest();
        assertEquals("GET", recorded.getMethod(), "the stub of the deployment recorded another method");
        assertEquals("/v1/things", recorded.getTarget(), "the stub of the deployment recorded another target");
        assertEquals("bootable-test", recorded.getHeaders().get("X-Deployment"),
                () -> "the stub of the deployment lost a header of the request: " + recorded.getHeaders());
        assertEquals(1, mockWebServer.getRequestCount(), "the stub of the deployment did not count the request");
    }

    @Test
    @Order(3)
    void deploymentStubRefusesARequestThatHasNoQueuedResponse() throws Exception {
        // Not a hang: a stub that lives as long as the deployment answers the requests nobody stubbed
        final var response = HTTP.send(HttpRequest.newBuilder(URI.create(mockWebServer.url("/not-stubbed"))).GET()
                .timeout(Duration.ofSeconds(20)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(MockWebServerTestBootableExtension.UNSTUBBED_STATUS, response.statusCode(),
                "the stub of the deployment waited for a response nobody queued");
    }

    @Test
    @Order(4)
    void deploymentConfigurationReachedTheExtension() throws IOException {
        final var markers = Files.readString(MARKER_FILE);
        final var started = MockWebServerTestBootableExtension.START_MARKER + " "
                + MockWebServerTestBootableExtension.class.getName();
        assertTrue(markers.contains(started), "the marker file has no start marker of the extension: " + markers);
        // the marker line of start() carries the configuration the extension was started with
        assertTrue(markers.contains("port=" + mockWebServer.getListenPort()),
                "the start marker has no port of the running stub: " + markers);
        assertTrue(markers.contains("url=" + mockWebServer.baseUrl()),
                "the start marker has no base URL of the running stub: " + markers);
    }
}
