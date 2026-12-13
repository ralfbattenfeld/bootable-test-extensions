package io.github.ralfbattenfeld.test.bootable.library.h2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;

import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;

import org.jboss.weld.junit.jupiter.WeldInitiator;
import org.jboss.weld.junit.jupiter.WeldJunit5Extension;
import org.jboss.weld.junit.jupiter.WeldSetup;

import io.github.ralfbattenfeld.test.bootable.extension.cdi.TestBootableCdiExtension;
import jakarta.inject.Inject;

/**
 * The Weld twin of {@link CdiExtensionH2SqlIT}: the same H2 library and the same {@link TestBootableCdiExtension}
 * portable extension, but in a Weld SE container instead of a TomEE OpenEJB one. {@link WeldJunit5Extension} boots the
 * Weld container in the test JVM - once for the whole class, {@link TestInstance.Lifecycle#PER_CLASS} - from
 * {@link #weld}, which registers {@link TestBootableCdiExtension} as the container's portable extension (the Weld
 * counterpart of the composer's {@code @CdiExtensions}) and {@link H2TestBootableExtension} as the bean of the
 * container. The explicit registration is not optional: the {@link WeldInitiator} of {@link WeldJunit5Extension}
 * disables automatic discovery, and with it the service-loader pickup of portable extensions.
 * <p>
 * Nothing in this test calls {@link H2TestBootableExtension#start(Properties)} either: the CDI extension observes
 * {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the container and starts
 * them, so by the first test line of this class the container has already started the H2 server - the TCP listener, the
 * database, the fixture of {@link H2TestBootableExtension#INIT_SQL_PROPERTY} - with the configuration this test passed
 * as JVM system properties in its static initializer, which is exactly where
 * {@link TestBootableCdiExtension#configuration()} reads from. The test then injects the bean of the container and runs
 * real SQL over the JDBC url the extension reports, exactly like the OpenEJB twin does.
 * <p>
 * The point of the class is the container: the openejb-junit IT proves the extension works in TomEE OpenEJB, this one
 * proves the very same pair works in Weld (weld-junit-jupiter 6, Weld SE), so the modules are not welded to a single
 * CDI implementation. Run it with {@code mvn verify} (it is an IT).
 */
@ExtendWith(WeldJunit5Extension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class WeldCdiExtensionH2SqlIT {

    /** The Weld container of the class: the CDI portable extension and the H2 extension as its bean. */
    @WeldSetup
    WeldInitiator weld = WeldInitiator.from(TestBootableCdiExtension.class, H2TestBootableExtension.class).build();

    /** The directory of the database files of this run, inside the target directory of the module. */
    private static final Path BASE_DIR = Path.of("target", "h2-weld-cdi-it");

    /** The marker file of this run; see {@link H2TestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "weld-cdi-h2-markers.txt");

    /** The fixture of the container: two statements, one table, two rows. */
    private static final String INIT_SQL = "create table bookings(ref varchar(20), seats int); insert into bookings values ('A-1', 2), ('B-7', 5)";

    /** The probe value this test puts into the configuration of the container. */
    private static final String PROBE = "weld-cdi-h2-it";

    static {
        // The Weld container boots in the beforeAll() of WeldJunit5Extension, which runs AFTER the initialization of
        // this class, and TestBootableCdiExtension reads the configuration of the extensions from the JVM system
        // properties at that point. So the configuration belongs into the static initializer of the test class, and
        // the database directory and the marker file of this run are deleted here for the same reason: the container
        // creates them as part of its boot.
        System.setProperty("test.bootable." + H2TestBootableExtension.PORT_PROPERTY, "0");
        System.setProperty("test.bootable." + H2TestBootableExtension.BASE_DIR_PROPERTY, BASE_DIR.toString());
        System.setProperty("test.bootable." + H2TestBootableExtension.DATABASE_PROPERTY, "deployment");
        System.setProperty("test.bootable." + H2TestBootableExtension.INIT_SQL_PROPERTY, INIT_SQL);
        System.setProperty(H2TestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        System.setProperty("test.bootable.it.marker", PROBE);
        delete(BASE_DIR);
        delete(MARKER_FILE);
    }

    /**
     * The bean of the Weld container, injected by the extension: the same object the CDI extension started, obtained
     * the way a test in a deployment obtains it - which is what makes the SQL assertions below assertions about the
     * database of a container, not about a database this test constructed.
     */
    @Inject
    H2TestBootableExtension h2;

    @Test
    @Order(1)
    void cdiExtensionOfTheContainerStartedTheH2Extension() {
        assertNotNull(h2, "the container has no H2TestBootableExtension bean to inject");
        assertTrue(h2.isStarted(), "the CDI extension did not start the H2 extension of the container");
        assertEquals(1, h2.getStartCount(), "the container started the H2 extension more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(H2TestBootableExtension.class, h2.getClass(),
                "the injected H2 extension is not a container-managed bean: " + h2.getClass().getName());
        assertTrue(h2.getListenPort() > 0, "the H2 server of the container listens on no port: " + h2.tcpUrl());
        assertTrue(h2.server().isRunning(false),
                () -> "the TCP server of the container says it is not running: " + h2.tcpUrl());
        assertEquals("deployment", h2.getDatabase(), "the database of the container configuration");
        assertEquals(h2.jdbcUrl(), "jdbc:h2:" + h2.tcpUrl() + "/deployment", "the JDBC url of the container");
    }

    @Test
    @Order(2)
    void fixtureOfTheContainerIsQueryableOverJdbc() throws Exception {
        try (var connection = h2.connect();
                var statement = connection.createStatement();
                var result = statement.executeQuery("select ref, seats from bookings order by ref")) {
            final var rows = new StringBuilder();
            while (result.next()) {
                rows.append(result.getString("ref")).append('=').append(result.getInt("seats")).append(' ');
            }
            assertEquals("A-1=2 B-7=5 ", rows.toString(),
                    "the fixture of the container, over the JDBC url of the extension");
        }
        try (var connection = h2.connect();
                var statement = connection.createStatement();
                var result = statement.executeQuery("select sum(seats) from bookings")) {
            result.next();
            assertEquals(7, result.getInt(1), "the aggregate of the fixture over the JDBC url of the extension");
        }
    }

    @Test
    @Order(3)
    void containerCanWriteItsOwnData() throws Exception {
        try (var connection = h2.connect();
                var statement = connection.createStatement()) {
            statement.execute("create table orders(id int primary key, note varchar(40))");
            statement.execute("insert into orders values (1, 'written by the container'), (2, 'and committed')");
            try (var result = statement.executeQuery("select note from orders where id = 2")) {
                result.next();
                assertEquals("and committed", result.getString(1), "a write of the container is not readable");
            }
        }
        try (var connection = h2.connect();
                var statement = connection.createStatement();
                var result = statement.executeQuery(
                        "select table_name from information_schema.tables where table_schema = 'PUBLIC' order by table_name")) {
            final var tables = new StringBuilder();
            while (result.next()) {
                tables.append(result.getString(1)).append(' ');
            }
            assertEquals("BOOKINGS ORDERS ", tables.toString(), "the tables of the database of the container");
        }
    }

    @Test
    @Order(4)
    void aSecondClientSeesTheDatabaseOfTheContainer() throws Exception {
        // A client that knows nothing about the bean: the url, the user and the password of the container are all it
        // needs, which is how the code under test reaches the database of the test.
        try (var connection = DriverManager.getConnection(h2.jdbcUrl(), h2.getUser(), h2.getPassword());
                var statement = connection.createStatement();
                var result = statement.executeQuery("select count(*) from orders")) {
            result.next();
            assertEquals(2, result.getInt(1), "a second JDBC client does not see the data of the container");
        }
        assertTrue(h2.embeddedUrl().startsWith("jdbc:h2:" + BASE_DIR.toAbsolutePath().resolve("deployment")),
                () -> "the database file of the container is not inside its configured directory: " + h2.embeddedUrl());
    }

    @Test
    @Order(5)
    void containerConfigurationReachedTheExtension() throws IOException {
        final var markers = Files.readString(MARKER_FILE);
        final var started = H2TestBootableExtension.START_MARKER + " " + H2TestBootableExtension.class.getName();
        assertTrue(markers.contains(started), "the marker file has no start marker of the extension: " + markers);
        // the marker line of start() carries the configuration the extension was started with
        assertTrue(markers.contains("database=deployment"), "the start marker has no database name: " + markers);
        assertTrue(markers.contains("jdbcUrl=" + h2.jdbcUrl()),
                "the start marker has no JDBC url of the running server: " + markers);
        assertTrue(markers.contains("initStatements=2 tables=1"),
                "the start marker does not report the applied fixture: " + markers);
    }

    private static void delete(final Path path) {
        try {
            if (!Files.isDirectory(path)) {
                Files.deleteIfExists(path);
                return;
            }
            try (var paths = Files.walk(path)) {
                for (final var each : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(each);
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("cannot delete " + path, ex);
        }
    }
}
