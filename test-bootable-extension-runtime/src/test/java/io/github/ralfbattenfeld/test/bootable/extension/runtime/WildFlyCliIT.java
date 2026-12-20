package io.github.ralfbattenfeld.test.bootable.extension.runtime;

import static io.github.ralfbattenfeld.test.bootable.extension.runtime.WildFlyCliIT.BOOTABLE_JAR;
import static io.github.ralfbattenfeld.test.bootable.extension.runtime.WildFlyCliIT.INSTALL_DIR;
import static io.github.ralfbattenfeld.test.bootable.extension.runtime.WildFlyCliIT.MANAGEMENT_PORT;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.ralfbattenfeld.test.bootable.extension.BootableExtension;
import io.github.ralfbattenfeld.test.bootable.extension.BootableExtensions;
import io.github.ralfbattenfeld.test.bootable.extension.WildFlyCli;
import io.github.ralfbattenfeld.test.bootable.extension.WildFlyCliException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * The WildFly CLI as an injectable instance: the test methods declare a {@link WildFlyCli} parameter and the runner
 * resolves it to a session connected to the management interface of the server this class started - the programmatic
 * counterpart of the jboss-cli console, command for command. The server lifecycle is the one of
 * {@link BootableJarStartIT} (same bootable JAR, same port, boundTo = BeforeAll); what is under test here is the
 * injection itself and the CLI commands a test can run through it, up to deploying a WAR through
 * {@code cli.execute("deploy ...")}. Named *IT so failsafe runs it in the integration-test phase, after the
 * wildfly-maven-plugin has produced the bootable JAR in the package phase.
 */
@BootableExtensions({
        @BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR, managementPort = MANAGEMENT_PORT, startupTimeout = 90, shutdownTimeout = 5) })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("WildFly CLI injected into the test class")
class WildFlyCliIT {

    /** Relative to the module base dir, which is the surefire/failsafe working directory. */
    static final String BOOTABLE_JAR = "target/test-bootable-extension-runtime-bootable.jar";
    static final String INSTALL_DIR = "target/bootable-install";
    static final int MANAGEMENT_PORT = 9990;

    /** The deployment of this module, embedded by wildfly-maven-plugin into the bootable JAR. */
    private static final String DEPLOYMENT_NAME = "test-bootable-extension-runtime-0.0.4-SNAPSHOT.jar";

    @Test
    @Order(1)
    @DisplayName("the injected CLI reads server-state = running from the started server")
    void injectedCliReadsServerState(WildFlyCli cli) {
        final var output = cli.execute(":read-attribute(name=server-state)");
        assertTrue(output.contains("running"), () -> "unexpected CLI output: " + output);
    }

    @Test
    @Order(2)
    @DisplayName("the injected CLI sees the deployments of the started server")
    void injectedCliListsDeployments(WildFlyCli cli) {
        final var output = cli.execute("ls /deployment");
        assertTrue(output.contains(DEPLOYMENT_NAME),
                () -> "deployment " + DEPLOYMENT_NAME + " missing in CLI output: " + output);
    }

    @Test
    @Order(3)
    @DisplayName("a failing CLI command throws WildFlyCliException")
    void failingCommandThrows(WildFlyCli cli) {
        assertThrows(WildFlyCliException.class, () -> cli.execute("this-is-not-a-cli-command"));
    }

    @Test
    @Order(4)
    @DisplayName("a test builds its own CLI session against the management port of the annotation")
    void ownSessionWorks() {
        try (final var cli = new WildFlyCli(MANAGEMENT_PORT)) {
            final var output = cli.execute(":read-attribute(name=server-state)");
            assertTrue(output.contains("running"), () -> "unexpected CLI output: " + output);
        }
    }
}
