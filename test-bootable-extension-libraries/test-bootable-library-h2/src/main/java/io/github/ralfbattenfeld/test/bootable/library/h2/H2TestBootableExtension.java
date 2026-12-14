package io.github.ralfbattenfeld.test.bootable.library.h2;

import io.github.ralfbattenfeld.test.bootable.extension.api.ITestBootableExtension;
import jakarta.enterprise.context.ApplicationScoped;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.h2.tools.Server;

/**
 * Starts and stops a real H2 database for the life time of a test, over the TCP server of H2:
 * {@link #start(Properties)} brings up a server that answers JDBC, {@link #stop()} closes the listener and shuts the
 * database down. A test of a deployment talks SQL to it over {@code jdbc:h2:tcp://127.0.0.1:<port>/<database>}, exactly
 * as it talks to a database of its own server - which is the point: the JDBC layer, the credentials, the driver, the
 * connection pool configuration and a query are all real, nothing of it is mocked.
 * <p>
 * The database itself is opened by this JVM, embedded, and the TCP server serves it; a client never opens a file
 * database of its own. That ordering is what keeps {@code -ifNotExists} out of the setup: H2 refuses a remote client
 * that asks for a database which does not exist ("remote database creation (not recommended in secure environments)"),
 * so only the extension decides which database exists, and {@link #INIT_SQL_PROPERTY} is the fixture that fills it.
 * <p>
 * Configuration, read from the {@code Properties} of {@link #start(Properties)} - the CDI extension of
 * {@code test-bootable-extension-cdi} passes the JVM system properties with the prefix {@code test.bootable.} stripped,
 * so {@code -Dtest.bootable.h2.port=17306} arrives as {@code h2.port=17306}, and a bootable JAR is configured the same
 * way with {@code @BootableExtension(jvmArgs = "-Dtest.bootable.h2.port=17306")}:
 * <ul>
 * <li>{@value #PORT_PROPERTY} - the port to listen on, {@value #DEFAULT_PORT} (the default) lets the operating system
 * pick a free one; read it back with {@link #getListenPort()},</li>
 * <li>{@value #ADDRESS_PROPERTY} - the address of the endpoint, {@value #DEFAULT_ADDRESS} by default; see the note on
 * the reachability of the server below,</li>
 * <li>{@value #BASE_DIR_PROPERTY} - the directory of the database files, {@value #DEFAULT_BASE_DIR} by default,
 * resolved against the working directory of the JVM that starts the server (the module base directory of a test),</li>
 * <li>{@value #DATABASE_PROPERTY} - the name of the database inside that directory, {@value #DEFAULT_DATABASE} by
 * default; it is also the name a client uses in its JDBC url,</li>
 * <li>{@value #USER_PROPERTY} / {@value #PASSWORD_PROPERTY} - the credentials of the database and of
 * {@link #connect()}, {@value #DEFAULT_USER} / {@value #DEFAULT_PASSWORD} by default,</li>
 * <li>{@value #INIT_SQL_PROPERTY} - SQL statements, separated by {@code ;}, executed on the database before
 * {@code start()} returns (create the tables, insert the rows a test expects),</li>
 * <li>{@value #IF_NOT_EXISTS_PROPERTY} - {@code true} lets JDBC clients create their own databases; {@code false} by
 * default and only worth turning on deliberately,</li>
 * <li>{@value #MARKER_FILE_PROPERTY} - the file the markers are appended to.</li>
 * </ul>
 * <p>
 * Reachability: the TCP server of H2 {@value #H2_VERSION_NOTE} binds its listener to all interfaces of the host - the
 * {@code -tcpAddress} option does not exist for it, so the server cannot be pinned to the loopback interface, and
 * {@link #getListenAddress()} is the address of the endpoint clients are pointed at, not the address the socket is
 * bound to. Two defaults keep that harmless in a test: the port is ephemeral, so nothing is listening on a well-known
 * port, and remote database creation is off, so an incoming connection can only reach the one database this extension
 * opened - with its own user and password.
 * <p>
 * In a deployment: this class is {@code @ApplicationScoped} and the module JAR carries a {@code beans.xml}, so a
 * deployment that contains it makes it a bean and {@code TestBootableCdiExtension} of the
 * {@code test-bootable-extension-cdi} module - which discovers every bean implementing the API - starts it when the
 * deployment is validated and stops it when the deployment shuts down.
 */
@ApplicationScoped
public class H2TestBootableExtension implements ITestBootableExtension {

    /** Written to the log and the marker file when the database is up. */
    public static final String START_MARKER = "TEST-BOOTABLE-H2-STARTED";

    /** Written to the log and the marker file when the server is closed and the database shut down. */
    public static final String STOP_MARKER = "TEST-BOOTABLE-H2-STOPPED";

    /** The port to listen on; {@link #DEFAULT_PORT} lets the operating system choose one. */
    public static final String PORT_PROPERTY = "h2.port";

    /** The address of the endpoint of the JDBC urls of this extension; see the class javadoc on reachability. */
    public static final String ADDRESS_PROPERTY = "h2.address";

    /** The directory the database files of the server live in. */
    public static final String BASE_DIR_PROPERTY = "h2.baseDir";

    /** The name of the database, inside {@link #BASE_DIR_PROPERTY}, and the name clients use in their JDBC url. */
    public static final String DATABASE_PROPERTY = "h2.database";

    /** The user of the database; {@link #connect()} connects as it. */
    public static final String USER_PROPERTY = "h2.user";

    /** The password of {@link #USER_PROPERTY}. */
    public static final String PASSWORD_PROPERTY = "h2.password";

    /** SQL statements, separated by {@code ;}, executed on the database by {@link #start(Properties)}. */
    public static final String INIT_SQL_PROPERTY = "h2.initSql";

    /**
     * {@code true} passes the {@code -ifNotExists} option of the H2 TCP server, which lets a JDBC client create a
     * database of its own. Off by default: the extension opens the one database there is, and a client that asks for
     * another one is refused - the H2 documentation itself calls remote database creation not recommended.
     */
    public static final String IF_NOT_EXISTS_PROPERTY = "h2.ifNotExists";

    /** File the markers are appended to; the path is resolved against the working directory of the JVM that starts. */
    public static final String MARKER_FILE_PROPERTY = "test.bootable.marker.file";

    /** H2 listens on a port the operating system picks; the real one is {@link #getListenPort()}. */
    public static final int DEFAULT_PORT = 0;

    public static final String DEFAULT_ADDRESS = "127.0.0.1";

    public static final String DEFAULT_BASE_DIR = "target/h2";

    public static final String DEFAULT_DATABASE = "test-bootable";

    public static final String DEFAULT_USER = "sa";

    public static final String DEFAULT_PASSWORD = "sa";

    /** Note on the H2 version the reachability behaviour of the class javadoc was verified against. */
    static final String H2_VERSION_NOTE = "2.5.252";

    private static final Logger _LOGGER = Logger.getLogger(H2TestBootableExtension.class.getName());

    /** The TCP server of the running database, {@code null} while none is listening. */
    private volatile Server _server;

    /** {@code true} between {@link #start(Properties)} and {@link #stop()}. */
    private final AtomicBoolean _started = new AtomicBoolean();

    /** The address of the endpoint, from {@link #ADDRESS_PROPERTY}. */
    private volatile InetAddress _listenAddress;

    /** The port the server listens on. */
    private volatile int _listenPort;

    /** The directory of the database files, absolute. */
    private volatile Path _baseDir;

    /** The name of the database. */
    private volatile String _database;

    private volatile String _user;

    private volatile String _password;

    /**
     * The {@code Properties} of the {@link #start(Properties)} call that started the running server: {@code stop()}
     * reads {@link #MARKER_FILE_PROPERTY} from them, because the configuration of the shutdown is the configuration
     * this server was started with - the JVM system properties of a bootable JAR are not what configured it.
     */
    private volatile Properties _configuration = new Properties();

    /** How often {@link #start(Properties)} was called, however it went. */
    private final AtomicInteger _startCount = new AtomicInteger();

    /** See {@link #write(Properties, String)}: the first marker write recreates the marker file. */
    private final AtomicBoolean _markerFileFresh = new AtomicBoolean();

    /**
     * Starts the database: a server that is already listening is reported and left alone, so calling {@code start()}
     * twice does not put a second listener on the port and does not reset the content of the database.
     * <p>
     * When this method returns, the server listens, the database is open, and the statements of
     * {@link #INIT_SQL_PROPERTY} have run - a failure of any of that shuts the server down again, reports itself in the
     * marker file and throws, so no deployment ever sees a database that is half up.
     *
     * @throws IllegalStateException
     *             when the server cannot listen, the database cannot be opened, or the SQL of
     *             {@link #INIT_SQL_PROPERTY} fails
     */
    @Override
    public synchronized void start(final Properties properties) {
        final var startCount = _startCount.incrementAndGet();
        if (_server != null) {
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount
                    + " already listening on " + tcpUrl());
            return;
        }
        _configuration = properties;
        _database = properties.getProperty(DATABASE_PROPERTY, DEFAULT_DATABASE);
        _user = properties.getProperty(USER_PROPERTY, DEFAULT_USER);
        _password = properties.getProperty(PASSWORD_PROPERTY, DEFAULT_PASSWORD);
        final var port = intProperty(properties, PORT_PROPERTY, DEFAULT_PORT);
        final var initSql = properties.getProperty(INIT_SQL_PROPERTY);
        Server server = null;
        try {
            _listenAddress = InetAddress.getByName(properties.getProperty(ADDRESS_PROPERTY, DEFAULT_ADDRESS));
            _baseDir = Path.of(properties.getProperty(BASE_DIR_PROPERTY, DEFAULT_BASE_DIR)).toAbsolutePath();
            Files.createDirectories(_baseDir);
            final var args = new ArrayList<String>();
            args.add("-tcpPort");
            args.add(Integer.toString(port));
            // -baseDir makes the server own the directory of its databases: a client names a database, it does not
            // choose a path on the file system
            args.add("-baseDir");
            args.add(_baseDir.toString());
            if (Boolean.parseBoolean(properties.getProperty(IF_NOT_EXISTS_PROPERTY))) {
                args.add("-ifNotExists");
            }
            server = Server.createTcpServer(args.toArray(String[]::new));
            server.start();
            _listenPort = server.getPort();
            _server = server;
            _started.set(true);
            // The TCP server serves the databases of its own JVM and opens one only when a client asks for it, so the
            // first client is this one: the database is open, the fixture of INIT_SQL_PROPERTY is applied, and a broken
            // configuration fails here instead of in the first test of the deployment.
            final var fixture = openDatabase(initSql);
            write(properties,
                    START_MARKER + " " + getClass().getName() + " startCount=" + startCount + " url=" + tcpUrl()
                            + " jdbcUrl=" + jdbcUrl() + " database=" + _database + " user=" + _user + " initStatements="
                            + fixture[0] + " tables=" + fixture[1]);
        } catch (SQLException | IOException | RuntimeException ex) {
            if (server != null) {
                server.stop();
            }
            _server = null;
            _started.set(false);
            _LOGGER.log(Level.SEVERE, START_MARKER + " " + getClass().getName() + " cannot listen on port " + port, ex);
            write(properties, START_MARKER + " " + getClass().getName() + " FAILED port=" + port + ' ' + ex);
            throw new IllegalStateException("cannot start the H2 TCP server on port " + port, ex);
        }
    }

    /**
     * Stops the server: closes the listener, so no JDBC client can connect any more, and shuts the database down, so
     * the file is closed and unlocked. Repeated calls, and a call that never started a server, are no-ops that only
     * report.
     */
    @Override
    public synchronized void stop() {
        final var server = _server;
        final var properties = _configuration;
        _server = null;
        _started.set(false);
        if (server == null) {
            write(properties, STOP_MARKER + " " + getClass().getName() + " no H2 server was running");
            return;
        }
        final var url = tcpUrl();
        // stop() closes the listener and the databases of the server and leaves no server thread behind; shutdown()
        // would leave the listener accepting, which keeps a test JVM alive
        server.stop();
        shutdownDatabase();
        write(properties, STOP_MARKER + " " + getClass().getName() + " url=" + url);
    }

    /**
     * A JDBC connection to the running database, as any client gets it: over the TCP url, as {@link #getUser()}. The
     * caller closes it.
     */
    public Connection connect() throws SQLException {
        requireServer();
        return DriverManager.getConnection(jdbcUrl(), _user, _password);
    }

    /** The running TCP server, for the assertions a JDBC connection cannot do; see H2 {@link Server}. */
    public Server server() {
        return requireServer();
    }

    /** {@code true} between {@code start()} and {@code stop()}. */
    public boolean isStarted() {
        return _started.get();
    }

    /** How often {@link #start(Properties)} was called, including repeated and failed calls. */
    public int getStartCount() {
        return _startCount.get();
    }

    /**
     * The port the server listens on - with {@link #DEFAULT_PORT} configured, the free port the operating system
     * picked, which is why a test reads its endpoint here instead of assuming a port.
     */
    public int getListenPort() {
        return _listenPort;
    }

    /** The address of the endpoint of {@link #jdbcUrl()}; the socket itself is bound to all interfaces. */
    public InetAddress getListenAddress() {
        return _listenAddress;
    }

    /** The directory of the database files, absolute. */
    public Path getBaseDir() {
        return _baseDir;
    }

    /** The name of the database, {@link #DEFAULT_DATABASE} when the configuration named none. */
    public String getDatabase() {
        return _database;
    }

    /** The user of the database. */
    public String getUser() {
        return _user;
    }

    /** The password of {@link #getUser()}. */
    public String getPassword() {
        return _password;
    }

    /** The {@code tcp://host:port} of the running server, for a log line, a marker or an assertion. */
    public String tcpUrl() {
        final var address = _listenAddress;
        return address == null ? "tcp://not-started" : "tcp://" + address.getHostAddress() + ':' + _listenPort;
    }

    /**
     * The JDBC url a client connects with: {@code jdbc:h2:tcp://host:port/<database>}. The url of the database this
     * extension opened; a client cannot create another one over TCP, see {@link #IF_NOT_EXISTS_PROPERTY}.
     */
    public String jdbcUrl() {
        return "jdbc:h2:" + tcpUrl() + '/' + _database;
    }

    /**
     * The JDBC url of the database as a file of this JVM: {@code jdbc:h2:<baseDir>/<database>}, opened by
     * {@link #start(Properties)} and kept open while the JVM lives ({@code DB_CLOSE_DELAY=-1}). A test uses it to look
     * at the same database without going over the TCP listener.
     */
    public String embeddedUrl() {
        return "jdbc:h2:" + _baseDir.resolve(_database) + ";DB_CLOSE_DELAY=-1";
    }

    private Server requireServer() {
        final var server = _server;
        if (server == null) {
            throw new IllegalStateException(
                    getClass().getSimpleName() + " has no H2 server running; start() it before using it");
        }
        return server;
    }

    /**
     * Opens the database of this JVM, runs the statements of {@link #INIT_SQL_PROPERTY} on it, and counts the tables
     * that exist afterwards - the proof that the database answers, and the content the marker file reports.
     *
     * @return the number of executed statements and the number of tables of the {@code PUBLIC} schema
     */
    private int[] openDatabase(final String initSql) throws SQLException {
        var statements = 0;
        try (var connection = DriverManager.getConnection(embeddedUrl(), _user, _password);
                var statement = connection.createStatement()) {
            if (initSql != null && !initSql.isBlank()) {
                for (final var sql : initSql.split(";")) {
                    if (!sql.isBlank()) {
                        statement.execute(sql.trim());
                        statements++;
                    }
                }
            }
            try (var result = statement
                    .executeQuery("select count(*) from information_schema.tables where table_schema = 'PUBLIC'")) {
                result.next();
                return new int[] { statements, result.getInt(1) };
            }
        }
    }

    /**
     * Shuts the database of this JVM down. The TCP listener is closed by the caller, so no client is left with an open
     * session; {@code SHUTDOWN} closes the engine and releases the file lock of the database, which is what makes the
     * file reusable by the next start of a test.
     */
    private void shutdownDatabase() {
        try (var connection = DriverManager.getConnection(embeddedUrl(), _user, _password);
                var statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        } catch (SQLException | RuntimeException ex) {
            // the listener is closed already, so the server is stopped; a database that will not shut down is noise,
            // not a test that must fail
            _LOGGER.log(Level.WARNING, STOP_MARKER + " " + getClass().getName() + " cannot shut " + embeddedUrl()
                    + " down; its listener is closed", ex);
        }
    }

    private static int intProperty(final Properties properties, final String name, final int defaultValue) {
        final var value = properties.getProperty(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(name + '=' + value + " is not a port number", ex);
        }
    }

    /** Logs the marker and appends it to the marker file, if the configuration names one. */
    private void write(final Properties properties, final String marker) {
        _LOGGER.info(marker);
        final var file = properties.getProperty(MARKER_FILE_PROPERTY);
        if (file == null || file.isBlank()) {
            _LOGGER.info(marker + ": no " + MARKER_FILE_PROPERTY + " in the configuration, no marker file written");
            return;
        }
        final var path = Path.of(file).toAbsolutePath();
        try {
            final var parent = path.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            // The FIRST write of this extension recreates the file, every later one appends: the process that started
            // the server owns the content of the file, so a test never has to delete it. Deleting it from a test JVM
            // cannot be synchronised with the server JVM, which writes its STARTED marker as part of the deployment.
            final var firstWrite = _markerFileFresh.compareAndSet(false, true);
            Files.writeString(path, marker + System.lineSeparator(), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    firstWrite ? StandardOpenOption.TRUNCATE_EXISTING : StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ex) {
            _LOGGER.log(Level.SEVERE, "cannot write " + marker + " to " + path, ex);
        }
    }
}
