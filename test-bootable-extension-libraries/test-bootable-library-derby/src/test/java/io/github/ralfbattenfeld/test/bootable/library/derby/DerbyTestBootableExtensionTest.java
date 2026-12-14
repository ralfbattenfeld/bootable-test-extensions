package io.github.ralfbattenfeld.test.bootable.library.derby;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Comparator;
import java.util.Properties;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Asserts what {@link DerbyTestBootableExtension} does with its two lifecycle calls, in this JVM: the Derby server it
 * starts is a library server, so no bootable JAR is needed to exercise it and the test runs in the surefire phase. One
 * extension instance is shared by the methods, in the order below, because they assert on a sequence: the start that
 * opens the listener and creates the database, real JDBC queries over that listener, the repeated start that must not
 * disturb either, the stop that shuts the database down and closes the port, a new start that has to find the data of
 * the previous run in the database directory, and the markers the calls left in the marker file - the same channel the
 * integration tests of the CDI module read, for the same reason (the log of a stopped server is gone with it).
 * <p>
 * Two settings keep the test alone on the machine: the port is {@value DerbyTestBootableExtension#DEFAULT_PORT}, so the
 * extension picks a free one, and the database of the server lives under {@link #BASE_DIR}, the target directory of
 * this module, which is emptied before the first start - the test asserts on a database it created itself.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("DerbyTestBootableExtension starts a real Derby database and shuts it down again")
class DerbyTestBootableExtensionTest {

    private static final DerbyTestBootableExtension EXTENSION = new DerbyTestBootableExtension();

    /** Marker file of this test, relative to the module base directory, as the ITs of the CDI module do it. */
    private static final Path MARKER_FILE = Path.of("target", "derby-library-markers.txt");

    /** Directory of the database directories of this test, relative to the module base directory. */
    private static final Path BASE_DIR = Path.of("target", "derby-unit");

    private static final String DATABASE = "unit-test";

    /**
     * The fixture of {@link DerbyTestBootableExtension#INIT_SQL_PROPERTY}: three statements, one table, two rows. Derby
     * takes one row per INSERT, so the rows of the H2 fixture are three statements here.
     */
    private static final String INIT_SQL = "create table items(name varchar(20), qty int);"
            + " insert into items values ('alpha', 1);" + " insert into items values ('beta', 2)";

    @BeforeAll
    static void startClean() throws Exception {
        // Not a race the extension has to survive: this JVM is the only writer of the marker file, and the database
        // directory is this test's own - a leftover table of an earlier run would break the fixture of start().
        Files.deleteIfExists(MARKER_FILE);
        deleteTree(BASE_DIR);
    }

    @Test
    @Order(1)
    @DisplayName("start() opens the network endpoint and the database, with the fixture applied")
    void startOpensEndpointAndDatabase() {
        EXTENSION.start(configuration());
        assertTrue(EXTENSION.isStarted(), "start() did not leave the extension in the started state");
        assertEquals(1, EXTENSION.getStartCount(), "start() was not the first call");
        assertTrue(EXTENSION.getListenPort() > 0,
                () -> "the server does not report a port: " + EXTENSION.serverUrl() + " configured "
                        + DerbyTestBootableExtension.PORT_PROPERTY + '=' + DerbyTestBootableExtension.DEFAULT_PORT);
        assertEquals(BASE_DIR.toAbsolutePath(), EXTENSION.getDatabasesDir(),
                "the databases directory of the configuration");
        assertEquals(DATABASE, EXTENSION.getDatabase(), "the database of the configuration");
        assertEquals(BASE_DIR.toAbsolutePath().resolve(DATABASE), EXTENSION.getDatabaseDir(),
                "the database directory of the configuration");
        assertTrue(EXTENSION.jdbcUrl().equals("jdbc:" + EXTENSION.serverUrl() + '/' + DATABASE),
                () -> "the JDBC url is not the endpoint and the database of the extension: " + EXTENSION.jdbcUrl());
        assertTrue(Files.isDirectory(EXTENSION.getDatabaseDir()),
                () -> "start() did not create the database directory " + EXTENSION.getDatabaseDir());
    }

    @Test
    @Order(2)
    @DisplayName("a JDBC client over the network reads the table the fixture created")
    void theEndpointAnswersJdbcWithTheFixture() throws Exception {
        try (var connection = EXTENSION.connect();
                var statement = connection.createStatement();
                var result = statement.executeQuery("select name, qty from items order by name")) {
            final var rows = new StringBuilder();
            while (result.next()) {
                rows.append(result.getString("name")).append('=').append(result.getInt("qty")).append(' ');
            }
            assertEquals("alpha=1 beta=2 ", rows.toString(), "the rows of the fixture, over the network connection");
        }
        assertEquals(DerbyTestBootableExtension.DEFAULT_USER, EXTENSION.getUser(), "the default user is in use");
    }

    @Test
    @Order(3)
    @DisplayName("a second start() keeps the single endpoint and its data")
    void repeatedStartKeepsTheSingleServer() throws Exception {
        final var port = EXTENSION.getListenPort();
        EXTENSION.start(configuration());
        assertEquals(2, EXTENSION.getStartCount(), "start() did not count the repeated call");
        assertEquals(port, EXTENSION.getListenPort(), "the repeated start() moved the listener off port " + port);
        try (var connection = EXTENSION.connect();
                var statement = connection.createStatement();
                var result = statement.executeQuery("select count(*) from items")) {
            result.next();
            assertEquals(2, result.getInt(1), "the repeated start() reset the content of the database");
        }
    }

    @Test
    @Order(4)
    @DisplayName("stop() shuts the database down and closes the listener")
    void stopClosesTheListener() throws Exception {
        final var jdbcUrl = EXTENSION.jdbcUrl();
        EXTENSION.stop();
        assertFalse(EXTENSION.isStarted(), "stop() did not leave the extension in the stopped state");
        assertThrows(IllegalStateException.class, EXTENSION::connect,
                "the extension hands out a connection after stop()");
        // The credentials of the extension itself, not hardcoded ones; closed should the connection ever open -
        // reaching the end of the lambda means a server is still answering.
        assertThrows(SQLException.class, () -> {
            try (var ignored = DriverManager.getConnection(jdbcUrl, EXTENSION.getUser(), EXTENSION.getPassword())) {
                // no-op: the stopped server is still answering
            }
        }, () -> "a server is still answering on " + jdbcUrl);
        assertNull(System.getProperty("derby.system.home"),
                "stop() did not restore the derby.system.home it had pointed at the databases directory");
        assertTrue(Files.isDirectory(EXTENSION.getDatabaseDir().resolve("log")),
                () -> "no database directory of the run in " + EXTENSION.getDatabaseDir());
        EXTENSION.stop();
    }

    @Test
    @Order(5)
    @DisplayName("the database directory of the shut down server opens again, with its data")
    void databaseDirectorySurvivesTheShutdown() throws Exception {
        // The configuration of a next deployment, on the files the previous one left behind: no fixture, because the
        // tables of the previous run are already there - a start() that had left the database locked would fail here.
        final var properties = configuration();
        properties.remove(DerbyTestBootableExtension.INIT_SQL_PROPERTY);
        EXTENSION.start(properties);
        assertTrue(EXTENSION.isStarted(), "start() on the database directory of the previous run did not start");
        try (var connection = EXTENSION.connect();
                var statement = connection.createStatement();
                var result = statement.executeQuery("select name from items order by name")) {
            final var rows = new StringBuilder();
            while (result.next()) {
                rows.append(result.getString("name")).append(' ');
            }
            assertEquals("alpha beta ", rows.toString(),
                    "the data of the previous run, in a database reopened from its directory");
        }
        EXTENSION.stop();
    }

    @Test
    @Order(6)
    @DisplayName("start() and stop() leave their markers in the marker file of the configuration")
    void markersAreAppendedToTheMarkerFile() throws Exception {
        final var name = DerbyTestBootableExtension.class.getName();
        EXTENSION.stop();
        assertTrue(Files.isRegularFile(MARKER_FILE), "no marker file at " + MARKER_FILE);
        final var markers = Files.readString(MARKER_FILE);
        assertTrue(markers.contains(DerbyTestBootableExtension.START_MARKER + ' ' + name + " startCount=1"),
                () -> "no start marker in " + MARKER_FILE + ": " + markers);
        assertTrue(markers.contains("jdbcUrl=jdbc:derby:"),
                () -> "the start marker does not report the JDBC url of the database: " + markers);
        assertTrue(markers.contains("initStatements=3 tables=1"),
                () -> "the start marker does not report the applied fixture: " + markers);
        assertTrue(
                markers.contains(DerbyTestBootableExtension.START_MARKER + ' ' + name + " startCount=2")
                        && markers.contains("already listening on derby://"),
                () -> "the repeated start() is not reported as a no-op: " + markers);
        assertTrue(markers.contains(DerbyTestBootableExtension.STOP_MARKER + ' ' + name + " url=derby://"),
                () -> "no stop marker in " + MARKER_FILE + ": " + markers);
        assertTrue(
                markers.contains(DerbyTestBootableExtension.STOP_MARKER + ' ' + name + " no Derby server was running"),
                () -> "the stop() of a stopped extension is not reported: " + markers);
    }

    @AfterAll
    static void ensureServerIsShutDown() {
        // Idempotent: a second stop() only reports that no server was listening.
        EXTENSION.stop();
    }

    /**
     * The configuration a test would pass as {@code @BootableExtension(jvmArgs = ...)}: a free port, the directory of
     * the database directories, the name and credentials of the database, the fixture and the marker file.
     */
    private static Properties configuration() {
        final var properties = new Properties();
        properties.setProperty(DerbyTestBootableExtension.PORT_PROPERTY,
                String.valueOf(DerbyTestBootableExtension.DEFAULT_PORT));
        properties.setProperty(DerbyTestBootableExtension.DATABASES_DIR_PROPERTY, BASE_DIR.toString());
        properties.setProperty(DerbyTestBootableExtension.DATABASE_PROPERTY, DATABASE);
        properties.setProperty(DerbyTestBootableExtension.INIT_SQL_PROPERTY, INIT_SQL);
        properties.setProperty(DerbyTestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
        return properties;
    }

    private static void deleteTree(final Path directory) throws Exception {
        if (!Files.isDirectory(directory)) {
            return;
        }
        try (var paths = Files.walk(directory)) {
            for (final var path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }
}
