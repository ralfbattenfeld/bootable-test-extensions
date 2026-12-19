package io.github.ralfbattenfeld.test.bootable.extension.example.helloworldrs;

import static io.github.ralfbattenfeld.test.bootable.extension.example.helloworldrs.HelloWorldRsIT.BOOTABLE_JAR;
import static io.github.ralfbattenfeld.test.bootable.extension.example.helloworldrs.HelloWorldRsIT.INSTALL_DIR;
import static io.github.ralfbattenfeld.test.bootable.extension.example.helloworldrs.HelloWorldRsIT.MANAGEMENT_PORT;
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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * The WildFly quickstart helloworld-rs as an integration test: the quickstart - a Jakarta REST application whose
 * /rest/HelloWorld endpoint answers "Hello World!" - runs on the bootable JAR this module builds, with no Docker, no
 * managed server and no manual CLI step in between.
 * <p>
 * The quickstart carries no CLI script of its own; its manual steps are the server, the deployment and the check. This
 * test maps them one for one:
 * <ul>
 * <li><b>The server</b> - the bootable JAR provisions the layers the quickstart needs: the Jakarta REST stack (RESTEasy
 * with the servlet container that serves the index.html of the WAR), the deployment scanner and the management
 * interface. The layers are the whole configuration of the quickstart, so there is nothing to replay through a CLI
 * session of the test.</li>
 * <li><b>The deployment</b> - the unmodified quickstart WAR deploys through {@code cli.execute("deploy ...")}, the same
 * command the jboss-cli console runs; the command blocks until the deployment has started and the JAX-RS application of
 * the quickstart is registered under its /rest path.</li>
 * </ul>
 * The assertions are the ones of the quickstart's own README and its own IT: the index page of the WAR answers with its
 * meta refresh to the endpoint, the /rest/HelloWorld endpoint answers "Hello World!" - the exact check of the
 * quickstart's RESTEndPointIT - and the deployed WAR shows up in the management model of the running server. Named *IT
 * so failsafe runs it in the integration-test phase, after the wildfly-maven-plugin has produced the bootable JAR in
 * the package phase.
 */
@BootableExtensions({
        @BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR, managementPort = MANAGEMENT_PORT, startupTimeout = 90, shutdownTimeout = 5) })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("helloworld-rs quickstart on a bootable server with the Jakarta REST stack")
class HelloWorldRsIT {

    /** Relative to the module base dir, which is the surefire/failsafe working directory. */
    static final String BOOTABLE_JAR = "target/helloworld-rs-harness-bootable.jar";
    static final String INSTALL_DIR = "target/bootable-install";
    static final int MANAGEMENT_PORT = 9990;

    /** The quickstart WAR the before-all deploys; built by the sibling module of the aggregator. */
    private static final String APP_WAR = "../helloworld-rs/target/helloworld-rs.war";

    /** The application of the quickstart, on the default HTTP port of the server. */
    private static final String APP_BASE_URL = "http://localhost:8080/helloworld-rs";

    /**
     * Deploys the quickstart WAR. The before-all opens its own CLI session - the injected {@link WildFlyCli} parameters
     * belong to the test methods - and closes it with the block; every operation fails the class through a
     * WildFlyCliException if the server rejects it, so a broken deployment never reaches a test.
     */
    @BeforeAll
    static void deploy() {
        try (final var cli = new WildFlyCli(MANAGEMENT_PORT)) {
            // The quickstart WAR deploys onto the running server; 'deploy' blocks until the deployment has
            // started, the JakartaRESTActivator of the quickstart registers the JAX-RS application under its
            // /rest path and the HelloWorld resource is reachable at /rest/HelloWorld.
            cli.execute("deploy " + APP_WAR);
        }
    }

    @Test
    @Order(1)
    @DisplayName("the index page of the quickstart answers, as the quickstart's README reaches the application")
    void indexPageIsAvailable() throws Exception {
        // The context root redirects to its trailing-slash form, where the servlet container serves the
        // index.html of the quickstart - the page whose meta refresh sends a browser to the REST endpoint.
        final var body = get("/");
        assertTrue(body.contains("rest/HelloWorld"), () -> "unexpected index page: " + body);
    }

    @Test
    @Order(2)
    @DisplayName("the /rest/HelloWorld endpoint answers 'Hello World!', as the quickstart's own IT checks")
    void helloWorldEndpointAnswers() throws Exception {
        // The exact check of the quickstart's own RESTEndPointIT: the same URL, the same expected body.
        final var body = get("/rest/HelloWorld");
        assertEquals("Hello World!", body);
    }

    @Test
    @Order(3)
    @DisplayName("the deployed quickstart WAR shows up in the management model of the running server")
    void deployedWarIsVisible(WildFlyCli cli) {
        // The injected CLI of the test method: the deployment the before-all made is part of the server model.
        assertTrue(cli.execute("ls /deployment").contains("helloworld-rs.war"));
    }

    /** The GET of a URL of the quickstart, with the status check of the quickstart's own test. */
    private static String get(final String path) throws IOException, InterruptedException {
        try (final var client = HttpClient.newHttpClient()) {
            final var response = client.send(HttpRequest.newBuilder(URI.create(APP_BASE_URL + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), () -> "GET " + path + " responded with " + response.statusCode());
            return response.body();
        }
    }
}
