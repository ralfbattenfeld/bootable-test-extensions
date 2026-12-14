package io.github.ralfbattenfeld.test.bootable.extension;

import org.apache.commons.io.FileUtils;
import org.apache.maven.plugin.MojoExecutionException;
import org.jboss.as.controller.client.ModelControllerClient;
import org.wildfly.core.launcher.BootableJarCommandBuilder;
import org.wildfly.core.launcher.CommandBuilder;
import org.wildfly.core.launcher.Launcher;
import org.wildfly.plugin.common.StandardOutput;
import org.wildfly.plugin.server.ServerContext;
import org.wildfly.plugin.server.ServerType;
import org.wildfly.plugin.tools.server.ServerManager;

import java.io.File;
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

public class BootableRunner {

    private static final Logger _LOGGER = Logger.getAnonymousLogger();

    private static final AtomicBoolean _Initialized = new AtomicBoolean();

    private Map<String, String> env;

    private ServerManager serverManager;

    protected StandardOutput standardOutput() throws IOException {
        return StandardOutput.parse(null, false);
    }

    protected Path getServerHome() throws Exception {
        return null;
    }

    protected ModelControllerClient createClient(final int port) throws NumberFormatException, UnknownHostException {
        return ModelControllerClient.Factory.create(InetAddress.getByName("localhost"), port);
    }

    public ServerContext startServer(final ServerType serverType, BootableJarConfig config) throws Exception {
        _LOGGER.info("Starting Server with:");
        _LOGGER.info("  bindAddress       : " + config.getBindAddress());
        _LOGGER.info("  bootableJar       : " + config.getBootableJar());
        _LOGGER.info("  cliScript         : " + config.getCliScript());
        _LOGGER.info("  debugPort         : " + config.getDebugPort());
        _LOGGER.info("  installDir        : " + config.getInstallDir());
        _LOGGER.info("  jvmArgs           : " + config.getJvmArgs());
        _LOGGER.info("  portOffset        : " + config.getPortOffset());
        _LOGGER.info("  propertiesFile    : " + config.getPropertiesFile());
        _LOGGER.info("  startupTimeout    : " + config.getStartupTimeout());
        _LOGGER.info("  shutdownTimeout   : " + config.getShutdownTimeout());
        _LOGGER.info("  skipShutdown      : " + config.isSkipShutdown());
        _LOGGER.info("  continueIfStarted : " + config.isContinueIfStarted());
        _LOGGER.info("  cleanInstallDir   : " + config.isCleanInstallDirBeforeStart());
        _LOGGER.info("  WaitRemainingTime : " + config.isWaitRemainingStartupTime());
        try {
            if (config.isCleanInstallDirBeforeStart() && !config.getInstallDir().isEmpty()) {
                FileUtils.deleteQuietly(new File(config.getInstallDir()));
            }
            final var out = standardOutput();
            try (var client = createClient(config.getManagementPort())) {
                if (ServerManager.isRunning(client)) {
                    if (config.isContinueIfStarted()) {
                        final var serverManager = ServerManager.builder().client(client).build()
                                .get(config.getStartupTimeout(), TimeUnit.SECONDS);
                        serverManager.waitFor(config.getStartupTimeout(), TimeUnit.SECONDS);
                    } else {
                        throw new MojoExecutionException(String.format("%s server is already running?", serverType));
                    }
                }
                final var commandBuilder = getCommandBuilder(config);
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
                if (ServerType.DOMAIN.equals(serverType)) {
                    serverManager = ServerManager.builder().process(process).client(client).domain();
                } else {
                    serverManager = ServerManager.builder().process(process).client(client).standalone();
                }
                // Note that if this thread is started and no shutdown goal is executed this
                // stop the stdout and stderr
                // from being logged any longer. The user was warned in the documentation.
                out.startConsumer(process);
                var startTime = System.currentTimeMillis();
                if (!serverManager.waitFor(config.getStartupTimeout(), TimeUnit.SECONDS)) {
                    throw new MojoExecutionException(
                            String.format("Server failed to start in %s seconds.", config.getStartupTimeout()));
                }
                if (!process.isAlive()) {
                    throw new MojoExecutionException(
                            "The process has been terminated before the start goal has completed.");
                }

                if (config.isWaitRemainingStartupTime()) {
                    var waitTime = config.getStartupTimeout() * 1000 - (System.currentTimeMillis() - startTime);
                    _LOGGER.info(String.format("Wait for Server: %d [ms]", waitTime));
                    TimeUnit.MILLISECONDS.sleep(waitTime);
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
                        return Paths.get(config.getInstallDir());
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

    public void shutdown(BootableJarConfig config) throws Exception {
        _LOGGER.info("Server shutdown: " + config.getBootableJar());
        try (var client = createClient(config.getManagementPort())) {
            if (ServerManager.isRunning(client)) {
                final var serverManager = ServerManager.builder().client(client).build().get(config.getStartupTimeout(),
                        TimeUnit.SECONDS);
                serverManager.shutdown();
                try {
                    TimeUnit.SECONDS.sleep(config.getShutdownTimeout());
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
    }

    public String goal() {
        return "shutdown";
    }

    private CommandBuilder getCommandBuilder(BootableJarConfig config) {
        final var bootableJarPath = Paths.get(config.getBootableJar());
        final var installDirPath = Paths.get(config.getInstallDir());
        final var builder = BootableJarCommandBuilder.of(bootableJarPath).setInstallDir(installDirPath);
        if (!config.getJavaHome().isEmpty()) {
            builder.setJavaHome(Paths.get(config.getJavaHome()));
        }
        if (config.getPortOffset() != 0) {
            builder.addServerArgument("-Djboss.socket.binding.port-offset=" + config.getPortOffset());
        }
        if (!config.getCliScript().isEmpty()) {
            builder.addServerArgument("--cli-script=" + config.getCliScript());
        }
        if (!config.getPropertiesFile().isEmpty()) {
            builder.addServerArgument("--properties=" + config.getPropertiesFile());
        }
        if (!config.getDeployment().isEmpty()) {
            builder.addServerArgument("--deployment=" + config.getDeployment());
        }
        if (!config.getBindAddress().isEmpty()) {
            builder.setBindAddressHint(config.getBindAddress());
        }
        if (config.getDebugPort() != 0) {
            builder.setDebug(false, config.getDebugPort());
        }
        // one JVM argument per token: setJavaOptions(String) binds to the varargs overload and passes the whole
        // string as a single argument, swallowing every -D after the first into the value of the first one
        final var javaOptions = JavaOptions.split(config.getJvmArgs());
        if (!javaOptions.isEmpty()) {
            builder.setJavaOptions(javaOptions);
        }
        if (!config.getServerArgs().isEmpty()) {
            builder.addServerArgument(config.getServerArgs());
        }
        return builder;
    }

}
