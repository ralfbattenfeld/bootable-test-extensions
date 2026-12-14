package io.github.ralfbattenfeld.test.bootable.library.h2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * Asserts what {@link H2TestBootableExtension} does with its two lifecycle calls, in this JVM: the H2 server it starts
 * is a library server, so no bootable JAR is needed to exercise it and the test runs in the surefire phase. One
 * extension instance is shared by the methods, in the order below, because they assert on a sequence: the start that
 * opens the listener and the database, real JDBC queries over that listener, the repeated start that must not disturb
 * either, the stop that closes the port and shuts the database down, a new start that has to find the data of the
 * previous run in the database file, and the markers the calls left in the marker file - the same channel the
 * integration tests of the CDI module read, for the same reason (the log of a stopped server is gone with it).
 * <p>
 * Two settings keep the test alone on the machine: the port is {@value H2TestBootableExtension#DEFAULT_PORT}, so the
 * operating system picks a free one, and the databases of the server live under {@value #BASE_DIR}, the target
 * directory of this module, which is emptied before the first start - the test asserts on a database it created itself.
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("H2TestBootableExtension starts a real H2 database and shuts it down again")
class H2TestBootableExtensionTest {

    private static final H2TestBootableExtension EXTENSION = new H2TestBootableExtension();

    /** Marker file of this test, relative to the module base directory, as the ITs of the CDI module do it. */
    private static final Path MARKER_FILE = Path.of("target", "h2-library-markers.txt");

    /** Directory of the database files of this test, relative to the module base directory. */
    private static final Path BASE_DIR = Path.of("target", "h2-unit");

    private static final String DATABASE = "unit-test";

    /** The fixture of {@link H2TestBootableExtension#INIT_SQL_PROPERTY}: two statements, one table, two rows. */
    private static final String INIT_SQL = "create table items(name varchar(20), qty int); insert into items values ('alpha', 1), ('beta', 2)";

    @BeforeAll
    static void startClean() throws Exception {
        // Not a race the extension has to survive: this JVM is the only writer of the marker file, and the database
        // directory is this test's own - a leftover table of an earlier run would break the fixture of start().
        Files.deleteIfExists(MARKER_FILE);
        deleteTree(BASE_DIR);
    }

    @Test
    @Order(1)
    @DisplayName("start() opens the TCP endpoint and the database, with the fixture applied")
    void startOpensEndpointAndDatabase() {
        EXTENSION.start(configuration());
        assertTrue(EXTENSION.isStarted(), "start() did not leave the extension in the started state");
        assertEquals(1, EXTENSION.getStartCount(), "start() was not the first call");
        assertTrue(EXTENSION.getListenPort() > 0, () -> "the server does not report a port: " + EXTENSION.tcpUrl()
                + " configured " + H2TestBootableExtension.PORT_PROPERTY + '=' + H2TestBootableExtension.DEFAULT_PORT);
        assertTrue(EXTENSION.server().isRunning(false),
                () -> "the TCP server says it is not running: " + EXTENSION.tcpUrl());
        assertEquals(BASE_DIR.toAbsolutePath(), EXTENSION.getBaseDir(), "the base directory of the configuration");
        assertEquals(DATABASE, EXTENSION.getDatabase(), "the database of the configuration");
        assertTrue(EXTENSION.jdbcUrl().equals("jdbc:h2:" + EXTENSION.tcpUrl() + '/' + DATABASE),
                () -> "the JDBC url is not the endpoint and the database of the extension: " + EXTENSION.jdbcUrl());
        assertTrue(EXTENSION.embeddedUrl().startsWith("jdbc:h2:" + BASE_DIR.toAbsolutePath().resolve(DATABASE)),
                () -> "the database url of this JVM is not inside the base directory: " + EXTENSION.embeddedUrl());
    }

    @Test
    @Order(2)
    @DisplayName("a JDBC client over TCP reads the table the fixture created")
    void theEndpointAnswersJdbcWithTheFixture() throws Exception {
        try (var connection = EXTENSION.connect();
                var statement = connection.createStatement();
                var result = statement.executeQuery("select name, qty from items order by name")) {
            final var rows = new StringBuilder();
            while (result.next()) {
                rows.append(result.getString("name")).append('=').append(result.getInt("qty")).append(' ');
            }
            assertEquals("alpha=1 beta=2 ", rows.toString(), "the rows of the fixture, over the TCP connection");
        }
        assertEquals(H2TestBootableExtension.DEFAULT_USER, EXTENSION.getUser(), "the default user is in use");
    }

    @Test
    @Order(3)
    @DisplayName("a TCP client may use the database, it may not create one of its own")
    void clientCannotCreateItsOwnDatabase() {
        final var url = "jdbc:h2:" + EXTENSION.tcpUrl() + "/intruder";
        // The credentials of the extension itself, not hardcoded ones: the assertion is about the default user the
        // configuration set. The connection is closed should it ever open - reaching the end of the lambda means the
        // client created the database, which the assertion below then fails on.
        final var ex = assertThrows(SQLException.class, () -> {
            try (var ignored = DriverManager.getConnection(url, EXTENSION.getUser(), EXTENSION.getPassword())) {
                // no-op: the client opened the database although it may not
            }
        }, () -> "a client created the database " + url + " although " + H2TestBootableExtension.IF_NOT_EXISTS_PROPERTY
                + " is off");
        assertTrue(ex.getMessage().contains("intruder"),
                () -> "not the refusal of the new database: " + ex.getMessage());
    }

    @Test
    @Order(4)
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
    @Order(5)
    @DisplayName("stop() closes the listener and shuts the database down")
    void stopClosesTheListener() throws Exception {
        final var jdbcUrl = EXTENSION.jdbcUrl();
        EXTENSION.stop();
        assertFalse(EXTENSION.isStarted(), "stop() did not leave the extension in the stopped state");
        assertThrows(IllegalStateException.class, EXTENSION::connect,
                "the extension hands out a connection after stop()");
        // Closed should it ever open: reaching the end of the lambda means a server is still answering.
        assertThrows(SQLException.class, () -> {
            try (var ignored = DriverManager.getConnection(jdbcUrl, EXTENSION.getUser(), EXTENSION.getPassword())) {
                // no-op: the stopped server is still answering
            }
        }, () -> "a server is still answering on " + jdbcUrl);
        assertTrue(Files.isRegularFile(BASE_DIR.toAbsolutePath().resolve(DATABASE + ".mv.db")),
                () -> "no database file of the run in " + BASE_DIR.toAbsolutePath());
        EXTENSION.stop();
    }

    @Test
    @Order(6)
    @DisplayName("the database file of the shut down server opens again, with its data")
    void databaseFileSurvivesTheShutdown() throws Exception {
        // The configuration of a next deployment, on the files the previous one left behind: no fixture, because the
        // tables of the previous run are already there - a start() that had left the file locked would fail here.
        final var properties = configuration();
        properties.remove(H2TestBootableExtension.INIT_SQL_PROPERTY);
        EXTENSION.start(properties);
        assertTrue(EXTENSION.isStarted(), "start() on the database files of the previous run did not start");
        try (var connection = EXTENSION.connect();
                var statement = connection.createStatement();
                var result = statement.executeQuery("select name from items order by name")) {
            final var rows = new StringBuilder();
            while (result.next()) {
                rows.append(result.getString("name")).append(' ');
            }
            assertEquals("alpha beta ", rows.toString(),
                    "the data of the previous run, in a database reopened from its file");
        }
        EXTENSION.stop();
    }

    @Test
    @Order(7)
    @DisplayName("start() and stop() leave their markers in the marker file of the configuration")
    void markersAreAppendedToTheMarkerFile() throws Exception {
        final var name = H2TestBootableExtension.class.getName();
        EXTENSION.stop();
        assertTrue(Files.isRegularFile(MARKER_FILE), "no marker file at " + MARKER_FILE);
        final var markers = Files.readString(MARKER_FILE);
        assertTrue(markers.contains(H2TestBootableExtension.START_MARKER + ' ' + name + " startCount=1"),
                () -> "no start marker in " + MARKER_FILE + ": " + markers);
        assertTrue(markers.contains("jdbcUrl=jdbc:h2:tcp://"),
                () -> "the start marker does not report the JDBC url of the database: " + markers);
        assertTrue(markers.contains("initStatements=2 tables=1"),
                () -> "the start marker does not report the applied fixture: " + markers);
        assertTrue(
                markers.contains(H2TestBootableExtension.START_MARKER + ' ' + name + " startCount=2")
                        && markers.contains("already listening on tcp://"),
                () -> "the repeated start() is not reported as a no-op: " + markers);
        assertTrue(markers.contains(H2TestBootableExtension.STOP_MARKER + ' ' + name + " url=tcp://"),
                () -> "no stop marker in " + MARKER_FILE + ": " + markers);
        assertTrue(markers.contains(H2TestBootableExtension.STOP_MARKER + ' ' + name + " no H2 server was running"),
                () -> "the stop() of a stopped extension is not reported: " + markers);
    }

    @AfterAll
    static void ensureServerIsShutDown() {
        // Idempotent: a second stop() only reports that no server was listening.
        EXTENSION.stop();
    }

    /**
     * The configuration a test would pass as {@code @BootableExtension(jvmArgs = ...)}: a free port, the directory of
     * the database files, the name and credentials of the database, the fixture and the marker file.
     */
    private static Properties configuration() {
        final var properties = new Properties();
        properties.setProperty(H2TestBootableExtension.PORT_PROPERTY,
                String.valueOf(H2TestBootableExtension.DEFAULT_PORT));
        properties.setProperty(H2TestBootableExtension.BASE_DIR_PROPERTY, BASE_DIR.toString());
        properties.setProperty(H2TestBootableExtension.DATABASE_PROPERTY, DATABASE);
        properties.setProperty(H2TestBootableExtension.INIT_SQL_PROPERTY, INIT_SQL);
        properties.setProperty(H2TestBootableExtension.MARKER_FILE_PROPERTY, MARKER_FILE.toString());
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
