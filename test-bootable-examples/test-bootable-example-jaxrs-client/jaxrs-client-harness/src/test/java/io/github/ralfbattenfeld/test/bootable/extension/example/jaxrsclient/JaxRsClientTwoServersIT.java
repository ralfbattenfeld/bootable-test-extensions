package io.github.ralfbattenfeld.test.bootable.extension.example.jaxrsclient;

import static io.github.ralfbattenfeld.test.bootable.extension.example.jaxrsclient.JaxRsClientTwoServersIT.BOOTABLE_JAR;
import static io.github.ralfbattenfeld.test.bootable.extension.example.jaxrsclient.JaxRsClientTwoServersIT.INSTALL_DIR_A;
import static io.github.ralfbattenfeld.test.bootable.extension.example.jaxrsclient.JaxRsClientTwoServersIT.INSTALL_DIR_B;
import static io.github.ralfbattenfeld.test.bootable.extension.example.jaxrsclient.JaxRsClientTwoServersIT.MANAGEMENT_PORT_A;
import static io.github.ralfbattenfeld.test.bootable.extension.example.jaxrsclient.JaxRsClientTwoServersIT.MANAGEMENT_PORT_B;
import static io.github.ralfbattenfeld.test.bootable.extension.example.jaxrsclient.JaxRsClientTwoServersIT.PORT_OFFSET_B;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ralfbattenfeld.test.bootable.extension.BootableExtension;
import io.github.ralfbattenfeld.test.bootable.extension.BootableExtensions;
import io.github.ralfbattenfeld.test.bootable.extension.WildFlyCli;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * The WildFly quickstart jaxrs-client as an integration test that bootstraps TWO servers: a Jakarta REST application
 * that stores contacts in an in-memory repository runs on two bootable WildFly servers that this one test class starts
 * from the SAME bootable JAR - the second one extracted into its own install dir and running on a port offset - with no
 * managed server and no manual CLI step in between.
 * <p>
 * The quickstart normally reaches its running state by hand: a provisioned server of the wildfly-maven-plugin, started
 * with wildfly:start, the WAR deployed onto it and the quickstart's own ITs driving the REST endpoints with a RESTEasy
 * client against http://localhost:8080. This test replaces those steps one for one:
 * <ul>
 * <li><b>The two servers</b> - the two {@link BootableExtension} entries of the annotation: the same
 * {@code jaxrs-client-harness-bootable.jar} twice, the first into {@code target/bootable-install-a} on the default
 * ports (management 9990, HTTP 8080), the second into {@code target/bootable-install-b} with a port offset of 100
 * (management 10090, HTTP 8180). The runner starts and stops both around the tests, keyed by JAR + install dir +
 * management port.</li>
 * <li><b>The deployment</b> - the unmodified quickstart WAR deploys onto BOTH servers through
 * {@code cli.execute("deploy ...")}, one CLI session per management port; the command blocks until each deployment has
 * started.</li>
 * <li><b>The verification</b> - the quickstart's own IT flow (add a contact, fetch it, delete it, list them all, delete
 * them all) runs against each server, plus what a second server adds: the independence of the two in-memory contact
 * repositories and an asynchronous round trip on both, the flavor the quickstart's AsyncContactsRestClientIT
 * demonstrates.</li>
 * </ul>
 * The client is the JDK {@link HttpClient} driving JSON bodies - the quickstart's ITs use a RESTEasy client for the
 * same endpoints; the assertions are the ones of its AbstractContactsRestClientIT. Named *IT so failsafe runs it in the
 * integration-test phase, after the wildfly-maven-plugin has produced the bootable JAR in the package phase.
 */
@BootableExtensions({
        @BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR_A, managementPort = MANAGEMENT_PORT_A, startupTimeout = 90, shutdownTimeout = 5),
        @BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR_B, managementPort = MANAGEMENT_PORT_B, portOffset = PORT_OFFSET_B, startupTimeout = 90, shutdownTimeout = 5) })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("jaxrs-client quickstart on two bootable servers bootstrapped from one JAR")
class JaxRsClientTwoServersIT {

    /** Relative to the module base dir, which is the surefire/failsafe working directory. */
    static final String BOOTABLE_JAR = "target/jaxrs-client-harness-bootable.jar";

    /** The two servers start from the same JAR; each gets its own install dir to extract into. */
    static final String INSTALL_DIR_A = "target/bootable-install-a";
    static final int MANAGEMENT_PORT_A = 9990;
    static final String INSTALL_DIR_B = "target/bootable-install-b";
    static final int MANAGEMENT_PORT_B = 10090;
    /** The port offset of the second server: every socket binding shifts by it - HTTP 8080 becomes 8180. */
    static final int PORT_OFFSET_B = 100;

    /** The quickstart WAR the before-all deploys onto both servers; built by the sibling module of the aggregator. */
    private static final String APP_WAR = "../jaxrs-client/target/jaxrs-client.war";

    /** The contact resource of the quickstart, on the default HTTP port of each server. */
    private static final String SERVER_A_CONTACTS = "http://localhost:8080/jaxrs-client/rest/contacts";
    private static final String SERVER_B_CONTACTS = "http://localhost:8180/jaxrs-client/rest/contacts";

    /** The contact of the quickstart's own ITs, down to the phone number. */
    private static final String CONTACT_NAME = "New Contact";
    private static final String CONTACT_PHONE = "+55-61-5555-1234";

    /** The JSON body the POST of the quickstart's ITs sends; the server maps it with its JSON-B provider. */
    private static final String CONTACT_JSON = "{\"name\":\"" + CONTACT_NAME + "\",\"phoneNumber\":\"" + CONTACT_PHONE
            + "\"}";

    /** The id of a contact in the JSON the server answers; the id the quickstart's ITs assert on. */
    private static final Pattern ID_PATTERN = Pattern.compile("\"id\"\\s*:\\s*(\\d+)");

    /**
     * Deploys the quickstart WAR onto BOTH servers. The before-all opens one CLI session per management port - the
     * injected {@link WildFlyCli} parameters belong to the test methods and to a single server, and this class works
     * with two - and closes them with the block; every operation fails the class through a WildFlyCliException if a
     * server rejects it, so a broken deployment never reaches a test.
     */
    @BeforeAll
    static void deployToBothServers() {
        for (final var managementPort : new int[] { MANAGEMENT_PORT_A, MANAGEMENT_PORT_B }) {
            try (final var cli = new WildFlyCli(managementPort)) {
                // 'deploy' blocks until the deployment has started on the server it addresses.
                cli.execute("deploy " + APP_WAR);
            }
        }
    }

    @Test
    @Order(1)
    @DisplayName("the contact round trip of the quickstart's IT runs on the first server")
    void contactRoundTripOnServerA() throws Exception {
        runContactsRoundTrip(SERVER_A_CONTACTS);
    }

    @Test
    @Order(2)
    @DisplayName("the same contact round trip runs on the second server, from the same bootable JAR")
    void contactRoundTripOnServerB() throws Exception {
        runContactsRoundTrip(SERVER_B_CONTACTS);
    }

    @Test
    @Order(3)
    @DisplayName("the two servers keep independent in-memory contact repositories")
    void repositoriesAreIndependent() throws Exception {
        // A contact created on the first server must not show up on the second one: the repository of the quickstart
        // is a static field of the deployment, and each server carries its own copy of the deployment.
        final var createdOnA = send("POST", SERVER_A_CONTACTS, CONTACT_JSON);
        assertEquals(200, createdOnA.statusCode(), () -> "POST on server A responded with " + createdOnA.statusCode());
        final var listOfB = send("GET", SERVER_B_CONTACTS, null);
        assertEquals(200, listOfB.statusCode(), () -> "GET on server B responded with " + listOfB.statusCode());
        assertEquals("[]", listOfB.body().trim(), () -> "server B sees the contact of server A: " + listOfB.body());
        // Clean up both repositories again, so the following tests start from the empty state.
        assertEquals(200, send("DELETE", SERVER_A_CONTACTS, null).statusCode());
        assertEquals(200, send("DELETE", SERVER_B_CONTACTS, null).statusCode());
    }

    @Test
    @Order(4)
    @DisplayName("the asynchronous round trip of the quickstart's async IT runs on both servers")
    void asyncRoundTripOnBothServers() throws Exception {
        // The flavor the quickstart's AsyncContactsRestClientIT demonstrates: the request is sent asynchronously and
        // its response picked up from the future - here with the JDK HttpClient, which answers sendAsync the same way.
        try (final var client = HttpClient.newHttpClient()) {
            final var onA = client.sendAsync(postRequest(SERVER_A_CONTACTS), HttpResponse.BodyHandlers.ofString());
            final var onB = client.sendAsync(postRequest(SERVER_B_CONTACTS), HttpResponse.BodyHandlers.ofString());
            final var responseA = onA.get(30, TimeUnit.SECONDS);
            final var responseB = onB.get(30, TimeUnit.SECONDS);
            assertEquals(200, responseA.statusCode(),
                    () -> "async POST on server A responded with " + responseA.statusCode());
            assertEquals(200, responseB.statusCode(),
                    () -> "async POST on server B responded with " + responseB.statusCode());
            // Both repositories were empty (the previous tests cleaned up), so the first contact of each server
            // carries id=1 - and the two ids live in the two separate repositories, not in one shared one.
            assertEquals("1", idOf(responseA.body()), "the async contact of server A should be persisted with Id=1!");
            assertEquals("1", idOf(responseB.body()), "the async contact of server B should be persisted with Id=1!");
            assertEquals(CONTACT_NAME, nameOf(responseA.body()), "the async contact of server A kept its name");
            assertEquals(CONTACT_NAME, nameOf(responseB.body()), "the async contact of server B kept its name");
        }
        assertEquals(200, send("DELETE", SERVER_A_CONTACTS, null).statusCode());
        assertEquals(200, send("DELETE", SERVER_B_CONTACTS, null).statusCode());
    }

    @Test
    @Order(5)
    @DisplayName("both servers carry the quickstart deployment in their management model")
    void bothServersCarryTheDeployment() {
        // The deployments of the two servers are separate: each shows the quickstart WAR of this example in its own
        // management model, and only there - the harness deployment is not part of the assertion, it is the WAR
        // name the 'deploy' command of the before-all reported.
        try (final var cliA = new WildFlyCli(MANAGEMENT_PORT_A);
                final var cliB = new WildFlyCli(MANAGEMENT_PORT_B)) {
            assertTrue(cliA.execute("ls /deployment").contains("jaxrs-client.war"),
                    () -> "the management model of the first server does not list the quickstart WAR");
            assertTrue(cliB.execute("ls /deployment").contains("jaxrs-client.war"),
                    () -> "the management model of the second server does not list the quickstart WAR");
        }
    }

    /**
     * The contact flow of the quickstart's AbstractContactsRestClientIT, against one server: add a contact (it comes
     * back with id=1), fetch it by id, delete it and find the list empty, add two more and find both in the list,
     * delete them all and find the list empty again. One difference to the quickstart's own testGetAll: the repository
     * of the quickstart is a ConcurrentHashMap, so the order of the list is not defined - the assertion asks for both
     * contacts instead of for the first element.
     */
    private static void runContactsRoundTrip(final String baseUrl) throws Exception {
        // add: the server persists the contact and answers it back with the id it assigned
        final var created = send("POST", baseUrl, CONTACT_JSON);
        assertEquals(200, created.statusCode(), () -> "POST " + baseUrl + " responded with " + created.statusCode());
        assertEquals("1", idOf(created.body()), "A contact should be persisted with Id=1!");
        // fetch: the contact comes back by its id, with the name and the phone number it was created with
        final var fetched = send("GET", baseUrl + "/1", null);
        assertEquals(200, fetched.statusCode(), () -> "GET " + baseUrl + "/1 responded with " + fetched.statusCode());
        assertEquals(CONTACT_NAME, nameOf(fetched.body()), "Fetched contact with equal name");
        assertEquals(CONTACT_PHONE, phoneNumberOf(fetched.body()), "Fetched contact with equal phone");
        // delete: the contact is gone and the list is empty again
        assertEquals(200, send("DELETE", baseUrl + "/1", null).statusCode(), "Contact 1 should be dropped");
        assertEquals("[]", send("GET", baseUrl, null).body().trim(), "There should be no more contacts left");
        // add two and list them: both are in the list, in no particular order
        assertEquals(200, send("POST", baseUrl, CONTACT_JSON).statusCode());
        assertEquals(200, send("POST", baseUrl, CONTACT_JSON).statusCode());
        final var listed = send("GET", baseUrl, null);
        assertEquals(200, listed.statusCode(), () -> "GET " + baseUrl + " responded with " + listed.statusCode());
        assertTrue(listed.body().contains("\"id\":1") && listed.body().contains("\"id\":2"),
                () -> "the list should hold the contacts with Id=1 and Id=2: " + listed.body());
        // delete all: the list is empty again
        assertEquals(200, send("DELETE", baseUrl, null).statusCode(), "All contacts should be dropped");
        assertEquals("[]", send("GET", baseUrl, null).body().trim(), "There should be no more contacts left");
    }

    /** The POST the asynchronous test sends: the JSON contact of the quickstart's ITs. */
    private static HttpRequest postRequest(final String url) {
        return HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(CONTACT_JSON)).build();
    }

    /** One request of the contact flow, with the body the quickstart's ITs send and the one it expects back. */
    private static HttpResponse<String> send(final String method, final String url, final String body)
            throws IOException, InterruptedException {
        try (final var client = HttpClient.newHttpClient()) {
            final var builder = HttpRequest.newBuilder(URI.create(url));
            if (body != null) {
                builder.header("Content-Type", "application/json");
                builder.method(method, HttpRequest.BodyPublishers.ofString(body));
            } else {
                builder.method(method, HttpRequest.BodyPublishers.noBody());
            }
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    /** The id field of a contact in the JSON the server answers. */
    private static String idOf(final String json) {
        final var matcher = ID_PATTERN.matcher(json);
        assertTrue(matcher.find(), () -> "no id in the server response: " + json);
        return matcher.group(1);
    }

    /** The name field of a contact in the JSON the server answers. */
    private static String nameOf(final String json) {
        return fieldOf(json, "name");
    }

    /** The phoneNumber field of a contact in the JSON the server answers. */
    private static String phoneNumberOf(final String json) {
        return fieldOf(json, "phoneNumber");
    }

    /** A string field of a contact in the JSON the server answers. */
    private static String fieldOf(final String json, final String field) {
        final var matcher = Pattern.compile("\"" + field + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
        assertTrue(matcher.find(), () -> "no " + field + " in the server response: " + json);
        return matcher.group(1);
    }
}
