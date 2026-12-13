package io.github.ralfbattenfeld.test.bootable.library.wiremock;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ralfbattenfeld.test.bootable.extension.cdi.TestBootableCdiExtension;
import jakarta.inject.Inject;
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

/**
 * The WireMock library of this module, running as a bean of a real Jakarta EE deployment: the TomEE
 * {@link RunWithApplicationComposer ApplicationComposer} of JUnit 5 boots a container in the test JVM and composes an
 * application out of {@link WireMockTestBootableExtension}, with {@link TestBootableCdiExtension} of the CDI module
 * registered as a portable CDI extension of that application.
 * <p>
 * Nothing in this test calls {@link WireMockTestBootableExtension#start(Properties)}: the CDI extension observes
 * {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the deployment and starts
 * them, so by the first test line of this class the deployment has already started the HTTP stub server - with the
 * configuration this test passed as {@link #configuration()}. The test then injects the bean of the deployment, stubs
 * what the deployment calls and does real HTTP over the port the extension listens on: the 404 of an unstubbed call,
 * the answer of a stub, the request the server records, and the marker file the start left behind.
 * <p>
 * This is the same pair - the CDI extension and this library - that a bootable JAR runs, only without WildFly: the
 * composer boots the container in-process, which makes the port, the endpoint and the injected bean observable from the
 * test. Run it with {@code mvn verify} (it is an IT, the container boot costs a second).
 * <p>
 * {@code @TestInstance(PER_CLASS)} belongs to {@link ExtensionMode#PER_ALL} here: the composer boots one container for
 * the class and injects the deployment bean into the test instance, so it needs one test instance for the whole class.
 * With the default per-method lifecycle it refuses to start ("No test instances available for the given extension
 * context"), and per-each mode would restart the container - and the stub server - for every test method.
 */
@RunWithApplicationComposer(mode = ExtensionMode.PER_ALL)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Classes(cdi = true, value = WireMockTestBootableExtension.class)
@CdiExtensions(TestBootableCdiExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
// public, not package-private: the composer invokes the @Configuration method of the test class reflectively, from its
// own package, and reflection refuses to invoke a member of a class that is not accessible to it
public class CdiExtensionWireMockIT {

    /** The marker file of this run; see {@link WireMockTestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "cdi-wiremock-markers.txt");

    /** The probe value the extension reports back in the marker file: proof of the properties that reached it. */
    private static final String PROBE = "cdi-wiremock-it";

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    static {
        // The container boots in the beforeAll() of the composer extension, which runs BEFORE any @BeforeAll method of
        // this class, and the CDI extension reads the configuration of the extensions from the JVM system properties at
        // that point. So the configuration belongs into the initialisation of the test class, which the JVM guarantees
        // to have finished before the first callback of the extension, and the marker file of this run is deleted here
        // for the same reason. configuration() passes the very same properties again as the composer configuration.
        System.setProperty("test.bootable." + WireMockTestBootableExtension.PORT_PROPERTY, "0");
        System.setProperty(WireMockTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        System.setProperty("test.bootable.it.marker", PROBE);
        deleteMarkerFile();
    }

    /**
     * The bean of the composed deployment, injected by the container: the same object the CDI extension started,
     * obtained the way a test in a deployment obtains it - which is what makes the HTTP assertions below assertions
     * about the stub server of a deployment, not about a server this test constructed.
     */
    @Inject
    WireMockTestBootableExtension wiremock;

    /**
     * The configuration of the composed application. The composer publishes these properties as the JVM system
     * properties of the running container, which is exactly where {@link TestBootableCdiExtension} reads its extension
     * configuration from: the {@code test.bootable.} prefix is stripped there, so {@code test.bootable.wiremock.port}
     * arrives at the extension as {@code wiremock.port}.
     */
    @Configuration
    public Properties configuration() {
        final var properties = new Properties();
        properties.setProperty("test.bootable." + WireMockTestBootableExtension.PORT_PROPERTY, "0");
        properties.setProperty(WireMockTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        properties.setProperty("test.bootable.it.marker", PROBE);
        return properties;
    }

    @Test
    @Order(1)
    void cdiExtensionOfTheDeploymentStartedTheWireMockExtension() {
        assertNotNull(wiremock, "the deployment has no WireMockTestBootableExtension bean to inject");
        assertTrue(wiremock.isStarted(), "the CDI extension did not start the WireMock extension of the deployment");
        assertEquals(1, wiremock.getStartCount(), "the deployment started the WireMock extension more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(WireMockTestBootableExtension.class, wiremock.getClass(),
                "the injected WireMock extension is not a container-managed bean: " + wiremock.getClass().getName());
        assertTrue(wiremock.getListenPort() > 0,
                "the stub server of the deployment listens on no port: " + wiremock.baseUrl());
        assertEquals("http://" + WireMockTestBootableExtension.LISTEN_ADDRESS + ':' + wiremock.getListenPort(),
                wiremock.baseUrl(), "unexpected base URL of the deployment");
        assertEquals(0, wiremock.wireMockServer().getStubMappings().size(),
                "the stub server of the deployment starts with stubs");
    }

    @Test
    @Order(2)
    void unstubbedCallOfTheDeploymentIsRefused() throws Exception {
        // A stub server nobody told anything about: the code under test of a deployment that calls an endpoint without
        // a stub sees the 404 WireMock answers by default.
        final var response = send(
                HttpRequest.newBuilder(URI.create(wiremock.baseUrl() + "/not-stubbed")).GET().build());
        assertEquals(404, response.statusCode(), () -> "an unstubbed call did not get 404: " + response.body());
    }

    @Test
    @Order(3)
    void stubOfTheDeploymentAnswersTheCallOfTheDeployment() throws Exception {
        // urlPathEqualTo, not urlEqualTo: the call below carries a query string, and urlEqualTo matches the query too
        wiremock.wireMockServer().stubFor(get(urlPathEqualTo("/inventory/books")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("{\"title\":\"Bootable in Action\"}")));
        final var response = send(
                HttpRequest.newBuilder(URI.create(wiremock.baseUrl() + "/inventory/books?lang=en")).GET().build());
        assertEquals(200, response.statusCode(), () -> "the stub of the deployment did not answer: " + response.body());
        assertEquals("application/json", response.header("Content-Type").orElse(null),
                "the stub of the deployment lost its response header");
        assertEquals("{\"title\":\"Bootable in Action\"}", response.body(),
                "the stub of the deployment answered another body than the one it was told to");
    }

    @Test
    @Order(4)
    void deploymentRecordsWhatItWasCalledWith() throws Exception {
        wiremock.wireMockServer().stubFor(post(urlEqualTo("/orders"))
                .willReturn(aResponse().withStatus(201).withHeader("Location", "/orders/1").withBody("{\"id\":1}")));
        final var response = send(HttpRequest.newBuilder(URI.create(wiremock.baseUrl() + "/orders"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{\"sku\":\"X\"}"))
                .build());
        assertEquals(201, response.statusCode(), () -> "the POST stub did not answer: " + response.body());

        // the request the server recorded, matched the way WireMock matches: URL, method and header
        final var recorded = wiremock.wireMockServer().findAll(
                postRequestedFor(urlEqualTo("/orders")).withHeader("Content-Type", equalTo("application/json")));
        assertEquals(1, recorded.size(),
                () -> "the POST /orders is not recorded as sent: " + wiremock.wireMockServer().getAllServeEvents());
    }

    @Test
    @Order(5)
    void deploymentConfigurationReachedTheExtension() throws IOException {
        final var markers = Files.readString(MARKER_FILE);
        final var started = WireMockTestBootableExtension.START_MARKER + " "
                + WireMockTestBootableExtension.class.getName();
        assertTrue(markers.contains(started), "the marker file has no start marker of the extension: " + markers);
        // the marker line of start() carries the configuration the extension was started with
        assertTrue(markers.contains("baseUrl=" + wiremock.baseUrl()),
                "the start marker has no base URL of the running server: " + markers);
        assertTrue(markers.contains("port=" + wiremock.getListenPort()),
                "the start marker has no port of the running server: " + markers);
    }

    /** Status and body of a call, so a test can assert on a refusal without losing the body of the refusal. */
    private static Response send(final HttpRequest request) throws IOException, InterruptedException {
        final var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        return new Response(response.statusCode(), response.body(), response);
    }

    private record Response(int statusCode, String body, HttpResponse<String> raw) {

        Optional<String> header(final String name) {
            return raw.headers().firstValue(name);
        }
    }

    private static void deleteMarkerFile() {
        try {
            Files.deleteIfExists(MARKER_FILE);
        } catch (IOException ex) {
            throw new IllegalStateException("cannot delete the marker file " + MARKER_FILE, ex);
        }
    }
}
