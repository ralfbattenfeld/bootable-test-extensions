package io.github.ralfbattenfeld.test.bootable.extension.runtime;

import org.jboss.as.controller.client.ModelControllerClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.wildfly.plugin.tools.server.ServerManager;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Carries no {@code @BootableExtension}: it only looks at the management port left behind by
 * {@link ExtensionManagedShutdownIT}, the class that runs before it (failsafe
 * {@code runOrder=alphabetical}, single forked JVM for all ITs of the module).
 *
 * The port being closed again is what proves that the extension's {@code afterAll} stopped the server
 * of that class; nothing in that class shuts it down itself. Run on its own
 * ({@code -Dit.test=ServerStoppedAfterClassIT}) the test is vacuous, since no server was started.
 */
@DisplayName("Server of the preceding class is stopped by the extension's afterAll")
class ServerStoppedAfterClassIT {

    @Test
    void managementPortIsClosedAfterTheAnnotatedClass() throws Exception {
        try (var client = ModelControllerClient.Factory.create(InetAddress.getByName("localhost"),
            BootableJarStartIT.MANAGEMENT_PORT)) {
            // ServerManager.isRunning() reports false, not an exception, for a closed port.
            assertFalse(ServerManager.isRunning(client),
                "a server is still answering on port " + BootableJarStartIT.MANAGEMENT_PORT
                    + "; ExtensionManagedShutdownIT leaves its server running");
        }
    }
}
