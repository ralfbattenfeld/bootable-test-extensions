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
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

public class BootableJunit5Runner implements BeforeAllCallback, BeforeEachCallback, AfterAllCallback, AfterEachCallback, TestInstancePreConstructCallback, TestInstancePreDestroyCallback {

    private static final Logger _LOGGER = Logger.getAnonymousLogger();

//    private static final int _MANAGEMENT_PORT = 9990;

    private static final AtomicBoolean _Initialized = new AtomicBoolean();

    private Map<String, String> env;

    private ServerManager serverManager;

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
        if (_Initialized.compareAndSet(false, true)) {
            _LOGGER.info("beforeAll");
            final var testClassOptional = context.getTestClass();
            if (testClassOptional.isPresent()) {
                var bootableExtensionsArray = context.getTestClass().get().getAnnotationsByType(BootableExtensions.class);
                int maxWaitTime = -1;
                for (BootableExtensions extensions : bootableExtensionsArray) {
                    for (BootableExtension bootableExtension : extensions.value()) {
                        if (BootableExtension.TestLifeCycle.BeforeAll.equals(bootableExtension.boundTo())) {                        
                            final var startTime = System.currentTimeMillis();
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
                                    final Long remaining = (bootableExtension.startupTimeout() * 1000) - alreadyWaited;
                                    if (remaining > 0) {
                                        _LOGGER.info("Waiting for server startup: " + remaining + "[ms]");
                                        TimeUnit.MILLISECONDS.sleep(remaining);
                                    }
                                }
                            }
                        }
                    }
                }
                if (maxWaitTime > 0) {
                    _LOGGER.info("Waiting for overall startup time ...");
                    TimeUnit.SECONDS.sleep(maxWaitTime);
                    _LOGGER.info("Waiting for overall startup time done");
                }
            }
            // var bootableExtensionArray =
            // factoryContext.getTestClass().getAnnotationsByType(BootableExtension.class);
            // for (BootableExtension bootableExtension : bootableExtensionArray) {
            // startServer(ServerType.STANDALONE, bootableExtension);
            // }
        }
    }

    @Override
    public void afterEach(ExtensionContext context) throws Exception {
        _LOGGER.info("afterEach");
    }

    @Override
    public void afterAll(ExtensionContext context) throws Exception {
        _LOGGER.info("afterAll");
    }

    @Override
    public void preConstructTestInstance(TestInstanceFactoryContext factoryContext, ExtensionContext context) throws Exception {
        _LOGGER.info("preConstructTestInstance");
    }

    /**
     * Shutdown servers in the reverse order
     */
    @Override
    public void preDestroyTestInstance(ExtensionContext context) throws Exception {
        _LOGGER.info("preDestroyTestInstance");
        if (context.getTestClass().isPresent()) {
            var bootableExtensionsArray = context.getTestClass().get().getAnnotationsByType(BootableExtensions.class);
            for (BootableExtensions extensions : bootableExtensionsArray) {
                for (var i = extensions.value().length - 1; i >= 0; i--) {
                    shutdown(extensions.value()[i]);
                }
            }
            var bootableExtensionArray = context.getTestClass().get().getAnnotationsByType(BootableExtension.class);
            for (var i = bootableExtensionArray.length - 1; i >= 0; i--) {
                shutdown(bootableExtensionArray[i]);
            }
        }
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
        _LOGGER.info("  continueIfStarted : " + extension.continueIfStarted());
        try {
            final var out = standardOutput();
            try (var client = createClient(extension.managementPort())) {
                if (ServerManager.isRunning(client)) {
                    if (extension.continueIfStarted()) {
                        final var serverManager = ServerManager.builder().client(client).build().get(extension.startupTimeout(), TimeUnit.SECONDS);
                        serverManager.waitFor(extension.startupTimeout(), TimeUnit.SECONDS);
                    } else {
                        throw new MojoExecutionException(String.format("%s server is already running?", serverType));
                    }
                }
                final var commandBuilder = getCommandBuilder(extension);
                _LOGGER.info(String.format("%s server is starting up.", serverType));
                final var launcher = Launcher.of(commandBuilder).setRedirectErrorStream(true);
                if (env != null) {
                    for (Map.Entry<String, String> entry : env.entrySet()) {
                        if (entry.getKey() != null && entry.getValue() != null) {
                            launcher.addEnvironmentVariable(entry.getKey(), entry.getValue());
                        }
                    }
                }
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
                    throw new MojoExecutionException(String.format("Server failed to start in %s seconds.", extension.startupTimeout()));
                }
                if (!process.isAlive()) {
                    throw new MojoExecutionException("The process has been terminated before the start goal has completed.");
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

    public void shutdown(BootableExtension bootableExtension) throws Exception {
        if (BootableExtension.TestLifeCycle.AfterAll.equals(bootableExtension.boundTo())) {           
            _LOGGER.info("Server shutdown: " + bootableExtension.bootableJar());
            try (var client = createClient(bootableExtension.managementPort())) {
                if (ServerManager.isRunning(client)) {
                    final var serverManager = ServerManager.builder().client(client).build().get(bootableExtension.startupTimeout(), TimeUnit.SECONDS);
                    serverManager.shutdown();
                    try {
                        TimeUnit.SECONDS.sleep(bootableExtension.shutdownTimeout());
                    } catch (InterruptedException ignore) {
                        _LOGGER.log(Level.FINER, ignore.getMessage(), ignore);
                    }
                }
            } catch (IOException e) {
                throw new Exception(String.format("Please make sure a server is running before executing goal " + "%s. Reason: %s", goal(), e.getMessage()), e);
            } catch (Exception e) {
                throw new Exception(String.format("Could not execute goal %s. Reason: %s", goal(), e.getMessage()), e);
            }
        }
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
        if (!extension.jvmArgs().isEmpty()) {
            builder.addJavaOption(extension.jvmArgs());
        }
        return builder;
    }

}
