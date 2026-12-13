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

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;

import org.jboss.weld.junit.jupiter.WeldInitiator;
import org.jboss.weld.junit.jupiter.WeldJunit5Extension;
import org.jboss.weld.junit.jupiter.WeldSetup;

import io.github.ralfbattenfeld.test.bootable.extension.cdi.TestBootableCdiExtension;
import jakarta.inject.Inject;

/**
 * The Weld twin of {@link CdiExtensionWireMockIT}: the same WireMock library and the same
 * {@link TestBootableCdiExtension} portable extension, but in a Weld SE container instead of a TomEE OpenEJB one.
 * {@link WeldJunit5Extension} boots the Weld container in the test JVM - once for the whole class,
 * {@link TestInstance.Lifecycle#PER_CLASS} - from {@link #weld}, which registers {@link TestBootableCdiExtension} as
 * the container's portable extension (the Weld counterpart of the composer's {@code @CdiExtensions}) and
 * {@link WireMockTestBootableExtension} as the bean of the container. The explicit registration is not optional: the
 * {@link WeldInitiator} of {@link WeldJunit5Extension} disables automatic discovery, and with it the service-loader
 * pickup of portable extensions.
 * <p>
 * Nothing in this test calls {@link WireMockTestBootableExtension#start(java.util.Properties)} either: the CDI
 * extension observes {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the
 * container and starts them, so by the first test line of this class the container has already started the HTTP stub
 * server - with the configuration this test passed as JVM system properties in its static initializer, which is exactly
 * where {@link TestBootableCdiExtension#configuration()} reads from. The test then injects the bean of the container,
 * stubs what the container calls and does real HTTP over the port the extension listens on, exactly like the OpenEJB
 * twin does.
 * <p>
 * The point of the class is the container: the openejb-junit IT proves the extension works in TomEE OpenEJB, this one
 * proves the very same pair works in Weld (weld-junit-jupiter 6, Weld SE), so the modules are not welded to a single
 * CDI implementation. Run it with {@code mvn verify} (it is an IT, the container boot costs a second).
 */
@ExtendWith(WeldJunit5Extension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WeldCdiExtensionWireMockIT {

    /** The Weld container of the class: the CDI portable extension and the WireMock extension as its bean. */
    @WeldSetup
    WeldInitiator weld = WeldInitiator.from(TestBootableCdiExtension.class, WireMockTestBootableExtension.class)
            .build();

    /** The marker file of this run; see {@link WireMockTestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "weld-cdi-wiremock-markers.txt");

    /** The probe value the extension reports back in the marker file: proof of the properties that reached it. */
    private static final String PROBE = "weld-cdi-wiremock-it";

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    static {
        // The Weld container boots in the beforeAll() of WeldJunit5Extension, which runs AFTER the initialization of
        // this class, and the CDI extension reads the configuration of the extensions from the JVM system properties at
        // that point. So the configuration belongs into the static initializer of the test class, and the marker file
        // of this run is deleted here for the same reason.
        System.setProperty("test.bootable." + WireMockTestBootableExtension.PORT_PROPERTY, "0");
        System.setProperty(WireMockTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        System.setProperty("test.bootable.it.marker", PROBE);
        deleteMarkerFile();
    }

    /**
     * The bean of the Weld container, injected by the extension: the same object the CDI extension started, obtained
     * the way a test in a deployment obtains it - which is what makes the HTTP assertions below assertions about the
     * stub server of a container, not about a server this test constructed.
     */
    @Inject
    WireMockTestBootableExtension wiremock;

    @Test
    @Order(1)
    void cdiExtensionOfTheContainerStartedTheWireMockExtension() {
        assertNotNull(wiremock, "the container has no WireMockTestBootableExtension bean to inject");
        assertTrue(wiremock.isStarted(), "the CDI extension did not start the WireMock extension of the container");
        assertEquals(1, wiremock.getStartCount(), "the container started the WireMock extension more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(WireMockTestBootableExtension.class, wiremock.getClass(),
                "the injected WireMock extension is not a container-managed bean: " + wiremock.getClass().getName());
        assertTrue(wiremock.getListenPort() > 0,
                "the stub server of the container listens on no port: " + wiremock.baseUrl());
        assertEquals("http://" + WireMockTestBootableExtension.LISTEN_ADDRESS + ':' + wiremock.getListenPort(),
                wiremock.baseUrl(), "unexpected base URL of the container");
        assertEquals(0, wiremock.wireMockServer().getStubMappings().size(),
                "the stub server of the container starts with stubs");
    }

    @Test
    @Order(2)
    void unstubbedCallOfTheContainerIsRefused() throws Exception {
        final var response = send(
                HttpRequest.newBuilder(URI.create(wiremock.baseUrl() + "/not-stubbed")).GET().build());
        assertEquals(404, response.statusCode(), () -> "an unstubbed call did not get 404: " + response.body());
    }

    @Test
    @Order(3)
    void stubOfTheContainerAnswersTheCallOfTheContainer() throws Exception {
        // urlPathEqualTo, not urlEqualTo: the call below carries a query string, and urlEqualTo matches the query too
        wiremock.wireMockServer().stubFor(get(urlPathEqualTo("/inventory/books")).willReturn(aResponse().withStatus(200)
                .withHeader("Content-Type", "application/json").withBody("{\"title\":\"Bootable in Action\"}")));
        final var response = send(
                HttpRequest.newBuilder(URI.create(wiremock.baseUrl() + "/inventory/books?lang=en")).GET().build());
        assertEquals(200, response.statusCode(), () -> "the stub of the container did not answer: " + response.body());
        assertEquals("application/json", response.header("Content-Type").orElse(null),
                "the stub of the container lost its response header");
        assertEquals("{\"title\":\"Bootable in Action\"}", response.body(),
                "the stub of the container answered another body than the one it was told to");
    }

    @Test
    @Order(4)
    void containerRecordsWhatItWasCalledWith() throws Exception {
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
    void containerConfigurationReachedTheExtension() throws IOException {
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
