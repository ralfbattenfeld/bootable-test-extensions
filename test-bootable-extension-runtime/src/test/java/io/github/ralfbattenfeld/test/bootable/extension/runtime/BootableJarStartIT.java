package io.github.ralfbattenfeld.test.bootable.extension.runtime;

import static io.github.ralfbattenfeld.test.bootable.extension.runtime.BootableJarStartIT.BOOTABLE_JAR;
import static io.github.ralfbattenfeld.test.bootable.extension.runtime.BootableJarStartIT.INSTALL_DIR;
import static io.github.ralfbattenfeld.test.bootable.extension.runtime.BootableJarStartIT.MANAGEMENT_PORT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ralfbattenfeld.test.bootable.extension.BootableExtension;
import io.github.ralfbattenfeld.test.bootable.extension.BootableExtensions;
import io.github.ralfbattenfeld.test.bootable.extension.BootableJarConfig;
import io.github.ralfbattenfeld.test.bootable.extension.BootableRunner;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import org.jboss.as.controller.client.ModelControllerClient;
import org.jboss.dmr.ModelNode;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.wildfly.plugin.tools.server.ServerManager;

/**
 * Starts the bootable JAR produced by this module (target/${bootable.jar.name} =
 * target/test-bootable-extension-runtime-bootable.jar) through the core module's JUnit 5 extension
 * {@code BootableJunit5Runner}, which is registered by {@code @BootableExtensions} (it is the annotation whose
 * {@code @BootableExtension} entries {@code beforeAll} reads; a bare {@code @BootableExtension} registers the extension
 * but the runner's start-up loop only iterates over {@code @BootableExtensions}). The server is started once for the
 * whole class (boundTo = BeforeAll) on the default management port 9990. The last test stops it through
 * {@link BootableRunner} - that shutdown is the behaviour under test - with {@code @AfterAll} as an idempotent safety
 * net; the extension's {@code afterAll} would stop it as well, see {@link ExtensionManagedShutdownIT}. Named *IT so
 * failsafe runs it in the integration-test phase, after the wildfly-maven-plugin has produced the bootable JAR in the
 * package phase.
 */
@BootableExtensions({
        @BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR, managementPort = MANAGEMENT_PORT, startupTimeout = 90, shutdownTimeout = 5) })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("Bootable JAR started by BootableJunit5Runner")
class BootableJarStartIT {

    /** Relative to the module base dir, which is the surefire/failsafe working directory. */
    static final String BOOTABLE_JAR = "target/test-bootable-extension-runtime-bootable.jar";
    static final String INSTALL_DIR = "target/bootable-install";
    static final int MANAGEMENT_PORT = 9990;

    /** The deployment of this module, embedded by wildfly-maven-plugin into the bootable JAR. */
    private static final String DEPLOYMENT_NAME = "test-bootable-extension-runtime-1.0.0-SNAPSHOT.jar";

    private static final Path SERVER_LOG = Path.of(INSTALL_DIR, "standalone", "log", "server.log");

    @Test
    @Order(1)
    @DisplayName("the module built an executable bootable JAR")
    void bootableJarExists() {
        assertTrue(Files.isRegularFile(Path.of(BOOTABLE_JAR)),
                BOOTABLE_JAR + " is missing; build the module with 'mvn package' (wildfly-maven-plugin)");
    }

    @Test
    @Order(2)
    @DisplayName("the runner started the server and its management interface answers")
    void serverIsRunning() throws Exception {
        try (var client = managementClient()) {
            assertTrue(ServerManager.isRunning(client),
                    "management interface on port " + MANAGEMENT_PORT + " does not report a running server");
        }
    }

    @Test
    @Order(3)
    @DisplayName("read-attribute server-state returns 'running'")
    void serverStateIsRunning() throws Exception {
        try (var client = managementClient()) {
            final var op = new ModelNode();
            op.get("operation").set("read-attribute");
            op.get("name").set("server-state");
            final var result = client.execute(op);
            assertEquals("success", result.get("outcome").asString(), () -> result.toString());
            assertEquals("running", result.get("result").asString().toLowerCase(Locale.ROOT));
        }
    }

    @Test
    @Order(4)
    @DisplayName("this module's deployment is deployed and enabled")
    void deploymentIsDeployedAndEnabled() throws Exception {
        try (var client = managementClient()) {
            final var op = new ModelNode();
            op.get("operation").set("read-resource");
            op.get("address").add("deployment", DEPLOYMENT_NAME);
            final var result = client.execute(op);
            assertEquals("success", result.get("outcome").asString(),
                    "deployment " + DEPLOYMENT_NAME + " not found in the bootable server: " + result);
            final var deployment = result.get("result");
            assertTrue(deployment.isDefined(), "no resource at /deployment=" + DEPLOYMENT_NAME);
            assertTrue(deployment.get("enabled").asBoolean(), "deployment is not enabled");
        }
    }

    @Test
    @Order(5)
    @DisplayName("the deployment (CDI container, RuntimeStartupBean) started at boot")
    void deploymentStartedOnBoot() throws Exception {
        // WFLYSRV0010 ("Deployed \"...\"") is logged once the deployment and with it the CDI
        // container that instantiates RuntimeStartupBean has finished starting.
        assertTrue(Files.isRegularFile(SERVER_LOG), "server log not found at " + SERVER_LOG);
        final var log = Files.readString(SERVER_LOG);
        assertTrue(log.contains("WFLYSRV0010") && log.contains(DEPLOYMENT_NAME),
                "no 'Deployed \"" + DEPLOYMENT_NAME + "\"' (WFLYSRV0010) marker in " + SERVER_LOG);
    }

    @Test
    @Order(99)
    @DisplayName("graceful shutdown via the management interface stops the server")
    void gracefulShutdownStopsServer() throws Exception {
        new BootableRunner().shutdown(shutdownConfig());
        try (var client = managementClient()) {
            assertFalse(ServerManager.isRunning(client),
                    "server is still running on port " + MANAGEMENT_PORT + " after shutdown");
        }
    }

    @AfterAll
    static void ensureServerIsShutDown() throws Exception {
        // Idempotent: BootableRunner.shutdown() checks ServerManager.isRunning() first, so this is
        // a no-op when the shutdown test above already stopped the server.
        new BootableRunner().shutdown(shutdownConfig());
    }

    private static BootableJarConfig shutdownConfig() {
        return BootableJarConfig.builder().bootableJar(BOOTABLE_JAR).installDir(INSTALL_DIR)
                .managementPort(MANAGEMENT_PORT).startupTimeout(30).shutdownTimeout(5).build();
    }

    private static ModelControllerClient managementClient() throws Exception {
        return ModelControllerClient.Factory.create(InetAddress.getByName("localhost"), MANAGEMENT_PORT);
    }
}
