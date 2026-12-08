package io.github.ralfbattenfeld.test.bootable.library.ldap;

import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPException;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Asserts what {@link LdapTestBootableExtension} does with its two lifecycle calls, in this JVM: the LDAP server it
 * starts is a library server, so no bootable JAR is needed to exercise it and the test runs in the surefire phase. One
 * extension instance is shared by the methods, in the order below, because they assert on a sequence: the start, the
 * endpoint it opens, the repeated start that must not disturb it, the stop that closes the port again, and the markers
 * the two calls left in the marker file - the same channel the integration tests of the CDI module read, for the same
 * reason (the log of a stopped server is gone with it).
 * <p>
 * The port is configured as {@value LdapTestBootableExtension#DEFAULT_PORT}, so the operating system picks a free one
 * and this test cannot collide with a port another module of the build uses.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("LdapTestBootableExtension starts an in-memory LDAP server and shuts it down again")
class LdapTestBootableExtensionTest {

    private static final LdapTestBootableExtension EXTENSION = new LdapTestBootableExtension();

    /** Marker file of this test, relative to the module base directory, as the ITs of the CDI module do it. */
    private static final Path MARKER_FILE = Path.of("target", "ldap-library-markers.txt");

    @BeforeAll
    static void deleteMarkerFile() throws Exception {
        // Not a race the extension has to survive: this JVM is the only writer here, and the file is read after stop().
        Files.deleteIfExists(MARKER_FILE);
    }

    @Test
    @Order(1)
    @DisplayName("start() launches the directory server and reports the configuration in effect")
    void startLaunchesTheDirectoryServer() {
        EXTENSION.start(configuration());
        assertTrue(EXTENSION.isStarted(), "start() did not leave the extension in the started state");
        assertEquals(1, EXTENSION.getStartCount(), "start() was not the first call");
        assertTrue(EXTENSION.getListenPort() > 0,
                () -> "the server does not report a port: " + EXTENSION.url() + " configured "
                        + LdapTestBootableExtension.PORT_PROPERTY + '=' + LdapTestBootableExtension.DEFAULT_PORT);
        assertTrue(EXTENSION.url().startsWith("ldap://"), () -> "not an LDAP URL: " + EXTENSION.url());
        assertEquals(LdapTestBootableExtension.DEFAULT_BASE_DN, EXTENSION.getBaseDn(), "the default base DN is in use");
        assertEquals(LdapTestBootableExtension.DEFAULT_BIND_DN, EXTENSION.getBindDn(), "the default bind DN is in use");
    }

    @Test
    @Order(2)
    @DisplayName("the endpoint answers LDAP with the credentials the extension reports")
    void theEndpointAnswersLdap() throws Exception {
        try (var connection = EXTENSION.connect()) {
            assertTrue(connection.isConnected(), "connect() is not bound: " + EXTENSION.getBindDn());
            final var baseEntry = connection.getEntry(EXTENSION.getBaseDn(), "dc");
            assertNotNull(baseEntry, () -> "the base DN " + EXTENSION.getBaseDn() + " is not in the directory");
            assertEquals("bootable", baseEntry.getAttributeValue("dc"), "the base DN entry of the directory");
        }
    }

    @Test
    @Order(3)
    @DisplayName("a second start() keeps the single server and its content")
    void repeatedStartKeepsTheSingleServer() throws Exception {
        final var port = EXTENSION.getListenPort();
        final var entries = EXTENSION.directoryServer().countEntries();
        EXTENSION.start(configuration());
        assertEquals(2, EXTENSION.getStartCount(), "start() did not count the repeated call");
        assertEquals(port, EXTENSION.getListenPort(), "the repeated start() moved the listener off port " + port);
        assertEquals(entries, EXTENSION.directoryServer().countEntries(),
                "the repeated start() reset the content of the directory");
    }

    @Test
    @Order(4)
    @DisplayName("stop() closes the listen port and releases the server")
    void stopClosesTheListenPort() {
        final var host = EXTENSION.getListenAddress().getHostAddress();
        final var port = EXTENSION.getListenPort();
        EXTENSION.stop();
        assertFalse(EXTENSION.isStarted(), "stop() did not leave the extension in the stopped state");
        assertThrows(LDAPException.class, () -> new LDAPConnection(host, port),
                () -> "a server is still answering on " + host + ':' + port);
        assertThrows(IllegalStateException.class, EXTENSION::connect,
                "the extension does not hand out a connection after stop()");
    }

    @Test
    @Order(5)
    @DisplayName("start() and stop() leave their markers in the marker file of the configuration")
    void markersAreAppendedToTheMarkerFile() throws Exception {
        assertTrue(Files.isRegularFile(MARKER_FILE), "no marker file at " + MARKER_FILE);
        final var markers = Files.readString(MARKER_FILE);
        final var name = LdapTestBootableExtension.class.getName();
        assertTrue(markers.contains(LdapTestBootableExtension.START_MARKER + ' ' + name),
                () -> "no start marker in " + MARKER_FILE + ": " + markers);
        assertTrue(markers.contains("baseDn=" + LdapTestBootableExtension.DEFAULT_BASE_DN),
                () -> "the start marker does not report the configuration: " + markers);
        assertTrue(markers.contains("baseEntryAdded=1 entries=1"),
                () -> "the start marker does not report the created entry of the base DN: " + markers);
        assertTrue(markers.contains(LdapTestBootableExtension.STOP_MARKER + ' ' + name),
                () -> "no stop marker in " + MARKER_FILE + ": " + markers);
    }

    @AfterAll
    static void ensureServerIsShutDown() {
        // Idempotent: a second stop() only reports that no server was listening.
        EXTENSION.stop();
    }

    /**
     * The configuration a test would pass as {@code @BootableExtension(jvmArgs = ...)}: a free port, the marker file.
     */
    private static Properties configuration() {
        final var properties = new Properties();
        properties.setProperty(LdapTestBootableExtension.PORT_PROPERTY,
                String.valueOf(LdapTestBootableExtension.DEFAULT_PORT));
        properties.setProperty(LdapTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        return properties;
    }
}
