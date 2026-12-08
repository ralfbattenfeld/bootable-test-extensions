package io.github.ralfbattenfeld.test.bootable.library.ldap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import org.apache.openejb.junit5.ExtensionMode;
import org.apache.openejb.junit5.RunWithApplicationComposer;
import org.apache.openejb.testing.CdiExtensions;
import org.apache.openejb.testing.Classes;
import org.apache.openejb.testing.Configuration;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchResultEntry;
import com.unboundid.ldap.sdk.SearchScope;

import io.github.ralfbattenfeld.test.bootable.extension.cdi.TestBootableCdiExtension;
import jakarta.inject.Inject;

/**
 * The LDAP library of this module, running as a bean of a real Jakarta EE deployment: the TomEE
 * {@link RunWithApplicationComposer ApplicationComposer} of JUnit 5 boots a container in the test JVM and composes an
 * application out of {@link LdapTestBootableExtension}, with {@link TestBootableCdiExtension} of the CDI module
 * registered as a portable CDI extension of that application.
 * <p>
 * Nothing in this test calls {@link LdapTestBootableExtension#start(Properties)}: the CDI extension observes
 * {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the deployment and starts
 * them, so by the first test line of this class the deployment has already started the in-memory LDAP server - with the
 * configuration this test passed as {@link #configuration()}. The test then injects the bean of the deployment and does
 * real LDAP lookups over the port the extension listens on: the base DN entry, the entries of
 * {@code src/test/resources/ldap/it-directory.ldif}, a subtree search, a lookup of a missing entry, and binds of the
 * directory users of that file.
 * <p>
 * This is the same pair - the CDI extension and this library - that a bootable JAR runs, only without WildFly: the
 * composer boots the container in-process, which makes the port, the entries and the injected bean observable from the
 * test. Run it with {@code mvn verify} (it is an IT, the container boot costs a second).
 * <p>
 * {@code @TestInstance(PER_CLASS)} belongs to {@link ExtensionMode#PER_ALL} here: the composer boots one container for
 * the class and injects the deployment bean into the test instance, so it needs one test instance for the whole class.
 * With the default per-method lifecycle it refuses to start ("No test instances available for the given extension
 * context"), and per-each mode would restart the container - and the LDAP server - for every test method.
 */
@RunWithApplicationComposer(mode = ExtensionMode.PER_ALL)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Classes(cdi = true, value = LdapTestBootableExtension.class)
@CdiExtensions(TestBootableCdiExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
// public, not package-private: the composer invokes the @Configuration method of the test class reflectively, from its
// own package, and reflection refuses to invoke a member of a class that is not accessible to it
public class CdiExtensionLdapLookupIT {

    /** The LDIF of the directory content, loaded through {@link LdapTestBootableExtension#LDIF_PROPERTY}. */
    private static final String LDIF_RESOURCE = "/ldap/it-directory.ldif";

    /** The marker file of this run; see {@link LdapTestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "cdi-ldap-markers.txt");

    /** The probe value the extension reports back in the marker file: proof of the properties that reached it. */
    private static final String PROBE = "cdi-ldap-it";

    static {
        // The container boots in the beforeAll() of the composer extension, which runs BEFORE any @BeforeAll method of
        // this class, and the CDI extension reads the configuration of the extensions from the JVM system properties at
        // that point. So the configuration belongs into the initialisation of the test class, which the JVM guarantees
        // to have finished before the first callback of the extension, and the marker file of this run is deleted here
        // for the same reason. configuration() passes the very same properties again as the composer configuration.
        System.setProperty("test.bootable." + LdapTestBootableExtension.PORT_PROPERTY, "0");
        System.setProperty("test.bootable." + LdapTestBootableExtension.LDIF_PROPERTY, ldifFile());
        System.setProperty(LdapTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        deleteMarkerFile();
    }

    /**
     * The bean of the composed deployment, injected by the container: the same object the CDI extension started,
     * obtained the way a test in a deployment obtains it - which is what makes the LDAP assertions below assertions
     * about the server of a deployment, not about a server this test constructed.
     */
    @Inject
    LdapTestBootableExtension ldap;

    /**
     * The configuration of the composed application. The composer publishes these properties as the JVM system
     * properties of the running container, which is exactly where {@link TestBootableCdiExtension} reads its extension
     * configuration from: the {@code test.bootable.} prefix is stripped there, so {@code test.bootable.ldap.port}
     * arrives at the extension as {@code ldap.port}.
     */
    @Configuration
    public Properties configuration() {
        final var properties = new Properties();
        properties.setProperty("test.bootable." + LdapTestBootableExtension.PORT_PROPERTY, "0");
        properties.setProperty("test.bootable." + LdapTestBootableExtension.LDIF_PROPERTY, ldifFile());
        properties.setProperty(LdapTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        properties.setProperty("test.bootable.it.marker", PROBE);
        return properties;
    }

    @Test
    @Order(1)
    void cdiExtensionOfTheDeploymentStartedTheLdapExtension() {
        assertNotNull(ldap, "the deployment has no LdapTestBootableExtension bean to inject");
        assertTrue(ldap.isStarted(), "the CDI extension did not start the LDAP extension of the deployment");
        assertEquals(1, ldap.getStartCount(), "the deployment started the LDAP extension more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(LdapTestBootableExtension.class, ldap.getClass(),
                "the injected LDAP extension is not a container-managed bean: " + ldap.getClass().getName());
        assertTrue(ldap.getListenPort() > 0, "the LDAP server of the deployment listens on no port: " + ldap.url());
        assertTrue(ldap.url().startsWith("ldap://" + LdapTestBootableExtension.LISTEN_ADDRESS + ":"),
                "unexpected LDAP url of the deployment: " + ldap.url());
    }

    @Test
    @Order(2)
    void baseDnOfTheDeploymentIsLookableUp() throws LDAPException {
        try (var connection = ldap.connect()) {
            final var base = connection.getEntry(ldap.getBaseDn(), "dc", "objectClass");
            assertNotNull(base, "the base DN of the deployment has no entry: " + ldap.getBaseDn());
            assertEquals("bootable", base.getAttributeValues("dc")[0], "unexpected base DN entry " + base);
            assertTrue(base.getObjectClassValues().length > 0, "the base DN entry has no object class: " + base);
        }
    }

    @Test
    @Order(3)
    void ldifEntriesOfTheDeploymentAreSearchable() throws LDAPException {
        assertEquals(6, ldap.directoryServer().countEntries(),
                "the directory of the deployment does not hold the base entry plus the five entries of "
                        + LDIF_RESOURCE);
        try (var connection = ldap.connect()) {
            final var peopleDn = "ou=people," + ldap.getBaseDn();
            final var people = connection.search(peopleDn, SearchScope.ONE, "(objectClass=inetOrgPerson)", "uid");
            final var uids = people.getSearchEntries().stream().map(entry -> entry.getAttributeValue("uid")).sorted()
                    .toList();
            assertEquals(List.of("alice", "bob"), uids, "unexpected people under " + peopleDn);

            // a subtree search from the base DN finds the same users without knowing their DNs
            final var bob = connection.search(ldap.getBaseDn(), SearchScope.SUB, "(uid=bob)", "cn");
            assertEquals(1, bob.getEntryCount(), "a subtree search of (uid=bob) does not find exactly one entry");
            assertEquals("Bob Brown", bob.getSearchEntries().get(0).getAttributeValue("cn"));
        }
    }

    @Test
    @Order(4)
    void userEntryIsLookedUpAndMissingEntryIsNotAnError() throws LDAPException {
        final var aliceDn = "uid=alice,ou=people," + ldap.getBaseDn();
        try (var connection = ldap.connect()) {
            final SearchResultEntry alice = connection.searchForEntry(aliceDn, SearchScope.BASE, "(objectClass=*)",
                    "cn", "mail", "member");
            assertNotNull(alice, "no entry at " + aliceDn);
            assertEquals("Alice Anderson", alice.getAttributeValue("cn"));
            assertEquals("alice@bootable.ldap.test", alice.getAttributeValue("mail"));

            // the group entry of the LDIF: a lookup of an entry that points back at the users
            final var groupDn = "cn=teamleads,ou=groups," + ldap.getBaseDn();
            final var group = connection.getEntry(groupDn, "member");
            assertNotNull(group, "no entry at " + groupDn);
            assertEquals(2, group.getAttributeValues("member").length, "unexpected members of " + groupDn);

            assertNull(connection.searchForEntry("uid=nobody,ou=people," + ldap.getBaseDn(), SearchScope.BASE,
                    "(objectClass=*)"), "a lookup of a missing entry is not null");
        }
    }

    @Test
    @Order(5)
    void directoryUsersOfTheLdifCanBind() throws LDAPException {
        final var aliceDn = "uid=alice,ou=people," + ldap.getBaseDn();
        final var host = ldap.getListenAddress().getHostAddress();
        final var port = ldap.getListenPort();
        try (var alice = new LDAPConnection(host, port, aliceDn, "alice-secret")) {
            assertTrue(alice.isConnected(), "the bind of " + aliceDn + " did not produce a connection");
            // the bound connection sees the directory as the user itself: the lookup needs no admin credentials
            assertNotNull(alice.getEntry(aliceDn, "cn"), "the bound user cannot look its own entry up");
            assertNotNull(alice.getEntry("ou=people," + ldap.getBaseDn(), "ou"),
                    "the bound user cannot look the people container up");
        }
        final var wrongPassword = assertThrows(LDAPException.class,
                () -> new LDAPConnection(host, port, aliceDn, "not-alice-secret"),
                "the directory accepted a wrong password for " + aliceDn);
        assertEquals(ResultCode.INVALID_CREDENTIALS, wrongPassword.getResultCode(),
                "the directory refused " + aliceDn + " for the wrong reason: " + wrongPassword);
    }

    @Test
    @Order(6)
    void deploymentConfigurationReachedTheExtension() throws IOException {
        final var markers = Files.readString(MARKER_FILE);
        final var started = LdapTestBootableExtension.START_MARKER + " " + LdapTestBootableExtension.class.getName();
        assertTrue(markers.contains(started), "the marker file has no start marker of the extension: " + markers);
        // the marker line of start() carries the configuration the extension was started with
        assertTrue(markers.contains("baseDn=" + ldap.getBaseDn()), "the start marker has no base DN: " + markers);
        assertTrue(markers.contains("baseEntryAdded=1 entries=6"),
                "the start marker does not report the base entry plus the LDIF content: " + markers);
        assertTrue(markers.contains("url=" + ldap.url()),
                "the start marker has no url of the running server: " + markers);
    }

    /** The absolute path of {@link #LDIF_RESOURCE}: the extension loads a file, and test resources are files here. */
    private static String ldifFile() {
        final var url = CdiExtensionLdapLookupIT.class.getResource(LDIF_RESOURCE);
        if (url == null) {
            throw new IllegalStateException("no " + LDIF_RESOURCE + " on the test classpath");
        }
        try {
            final URI uri = url.toURI();
            return Path.of(uri).toString();
        } catch (URISyntaxException ex) {
            throw new IllegalStateException("cannot read " + LDIF_RESOURCE + " from " + url, ex);
        }
    }

    private static void deleteMarkerFile() {
        try {
            Files.deleteIfExists(MARKER_FILE);
        } catch (IOException ex) {
            throw new IllegalStateException("cannot delete the marker file " + MARKER_FILE, ex);
        }
    }
}
