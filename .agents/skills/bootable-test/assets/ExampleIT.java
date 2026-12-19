package io.github.ralfbattenfeld.test.bootable.extension.example.@package@;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.ralfbattenfeld.test.bootable.extension.BootableExtension;
import io.github.ralfbattenfeld.test.bootable.extension.BootableExtensions;
import io.github.ralfbattenfeld.test.bootable.extension.WildFlyCli;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * The WildFly quickstart @name@ - @summary@ - as an integration test: the quickstart runs on the bootable JAR this
 * module builds, with no Docker, no managed server and no manual CLI step in between.
 * <p>
 * TODO: map the manual steps of the quickstart one for one onto what the example does, the way
 * HaSingletonDeploymentIT does it:
 * <ul>
 * <li><b>The server</b> - the bootable JAR provisions the layers the quickstart needs (see the layers of
 * harness-pom.xml and the cheat sheet in the docs module).</li>
 * <li><b>The configuration</b> - what the quickstart's CLI script configures (if it carries one): which steps the
 * layers replace, which ones the before-all replays through the CLI session.</li>
 * <li><b>The deployment</b> - the unmodified quickstart archive deploys through {@code cli.execute("deploy ...")},
 * the same command the jboss-cli console runs.</li>
 * </ul>
 * Named *IT so failsafe runs it in the integration-test phase, after the wildfly-maven-plugin has produced the
 * bootable JAR in the package phase.
 */
@BootableExtensions({
        @BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR, managementPort = MANAGEMENT_PORT, startupTimeout = 90, shutdownTimeout = 5) })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("@name@ quickstart on a bootable server")
class @Name@IT {

    /** Relative to the module base dir, which is the surefire/failsafe working directory. */
    static final String BOOTABLE_JAR = "target/@name@-harness-bootable.jar";
    static final String INSTALL_DIR = "target/bootable-install";
    static final int MANAGEMENT_PORT = 9990;

    /** The quickstart archive the before-all deploys; built by the sibling module of the aggregator. */
    private static final String APP_WAR = "../@name@/target/@name@.war";

    /** The base URL of the quickstart, on the default HTTP port of the server. */
    private static final String APP_BASE_URL = "http://localhost:8080/@name@";

    /**
     * The server log of the provisioned server: the assertions that read the application's log entries read it, as a
     * reader of the log would in the manual run of the quickstart.
     */
    private static final Path SERVER_LOG = Path.of(INSTALL_DIR, "standalone", "log", "server.log");

    /** How long the feature of the quickstart may take to show up in the server log. */
    private static final Duration FEATURE_TIMEOUT = Duration.ofSeconds(60);

    /**
     * Deploys the quickstart archive. The before-all opens its own CLI session - the injected {@link WildFlyCli}
     * parameters belong to the test methods - and closes it with the block; every operation fails the class through
     * a WildFlyCliException if the server rejects it, so a broken deployment never reaches a test.
     */
    @BeforeAll
    static void deploy() {
        try (final var cli = new WildFlyCli(MANAGEMENT_PORT)) {
            // TODO: when the quickstart carries a CLI script, replay its configuration steps here (connection
            // factories, defaults, socket bindings, ...), before the deploy - see HelloWorldMdbRemoteBrokerIT.

            // The quickstart archive deploys onto the running server; 'deploy' blocks until the deployment has
            // started.
            cli.execute("deploy " + APP_WAR);
        }
    }

    @Test
    @Order(1)
    @DisplayName("TODO: the first check of the quickstart's own README")
    void firstCheck() throws Exception {
        // TODO: replace with the assertions that prove the feature of the quickstart. The three patterns of the
        // examples:
        //   1. an HTTP check of what the application answers - get("/");
        //   2. a server-log check of what the application logs - awaitLogEntry("...");
        //   3. a management-model check of what the server reports -
        //      cli.execute("...:read-resource(include-runtime=true)"), see the third test below.
        // Beware: the context root 302-redirects to its trailing-slash form, so request the path where the
        // resource actually is.
        assertFalse(get("/").isBlank()); // TODO: assert on what the quickstart really answers
    }

    @Test
    @Order(2)
    @DisplayName("TODO: the second check of the quickstart's own README")
    void secondCheck(WildFlyCli cli) {
        // TODO: the CLI check of the runtime state the quickstart's README documents -
        // cli.execute("/subsystem=...:read-resource(include-runtime=true)") - and the deployment in the model:
        assertTrue(cli.execute("ls /deployment").contains("@name@.war"));
    }

    /** The GET against the quickstart, with the status check. */
    private static String get(final String path) throws IOException, InterruptedException {
        try (final var client = HttpClient.newHttpClient()) {
            final var response = client.send(HttpRequest.newBuilder(URI.create(APP_BASE_URL + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), () -> "GET " + path + " responded with " + response.statusCode());
            return response.body();
        }
    }

    /**
     * Polls the server log until the entry shows up in it, and fails the test with the tail of the log when the entry
     * does not show up in time. The log is the place the quickstart reports features that leave no HTTP or
     * management trace, so the test reads it the way a person running the quickstart by hand would.
     */
    private static void awaitLogEntry(final String entry) throws IOException, InterruptedException {
        final var deadline = System.nanoTime() + FEATURE_TIMEOUT.toNanos();
        var log = "";
        while (System.nanoTime() < deadline) {
            log = Files.readString(SERVER_LOG);
            if (log.contains(entry)) {
                return;
            }
            Thread.sleep(250);
        }
        fail("the server did not log '" + entry + "' within " + FEATURE_TIMEOUT.toSeconds() + " s; " + SERVER_LOG
                + " ends with: " + log.substring(Math.max(0, log.length() - 500)));
    }
}