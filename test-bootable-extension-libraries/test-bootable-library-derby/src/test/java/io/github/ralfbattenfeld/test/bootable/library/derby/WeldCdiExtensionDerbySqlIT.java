package io.github.ralfbattenfeld.test.bootable.library.derby;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Comparator;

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
 * The Weld twin of {@link CdiExtensionDerbySqlIT}: the same Derby library and the same {@link TestBootableCdiExtension}
 * portable extension, but in a Weld SE container instead of a TomEE OpenEJB one. {@link WeldJunit5Extension} boots the
 * Weld container in the test JVM - once for the whole class, {@link TestInstance.Lifecycle#PER_CLASS} - from
 * {@link #weld}, which registers {@link TestBootableCdiExtension} as the container's portable extension (the Weld
 * counterpart of the composer's {@code @CdiExtensions}) and {@link DerbyTestBootableExtension} as the bean of the
 * container. The explicit registration is not optional: the {@link WeldInitiator} of {@link WeldJunit5Extension}
 * disables automatic discovery, and with it the service-loader pickup of portable extensions.
 * <p>
 * Nothing in this test calls {@link DerbyTestBootableExtension#start(Properties)} either: the CDI extension observes
 * {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the container and starts
 * them, so by the first test line of this class the container has already started the Derby server - the DRDA listener,
 * the database, the fixture of {@link DerbyTestBootableExtension#INIT_SQL_PROPERTY} - with the configuration this test
 * passed as JVM system properties in its static initializer, which is exactly where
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
class WeldCdiExtensionDerbySqlIT {

    /** The Weld container of the class: the CDI portable extension and the Derby extension as its bean. */
    @WeldSetup
    WeldInitiator weld = WeldInitiator.from(TestBootableCdiExtension.class, DerbyTestBootableExtension.class).build();

    /** The directory of the database directories of this run, inside the target directory of the module. */
    private static final Path BASE_DIR = Path.of("target", "derby-weld-cdi-it");

    /** The marker file of this run; see {@link DerbyTestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "weld-cdi-derby-markers.txt");

    /**
     * The fixture of the container: three statements, one table, two rows - Derby takes one row per INSERT, so the rows
     * are three statements here.
     */
    private static final String INIT_SQL = "create table bookings(ref varchar(20), seats int);"
            + " insert into bookings values ('A-1', 2);" + " insert into bookings values ('B-7', 5)";

    /** The probe value this test puts into the configuration of the container. */
    private static final String PROBE = "weld-cdi-derby-it";

    static {
        // The Weld container boots in the beforeAll() of WeldJunit5Extension, which runs AFTER the initialization of
        // this class, and TestBootableCdiExtension reads the configuration of the extensions from the JVM system
        // properties at that point. So the configuration belongs into the static initializer of the test class, and
        // the database directory and the marker file of this run are deleted here for the same reason: the container
        // creates them as part of its boot.
        System.setProperty("test.bootable." + DerbyTestBootableExtension.PORT_PROPERTY, "0");
        System.setProperty("test.bootable." + DerbyTestBootableExtension.DATABASES_DIR_PROPERTY, BASE_DIR.toString());
        // A database name of its own: Derby's embedded engine caches booted instances of this JVM by database name,
        // and its shutdown is asynchronous - the deployment of the openejb-junit twin, whose container stopped a
        // moment ago, still has its "deployment" instance cached, and a connection of this run would land on that
        // instance with its tables instead of on the database of this run.
        System.setProperty("test.bootable." + DerbyTestBootableExtension.DATABASE_PROPERTY, "weld-deployment");
        System.setProperty("test.bootable." + DerbyTestBootableExtension.INIT_SQL_PROPERTY, INIT_SQL);
        System.setProperty(DerbyTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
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
    DerbyTestBootableExtension derby;

    @Test
    @Order(1)
    void cdiExtensionOfTheContainerStartedTheDerbyExtension() {
        assertNotNull(derby, "the container has no DerbyTestBootableExtension bean to inject");
        assertTrue(derby.isStarted(), "the CDI extension did not start the Derby extension of the container");
        assertEquals(1, derby.getStartCount(), "the container started the Derby extension more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(DerbyTestBootableExtension.class, derby.getClass(),
                "the injected Derby extension is not a container-managed bean: " + derby.getClass().getName());
        assertTrue(derby.getListenPort() > 0,
                "the Derby server of the container listens on no port: " + derby.serverUrl());
        assertEquals("weld-deployment", derby.getDatabase(), "the database of the container configuration");
        assertEquals(derby.jdbcUrl(), "jdbc:" + derby.serverUrl() + "/weld-deployment",
                "the JDBC url of the container");
    }

    @Test
    @Order(2)
    void fixtureOfTheContainerIsQueryableOverJdbc() throws Exception {
        try (var connection = derby.connect();
                var statement = connection.createStatement();
                var result = statement.executeQuery("select ref, seats from bookings order by ref")) {
            final var rows = new StringBuilder();
            while (result.next()) {
                rows.append(result.getString("ref")).append('=').append(result.getInt("seats")).append(' ');
            }
            assertEquals("A-1=2 B-7=5 ", rows.toString(),
                    "the fixture of the container, over the JDBC url of the extension");
        }
        try (var connection = derby.connect();
                var statement = connection.createStatement();
                var result = statement.executeQuery("select sum(seats) from bookings")) {
            result.next();
            assertEquals(7, result.getInt(1), "the aggregate of the fixture over the JDBC url of the extension");
        }
    }

    @Test
    @Order(3)
    void containerCanWriteItsOwnData() throws Exception {
        try (var connection = derby.connect();
                var statement = connection.createStatement()) {
            statement.execute("create table orders(id int primary key, note varchar(40))");
            statement.execute("insert into orders values (1, 'written by the container')");
            statement.execute("insert into orders values (2, 'and committed')");
            try (var result = statement.executeQuery("select note from orders where id = 2")) {
                result.next();
                assertEquals("and committed", result.getString(1), "a write of the container is not readable");
            }
        }
        try (var connection = derby.connect();
                var statement = connection.createStatement();
                var result = statement.executeQuery("select t.tablename from sys.systables t join sys.sysschemas s"
                        + " on t.schemaid = s.schemaid where s.schemaname = 'APP' order by t.tablename")) {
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
        try (var connection = DriverManager.getConnection(derby.jdbcUrl(), derby.getUser(), derby.getPassword());
                var statement = connection.createStatement();
                var result = statement.executeQuery("select count(*) from orders")) {
            result.next();
            assertEquals(2, result.getInt(1), "a second JDBC client does not see the data of the container");
        }
        assertTrue(Files.isDirectory(derby.getDatabaseDir()),
                () -> "the database directory of the container is not where the configuration put it: "
                        + derby.getDatabaseDir());
    }

    @Test
    @Order(5)
    void containerConfigurationReachedTheExtension() throws IOException {
        final var markers = Files.readString(MARKER_FILE);
        final var started = DerbyTestBootableExtension.START_MARKER + " " + DerbyTestBootableExtension.class.getName();
        assertTrue(markers.contains(started), "the marker file has no start marker of the extension: " + markers);
        // the marker line of start() carries the configuration the extension was started with
        assertTrue(markers.contains("database=weld-deployment"), "the start marker has no database name: " + markers);
        assertTrue(markers.contains("jdbcUrl=" + derby.jdbcUrl()),
                "the start marker has no JDBC url of the running server: " + markers);
        assertTrue(markers.contains("initStatements=3 tables=1"),
                "the start marker does not report the applied fixture: " + markers);
    }

    private static void delete(final Path path) {
        try {
            if (!Files.isDirectory(path)) {
                Files.deleteIfExists(path);
                return;
            }
            try (var paths = Files.walk(path)) {
                for (final var each : paths.sorted(Comparator.reverseOrder()).toList()) {
                    Files.deleteIfExists(each);
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("cannot delete " + path, ex);
        }
    }
}
