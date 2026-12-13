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

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;

import org.jboss.weld.junit.jupiter.WeldInitiator;
import org.jboss.weld.junit.jupiter.WeldJunit5Extension;
import org.jboss.weld.junit.jupiter.WeldSetup;

import com.unboundid.ldap.sdk.LDAPConnection;
import com.unboundid.ldap.sdk.LDAPException;
import com.unboundid.ldap.sdk.ResultCode;
import com.unboundid.ldap.sdk.SearchResultEntry;
import com.unboundid.ldap.sdk.SearchScope;

import io.github.ralfbattenfeld.test.bootable.extension.cdi.TestBootableCdiExtension;
import jakarta.inject.Inject;

/**
 * The Weld twin of {@link CdiExtensionLdapLookupIT}: the same LDAP library and the same
 * {@link TestBootableCdiExtension} portable extension, but in a Weld SE container instead of a TomEE OpenEJB one.
 * {@link WeldJunit5Extension} boots the Weld container in the test JVM - once for the whole class,
 * {@link TestInstance.Lifecycle#PER_CLASS} - from {@link #weld}, which registers {@link TestBootableCdiExtension} as
 * the container's portable extension (the Weld counterpart of the composer's {@code @CdiExtensions}) and
 * {@link LdapTestBootableExtension} as the bean of the container. The explicit registration is not optional: the
 * {@link WeldInitiator} of {@link WeldJunit5Extension} disables automatic discovery, and with it the service-loader
 * pickup of portable extensions.
 * <p>
 * Nothing in this test calls {@link LdapTestBootableExtension#start(Properties)} either: the CDI extension observes
 * {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the container and starts
 * them, so by the first test line of this class the in-memory LDAP server is already running - with the configuration
 * this test passed as JVM system properties in its static initializer, which is exactly where
 * {@link TestBootableCdiExtension#configuration()} reads from. The test then injects the bean of the container and does
 * real LDAP lookups over the port the extension listens on, exactly like the OpenEJB twin does.
 * <p>
 * The point of the class is the container: the openejb-junit IT proves the extension works in TomEE OpenEJB, this one
 * proves the very same pair works in Weld (weld-junit-jupiter 6, Weld SE, CDI 4.1/5 API), so the modules are not welded
 * to a single CDI implementation. Run it with {@code mvn verify} (it is an IT).
 */
@ExtendWith(WeldJunit5Extension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WeldCdiExtensionLdapIT {

    /** The Weld container of the class: the CDI portable extension and the LDAP extension as its bean. */
    @WeldSetup
    WeldInitiator weld = WeldInitiator.from(TestBootableCdiExtension.class, LdapTestBootableExtension.class).build();

    /** The LDIF of the directory content, loaded through {@link LdapTestBootableExtension#LDIF_PROPERTY}. */
    private static final String LDIF_RESOURCE = "/ldap/it-directory.ldif";

    /** The marker file of this run; see {@link LdapTestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "weld-cdi-ldap-markers.txt");

    /** The probe value the extension reports back in the marker file: proof of the properties that reached it. */
    private static final String PROBE = "weld-cdi-ldap-it";

    static {
        // The Weld container boots in the beforeAll() of WeldJunit5Extension, which runs AFTER the initialization of
        // this class, and TestBootableCdiExtension reads the configuration of the extensions from the JVM system
        // properties at that point. So the configuration belongs into the static initializer of the test class, and
        // the marker file of this run is deleted here for the same reason.
        System.setProperty("test.bootable." + LdapTestBootableExtension.PORT_PROPERTY, "0");
        System.setProperty("test.bootable." + LdapTestBootableExtension.LDIF_PROPERTY, ldifFile());
        System.setProperty(LdapTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        System.setProperty("test.bootable.it.marker", PROBE);
        deleteMarkerFile();
    }

    /**
     * The bean of the Weld container, injected by the extension: the same object the CDI extension started, obtained
     * the way a test in a deployment obtains it - which is what makes the LDAP assertions below assertions about the
     * server of a container, not about a server this test constructed.
     */
    @Inject
    LdapTestBootableExtension ldap;

    @Test
    @Order(1)
    void cdiExtensionOfTheContainerStartedTheLdapExtension() {
        assertNotNull(ldap, "the container has no LdapTestBootableExtension bean to inject");
        assertTrue(ldap.isStarted(), "the CDI extension did not start the LDAP extension of the container");
        assertEquals(1, ldap.getStartCount(), "the container started the LDAP extension more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(LdapTestBootableExtension.class, ldap.getClass(),
                "the injected LDAP extension is not a container-managed bean: " + ldap.getClass().getName());
        assertTrue(ldap.getListenPort() > 0, "the LDAP server of the container listens on no port: " + ldap.url());
        assertTrue(ldap.url().startsWith("ldap://" + LdapTestBootableExtension.LISTEN_ADDRESS + ":"),
                "unexpected LDAP url of the container: " + ldap.url());
    }

    @Test
    @Order(2)
    void baseDnOfTheContainerIsLookableUp() throws LDAPException {
        try (var connection = ldap.connect()) {
            final var base = connection.getEntry(ldap.getBaseDn(), "dc", "objectClass");
            assertNotNull(base, "the base DN of the container has no entry: " + ldap.getBaseDn());
            assertEquals("bootable", base.getAttributeValues("dc")[0], "unexpected base DN entry " + base);
            assertTrue(base.getObjectClassValues().length > 0, "the base DN entry has no object class: " + base);
        }
    }

    @Test
    @Order(3)
    void ldifEntriesOfTheContainerAreSearchable() throws LDAPException {
        assertEquals(6, ldap.directoryServer().countEntries(),
                "the directory of the container does not hold the base entry plus the five entries of "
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
    void containerConfigurationReachedTheExtension() throws IOException {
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
        final var url = WeldCdiExtensionLdapIT.class.getResource(LDIF_RESOURCE);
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
