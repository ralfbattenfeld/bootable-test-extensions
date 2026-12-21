package io.github.ralfbattenfeld.test.bootable.extension;

import org.apache.maven.plugin.MojoExecutionException;
import org.jboss.as.controller.client.ModelControllerClient;
import org.junit.jupiter.api.extension.*;
import org.wildfly.core.launcher.BootableJarCommandBuilder;
import org.wildfly.core.launcher.CommandBuilder;
import org.wildfly.core.launcher.Launcher;
import org.wildfly.plugin.common.StandardOutput;
import org.wildfly.plugin.server.ServerContext;
import org.wildfly.plugin.server.ServerType;
import org.wildfly.plugin.tools.server.ServerManager;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

public class BootableJunit5Runner implements BeforeAllCallback, BeforeEachCallback, AfterAllCallback, AfterEachCallback,
        TestInstancePreConstructCallback, TestInstancePreDestroyCallback, ParameterResolver {

    private static final Logger _LOGGER = Logger.getAnonymousLogger();

    /**
     * The servers this JVM has started, keyed by {@link #serverKey(BootableExtension)}.
     * <p>
     * It replaces the former single AtomicBoolean, which was set once per JVM (per forked test JVM): the first test
     * class started the server and every following class silently skipped its {@code beforeAll} - and after a per-class
     * shutdown that left the later classes without any server at all. A running server is claimed by its key and
     * released by {@code shutdown()}, so each test class gets the server it asked for and shares one that is already
     * running.
     */
    private static final Set<String> _Started = ConcurrentHashMap.newKeySet();

    private ServerManager serverManager;

    /**
     * The {@link WildFlyCli} sessions this runner has injected into the test methods of this class, one per method
     * invocation, closed by {@link #afterEach(ExtensionContext)} - and, as a safety net, by the shutdown callbacks. A
     * test keeps the reference only for the duration of its method; the next method gets a fresh session.
     */
    private final List<WildFlyCli> _resolvedClis = new ArrayList<>();

    static {
        // One-line records by default, but keep a format the caller already set
        // (-Djava.util.logging.SimpleFormatter.format=... on the command line / via the surefire and
        // failsafe systemPropertyVariables of the parent POM); a plain setProperty() used to override it.
        System.setProperty("java.util.logging.SimpleFormatter.format",
                System.getProperty("java.util.logging.SimpleFormatter.format", "%1$tF %1$tT.%1$tL %4$-5s %5$s%6$s%n"));
    }

    @Override
    public void beforeEach(ExtensionContext context) throws Exception {
        _LOGGER.info("beforeEach");
    }

    @Override
    public void beforeAll(ExtensionContext context) throws Exception {
        _LOGGER.info("beforeAll");
        final var testClassOptional = context.getTestClass();
        if (testClassOptional.isPresent()) {
            var bootableExtensionsArray = testClassOptional.get().getAnnotationsByType(BootableExtensions.class);
            int maxWaitTime = -1;
            for (BootableExtensions extensions : bootableExtensionsArray) {
                for (BootableExtension bootableExtension : extensions.value()) {
                    if (BootableExtension.TestLifeCycle.BeforeAll == bootableExtension.boundTo()) {
                        final var key = serverKey(bootableExtension);
                        if (!_Started.add(key)) {
                            _LOGGER.info("Server of an earlier test class is still running, not started again: " + key);
                            continue;
                        }
                        final var startTime = System.currentTimeMillis();
                        try {
                            // a stale JAR is rebuilt before the start, on request only (rebuild attribute or the
                            // bootable.rebuild property): the check runs once per JAR and is a no-op when fresh
                            BootableJarRebuild.rebuildIfRequested(bootableExtension.bootableJar(),
                                    bootableExtension.rebuild());
                            if (bootableExtension.shutdownIfStarted()) {
                                shutdown(bootableExtension);
                            }
                            if (bootableExtension.isParallel() && maxWaitTime < bootableExtension.startupTimeout()) {
                                maxWaitTime = bootableExtension.startupTimeout();
                            }
                            final var serverCtx = startServer(ServerType.STANDALONE, bootableExtension);
                            if (bootableExtension.isReloading() && !bootableExtension.isParallel()) {
                                TimeUnit.MILLISECONDS.sleep(2000);
                                if (serverCtx.process().isAlive()) {
                                    final var alreadyWaited = System.currentTimeMillis() - startTime;
                                    final Long remaining = (bootableExtension.startupTimeout() * 1000L) - alreadyWaited;
                                    if (remaining > 0) {
                                        _LOGGER.info("Waiting for server startup: " + remaining + "[ms]");
                                        TimeUnit.MILLISECONDS.sleep(remaining);
                                    }
                                }
                            }
                        } catch (Exception | Error ex) {
                            // no server is running for this key, let the next test class claim it
                            _Started.remove(key);
                            throw ex;
                        }
                    }
                }
            }
            if (maxWaitTime > 0) {
                _LOGGER.info("Waiting for overall startup time ...");
                TimeUnit.SECONDS.sleep(maxWaitTime);
                _LOGGER.info("Waiting for overall startup time done");
            }
            // A bare @BootableExtension on the class registers this extension too, but only
            // @BootableExtensions entries are started here: such a server is started by the test itself
            // and is shut down by shutdownServers(ExtensionContext, TestLifeCycle).
        }
    }

    @Override
    public void afterEach(ExtensionContext context) throws Exception {
        _LOGGER.info("afterEach");
        closeResolvedClis();
    }

    /**
     * Stops the servers that {@link #beforeAll(ExtensionContext)} started for this test class
     * ({@code boundTo = BeforeAll}), in the reverse of the start order.
     * <p>
     * This is the counterpart of the per-class start; {@code TestInstancePreDestroyCallback} cannot be that counterpart
     * because with the default PER_METHOD test lifecycle it fires after <em>every</em> test method, which would stop a
     * per-class server after the first test.
     */
    @Override
    public void afterAll(ExtensionContext context) throws Exception {
        _LOGGER.info("afterAll");
        closeResolvedClis();
        shutdownServers(context, BootableExtension.TestLifeCycle.BeforeAll);
    }

    @Override
    public void preConstructTestInstance(TestInstanceFactoryContext factoryContext, ExtensionContext context)
            throws Exception {
        _LOGGER.info("preConstructTestInstance");
    }

    /**
     * Stops the servers bound to {@code boundTo = AfterAll} on the teardown of the test instance, in the reverse of the
     * declaration order. Such servers are not started by {@link #beforeAll(ExtensionContext)}; they are started by the
     * test itself. The shutdown is idempotent, so {@code afterAll} stops what is left of them.
     */
    @Override
    public void preDestroyTestInstance(ExtensionContext context) throws Exception {
        _LOGGER.info("preDestroyTestInstance");
        closeResolvedClis();
        shutdownServers(context, BootableExtension.TestLifeCycle.AfterAll);
    }

    /**
     * Closes and forgets the {@link WildFlyCli} sessions injected into the test methods of this class. afterEach runs
     * after every method (passed or failed), so a session never outlives the method that received it; the calls from
     * afterAll and preDestroyTestInstance only sweep what a lifecycle without afterEach could have left behind.
     */
    private void closeResolvedClis() {
        for (final var cli : _resolvedClis) {
            cli.close();
        }
        _resolvedClis.clear();
    }

    /**
     * Resolves the {@link WildFlyCli} parameters of the test methods: an instance connected to the management interface
     * of the one server the test class describes with {@code @BootableExtension(s)}. Which server that is is decided by
     * the annotation, not by the test: a class describing more than one server (more than one distinct management port)
     * cannot be resolved and fails with a message that says so - such a test opens its own sessions with
     * {@code new WildFlyCli(host, port)} instead.
     */
    @Override
    public boolean supportsParameter(ParameterContext parameterContext, ExtensionContext context) {
        return WildFlyCli.class.equals(parameterContext.getParameter().getType());
    }

    @Override
    public WildFlyCli resolveParameter(ParameterContext parameterContext, ExtensionContext context)
            throws WildFlyCliException {
        final var ports = managementPortsOfTest(context);
        if (ports.size() != 1) {
            throw new IllegalStateException(String.format(
                    "A WildFlyCli parameter can only be injected when the test class describes exactly one server "
                            + "(one distinct @BootableExtension managementPort), but it describes %d: %s. "
                            + "Open the sessions of a multi-server test with new WildFlyCli(host, port) instead.",
                    ports.size(), ports));
        }
        final var cli = new WildFlyCli("localhost", ports.iterator().next());
        _resolvedClis.add(cli);
        return cli;
    }

    /**
     * The distinct management ports the test class describes: the {@code @BootableExtensions} entries plus the bare
     * {@code @BootableExtension} annotations, the same sources the start-up and the shutdown read.
     */
    private static Set<Integer> managementPortsOfTest(ExtensionContext context) {
        final var ports = new LinkedHashSet<Integer>();
        final var testClassOptional = context.getTestClass();
        if (testClassOptional.isEmpty()) {
            return ports;
        }
        for (final var extensions : testClassOptional.get().getAnnotationsByType(BootableExtensions.class)) {
            for (final var bootableExtension : extensions.value()) {
                ports.add(bootableExtension.managementPort());
            }
        }
        for (final var bootableExtension : testClassOptional.get().getAnnotationsByType(BootableExtension.class)) {
            ports.add(bootableExtension.managementPort());
        }
        return ports;
    }

    /**
     * Shuts down the servers of the test class that are bound to the given life cycle, in the reverse declaration
     * order, and releases them in {@code _Started} so a following test class can start its own server.
     */
    private void shutdownServers(ExtensionContext context, BootableExtension.TestLifeCycle boundTo) throws Exception {
        final var testClassOptional = context.getTestClass();
        if (testClassOptional.isEmpty()) {
            return;
        }
        var bootableExtensionsArray = testClassOptional.get().getAnnotationsByType(BootableExtensions.class);
        for (var e = bootableExtensionsArray.length - 1; e >= 0; e--) {
            var values = bootableExtensionsArray[e].value();
            for (var i = values.length - 1; i >= 0; i--) {
                if (values[i].boundTo() == boundTo) {
                    shutdown(values[i]);
                }
            }
        }
        var bootableExtensionArray = testClassOptional.get().getAnnotationsByType(BootableExtension.class);
        for (var i = bootableExtensionArray.length - 1; i >= 0; i--) {
            if (bootableExtensionArray[i].boundTo() == boundTo) {
                shutdown(bootableExtensionArray[i]);
            }
        }
    }

    /** Identifies the server an annotation describes: the same JAR, install dir and management port. */
    private static String serverKey(BootableExtension bootableExtension) {
        return bootableExtension.bootableJar() + '|' + bootableExtension.installDir() + '|'
                + bootableExtension.managementPort();
    }

    protected StandardOutput standardOutput() throws IOException {
        return StandardOutput.parse(null, false);
    }

    protected Path getServerHome() throws Exception {
        return null;
    }

    protected ModelControllerClient createClient(final int port) throws NumberFormatException, UnknownHostException {
        return ModelControllerClient.Factory.create(InetAddress.getByName("localhost"), port);
    }

    protected ServerContext startServer(final ServerType serverType, BootableExtension extension) throws Exception {
        _LOGGER.info("Starting Server with:");
        _LOGGER.info("  bindAddress       : " + extension.bindAddress());
        _LOGGER.info("  bootableJar       : " + extension.bootableJar());
        _LOGGER.info("  cliScript         : " + extension.cliScript());
        _LOGGER.info("  debugPort         : " + extension.debugPort());
        _LOGGER.info("  installDir        : " + extension.installDir());
        _LOGGER.info("  jvmArgs           : " + extension.jvmArgs());
        _LOGGER.info("  portOffset        : " + extension.portOffset());
        _LOGGER.info("  propertiesFile    : " + extension.propertiesFile());
        _LOGGER.info("  startupTimeout    : " + extension.startupTimeout());
        _LOGGER.info("  shutdownTimeout   : " + extension.shutdownTimeout());
        _LOGGER.info("  skipShutdown      : " + extension.skipShutdown());
        _LOGGER.info("  rebuild           : " + extension.rebuild());
        _LOGGER.info("  continueIfStarted : " + extension.continueIfStarted());
        try {
            final var out = standardOutput();
            try (var client = createClient(extension.managementPort())) {
                if (ServerManager.isRunning(client)) {
                    if (extension.continueIfStarted()) {
                        final var serverManager = ServerManager.builder().client(client).build()
                                .get(extension.startupTimeout(), TimeUnit.SECONDS);
                        serverManager.waitFor(extension.startupTimeout(), TimeUnit.SECONDS);
                    } else {
                        throw new MojoExecutionException(String.format("%s server is already running?", serverType));
                    }
                }
                final var commandBuilder = getCommandBuilder(extension);
                _LOGGER.info(String.format("%s server is starting up.", serverType));
                final var launcher = Launcher.of(commandBuilder).setRedirectErrorStream(true);
                out.getRedirect().ifPresent(launcher::redirectOutput);
                final var process = launcher.launch();
                if (serverType == ServerType.DOMAIN) {
                    serverManager = ServerManager.builder().process(process).client(client).domain();
                } else {
                    serverManager = ServerManager.builder().process(process).client(client).standalone();
                }
                // Note that if this thread is started and no shutdown goal is executed this
                // stop the stdout and stderr
                // from being logged any longer. The user was warned in the documentation.
                out.startConsumer(process);
                if (!serverManager.waitFor(extension.startupTimeout(), TimeUnit.SECONDS)) {
                    throw new MojoExecutionException(
                            String.format("Server failed to start in %s seconds.", extension.startupTimeout()));
                }
                if (!process.isAlive()) {
                    throw new MojoExecutionException(
                            "The process has been terminated before the start goal has completed.");
                }
                return new ServerContext() {

                    @Override
                    public Process process() {
                        return process;
                    }

                    @Override
                    public CommandBuilder commandBuilder() {
                        return commandBuilder;
                    }

                    @Override
                    public Path jbossHome() {
                        return Paths.get(extension.installDir());
                    }

                };
            } catch (Exception ex) {
                _LOGGER.info(ex.getMessage());
                throw ex;
            }
        } catch (Exception ex) {
            throw ex;
        }
    }

    /**
     * Stops the server the annotation describes, if it is running; stopping an already stopped server is a no-op, so
     * calling this repeatedly is safe.
     * <p>
     * <em>When</em> a server is stopped is decided by the caller: the runner stops {@code boundTo = BeforeAll} servers
     * in {@code afterAll} and {@code boundTo = AfterAll} ones on the teardown of the test instance. The {@code boundTo}
     * filter used to live in this method, which is why the servers started in {@code beforeAll} were never stopped at
     * all.
     * <p>
     * {@code skipShutdown} leaves the server running, for the next test class to reuse.
     */
    public void shutdown(BootableExtension bootableExtension) throws Exception {
        if (bootableExtension.skipShutdown()) {
            _LOGGER.info("Server shutdown skipped (skipShutdown): " + bootableExtension.bootableJar());
            return;
        }
        _LOGGER.info("Server shutdown: " + bootableExtension.bootableJar());
        try (var client = createClient(bootableExtension.managementPort())) {
            if (ServerManager.isRunning(client)) {
                final var serverManager = ServerManager.builder().client(client).build()
                        .get(bootableExtension.startupTimeout(), TimeUnit.SECONDS);
                serverManager.shutdown();
                try {
                    TimeUnit.SECONDS.sleep(bootableExtension.shutdownTimeout());
                } catch (InterruptedException ignore) {
                    _LOGGER.log(Level.FINER, ignore.getMessage(), ignore);
                }
            }
        } catch (IOException e) {
            throw new Exception(
                    String.format("Please make sure a server is running before executing goal " + "%s. Reason: %s",
                            goal(), e.getMessage()),
                    e);
        } catch (Exception e) {
            throw new Exception(String.format("Could not execute goal %s. Reason: %s", goal(), e.getMessage()), e);
        }
        // The server is gone: hand the slot over to the next test class.
        _Started.remove(serverKey(bootableExtension));
    }

    public String goal() {
        return "shutdown";
    }

    private CommandBuilder getCommandBuilder(BootableExtension extension) {
        final var bootableJarPath = Paths.get(extension.bootableJar());
        final var installDirPath = Paths.get(extension.installDir());
        final var builder = BootableJarCommandBuilder.of(bootableJarPath).setInstallDir(installDirPath);
        if (!extension.javaHome().isEmpty()) {
            builder.setJavaHome(Paths.get(extension.javaHome()));
        }
        if (extension.portOffset() != 0) {
            builder.addServerArgument("-Djboss.socket.binding.port-offset=" + extension.portOffset());
        }
        if (!extension.cliScript().isEmpty()) {
            builder.addServerArgument("--cli-script=" + extension.cliScript());
        }
        if (!extension.propertiesFile().isEmpty()) {
            builder.addServerArgument("--properties=" + extension.propertiesFile());
        }
        if (!extension.deployment().isEmpty()) {
            builder.addServerArgument("--deployment=" + extension.deployment());
        }
        if (!extension.bindAddress().isEmpty()) {
            builder.setBindAddressHint(extension.bindAddress());
        }
        if (extension.debugPort() != 0) {
            builder.setDebug(false, extension.debugPort());
        }
        // one JVM argument per token: addJavaOption(String) passes its argument through as a single argument,
        // which would swallow every -D after the first into the value of the first one
        final var javaOptions = JavaOptions.split(extension.jvmArgs());
        if (!javaOptions.isEmpty()) {
            builder.setJavaOptions(javaOptions);
        }
        return builder;
    }

}
