package io.github.ralfbattenfeld.test.bootable.library.apacheds;

import io.github.ralfbattenfeld.test.bootable.extension.api.ITestBootableExtension;

import jakarta.enterprise.context.ApplicationScoped;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Hashtable;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

import javax.naming.Context;
import javax.naming.directory.InitialDirContext;

import org.apache.directory.api.ldap.codec.api.LdapApiServiceFactory;
import org.apache.directory.api.ldap.codec.standalone.StandaloneLdapApiService;
import org.apache.directory.api.ldap.model.constants.SchemaConstants;
import org.apache.directory.api.ldap.model.ldif.LdifEntry;
import org.apache.directory.api.ldap.model.ldif.LdifReader;
import org.apache.directory.api.ldap.model.name.Dn;
import org.apache.directory.api.ldap.model.name.Rdn;
import org.apache.directory.api.ldap.model.schema.SchemaManager;
import org.apache.directory.api.ldap.schema.loader.JarLdifSchemaLoader;
import org.apache.directory.api.ldap.schema.manager.impl.DefaultSchemaManager;
import org.apache.directory.server.core.DefaultDirectoryService;
import org.apache.directory.server.core.api.DirectoryService;
import org.apache.directory.server.core.api.InstanceLayout;
import org.apache.directory.server.core.partition.impl.avl.AvlPartition;
import org.apache.directory.server.core.shared.DefaultDnFactory;
import org.apache.directory.server.configuration.ApacheDS;
import org.apache.directory.server.ldap.LdapServer;
import org.apache.directory.server.protocol.shared.transport.AbstractTransport;
import org.apache.directory.server.protocol.shared.transport.TcpTransport;

/**
 * ApacheDS {@link ITestBootableExtension}: {@code start()} launches an ApacheDS directory server - a real LDAP server,
 * in the JVM, with no external process and nothing to install - and {@code stop()} shuts it down again. A test of a
 * bootable JAR deployment therefore gets an LDAP endpoint whose lifetime is exactly the lifetime of the server it
 * tests: the extension is started when the deployment is validated and stopped when it shuts down, so the LDAP port is
 * open for the tests and closed by the shutdown, without any test-side start/stop code.
 * <p>
 * Every {@code start()} and {@code stop()} writes a line to the log and - when the configuration names a marker file -
 * appends that line to the file, which is what survives a shutdown: a bootable JAR removes its install directory,
 * {@code server.log} included, when its JVM exits. The marker is the report of the effective configuration
 * ({@value #START_MARKER} carries the LDAP URL, the base DN and the bind DN), so a test asserts on what the server it
 * is talking to really uses.
 * <p>
 * Configuration keys, read from the {@code Properties} {@code start()} receives - when the CDI extension of the
 * {@code test-bootable-extension-cdi} module starts this extension, that is the system properties of the server JVM,
 * each under its own name and once more with the {@code test.bootable.} prefix stripped. So a test configures the
 * server with
 * {@code @BootableExtension(jvmArgs = "-Dtest.bootable.apacheds.port=1636 -Dtest.bootable.apacheds.baseDn=dc=acme")}:
 * <ul>
 * <li>{@value #PORT_PROPERTY} - the port to listen on, {@value #DEFAULT_PORT} (the default) lets the operating system
 * pick a free one; read it back with {@link #getListenPort()},</li>
 * <li>{@value #BASE_DN_PROPERTY} - the base DN of the directory, {@value #DEFAULT_BASE_DN} by default,</li>
 * <li>{@value #BIND_DN_PROPERTY} / {@value #BIND_PASSWORD_PROPERTY} - the credentials {@link #connect()} binds with,
 * {@value #DEFAULT_BIND_DN} / {@value #DEFAULT_BIND_PASSWORD} by default,</li>
 * <li>{@value #LDIF_PROPERTY} - an LDIF file loaded into the directory before it starts listening,</li>
 * <li>{@value #MARKER_FILE_PROPERTY} - the file the markers are appended to; the path is resolved against the working
 * directory of the server JVM, the module base directory of the tests.</li>
 * </ul>
 * <p>
 * The directory starts with an entry for the configured base DN itself (an RDN of {@code dc=}, {@code o=}, {@code ou=}
 * or {@code c=}), which is what makes a search of the base DN succeed: the ApacheDS server registers the base DN as a
 * suffix, creates no entry for it and refuses any entry above that suffix. The {@value #LDIF_PROPERTY} of the
 * configuration adds the entries a test works on: it is read into the directory after that base DN entry, so it holds
 * the entries below the base DN (an entry of the base DN itself would collide with the synthesised one).
 * <p>
 * In a deployment: this class is {@code @ApplicationScoped} and the module JAR carries a {@code beans.xml}, so a
 * deployment that contains it makes it a bean and {@code TestBootableCdiExtension} of the
 * {@code test-bootable-extension-cdi} module - which discovers every bean implementing the API - starts it when the
 * deployment is validated and stops it when the deployment shuts down. Keep {@code LoggingTestBootableExtension} of
 * that module next to it to watch the CDI lifecycle itself.
 */
@ApplicationScoped
public class ApacheDsTestBootableExtension implements ITestBootableExtension {

    /** Written by {@link #start(Properties)}; carries the URL, the base DN and the bind DN in effect. */
    public static final String START_MARKER = "TEST-BOOTABLE-APACHEDS-STARTED";

    /** Written by {@link #stop()}. */
    public static final String STOP_MARKER = "TEST-BOOTABLE-APACHEDS-STOPPED";

    /**
     * Address the listener binds to. The loopback address, not a wildcard: the LDAP server of a test serves the tests
     * of its own host and nothing on the network.
     */
    public static final String LISTEN_ADDRESS = "127.0.0.1";

    /** Port to listen on; see {@link #start(Properties)}. */
    public static final String PORT_PROPERTY = "apacheds.port";

    /** Base DN of the directory; see {@link #start(Properties)}. */
    public static final String BASE_DN_PROPERTY = "apacheds.baseDn";

    /** Bind DN the tests use; see {@link #start(Properties)}. */
    public static final String BIND_DN_PROPERTY = "apacheds.bindDn";

    /** Password of {@link #BIND_DN_PROPERTY}; see {@link #start(Properties)}. */
    public static final String BIND_PASSWORD_PROPERTY = "apacheds.bindPassword";

    /** LDIF file loaded into the directory; see {@link #start(Properties)}. */
    public static final String LDIF_PROPERTY = "apacheds.ldif";

    /**
     * File the markers are appended to. Same key as in {@code LoggingTestBootableExtension} of the CDI module: one
     * {@code jvmArgs} string configures both extensions, and the file then shows the whole start/stop sequence.
     */
    public static final String MARKER_FILE_PROPERTY = "test.bootable.marker.file";

    /** Letting the operating system pick the port is the default: a fixed port collides as soon as two builds run. */
    public static final int DEFAULT_PORT = 0;

    /** Base DN used when the configuration names none. */
    public static final String DEFAULT_BASE_DN = "dc=bootable,dc=apacheds,dc=test";

    /** Bind DN used when the configuration names none. */
    public static final String DEFAULT_BIND_DN = "uid=admin,dc=bootable,dc=apacheds,dc=test";

    /** Bind password used when the configuration names none. */
    public static final String DEFAULT_BIND_PASSWORD = "admin";

    private static final Logger _LOGGER = Logger.getLogger(ApacheDsTestBootableExtension.class.getName());

    /**
     * Structural object class of the entry of a base DN, by RDN attribute of that DN: the ApacheDS server registers the
     * base DN as a suffix and creates no entry for it, so the entry of the base DN is synthesised from one of these
     * classes (each of them requires exactly its RDN attribute, which the DN already provides). A base DN built from
     * anything else - {@code uid=}, a multi-valued RDN - gets no synthesised entry; the {@value #LDIF_PROPERTY} of the
     * configuration has to provide it.
     */
    private static final Map<String, String> STRUCTURAL_CLASS_OF_RDN = Map.of("dc", "domain", "o", "organization", "ou",
            "organizationalUnit", "c", "country");

    /** The running ApacheDS server, {@code null} between {@code stop()} and the next {@code start()}. */
    private volatile ApacheDS _apacheDs;

    /** The directory service behind the running server, for the assertions a bound connection cannot do. */
    private volatile DirectoryService _directoryService;

    private volatile boolean _started;

    private volatile String _baseDn = DEFAULT_BASE_DN;

    private volatile String _bindDn = DEFAULT_BIND_DN;

    private volatile String _bindPassword = DEFAULT_BIND_PASSWORD;

    private volatile int _listenPort;

    private volatile InetAddress _listenAddress;

    /** The instance directory ApacheDS uses for its data, recreated on every start. */
    private volatile Path _instanceDirectory;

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
     * Starts the directory server: a server that is already listening is reported and left alone, so calling
     * {@code start()} twice does not put a second listener on the port and does not reset the content of the directory.
     *
     * @throws IllegalStateException
     *             when the server cannot listen, e.g. because a fixed port is taken; the CDI extension records the
     *             failure as a start failure of this extension
     */
    @Override
    public synchronized void start(final Properties properties) {
        final var startCount = _startCount.incrementAndGet();
        // The codec service singleton the LdapServer resolves from is normally registered by the OSGi container;
        // outside it the extension initializes the standalone implementation.
        if (LdapApiServiceFactory.getService() == null) {
            LdapApiServiceFactory.initialize(new StandaloneLdapApiService());
        }
        if (_apacheDs != null) {
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount
                    + " already listening on " + url());
            return;
        }
        _configuration = properties;
        _baseDn = properties.getProperty(BASE_DN_PROPERTY, DEFAULT_BASE_DN);
        _bindDn = properties.getProperty(BIND_DN_PROPERTY, DEFAULT_BIND_DN);
        _bindPassword = properties.getProperty(BIND_PASSWORD_PROPERTY, DEFAULT_BIND_PASSWORD);
        final var port = intProperty(properties, PORT_PROPERTY, DEFAULT_PORT);
        final var ldif = properties.getProperty(LDIF_PROPERTY);
        ApacheDS apacheDs = null;
        DirectoryService directoryService = null;
        try {
            // Create a fresh instance directory for every start: the server writes its data there, and a
            // leftover from a previous start would otherwise confuse the partition setup.
            _instanceDirectory = Files.createTempDirectory("apacheds-instance-");
            final var instanceLayout = new InstanceLayout(_instanceDirectory.toFile());

            // Build the SchemaManager directly from the LDIF files of the api-ldap-schema-data JAR
            // (the Jar loader reads them from the classpath), so that the DnFactory and the partitions
            // can be created with a fully working schema - no extraction, no work dir.
            final SchemaManager schemaManager = new DefaultSchemaManager(new JarLdifSchemaLoader());
            schemaManager.loadAllEnabled();
            // initialize() resolves the registries (syntaxes, comparators, attribute types, ...) and sets the
            // well-known AttributeType references (objectClassAT and friends) the model classes use.
            schemaManager.initialize();

            directoryService = new DefaultDirectoryService();
            directoryService.setInstanceLayout(instanceLayout);
            directoryService.setSchemaManager(schemaManager);
            directoryService.setDnFactory(new DefaultDnFactory(schemaManager, Rdn.EQUAL));
            directoryService.setShutdownHookEnabled(true);

            // The system partition (ou=system) holds the admin user; ApacheDS creates it automatically
            // when the directory service starts.
            final var systemPartition = new AvlPartition(schemaManager);
            systemPartition.setId("system");
            systemPartition.setSuffixDn(new Dn(schemaManager, "ou=system"));
            directoryService.setSystemPartition(systemPartition);

            // The data partition holds the test directory content.
            final var dataPartition = new AvlPartition(schemaManager);
            dataPartition.setId("bootable");
            dataPartition.setSuffixDn(new Dn(schemaManager, _baseDn));
            directoryService.addPartition(dataPartition);

            final var ldapServer = new LdapServer();
            ldapServer.setDirectoryService(directoryService);
            ldapServer.setTransports(new TcpTransport(LISTEN_ADDRESS, port));

            apacheDs = new ApacheDS(ldapServer);
            apacheDs.startup();

            // The server bootstrap creates uid=admin,ou=system with password 'secret' automatically; the
            // extension adds the configured admin DN so the test can bind with the configured credentials.
            addAdminEntry(directoryService, schemaManager, _bindDn, _bindPassword);

            // Create the base DN entry, so that a search of the base DN succeeds.
            final var baseEntry = addBaseDnEntry(directoryService, schemaManager, _baseDn);
            // Load the LDIF file, if configured.
            if (ldif != null && !ldif.isBlank()) {
                loadLdif(directoryService, ldif);
            }

            _listenAddress = InetAddress.getByName(LISTEN_ADDRESS);
            _listenPort = ((AbstractTransport) ldapServer.getTransports()[0]).getPort();
            _apacheDs = apacheDs;
            _directoryService = directoryService;
            _started = true;
            write(properties, START_MARKER + " " + getClass().getName() + " startCount=" + startCount + " url=" + url()
                    + " baseDn=" + _baseDn + " bindDn=" + _bindDn + " baseEntryAdded=" + baseEntry);
        } catch (Exception ex) {
            if (apacheDs != null) {
                try {
                    apacheDs.shutdown();
                } catch (Exception e) {
                    // best effort
                }
            }
            _apacheDs = null;
            _directoryService = null;
            _started = false;
            _LOGGER.log(Level.SEVERE, START_MARKER + " " + getClass().getName() + " cannot listen on port " + port, ex);
            write(properties, START_MARKER + " " + getClass().getName() + " FAILED port=" + port + ' ' + ex);
            throw new IllegalStateException("cannot start the ApacheDS server on port " + port, ex);
        }
    }

    /**
     * Shuts the server down: closes the listener, unbinds the open connections and purges the in-memory database.
     * Repeated calls, and a call that never started a server, are no-ops that only report.
     */
    @Override
    public synchronized void stop() {
        final var apacheDs = _apacheDs;
        final var properties = _configuration;
        _apacheDs = null;
        _directoryService = null;
        _started = false;
        _listenAddress = null;
        _listenPort = 0;
        _baseDn = DEFAULT_BASE_DN;
        _bindDn = DEFAULT_BIND_DN;
        _bindPassword = DEFAULT_BIND_PASSWORD;
        if (apacheDs == null) {
            write(properties, STOP_MARKER + " " + getClass().getName() + " no ApacheDS server was listening");
            return;
        }
        final var url = url();
        try {
            apacheDs.shutdown();
        } catch (Exception ex) {
            _LOGGER.log(Level.WARNING, STOP_MARKER + " " + getClass().getName() + " shutdown failed", ex);
        }
        // Clean up the instance directory.
        final var instanceDir = _instanceDirectory;
        if (instanceDir != null) {
            try {
                deleteDirectory(instanceDir.toFile());
            } catch (Exception ex) {
                _LOGGER.log(Level.WARNING, "cannot delete instance directory " + instanceDir, ex);
            }
        }
        write(properties, STOP_MARKER + " " + getClass().getName() + " url=" + url);
    }

    /**
     * A JNDI context to the running server, bound with {@link #getBindDn()} and {@link #getBindPassword()}: the
     * shortest way for a test to talk LDAP to the deployment it runs in. The caller closes it.
     */
    public InitialDirContext connect() throws Exception {
        requireServer();
        final var env = new Hashtable<String, String>();
        env.put(Context.INITIAL_CONTEXT_FACTORY, "com.sun.jndi.ldap.LdapCtxFactory");
        env.put(Context.PROVIDER_URL, "ldap://" + _listenAddress.getHostAddress() + ':' + _listenPort);
        env.put(Context.SECURITY_AUTHENTICATION, "simple");
        env.put(Context.SECURITY_PRINCIPAL, _bindDn);
        env.put(Context.SECURITY_CREDENTIALS, _bindPassword);
        return new InitialDirContext(env);
    }

    /**
     * The running directory service, for the assertions a bound connection cannot do:
     * {@link DirectoryService#getEntry(Dn)}, and the direct {@code add()} of fixture data.
     */
    public DirectoryService directoryService() {
        return requireDirectoryService();
    }

    /** {@code true} between {@code start()} and {@code stop()}. */
    public boolean isStarted() {
        return _started;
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

    /** The address the server listens on. */
    public InetAddress getListenAddress() {
        return _listenAddress;
    }

    /** The base DN in effect, {@link #DEFAULT_BASE_DN} when the configuration named none. */
    public String getBaseDn() {
        return _baseDn;
    }

    /** The bind DN in effect. */
    public String getBindDn() {
        return _bindDn;
    }

    /** The password of {@link #getBindDn()}. */
    public String getBindPassword() {
        return _bindPassword;
    }

    /** The {@code ldap://host:port} of the running server, for a log line, a marker or an assertion. */
    public String url() {
        final var address = _listenAddress;
        return address == null ? "ldap://not-started" : "ldap://" + address.getHostAddress() + ':' + _listenPort;
    }

    private ApacheDS requireServer() {
        final var apacheDs = _apacheDs;
        if (apacheDs == null) {
            throw new IllegalStateException(
                    getClass().getSimpleName() + " has no ApacheDS server running; start() it before using it");
        }
        return apacheDs;
    }

    private DirectoryService requireDirectoryService() {
        final var directoryService = _directoryService;
        if (directoryService == null) {
            throw new IllegalStateException(
                    getClass().getSimpleName() + " has no ApacheDS server running; start() it before using it");
        }
        return directoryService;
    }

    /**
     * Creates the entry the tests bind with: the configured bind DN with the configured password, through the admin
     * session (which needs no auth and no access control of its own). The entry is skipped when it exists already -
     * an LDIF of the configuration that carries it wins.
     */
    private static void addAdminEntry(final DirectoryService directoryService, final SchemaManager schemaManager,
            final String bindDn, final String password) throws Exception {
        final var adminDn = new Dn(schemaManager, bindDn);
        if (directoryService.getAdminSession().hasEntry(adminDn)) {
            return;
        }
        // the RDN of the bind DN is its leftmost component
        final var separator = bindDn.indexOf(',');
        final var rdn = bindDn.substring(0, separator < 0 ? bindDn.length() : separator).trim();
        final var equals = rdn.indexOf('=');
        final var entry = directoryService.newEntry(adminDn);
        entry.add(SchemaConstants.OBJECT_CLASS_AT, "top");
        entry.add(SchemaConstants.OBJECT_CLASS_AT, "uidObject");
        entry.add(rdn.substring(0, equals).trim(), rdn.substring(equals + 1).trim());
        entry.add("userPassword", password.getBytes(StandardCharsets.UTF_8));
        directoryService.getAdminSession().add(entry);
    }

    /**
     * Creates the entry of the base DN itself, unless it is already in the directory (the entries of the
     * {@value #LDIF_PROPERTY} win) or its RDN has no entry shape known from {@link #STRUCTURAL_CLASS_OF_RDN}. The
     * ApacheDS server registers the base DN as a suffix and creates no entry for it, so without this one the first
     * thing every LDAP test does - search the base DN - finds nothing. No ancestor of the base DN is created: the
     * suffix is the top of the tree, and the server refuses an entry above it ("not within any of the base DNs").
     *
     * @return {@code 1} when the entry was created, {@code 0} when it was there already or could not be synthesised
     */
    private static int addBaseDnEntry(final DirectoryService directoryService, final SchemaManager schemaManager,
            final String baseDn) throws Exception {
        // the RDN of the base DN is its leftmost component; everything above it is outside the suffix of the server
        final var separator = baseDn.indexOf(',');
        final var rdn = baseDn.substring(0, separator < 0 ? baseDn.length() : separator).trim();
        final var equals = rdn.indexOf('=');
        if (equals < 1 || rdn.indexOf('+') >= 0) {
            _LOGGER.warning("no entry created for " + baseDn + ": a malformed or multi-valued RDN is not synthesised, "
                    + "provide the entry in the " + LDIF_PROPERTY + " of the configuration");
            return 0;
        }
        final var attribute = rdn.substring(0, equals).trim().toLowerCase(Locale.ROOT);
        final var structuralClass = STRUCTURAL_CLASS_OF_RDN.get(attribute);
        if (structuralClass == null) {
            _LOGGER.warning(
                    "no entry created for " + baseDn + ": no structural object class known for the RDN attribute "
                            + attribute + ", provide the entry in the " + LDIF_PROPERTY + " of the configuration");
            return 0;
        }
        // the value of the structural class' required attribute is the value of the RDN itself
        final var entry = directoryService.newEntry(new Dn(schemaManager, baseDn));
        entry.add(SchemaConstants.OBJECT_CLASS_AT, "top");
        entry.add(SchemaConstants.OBJECT_CLASS_AT, structuralClass);
        entry.add(attribute, rdn.substring(equals + 1).trim());
        directoryService.getAdminSession().add(entry);
        return 1;
    }

    /**
     * Loads the LDIF file into the directory: reads it with the {@link LdifReader} of the API model and adds every
     * entry through the admin session, which needs no auth and no access control setup of its own.
     */
    private static void loadLdif(final DirectoryService directoryService, final String ldifPath) throws Exception {
        final var ldifFile = new java.io.File(ldifPath);
        if (!ldifFile.exists()) {
            throw new IOException("LDIF file not found: " + ldifPath);
        }
        try (final var reader = new LdifReader(ldifFile)) {
            for (final LdifEntry ldifEntry : reader) {
                directoryService.getAdminSession().add(ldifEntry.getEntry());
            }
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
            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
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

    /** Recursively deletes a directory. */
    private static void deleteDirectory(final java.io.File directory) {
        if (directory.isDirectory()) {
            final var files = directory.listFiles();
            if (files != null) {
                for (final var file : files) {
                    deleteDirectory(file);
                }
            }
        }
        directory.delete();
    }
}
