package io.github.ralfbattenfeld.test.bootable.library.oauth2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.base.Splitter;
import com.google.common.collect.Iterables;
import io.github.ralfbattenfeld.test.bootable.extension.cdi.TestBootableCdiExtension;
import jakarta.inject.Inject;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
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
 * The OAuth2 library of this module, running as a bean of a real Jakarta EE deployment: the TomEE
 * {@link RunWithApplicationComposer ApplicationComposer} of JUnit 5 boots a container in the test JVM and composes an
 * application out of {@link OAuth2TestBootableExtension}, with {@link TestBootableCdiExtension} of the CDI module
 * registered as a portable CDI extension of that application.
 * <p>
 * Nothing in this test calls {@link OAuth2TestBootableExtension#start(Properties)}: the CDI extension observes
 * {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the deployment and starts
 * them, so by the first test line of this class the deployment has already started the OAuth2 provider - with the
 * configuration this test passed as {@link #configuration()}, issuer id {@value #ISSUER_ID}. The test then injects the
 * bean of the deployment and does real OAuth2 over the port the extension listens on: the discovery document, a token
 * request at the token endpoint of the deployment, the claims of the JWT that comes back, the keys that publish it, and
 * the rejection of a token request that is not well-formed.
 * <p>
 * This is the same pair - the CDI extension and this library - that a bootable JAR runs, only without WildFly: the
 * composer boots the container in-process, which makes the port, the endpoints and the injected bean observable from
 * the test. Run it with {@code mvn verify} (it is an IT, the container boot costs a second).
 * <p>
 * {@code @TestInstance(PER_CLASS)} belongs to {@link ExtensionMode#PER_ALL} here: the composer boots one container for
 * the class and injects the deployment bean into the test instance, so it needs one test instance for the whole class.
 * With the default per-method lifecycle it refuses to start ("No test instances available for the given extension
 * context"), and per-each mode would restart the container - and the OAuth2 provider - for every test method.
 */
@RunWithApplicationComposer(mode = ExtensionMode.PER_ALL)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Classes(cdi = true, value = OAuth2TestBootableExtension.class)
@CdiExtensions(TestBootableCdiExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
// public, not package-private: the composer invokes the @Configuration method of the test class reflectively, from its
// own package, and reflection refuses to invoke a member of a class that is not accessible to it
public class CdiExtensionOAuth2TokenIT {

    /**
     * The issuer id the deployment configures: not the default, so the assertions prove the property reached the bean.
     */
    private static final String ISSUER_ID = "acme";

    /** The marker file of this run; see {@link OAuth2TestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "cdi-oauth2-markers.txt");

    /** The probe value the extension reports back in the marker file: proof of the properties that reached it. */
    private static final String PROBE = "cdi-oauth2-it";

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    static {
        // The container boots in the beforeAll() of the composer extension, which runs BEFORE any @BeforeAll method of
        // this class, and the CDI extension reads the configuration of the extensions from the JVM system properties at
        // that point. So the configuration belongs into the initialisation of the test class, which the JVM guarantees
        // to have finished before the first callback of the extension, and the marker file of this run is deleted here
        // for the same reason. configuration() passes the very same properties again as the composer configuration.
        System.setProperty("test.bootable." + OAuth2TestBootableExtension.PORT_PROPERTY, "0");
        System.setProperty("test.bootable." + OAuth2TestBootableExtension.ISSUER_ID_PROPERTY, ISSUER_ID);
        System.setProperty(OAuth2TestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        deleteMarkerFile();
    }

    /**
     * The bean of the composed deployment, injected by the container: the same object the CDI extension started,
     * obtained the way a test in a deployment obtains it - which is what makes the OAuth2 assertions below assertions
     * about the provider of a deployment, not about a provider this test constructed.
     */
    @Inject
    OAuth2TestBootableExtension oauth2;

    /**
     * The configuration of the composed application. The composer publishes these properties as the JVM system
     * properties of the running container, which is exactly where {@link TestBootableCdiExtension} reads its extension
     * configuration from: the {@code test.bootable.} prefix is stripped there, so {@code test.bootable.oauth2.port}
     * arrives at the extension as {@code oauth2.port}.
     */
    @Configuration
    public Properties configuration() {
        final var properties = new Properties();
        properties.setProperty("test.bootable." + OAuth2TestBootableExtension.PORT_PROPERTY, "0");
        properties.setProperty("test.bootable." + OAuth2TestBootableExtension.ISSUER_ID_PROPERTY, ISSUER_ID);
        properties.setProperty(OAuth2TestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        properties.setProperty("test.bootable.it.marker", PROBE);
        return properties;
    }

    @Test
    @Order(1)
    void cdiExtensionOfTheDeploymentStartedTheOAuth2Extension() {
        assertNotNull(oauth2, "the deployment has no OAuth2TestBootableExtension bean to inject");
        assertTrue(oauth2.isStarted(), "the CDI extension did not start the OAuth2 extension of the deployment");
        assertEquals(1, oauth2.getStartCount(), "the deployment started the OAuth2 extension more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(OAuth2TestBootableExtension.class, oauth2.getClass(),
                "the injected OAuth2 extension is not a container-managed bean: " + oauth2.getClass().getName());
        assertTrue(oauth2.getListenPort() > 0,
                "the OAuth2 provider of the deployment listens on no port: " + oauth2.issuerUrl());
        assertEquals(ISSUER_ID, oauth2.getIssuerId(), "the deployment configuration did not reach the extension");
        assertEquals(
                "http://" + OAuth2TestBootableExtension.LISTEN_ADDRESS + ':' + oauth2.getListenPort() + '/' + ISSUER_ID,
                oauth2.issuerUrl(), "unexpected issuer URL of the deployment");
    }

    @Test
    @Order(2)
    void discoveryDocumentOfTheDeploymentIsReachable() throws Exception {
        final var metadata = JSON.readTree(get(oauth2.wellKnownUrl()));
        assertEquals(oauth2.issuerUrl(), metadata.path("issuer").asText(),
                "the provider of the deployment advertises another issuer than the bean reports");
        assertTrue(metadata.path("token_endpoint").asText().startsWith(oauth2.issuerUrl()),
                () -> "the token endpoint of the deployment is not below its issuer: " + metadata);
        assertTrue(metadata.path("jwks_uri").asText().startsWith(oauth2.issuerUrl()),
                () -> "the JWKS of the deployment is not below its issuer: " + metadata);
    }

    @Test
    @Order(3)
    void deploymentProviderIssuesATokenTheDeploymentCanValidate() throws Exception {
        final var body = post(oauth2.tokenUrl(),
                "grant_type=client_credentials&client_id=bootable-deployment&client_secret=bootable-deployment&scope=openid");
        final var accessToken = JSON.readTree(body).path("access_token").asText();
        assertTrue(accessToken.chars().filter(c -> c == '.').count() == 2,
                () -> "the provider of the deployment did not return a compact JWS: " + body);

        final var claims = JSON.readTree(jwtPayload(accessToken));
        assertEquals(oauth2.issuerUrl(), claims.path("iss").asText(), "iss of the token of the deployment");
        assertEquals("bootable-deployment", claims.path("sub").asText(), "sub of the token of the deployment");
        assertTrue(claims.path("exp").asLong() > Instant.now().getEpochSecond(),
                () -> "the deployment got an expired token: " + claims);
        // the key id of the JWT has to be a key the deployment can fetch, which is the whole point of jwks_uri
        final var kid = JSON.readTree(jwtHeader(accessToken)).path("kid").asText();
        final var jwks = JSON.readTree(get(oauth2.issuerUrl() + "/jwks"));
        assertTrue(jwks.toString().contains(kid),
                () -> "the token is signed with kid " + kid + ", which the JWKS of the deployment does not publish");
    }

    @Test
    @Order(4)
    void deploymentProviderRefusesAnUnknownGrantType() throws Exception {
        final var status = postStatus(oauth2.tokenUrl(), "grant_type=not-a-grant-type&client_id=bootable-deployment");
        assertTrue(status == 400 || status == 401,
                () -> "the provider of the deployment answered the unknown grant type with " + status);
    }

    @Test
    @Order(5)
    void deploymentConfigurationReachedTheExtension() throws IOException {
        final var markers = Files.readString(MARKER_FILE);
        final var started = OAuth2TestBootableExtension.START_MARKER + " "
                + OAuth2TestBootableExtension.class.getName();
        assertTrue(markers.contains(started), "the marker file has no start marker of the extension: " + markers);
        // the marker line of start() carries the configuration the extension was started with
        assertTrue(markers.contains("issuerId=" + ISSUER_ID), "the start marker has no issuer id: " + markers);
        assertTrue(markers.contains("issuer=" + oauth2.issuerUrl()),
                "the start marker has no issuer of the running provider: " + markers);
        assertTrue(markers.contains("wellKnown=" + oauth2.wellKnownUrl()),
                "the start marker has no discovery document of the running provider: " + markers);
    }

    private static String get(final String url) throws Exception {
        final var response = send(
                HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).GET().build());
        assertEquals(200, response.status(), () -> "GET " + url + " is not 200: " + response.body());
        return response.body();
    }

    private static String post(final String url, final String form) throws Exception {
        final var response = send(formRequest(url, form).build());
        assertEquals(200, response.status(), () -> "POST " + url + " is not 200: " + response.body());
        return response.body();
    }

    private static int postStatus(final String url, final String form) throws Exception {
        return send(formRequest(url, form).build()).status();
    }

    private static HttpRequest.Builder formRequest(final String url, final String form) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form));
    }

    /** Status and body of a request, so a test can assert on a refusal without losing the body of the refusal. */
    private static Response send(final HttpRequest request) throws IOException, InterruptedException {
        final var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        return new Response(response.statusCode(), response.body());
    }

    private record Response(int status, String body) {
    }

    private static String jwtPayload(final String jwt) {
        return new String(Base64.getUrlDecoder().decode(pad(Iterables.get(Splitter.on('.').split(jwt), 1))), StandardCharsets.UTF_8);
    }

    private static String jwtHeader(final String jwt) {
        return new String(Base64.getUrlDecoder().decode(pad(Iterables.get(Splitter.on('.').split(jwt), 0))), StandardCharsets.UTF_8);
    }

    private static String pad(final String base64Url) {
        final var remainder = base64Url.length() % 4;
        return remainder == 0 ? base64Url : base64Url + "=".repeat(4 - remainder);
    }

    private static void deleteMarkerFile() {
        try {
            Files.deleteIfExists(MARKER_FILE);
        } catch (IOException ex) {
            throw new IllegalStateException("cannot delete the marker file " + MARKER_FILE, ex);
        }
    }
}
