package io.github.ralfbattenfeld.test.bootable.library.apacheds;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import javax.naming.NamingEnumeration;
import javax.naming.directory.SearchControls;
import javax.naming.directory.SearchResult;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link ApacheDsTestBootableExtension}: they start and stop a real ApacheDS directory server on an
 * OS-picked port and drive it with JNDI, so a broken bootstrap, a broken LDIF load or a port that does not answer are
 * caught without a container. The end-to-end wiring in a deployment (a bootable JAR, the CDI extension that starts this
 * extension) is the integration test {@link ApacheDsTestBootableExtensionIT}.
 */
class ApacheDsTestBootableExtensionTest {

    /** Counts the entries a test starts the directory with; the base DN entry is added by the extension. */
    private static final int FIXTURE_ENTRIES = 2;

    /**
     * A plain start: the server binds with the configured credentials, the search of the base DN finds the entries of
     * the fixture and the marker file carries the effective configuration - the URL the test is talking to, the base DN
     * and the bind DN.
     */
    @Test
    void bindsSearchesAndReports() throws Exception {
        final var extension = new ApacheDsTestBootableExtension();
        try {
            extension.start(configuration());

            assertTrue(extension.isStarted());
            assertEquals(0, ApacheDsTestBootableExtension.DEFAULT_PORT); // the default lets the OS pick the port
            assertTrue(extension.getListenPort() > 0, "the server must pick a free port");
            assertTrue(extension.url().startsWith("ldap://127.0.0.1:"), extension.url());
            assertTrue(extension.url().endsWith(":" + extension.getListenPort()), extension.url());

            // the fixture entries are searchable over a real LDAP connection
            final var context = extension.connect();
            try {
                final var controls = new SearchControls();
                controls.setSearchScope(SearchControls.SUBTREE_SCOPE);
                final var results = context.search(extension.getBaseDn(), "(cn=*)", controls);
                final var found = drain(results);
                assertEquals(FIXTURE_ENTRIES, found.size(), "the fixture entries must be searchable");
                assertTrue(found.contains("cn=alice"), found.toString());
                assertTrue(found.contains("cn=bob"), found.toString());
            } finally {
                context.close();
            }
        } finally {
            extension.stop();
        }

        assertFalse(extension.isStarted());
        final var markers = readMarkers();
        assertTrue(markers.contains(ApacheDsTestBootableExtension.START_MARKER), markers.toString());
        assertTrue(markers.contains(ApacheDsTestBootableExtension.STOP_MARKER), markers.toString());
        assertTrue(markers.contains("url=" + extension.url()), markers.toString());
        assertTrue(markers.contains("baseDn=" + ApacheDsTestBootableExtension.DEFAULT_BASE_DN), markers.toString());
        assertTrue(markers.contains("bindDn=" + ApacheDsTestBootableExtension.DEFAULT_BIND_DN), markers.toString());
    }

    /**
     * Starting a second time on a running server must not fail and must not reset the content of the directory: the
     * reported start count of the second call is the second, and the directory still answers its fixture entries.
     */
    @Test
    void doubleStartKeepsOneServerAndItsContent() throws Exception {
        final var extension = new ApacheDsTestBootableExtension();
        try {
            extension.start(configuration());
            final var port = extension.getListenPort();
            extension.start(configuration());

            assertEquals(2, extension.getStartCount());
            assertEquals(port, extension.getListenPort(), "a second start must not move the server");
            final var context = extension.connect();
            try {
                final var controls = new SearchControls();
                controls.setSearchScope(SearchControls.SUBTREE_SCOPE);
                assertEquals(FIXTURE_ENTRIES, drain(context.search(extension.getBaseDn(), "(cn=*)", controls)).size());
            } finally {
                context.close();
            }
        } finally {
            extension.stop();
        }
    }

    /**
     * Stopping a server that was never started (or stopped twice) is a no-op that only reports, and using the server
     * afterwards fails fast instead of hanging.
     */
    @Test
    void stopWithoutServerReportsAndRefusesUse() throws Exception {
        final var extension = new ApacheDsTestBootableExtension();
        extension.stop();
        assertFalse(extension.isStarted());
        assertEquals("ldap://not-started", extension.url());
        final var markers = readMarkers();
        assertTrue(markers.contains("no ApacheDS server was listening"), markers.toString());

        assertThrows(IllegalStateException.class, extension::connect);
        assertThrows(IllegalStateException.class, extension::directoryService);

        extension.stop(); // the second stop is a no-op, too
        assertTrue(readMarkers().contains(ApacheDsTestBootableExtension.STOP_MARKER));
    }

    /** A fixed port that another server already listens on must fail the start instead of hanging the caller. */
    @Test
    void occupiedFixedPortFailsTheStart() throws Exception {
        final var extension = new ApacheDsTestBootableExtension();
        try {
            extension.start(configuration());
            final var taken = extension.getListenPort();

            // a second extension on the same fixed port must fail, the first server keeps serving
            final var second = new ApacheDsTestBootableExtension();
            final var conflicting = configuration();
            conflicting.setProperty(ApacheDsTestBootableExtension.PORT_PROPERTY, Integer.toString(taken));
            assertThrows(IllegalStateException.class, () -> second.start(conflicting));

            // and the first server is still listening
            final var context = extension.connect();
            try {
                final var controls = new SearchControls();
                controls.setSearchScope(SearchControls.SUBTREE_SCOPE);
                assertEquals(FIXTURE_ENTRIES, drain(context.search(extension.getBaseDn(), "(cn=*)", controls)).size());
            } finally {
                context.close();
            }
        } finally {
            extension.stop();
        }
    }

    /**
     * The marker file of the unit test, recreated by the first start of every test (the extension truncates it on its
     * first write).
     */
    @TempDir
    Path _directory;

    /** The configuration of the unit test: a fixture LDIF, an OS-picked port and a per-test marker file. */
    private Properties configuration() {
        final var configuration = new Properties();
        configuration.setProperty(ApacheDsTestBootableExtension.LDIF_PROPERTY, fixture().toString());
        configuration.setProperty(ApacheDsTestBootableExtension.MARKER_FILE_PROPERTY,
                _directory.resolve("markers.log").toString());
        return configuration;
    }

    /** The fixture LDIF of the unit test: the entries the search of the base DN must find. */
    private Path fixture() {
        final Path fixture = _directory.resolve("fixture.ldif");
        try {
            Files.writeString(fixture, """
                    dn: cn=alice,%s
                    cn: alice
                    sn: Anderson
                    objectClass: top
                    objectClass: person
                    objectClass: organizationalPerson
                    uid: alice

                    dn: cn=bob,%s
                    cn: bob
                    sn: Brown
                    objectClass: top
                    objectClass: person
                    objectClass: organizationalPerson
                    uid: bob
                    """.formatted(ApacheDsTestBootableExtension.DEFAULT_BASE_DN,
                    ApacheDsTestBootableExtension.DEFAULT_BASE_DN));
        } catch (Exception ex) {
            throw new IllegalStateException("cannot write the fixture LDIF " + fixture, ex);
        }
        return fixture;
    }

    /** The markers written so far, empty when no start wrote any. */
    private String readMarkers() {
        final var markers = _directory.resolve("markers.log");
        try {
            return Files.exists(markers) ? Files.readString(markers) : "";
        } catch (Exception ex) {
            throw new IllegalStateException("cannot read " + markers, ex);
        }
    }

    /** Drains a search result into a list of names. */
    private static java.util.List<String> drain(final NamingEnumeration<SearchResult> results) throws Exception {
        final var names = new java.util.ArrayList<String>();
        while (results.hasMore()) {
            names.add(results.next().getNameInNamespace());
        }
        return names;
    }
}
