package io.github.ralfbattenfeld.test.bootable.library.oauth2;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Asserts what {@link OAuth2TestBootableExtension} does with its two lifecycle calls, in this JVM: the OAuth2 provider
 * it starts is a library server, so no bootable JAR is needed to exercise it and the test runs in the surefire phase.
 * One extension instance is shared by the methods, in the order below, because they assert on a sequence: the start,
 * the endpoints it opens, the discovery document and the real token the provider serves over HTTP, the repeated start
 * that must not disturb it, the stop that closes the port again, and the markers the two calls left in the marker file
 * - the same channel the integration tests of the CDI module read, for the same reason (the log of a stopped provider
 * is gone with it).
 * <p>
 * The token assertions go through HTTP, not through the Kotlin API of {@code MockOAuth2Server}: the point of the module
 * is that a deployment gets a real OAuth2 provider on a real port, so the test talks to it the way a deployment does -
 * GET the discovery document, POST a token request, decode the JWT - and uses no API of the provider beyond what
 * {@link OAuth2TestBootableExtension} itself uses. Jackson is on the classpath because the provider is built with it.
 * <p>
 * The port is configured as {@value OAuth2TestBootableExtension#DEFAULT_PORT}, so the operating system picks a free one
 * and this test cannot collide with a port another module of the build uses.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("OAuth2TestBootableExtension starts a mock OAuth2 provider and shuts it down again")
class OAuth2TestBootableExtensionTest {

    private static final OAuth2TestBootableExtension EXTENSION = new OAuth2TestBootableExtension();

    private static final ObjectMapper JSON = new ObjectMapper();

    /** Marker file of this test, relative to the module base directory, as the ITs of the CDI module do it. */
    private static final Path MARKER_FILE = Path.of("target", "oauth2-library-markers.txt");

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    @BeforeAll
    static void deleteMarkerFile() throws Exception {
        // Not a race the extension has to survive: this JVM is the only writer here, and the file is read after stop().
        Files.deleteIfExists(MARKER_FILE);
    }

    @Test
    @Order(1)
    @DisplayName("start() launches the provider and reports the endpoints in effect")
    void startLaunchesTheProvider() {
        EXTENSION.start(configuration());
        assertTrue(EXTENSION.isStarted(), "start() did not leave the extension in the started state");
        assertEquals(1, EXTENSION.getStartCount(), "start() was not the first call");
        assertTrue(EXTENSION.getListenPort() > 0,
                () -> "the provider does not report a port: " + EXTENSION.issuerUrl() + " configured "
                        + OAuth2TestBootableExtension.PORT_PROPERTY + '=' + OAuth2TestBootableExtension.DEFAULT_PORT);
        assertEquals(OAuth2TestBootableExtension.DEFAULT_ISSUER_ID, EXTENSION.getIssuerId(),
                "the default issuer id is in use");
        // the issuer is <scheme>://<host>:<the port that was picked>/<the issuer id>
        assertEquals(
                "http://" + OAuth2TestBootableExtension.LISTEN_ADDRESS + ':' + EXTENSION.getListenPort() + '/'
                        + OAuth2TestBootableExtension.DEFAULT_ISSUER_ID,
                EXTENSION.issuerUrl(), "unexpected issuer URL");
        assertEquals(EXTENSION.issuerUrl() + OAuth2TestBootableExtension.WELL_KNOWN_PATH, EXTENSION.wellKnownUrl(),
                "the discovery document is not below the issuer");
        assertEquals(EXTENSION.issuerUrl() + OAuth2TestBootableExtension.TOKEN_PATH, EXTENSION.tokenUrl(),
                "the token endpoint is not below the issuer");
    }

    @Test
    @Order(2)
    @DisplayName("the provider serves an OpenID Connect discovery document over HTTP")
    void discoveryDocumentIsServed() throws Exception {
        final var body = get(EXTENSION.wellKnownUrl());
        final var metadata = JSON.readTree(body);
        assertEquals(EXTENSION.issuerUrl(), metadata.path("issuer").asText(),
                () -> "the provider advertises another issuer than the extension reports: " + body);
        for (var endpoint : new String[] { "authorization_endpoint", "token_endpoint", "jwks_uri" }) {
            assertTrue(metadata.path(endpoint).isTextual(), () -> endpoint + " is missing from " + body);
            assertTrue(
                    metadata.path(endpoint).asText().startsWith(
                            "http://" + OAuth2TestBootableExtension.LISTEN_ADDRESS + ':' + EXTENSION.getListenPort()),
                    () -> endpoint + " is not on the port of the extension: " + body);
        }
        // the grant the test below uses has to be advertised, or the token request is a private agreement
        assertTrue(JSON.readTree(body).path("grant_types_supported").toString().contains("client_credentials"),
                () -> "the provider does not advertise client_credentials: " + body);
    }

    @Test
    @Order(3)
    @DisplayName("the provider issues a signed token whose claims name its own issuer")
    void providerIssuesAToken() throws Exception {
        final var form = "grant_type=client_credentials&client_id=bootable-test&scope=openid%20profile";
        final var request = HttpRequest.newBuilder(URI.create(EXTENSION.tokenUrl())).timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build();
        final var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), () -> "token request failed: " + response.body());
        final var accessToken = JSON.readTree(response.body()).path("access_token").asText();
        assertTrue(accessToken.chars().filter(c -> c == '.').count() == 2,
                () -> "the access token is not a compact JWS: " + accessToken);

        final var claims = JSON.readTree(jwtPayload(accessToken));
        assertEquals(EXTENSION.issuerUrl(), claims.path("iss").asText(), "the iss claim of the issued token");
        assertEquals("bootable-test", claims.path("sub").asText(), "the sub claim of the issued token");
        assertTrue(claims.path("exp").asLong() > java.time.Instant.now().getEpochSecond(),
                () -> "the token of a running provider is already expired: " + claims);
        assertTrue(claims.path("scope").asText().contains("openid"), () -> "the scope claim is lost: " + claims);

        // the keys of the provider are published, which is what lets a deployment validate the token it just got
        final var jwks = JSON.readTree(get(EXTENSION.issuerUrl() + "/jwks"));
        assertTrue(jwks.path("keys").size() > 0, () -> "the provider publishes no key: " + jwks);
    }

    @Test
    @Order(4)
    @DisplayName("a second start() keeps the single provider and its endpoints")
    void repeatedStartKeepsTheSingleProvider() {
        final var port = EXTENSION.getListenPort();
        final var issuer = EXTENSION.issuerUrl();
        EXTENSION.start(configuration());
        assertEquals(2, EXTENSION.getStartCount(), "start() did not count the repeated call");
        assertEquals(port, EXTENSION.getListenPort(), "the repeated start() moved the listener off port " + port);
        assertEquals(issuer, EXTENSION.issuerUrl(), "the repeated start() changed the issuer of the running provider");
    }

    @Test
    @Order(5)
    @DisplayName("stop() closes the listen port and releases the provider")
    void stopClosesTheListenPort() {
        final var wellKnown = EXTENSION.wellKnownUrl();
        final var issuer = EXTENSION.issuerUrl();
        EXTENSION.stop();
        assertFalse(EXTENSION.isStarted(), "stop() did not leave the extension in the stopped state");
        assertThrows(IOException.class, () -> get(wellKnown),
                () -> "the provider is still answering HTTP on " + issuer);
        assertThrows(IllegalStateException.class, EXTENSION::oauth2Server,
                "the extension hands out the provider object after stop()");
        // the endpoints stay readable: the marker of the shutdown has to name the provider that ran
        assertEquals(issuer, EXTENSION.issuerUrl(), "stop() erased the endpoint report of the extension");
        assertNotEquals(OAuth2TestBootableExtension.NOT_STARTED, issuer, "the stopped extension reports no issuer");
    }

    @Test
    @Order(6)
    @DisplayName("start() and stop() leave their markers in the marker file of the configuration")
    void markersAreAppendedToTheMarkerFile() throws Exception {
        assertTrue(Files.isRegularFile(MARKER_FILE), "no marker file at " + MARKER_FILE);
        final var markers = Files.readString(MARKER_FILE);
        final var name = OAuth2TestBootableExtension.class.getName();
        assertTrue(markers.contains(OAuth2TestBootableExtension.START_MARKER + ' ' + name),
                () -> "no start marker in " + MARKER_FILE + ": " + markers);
        assertTrue(markers.contains("issuerId=" + OAuth2TestBootableExtension.DEFAULT_ISSUER_ID),
                () -> "the start marker does not report the issuer id: " + markers);
        assertTrue(markers.contains("wellKnown=" + EXTENSION.issuerUrl() + OAuth2TestBootableExtension.WELL_KNOWN_PATH),
                () -> "the start marker does not report the discovery document: " + markers);
        assertTrue(markers.contains(OAuth2TestBootableExtension.STOP_MARKER + ' ' + name),
                () -> "no stop marker in " + MARKER_FILE + ": " + markers);
    }

    @AfterAll
    static void ensureProviderIsShutDown() {
        // Idempotent: a second stop() only reports that no provider was listening.
        EXTENSION.stop();
    }

    /** A GET of an absolute URL, as a deployment would do it against the provider of its own deployment. */
    private static String get(final String url) throws Exception {
        final var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20)).GET().build();
        final var response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), () -> "GET " + url + " is not 200: " + response.body());
        return response.body();
    }

    /** The claims of a compact JWS, as JSON: the second segment, base64url-decoded (padding added back). */
    private static String jwtPayload(final String jwt) {
        final var segments = jwt.split("\\.");
        assertEquals(3, segments.length, "not a compact JWS");
        final var payload = Base64.getUrlDecoder().decode(pad(segments[1]));
        return new String(payload, StandardCharsets.UTF_8);
    }

    private static String pad(final String base64Url) {
        final var remainder = base64Url.length() % 4;
        return remainder == 0 ? base64Url : base64Url + "=".repeat(4 - remainder);
    }

    /**
     * The configuration a test would pass as {@code @BootableExtension(jvmArgs = ...)}: a free port, the marker file.
     */
    private static Properties configuration() {
        final var properties = new Properties();
        properties.setProperty(OAuth2TestBootableExtension.PORT_PROPERTY,
                String.valueOf(OAuth2TestBootableExtension.DEFAULT_PORT));
        properties.setProperty(OAuth2TestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        return properties;
    }
}
