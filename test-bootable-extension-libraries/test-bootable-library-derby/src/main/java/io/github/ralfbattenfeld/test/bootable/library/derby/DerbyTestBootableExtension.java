package io.github.ralfbattenfeld.test.bootable.library.derby;

import io.github.ralfbattenfeld.test.bootable.extension.api.ITestBootableExtension;
import jakarta.enterprise.context.ApplicationScoped;
import java.io.IOException;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLWarning;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.apache.derby.drda.NetworkServerControl;

/**
 * Starts and stops a real Apache Derby database for the life time of a test, over the DRDA network server of Derby:
 * {@link #start(Properties)} brings up a server that answers JDBC, {@link #stop()} shuts the database down and closes
 * the listener. A test of a deployment talks SQL to it over {@code jdbc:derby://127.0.0.1:<port>/<database>}, exactly
 * as it talks to a database of its own server - which is the point: the JDBC layer, the credentials, the driver, the
 * connection pool configuration and a query are all real, nothing of it is mocked.
 * <p>
 * The database itself is a directory of Derby files under {@link #DATABASES_DIR_PROPERTY}; the network server opens it
 * when the first client asks for it, and this extension is that first client: it connects with {@code create=true},
 * applies the fixture of {@link #INIT_SQL_PROPERTY} and counts the tables, so a broken configuration fails here instead
 * of in the first test of the deployment. Unlike the embedded driver, the network server never opens a database from a
 * second engine of this JVM - every connection of the extension and of a test goes over the network url, which is also
 * how Derby itself asks for that ordering.
 * <p>
 * Configuration, read from the {@code Properties} of {@link #start(Properties)} - the CDI extension of
 * {@code test-bootable-extension-cdi} passes the JVM system properties with the prefix {@code test.bootable.} stripped,
 * so {@code -Dtest.bootable.derby.port=15270} arrives as {@code derby.port=15270}, and a bootable JAR is configured the
 * same way with {@code @BootableExtension(jvmArgs = "-Dtest.bootable.derby.port=15270")}:
 * <ul>
 * <li>{@value #PORT_PROPERTY} - the port to listen on, {@value #DEFAULT_PORT} (the default) lets this extension pick a
 * free one; read it back with {@link #getListenPort()},</li>
 * <li>{@value #ADDRESS_PROPERTY} - the address of the endpoint, {@value #DEFAULT_ADDRESS} by default; see the note on
 * the reachability of the server below,</li>
 * <li>{@value #DATABASES_DIR_PROPERTY} - the directory the database directories live in,
 * {@value #DEFAULT_DATABASES_DIR} by default, resolved against the working directory of the JVM that starts the server
 * (the module base directory of a test); it is also where the network server resolves the database name,</li>
 * <li>{@value #DATABASE_PROPERTY} - the name of the database directory inside that directory,
 * {@value #DEFAULT_DATABASE} by default; it is also the name a client uses in its JDBC url,</li>
 * <li>{@value #USER_PROPERTY} / {@value #PASSWORD_PROPERTY} - the credentials of the database and of
 * {@link #connect()}, {@value #DEFAULT_USER} / {@value #DEFAULT_PASSWORD} by default. Derby does not authenticate them
 * without a security manager, but it does bind the database to the user that created it, so the credentials of the
 * creating connection are the credentials of every connection,</li>
 * <li>{@value #INIT_SQL_PROPERTY} - SQL statements, separated by {@code ;}, executed on the database before
 * {@code start()} returns (create the tables, insert the rows a test expects),</li>
 * <li>{@value #MARKER_FILE_PROPERTY} - the file the markers are appended to.</li>
 * </ul>
 * <p>
 * Reachability: the DRDA server binds to the {@link #ADDRESS_PROPERTY} only, so unlike an embedded database nothing
 * outside the host can reach it, and the port is ephemeral by default. A client of another machine can still reach the
 * database with {@code derby.address} pointing at a reachable interface - the credentials are the only gate, as with
 * every Derby that runs without a security manager.
 * <p>
 * In a deployment: this class is {@code @ApplicationScoped} and the module JAR carries a {@code beans.xml}, so a
 * deployment that contains it makes it a bean and {@code TestBootableCdiExtension} of the
 * {@code test-bootable-extension-cdi} module - which discovers every bean implementing the API - starts it when the
 * deployment is validated and stops it when the deployment shuts down.
 */
@ApplicationScoped
public class DerbyTestBootableExtension implements ITestBootableExtension {

    /** Written to the log and the marker file when the database is up. */
    public static final String START_MARKER = "TEST-BOOTABLE-DERBY-STARTED";

    /** Written to the log and the marker file when the database is shut down and the listener closed. */
    public static final String STOP_MARKER = "TEST-BOOTABLE-DERBY-STOPPED";

    /** The port to listen on; {@link #DEFAULT_PORT} lets this extension pick a free one. */
    public static final String PORT_PROPERTY = "derby.port";

    /** The address of the endpoint of the JDBC urls of this extension; see the class javadoc on reachability. */
    public static final String ADDRESS_PROPERTY = "derby.address";

    /** The directory the database directories of the server live in. */
    public static final String DATABASES_DIR_PROPERTY = "derby.databasesDir";

    /**
     * The name of the database, a directory inside {@link #DATABASES_DIR_PROPERTY}, and the name clients use in their
     * JDBC url.
     */
    public static final String DATABASE_PROPERTY = "derby.database";

    /** The user of the database; {@link #connect()} connects as it. */
    public static final String USER_PROPERTY = "derby.user";

    /** The password of {@link #USER_PROPERTY}. */
    public static final String PASSWORD_PROPERTY = "derby.password";

    /** SQL statements, separated by {@code ;}, executed on the database by {@link #start(Properties)}. */
    public static final String INIT_SQL_PROPERTY = "derby.initSql";

    /** File the markers are appended to; the path is resolved against the working directory of the JVM that starts. */
    public static final String MARKER_FILE_PROPERTY = "test.bootable.marker.file";

    /** The network server listens on a port this extension picks; with {@link #DEFAULT_PORT} it is a free one. */
    public static final int DEFAULT_PORT = 0;

    public static final String DEFAULT_ADDRESS = "127.0.0.1";

    public static final String DEFAULT_DATABASES_DIR = "target/derby";

    public static final String DEFAULT_DATABASE = "test-bootable";

    public static final String DEFAULT_USER = "app";

    public static final String DEFAULT_PASSWORD = "app";

    /** The SQL state Derby throws when a {@code shutdown=true} connection over DRDA has shut the database down. */
    static final String DRDA_SHUTDOWN_SQL_STATE = "XJ042";

    /** Note on the Derby version the behaviour of the class javadoc was verified against. */
    static final String DERBY_VERSION_NOTE = "10.17.1.0";

    /** How long {@link #start(Properties)} waits for the network server to answer its first ping. */
    static final int STARTUP_TIMEOUT_SECONDS = 30;

    /** The pause between two pings of {@link #awaitServer(NetworkServerControl)}. */
    static final int POLL_INTERVAL_MILLIS = 100;

    static {
        // The service entry of the Derby JAR registers the embedded driver only, and its acceptsURL refuses the
        // network URLs of this extension - the documented Derby practice for the DRDA driver is to load
        // ClientDriver, whose constructor registers it with the DriverManager. Without it, every
        // jdbc:derby://... connection of this extension fails with "No suitable driver".
        try {
            Class.forName("org.apache.derby.jdbc.ClientDriver");
        } catch (ClassNotFoundException ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    private static final Logger _LOGGER = Logger.getLogger(DerbyTestBootableExtension.class.getName());

    /** The DRDA network server of the running database, {@code null} while none is listening. */
    private volatile NetworkServerControl _server;

    /** {@code true} between {@link #start(Properties)} and {@link #stop()}. */
    private final AtomicBoolean _started = new AtomicBoolean();

    /** The address of the endpoint, from {@link #ADDRESS_PROPERTY}. */
    private volatile InetAddress _listenAddress;

    /** The port the server listens on. */
    private volatile int _listenPort;

    /** The directory of the database directories, absolute. */
    private volatile Path _databasesDir;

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

    /**
     * The value {@code derby.system.home} had before {@link #start(Properties)} pointed it at the databases directory,
     * {@code null} when it was unset; {@link #stop()} restores it. The network server resolves the database name of a
     * connection against that property, in the JVM it runs in - this one.
     */
    private volatile String _previousSystemHome;

    /** How often {@link #start(Properties)} was called, however it went. */
    private final AtomicInteger _startCount = new AtomicInteger();

    /** See {@link #write(Properties, String)}: the first marker write recreates the marker file. */
    private final AtomicBoolean _markerFileFresh = new AtomicBoolean();

    /**
     * Starts the database: a server that is already listening is reported and left alone, so calling {@code start()}
     * twice does not put a second listener on the port and does not reset the content of the database.
     * <p>
     * When this method returns, the server listens, the database exists and the statements of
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
                    + " already listening on " + serverUrl());
            return;
        }
        _configuration = properties;
        _database = properties.getProperty(DATABASE_PROPERTY, DEFAULT_DATABASE);
        _user = properties.getProperty(USER_PROPERTY, DEFAULT_USER);
        _password = properties.getProperty(PASSWORD_PROPERTY, DEFAULT_PASSWORD);
        final var port = intProperty(properties, PORT_PROPERTY, DEFAULT_PORT);
        final var initSql = properties.getProperty(INIT_SQL_PROPERTY);
        NetworkServerControl server = null;
        try {
            _listenAddress = InetAddress.getByName(properties.getProperty(ADDRESS_PROPERTY, DEFAULT_ADDRESS));
            _databasesDir = Path.of(properties.getProperty(DATABASES_DIR_PROPERTY, DEFAULT_DATABASES_DIR))
                    .toAbsolutePath();
            Files.createDirectories(_databasesDir);
            _listenPort = port > 0 ? port : freePort(_listenAddress);
            // The network server resolves the database name of a connection against derby.system.home, in the JVM it
            // runs in - this one. stop() restores the previous value.
            _previousSystemHome = System.getProperty("derby.system.home");
            System.setProperty("derby.system.home", _databasesDir.toString());
            server = new NetworkServerControl(_listenAddress, _listenPort);
            server.start(logWriter());
            awaitServer(server);
            _server = server;
            _started.set(true);
            // The server opens the database when the first client asks for it, so the first client is this one: the
            // database is created when it does not exist, the fixture of INIT_SQL_PROPERTY is applied, and a broken
            // configuration fails here instead of in the first test of the deployment.
            final var fixture = openDatabase(initSql);
            write(properties,
                    START_MARKER + " " + getClass().getName() + " startCount=" + startCount + " url=" + serverUrl()
                            + " jdbcUrl=" + jdbcUrl() + " database=" + _database + " user=" + _user + " initStatements="
                            + fixture[0] + " tables=" + fixture[1]);
        } catch (Exception ex) {
            if (server != null) {
                shutdownQuietly(server);
            }
            _server = null;
            _started.set(false);
            restoreSystemHome();
            _LOGGER.log(Level.SEVERE, START_MARKER + " " + getClass().getName() + " cannot listen on port " + port, ex);
            write(properties, START_MARKER + " " + getClass().getName() + " FAILED port=" + port + ' ' + ex);
            throw new IllegalStateException("cannot start the Derby network server on port " + port, ex);
        }
    }

    /**
     * Stops the database: shuts the database of the server down over the network url, so the files are closed and
     * unlocked, and closes the listener, so no JDBC client can connect any more. Repeated calls, and a call that never
     * started a server, are no-ops that only report.
     */
    @Override
    public synchronized void stop() {
        final var server = _server;
        final var properties = _configuration;
        _server = null;
        _started.set(false);
        if (server == null) {
            write(properties, STOP_MARKER + " " + getClass().getName() + " no Derby server was running");
            return;
        }
        final var url = serverUrl();
        shutdownDatabaseQuietly();
        try {
            server.shutdown();
        } catch (Exception ex) {
            // the database is shut down, so the files are unlocked; a listener that will not close is noise, not a
            // test that must fail
            _LOGGER.log(Level.WARNING, STOP_MARKER + " " + getClass().getName() + " cannot close " + url, ex);
        }
        restoreSystemHome();
        write(properties, STOP_MARKER + " " + getClass().getName() + " url=" + url);
    }

    /**
     * A JDBC connection to the running database, as any client gets it: over the network url, as {@link #getUser()}.
     * The caller closes it.
     */
    public Connection connect() throws SQLException {
        requireServer();
        return DriverManager.getConnection(jdbcUrl(), _user, _password);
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
     * The port the server listens on - with {@link #DEFAULT_PORT} configured, the free port this extension picked,
     * which is why a test reads its endpoint here instead of assuming a port.
     */
    public int getListenPort() {
        return _listenPort;
    }

    /** The address of the endpoint of {@link #jdbcUrl()}; the socket is bound to it, not to all interfaces. */
    public InetAddress getListenAddress() {
        return _listenAddress;
    }

    /** The directory of the database directories, absolute. */
    public Path getDatabasesDir() {
        return _databasesDir;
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

    /** The directory of the database files, {@link #getDatabasesDir()} resolved with {@link #getDatabase()}. */
    public Path getDatabaseDir() {
        return _databasesDir.resolve(_database);
    }

    /** The {@code derby://host:port} of the running server, for a log line, a marker or an assertion. */
    public String serverUrl() {
        final var address = _listenAddress;
        return address == null ? "derby://not-started" : "derby://" + address.getHostAddress() + ':' + _listenPort;
    }

    /**
     * The JDBC url a client connects with: {@code jdbc:derby://host:port/<database>}. The url of the database this
     * extension opened; the server resolves the name against the databases directory of the configuration.
     */
    public String jdbcUrl() {
        return "jdbc:" + serverUrl() + '/' + _database;
    }

    private NetworkServerControl requireServer() {
        final var server = _server;
        if (server == null) {
            throw new IllegalStateException(
                    getClass().getSimpleName() + " has no Derby server running; start() it before using it");
        }
        return server;
    }

    /**
     * Opens the database of the running server - creating it when it does not exist - runs the statements of
     * {@link #INIT_SQL_PROPERTY} on it, and counts the tables of its {@code APP} schema: the proof that the database
     * answers, and the content the marker file reports.
     *
     * @return the number of executed statements and the number of tables of the {@code APP} schema
     */
    private int[] openDatabase(final String initSql) throws SQLException {
        var statements = 0;
        try (var connection = DriverManager.getConnection(jdbcUrl() + ";create=true", _user, _password);
                var statement = connection.createStatement()) {
            if (initSql != null && !initSql.isBlank()) {
                for (final var sql : initSql.split(";")) {
                    if (!sql.isBlank()) {
                        statement.execute(sql.trim());
                        statements++;
                    }
                }
            }
            // The catalog of a Derby database: the tables of a schema live in SYS.SYSTABLES, and the name of their
            // schema is only in SYS.SYSSCHEMAS, which the tables point at with their schemaid.
            try (var result = statement.executeQuery(
                    "select count(*) from sys.systables t join sys.sysschemas s on t.schemaid = s.schemaid"
                            + " where s.schemaname = 'APP'")) {
                result.next();
                return new int[] { statements, result.getInt(1) };
            }
        }
    }

    /**
     * Shuts the database down over the network url: Derby answers a {@code shutdown=true} connection with the SQL state
     * {@value #DRDA_SHUTDOWN_SQL_STATE} - the connection throws, and that exception is the success. The files are
     * closed and unlocked, which is what makes them reusable by the next start of a test.
     */
    private void shutdownDatabaseQuietly() {
        try (final var connection = DriverManager.getConnection(jdbcUrl() + ";shutdown=true", _user, _password)) {
            // a connection that does not throw shut nothing down; the server shutdown closes what is left
            final SQLWarning warning = connection.getWarnings();
            if (warning != null) {
                _LOGGER.log(Level.FINE, STOP_MARKER + " " + getClass().getName() + " shutdown reported " + warning);
            }
        } catch (final SQLException ex) {
            if (!DRDA_SHUTDOWN_SQL_STATE.equals(ex.getSQLState())) {
                _LOGGER.log(Level.WARNING, STOP_MARKER + " " + getClass().getName() + " cannot shut " + jdbcUrl()
                        + " down; its listener is closed next", ex);
            }
        }
    }

    /**
     * Waits until the server answers a ping: {@code start()} returns before the listener is necessarily up, so the
     * first ping races the server - the retry loop bridges the gap, and a server that will not come up reports its last
     * failure after {@link #STARTUP_TIMEOUT_SECONDS} instead of hanging.
     */
    private static void awaitServer(final NetworkServerControl server) throws Exception {
        final var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(STARTUP_TIMEOUT_SECONDS);
        Exception last = null;
        while (System.nanoTime() < deadline) {
            try {
                server.ping();
                return;
            } catch (final Exception ex) {
                last = ex;
                try {
                    Thread.sleep(POLL_INTERVAL_MILLIS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
            }
        }
        throw last;
    }

    /**
     * A port of the address that is free at this moment: bound and released again, so the network server can take it.
     * The gap between the two is the price of the DRDA server not reporting the port of a {@code 0} listener - it has
     * no accessor for it, so this extension picks the port instead of asking the operating system.
     */
    private static int freePort(final InetAddress address) throws IOException {
        try (final var socket = new ServerSocket(0, 1, address)) {
            return socket.getLocalPort();
        }
    }

    /**
     * The writer the network server logs its start-up through: its lines go to the log of this extension, so a server
     * that will not start reports why where the failure of {@link #start(Properties)} is looked for.
     */
    private static PrintWriter logWriter() {
        return new PrintWriter(new java.io.Writer() {
            @Override
            public void write(final char[] value, final int offset, final int length) {
                final var text = new String(value, offset, length).strip();
                if (!text.isEmpty()) {
                    _LOGGER.info(text);
                }
            }

            @Override
            public void flush() {
                // every write went to the log already; there is nothing buffered
            }

            @Override
            public void close() {
                // the writer is a log sink; there is nothing to release
            }
        });
    }

    private static void shutdownQuietly(final NetworkServerControl server) {
        try {
            server.shutdown();
        } catch (final Exception ex) {
            _LOGGER.log(Level.WARNING, START_MARKER + " " + DerbyTestBootableExtension.class.getName()
                    + " cannot close a half-started server", ex);
        }
    }

    private void restoreSystemHome() {
        final var previous = _previousSystemHome;
        _previousSystemHome = null;
        if (previous == null) {
            System.clearProperty("derby.system.home");
        } else {
            System.setProperty("derby.system.home", previous);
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
