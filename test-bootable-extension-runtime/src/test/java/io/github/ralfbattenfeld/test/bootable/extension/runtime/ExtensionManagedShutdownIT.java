package io.github.ralfbattenfeld.test.bootable.extension.runtime;

import io.github.ralfbattenfeld.test.bootable.extension.BootableExtension;
import io.github.ralfbattenfeld.test.bootable.extension.BootableExtensions;

import org.jboss.as.controller.client.ModelControllerClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.wildfly.plugin.tools.server.ServerManager;

import java.net.InetAddress;

import static io.github.ralfbattenfeld.test.bootable.extension.runtime.BootableJarStartIT.BOOTABLE_JAR;
import static io.github.ralfbattenfeld.test.bootable.extension.runtime.BootableJarStartIT.INSTALL_DIR;
import static io.github.ralfbattenfeld.test.bootable.extension.runtime.BootableJarStartIT.MANAGEMENT_PORT;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The server of this class is started AND stopped by {@code BootableJunit5Runner} alone: the class never touches
 * {@code BootableRunner} itself, so it pins the life cycle the extension owns. Two behaviours are asserted here:
 * <ul>
 * <li>{@code beforeAll} started the server (test 1), and</li>
 * <li>the teardown of a test instance did NOT stop it (test 2). With the default PER_METHOD lifecycle
 * {@code TestInstancePreDestroyCallback} fires after every test method, so the per-class shutdown must not live there -
 * it belongs to {@code afterAll}.</li>
 * </ul>
 * The shutdown in {@code afterAll} is not observable from inside the class that owns the server ({@code @AfterAll}
 * methods run before the extension's {@code AfterAllCallback}); it is asserted by {@link ServerStoppedAfterClassIT},
 * which failsafe runs after this class (alphabetical run order). Before the lifecycle was fixed, this class leaked its
 * server: {@code afterAll} only logged, and the shutdown path was reserved for {@code boundTo = AfterAll} annotations,
 * which {@code beforeAll} never starts.
 */
@BootableExtensions({
        @BootableExtension(bootableJar = BOOTABLE_JAR, installDir = INSTALL_DIR, managementPort = MANAGEMENT_PORT, startupTimeout = 90, shutdownTimeout = 5) })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("Server started and stopped by the extension")
class ExtensionManagedShutdownIT {

    @Test
    @Order(1)
    @DisplayName("beforeAll started the server")
    void serverIsRunning() throws Exception {
        try (var client = managementClient()) {
            assertTrue(ServerManager.isRunning(client), "the extension did not start the server of this class on port "
                    + BootableJarStartIT.MANAGEMENT_PORT);
        }
    }

    @Test
    @Order(2)
    @DisplayName("the teardown of the previous test instance left the server running")
    void serverSurvivesTestInstanceTeardown() throws Exception {
        // Runs after test 1, i.e. after that instance was constructed and destroyed: a server stopped
        // by preDestroyTestInstance would be gone here.
        try (var client = managementClient()) {
            assertTrue(ServerManager.isRunning(client),
                    "the server of this class was stopped between two test methods");
        }
    }

    private static ModelControllerClient managementClient() throws Exception {
        return ModelControllerClient.Factory.create(InetAddress.getByName("localhost"),
                BootableJarStartIT.MANAGEMENT_PORT);
    }
}
