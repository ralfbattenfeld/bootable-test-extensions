package io.github.ralfbattenfeld.test.bootable.library.oauth2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jboss.weld.junit.jupiter.WeldInitiator;
import org.jboss.weld.junit.jupiter.WeldJunit5Extension;
import org.jboss.weld.junit.jupiter.WeldSetup;

/**
 * The Weld twin of {@link CdiExtensionOAuth2TokenIT}: the same OAuth2 library and the same
 * {@link TestBootableCdiExtension} portable extension, but in a Weld SE container instead of a TomEE OpenEJB one.
 * {@link WeldJunit5Extension} boots the Weld container in the test JVM - once for the whole class,
 * {@link TestInstance.Lifecycle#PER_CLASS} - from {@link #weld}, which registers {@link TestBootableCdiExtension} as
 * the container's portable extension (the Weld counterpart of the composer's {@code @CdiExtensions}) and
 * {@link OAuth2TestBootableExtension} as the bean of the container. The explicit registration is not optional: the
 * {@link WeldInitiator} of {@link WeldJunit5Extension} disables automatic discovery, and with it the service-loader
 * pickup of portable extensions.
 * <p>
 * Nothing in this test calls {@link OAuth2TestBootableExtension#start(Properties)} either: the CDI extension observes
 * {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the container and starts
 * them, so by the first test line of this class the container has already started the OAuth2 provider - with the
 * configuration this test passed as JVM system properties in its static initializer, issuer id {@value #ISSUER_ID}. The
 * test then injects the bean of the container and does real OAuth2 over the port the extension listens on, exactly like
 * the OpenEJB twin does.
 * <p>
 * The point of the class is the container: the openejb-junit IT proves the extension works in TomEE OpenEJB, this one
 * proves the very same pair works in Weld (weld-junit-jupiter 6, Weld SE), so the modules are not welded to a single
 * CDI implementation. Run it with {@code mvn verify} (it is an IT, the container boot costs a second).
 */
@ExtendWith(WeldJunit5Extension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WeldCdiExtensionOAuth2TokenIT {

    /** The Weld container of the class: the CDI portable extension and the OAuth2 extension as its bean. */
    @WeldSetup
    WeldInitiator weld = WeldInitiator.from(TestBootableCdiExtension.class, OAuth2TestBootableExtension.class).build();

    /**
     * The issuer id the container configures: not the default, so the assertions prove the property reached the bean.
     */
    private static final String ISSUER_ID = "acme";

    /** The marker file of this run; see {@link OAuth2TestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "weld-cdi-oauth2-markers.txt");

    /** The probe value the extension reports back in the marker file: proof of the properties that reached it. */
    private static final String PROBE = "weld-cdi-oauth2-it";

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    static {
        // The Weld container boots in the beforeAll() of WeldJunit5Extension, which runs AFTER the initialization of
        // this class, and the CDI extension reads the configuration of the extensions from the JVM system properties at
        // that point. So the configuration belongs into the static initializer of the test class, and the marker file
        // of this run is deleted here for the same reason.
        System.setProperty("test.bootable." + OAuth2TestBootableExtension.PORT_PROPERTY, "0");
        System.setProperty("test.bootable." + OAuth2TestBootableExtension.ISSUER_ID_PROPERTY, ISSUER_ID);
        System.setProperty(OAuth2TestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        System.setProperty("test.bootable.it.marker", PROBE);
        deleteMarkerFile();
    }

    /**
     * The bean of the Weld container, injected by the extension: the same object the CDI extension started, obtained
     * the way a test in a deployment obtains it - which is what makes the OAuth2 assertions below assertions about the
     * provider of a container, not about a provider this test constructed.
     */
    @Inject
    OAuth2TestBootableExtension oauth2;

    @Test
    @Order(1)
    void cdiExtensionOfTheContainerStartedTheOAuth2Extension() {
        assertNotNull(oauth2, "the container has no OAuth2TestBootableExtension bean to inject");
        assertTrue(oauth2.isStarted(), "the CDI extension did not start the OAuth2 extension of the container");
        assertEquals(1, oauth2.getStartCount(), "the container started the OAuth2 extension more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(OAuth2TestBootableExtension.class, oauth2.getClass(),
                "the injected OAuth2 extension is not a container-managed bean: " + oauth2.getClass().getName());
        assertTrue(oauth2.getListenPort() > 0,
                "the OAuth2 provider of the container listens on no port: " + oauth2.issuerUrl());
        assertEquals(ISSUER_ID, oauth2.getIssuerId(), "the container configuration did not reach the extension");
        assertEquals(
                "http://" + OAuth2TestBootableExtension.LISTEN_ADDRESS + ':' + oauth2.getListenPort() + '/' + ISSUER_ID,
                oauth2.issuerUrl(), "unexpected issuer URL of the container");
    }

    @Test
    @Order(2)
    void discoveryDocumentOfTheContainerIsReachable() throws Exception {
        final var metadata = JSON.readTree(get(oauth2.wellKnownUrl()));
        assertEquals(oauth2.issuerUrl(), metadata.path("issuer").asText(),
                "the provider of the container advertises another issuer than the bean reports");
        assertTrue(metadata.path("token_endpoint").asText().startsWith(oauth2.issuerUrl()),
                () -> "the token endpoint of the container is not below its issuer: " + metadata);
        assertTrue(metadata.path("jwks_uri").asText().startsWith(oauth2.issuerUrl()),
                () -> "the JWKS of the container is not below its issuer: " + metadata);
    }

    @Test
    @Order(3)
    void containerProviderIssuesATokenTheContainerCanValidate() throws Exception {
        final var body = post(oauth2.tokenUrl(),
                "grant_type=client_credentials&client_id=bootable-deployment&client_secret=bootable-deployment&scope=openid");
        final var accessToken = JSON.readTree(body).path("access_token").asText();
        assertTrue(accessToken.chars().filter(c -> c == '.').count() == 2,
                () -> "the provider of the container did not return a compact JWS: " + body);

        final var claims = JSON.readTree(jwtPayload(accessToken));
        assertEquals(oauth2.issuerUrl(), claims.path("iss").asText(), "iss of the token of the container");
        assertEquals("bootable-deployment", claims.path("sub").asText(), "sub of the token of the container");
        assertTrue(claims.path("exp").asLong() > Instant.now().getEpochSecond(),
                () -> "the container got an expired token: " + claims);
        // the key id of the JWT has to be a key the container can fetch, which is the whole point of jwks_uri
        final var kid = JSON.readTree(jwtHeader(accessToken)).path("kid").asText();
        final var jwks = JSON.readTree(get(oauth2.issuerUrl() + "/jwks"));
        assertTrue(jwks.toString().contains(kid),
                () -> "the token is signed with kid " + kid + ", which the JWKS of the container does not publish");
    }

    @Test
    @Order(4)
    void containerProviderRefusesAnUnknownGrantType() throws Exception {
        final var status = postStatus(oauth2.tokenUrl(), "grant_type=not-a-grant-type&client_id=bootable-deployment");
        assertTrue(status == 400 || status == 401,
                () -> "the provider of the container answered the unknown grant type with " + status);
    }

    @Test
    @Order(5)
    void containerConfigurationReachedTheExtension() throws IOException {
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
        return new String(Base64.getUrlDecoder().decode(pad(jwt.split("\\.")[1])), StandardCharsets.UTF_8);
    }

    private static String jwtHeader(final String jwt) {
        return new String(Base64.getUrlDecoder().decode(pad(jwt.split("\\.")[0])), StandardCharsets.UTF_8);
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
