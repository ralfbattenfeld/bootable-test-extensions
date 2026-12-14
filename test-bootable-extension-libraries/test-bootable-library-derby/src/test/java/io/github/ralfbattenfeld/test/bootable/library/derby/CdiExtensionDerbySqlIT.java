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

import io.github.ralfbattenfeld.test.bootable.extension.cdi.TestBootableCdiExtension;
import jakarta.inject.Inject;

/**
 * The Derby library of this module, running as a bean of a real Jakarta EE deployment: the TomEE
 * {@link RunWithApplicationComposer ApplicationComposer} of JUnit 5 boots a container in the test JVM and composes an
 * application out of {@link DerbyTestBootableExtension}, with {@link TestBootableCdiExtension} of the CDI module
 * registered as a portable CDI extension of that application.
 * <p>
 * Nothing in this test calls {@link DerbyTestBootableExtension#start(Properties)}: the CDI extension observes
 * {@code AfterDeploymentValidation}, discovers the {@code ITestBootableExtension} beans of the deployment and starts
 * them, so by the first test line of this class the deployment has already started the Derby server - the DRDA
 * listener, the database, the fixture of {@link DerbyTestBootableExtension#INIT_SQL_PROPERTY} - with the configuration
 * this test passed as {@link #configuration()}. The test then injects the bean of the deployment and runs real SQL over
 * the JDBC url the extension reports: the rows of the fixture, a table the deployment creates itself, and the same
 * database seen from a second client.
 * <p>
 * This is the same pair - the CDI extension and this library - that a bootable JAR runs, only without WildFly: the
 * composer boots the container in-process, which makes the port, the rows and the injected bean observable from the
 * test. Run it with {@code mvn verify} (it is an IT, the container boot costs a second).
 * <p>
 * {@code @TestInstance(PER_CLASS)} belongs to {@link ExtensionMode#PER_ALL} here: the composer boots one container for
 * the class and injects the deployment bean into the test instance, so it needs one test instance for the whole class.
 * With the default per-method lifecycle it refuses to start ("No test instances available for the given extension
 * context"), and per-each mode would restart the container - and the database - for every test method.
 */
@RunWithApplicationComposer(mode = ExtensionMode.PER_ALL)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Classes(cdi = true, value = DerbyTestBootableExtension.class)
@CdiExtensions(TestBootableCdiExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
// public, not package-private: the composer invokes the @Configuration method of the test class reflectively, from its
// own package, and reflection refuses to invoke a member of a class that is not accessible to it
public class CdiExtensionDerbySqlIT {

    /** The directory of the database directories of this run, inside the target directory of the module. */
    private static final Path BASE_DIR = Path.of("target", "derby-cdi-it");

    /** The marker file of this run; see {@link DerbyTestBootableExtension#MARKER_FILE_PROPERTY}. */
    private static final Path MARKER_FILE = Path.of("target", "cdi-derby-markers.txt");

    /**
     * The fixture of the deployment: three statements, one table, two rows - Derby takes one row per INSERT, so the
     * rows are three statements here.
     */
    private static final String INIT_SQL = "create table bookings(ref varchar(20), seats int);"
            + " insert into bookings values ('A-1', 2);" + " insert into bookings values ('B-7', 5)";

    /** The probe value this test puts into the configuration of the deployment. */
    private static final String PROBE = "cdi-derby-it";

    static {
        // The container boots in the beforeAll() of the composer extension, which runs BEFORE any @BeforeAll method of
        // this class, and the CDI extension reads the configuration of the extensions from the JVM system properties
        // at that point. So the configuration belongs into the initialisation of the test class, which the JVM
        // guarantees to have finished before the first callback of the extension - and the database directory and the
        // marker file of this run are deleted here for the same reason: the deployment creates them as part of its
        // boot.
        System.setProperty("test.bootable." + DerbyTestBootableExtension.PORT_PROPERTY, "0");
        System.setProperty("test.bootable." + DerbyTestBootableExtension.DATABASES_DIR_PROPERTY, BASE_DIR.toString());
        System.setProperty("test.bootable." + DerbyTestBootableExtension.DATABASE_PROPERTY, "deployment");
        System.setProperty("test.bootable." + DerbyTestBootableExtension.INIT_SQL_PROPERTY, INIT_SQL);
        System.setProperty(DerbyTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        delete(BASE_DIR);
        delete(MARKER_FILE);
    }

    /**
     * The bean of the composed deployment, injected by the container: the same object the CDI extension started,
     * obtained the way a test in a deployment obtains it - which is what makes the SQL assertions below assertions
     * about the database of a deployment, not about a database this test constructed.
     */
    @Inject
    DerbyTestBootableExtension derby;

    /**
     * The configuration of the composed application. The composer publishes these properties as the JVM system
     * properties of the running container, which is exactly where {@link TestBootableCdiExtension} reads its extension
     * configuration from: the {@code test.bootable.} prefix is stripped there, so {@code test.bootable.derby.port}
     * arrives at the extension as {@code derby.port}.
     */
    @Configuration
    public Properties configuration() {
        final var properties = new Properties();
        properties.setProperty("test.bootable." + DerbyTestBootableExtension.PORT_PROPERTY, "0");
        properties.setProperty("test.bootable." + DerbyTestBootableExtension.DATABASES_DIR_PROPERTY,
                BASE_DIR.toString());
        properties.setProperty("test.bootable." + DerbyTestBootableExtension.DATABASE_PROPERTY, "deployment");
        properties.setProperty("test.bootable." + DerbyTestBootableExtension.INIT_SQL_PROPERTY, INIT_SQL);
        properties.setProperty(DerbyTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        properties.setProperty("test.bootable.it.marker", PROBE);
        return properties;
    }

    @Test
    @Order(1)
    void cdiExtensionOfTheDeploymentStartedTheDerbyExtension() {
        assertNotNull(derby, "the deployment has no DerbyTestBootableExtension bean to inject");
        assertTrue(derby.isStarted(), "the CDI extension did not start the Derby extension of the deployment");
        assertEquals(1, derby.getStartCount(), "the deployment started the Derby extension more than once");
        // the injected object is the contextual reference of the @ApplicationScoped bean, not the class itself
        assertNotSame(DerbyTestBootableExtension.class, derby.getClass(),
                "the injected Derby extension is not a container-managed bean: " + derby.getClass().getName());
        assertTrue(derby.getListenPort() > 0,
                "the Derby server of the deployment listens on no port: " + derby.serverUrl());
        assertEquals("deployment", derby.getDatabase(), "the database of the deployment configuration");
        assertEquals(derby.jdbcUrl(), "jdbc:" + derby.serverUrl() + "/deployment", "the JDBC url of the deployment");
    }

    @Test
    @Order(2)
    void fixtureOfTheDeploymentIsQueryableOverJdbc() throws Exception {
        try (var connection = derby.connect();
                var statement = connection.createStatement();
                var result = statement.executeQuery("select ref, seats from bookings order by ref")) {
            final var rows = new StringBuilder();
            while (result.next()) {
                rows.append(result.getString("ref")).append('=').append(result.getInt("seats")).append(' ');
            }
            assertEquals("A-1=2 B-7=5 ", rows.toString(),
                    "the fixture of the deployment, over the JDBC url of the extension");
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
    void deploymentCanWriteItsOwnData() throws Exception {
        try (var connection = derby.connect();
                var statement = connection.createStatement()) {
            statement.execute("create table orders(id int primary key, note varchar(40))");
            statement.execute("insert into orders values (1, 'written by the deployment')");
            statement.execute("insert into orders values (2, 'and committed')");
            try (var result = statement.executeQuery("select note from orders where id = 2")) {
                result.next();
                assertEquals("and committed", result.getString(1), "a write of the deployment is not readable");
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
            assertEquals("BOOKINGS ORDERS ", tables.toString(), "the tables of the database of the deployment");
        }
    }

    @Test
    @Order(4)
    void aSecondClientSeesTheDatabaseOfTheDeployment() throws Exception {
        // A client that knows nothing about the bean: the url, the user and the password of the deployment are all it
        // needs, which is how the code under test reaches the database of the test.
        try (var connection = DriverManager.getConnection(derby.jdbcUrl(), derby.getUser(), derby.getPassword());
                var statement = connection.createStatement();
                var result = statement.executeQuery("select count(*) from orders")) {
            result.next();
            assertEquals(2, result.getInt(1), "a second JDBC client does not see the data of the deployment");
        }
        assertTrue(Files.isDirectory(derby.getDatabaseDir()),
                () -> "the database directory of the deployment is not where the configuration put it: "
                        + derby.getDatabaseDir());
    }

    @Test
    @Order(5)
    void deploymentConfigurationReachedTheExtension() throws IOException {
        final var markers = Files.readString(MARKER_FILE);
        final var started = DerbyTestBootableExtension.START_MARKER + " " + DerbyTestBootableExtension.class.getName();
        assertTrue(markers.contains(started), "the marker file has no start marker of the extension: " + markers);
        // the marker line of start() carries the configuration the extension was started with
        assertTrue(markers.contains("database=deployment"), "the start marker has no database name: " + markers);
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
