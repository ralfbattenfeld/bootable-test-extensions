package io.github.ralfbattenfeld.test.bootable.extension;

import org.jboss.as.cli.CommandContext;
import org.jboss.as.cli.CommandContextFactory;
import org.jboss.as.cli.CommandLineException;
import org.jboss.as.cli.impl.CommandContextConfiguration;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.logging.Logger;

/**
 * The WildFly CLI ({@code jboss-cli.sh}) as a programmatic instance a test can hold and command.
 * <p>
 * It wraps the embedded CLI client of WildFly ({@code org.wildfly.core:wildfly-cli}, the library behind the
 * {@code jboss-cli} script): a {@link CommandContext} connected to the management interface of a running server. The
 * commands are the very same the CLI console accepts - {@code deploy target/myapp.war}, {@code :read-attribute(name=
 * server-state)}, {@code ls /deployment}, batch mode with {@code embed-server} / {@code batch} / {@code run-batch}, ...
 * - so everything the WildFly documentation shows for the CLI works from a test the same way.
 * <p>
 * The extension injects an instance that is already connected to the server it started: a test method of a class
 * annotated with {@link BootableExtension} simply declares a {@code WildFlyCli} parameter (the runner is a
 * {@code ParameterResolver} for it) and the session is closed again after every test method. Outside of that, a test
 * builds its own session against any management port - {@code new WildFlyCli(9990)} - and closes it itself.
 * <p>
 * Every command runs with output captured (nothing leaks into the test log) and its console output returned as a
 * {@link String}; a command that fails throws a {@link WildFlyCliException} carrying the output produced so far. A
 * command that would ask something interactively ({@code y/n} prompts) fails instead of blocking the test, because the
 * session was configured with error-on-interact.
 */
public final class WildFlyCli implements AutoCloseable {

    private static final Logger _LOGGER = Logger.getAnonymousLogger();

    private final CommandContext context;
    private final String host;
    private final int port;

    /**
     * Opens a CLI session against the management interface of localhost.
     *
     * @param managementPort
     *            the management (native) port of the server, 9990 by default
     *
     * @throws WildFlyCliException
     *             if the management interface does not answer
     */
    public WildFlyCli(final int managementPort) {
        this("localhost", managementPort, null, null);
    }

    /**
     * Opens a CLI session against the management interface of the given host.
     *
     * @param host
     *            the host the management interface listens on
     * @param managementPort
     *            the management (native) port of the server
     *
     * @throws WildFlyCliException
     *             if the management interface does not answer
     */
    public WildFlyCli(final String host, final int managementPort) {
        this(host, managementPort, null, null);
    }

    /**
     * Opens a CLI session with credentials, the way {@code jboss-cli.sh --connect --user=... --password=...} does.
     *
     * @param host
     *            the host the management interface listens on
     * @param managementPort
     *            the management (native) port of the server
     * @param username
     *            the CLI user, or null for no authentication
     * @param password
     *            the password of the user, may be null
     *
     * @throws WildFlyCliException
     *             if the management interface does not answer or rejects the credentials
     */
    public WildFlyCli(final String host, final int managementPort, final String username, final char[] password) {
        this.host = host;
        this.port = managementPort;
        try {
            final var builder = new CommandContextConfiguration.Builder()
                    // "host:port", the same form the --connect argument of jboss-cli.sh takes
                    .setController(host + ":" + managementPort)
                    // no console of its own: the session is fed by execute(), not by a terminal
                    .setInitConsole(false)
                    // a command that would interact (a y/n prompt) fails instead of blocking the test forever
                    .setErrorOnInteract(true);
            // NOT setSilent(true): silent means "input only, no output" and would empty every execute() result
            if (username != null) {
                builder.setUsername(username);
                builder.setPassword(password);
            }
            context = CommandContextFactory.getInstance().newCommandContext(builder.build());
            context.connectController(host + ":" + managementPort);
        } catch (CommandLineException e) {
            // CliInitializationException is a CommandLineException: one catch covers build and connect
            throw new WildFlyCliException(
                    String.format("Could not connect the WildFly CLI to %s:%d", host, managementPort), e);
        }
    }

    /**
     * Runs one CLI command line - exactly what one would type into the {@code jboss-cli} console - against the
     * connected server and returns everything the command printed.
     * <p>
     * The command may span several calls: the session keeps its node ({@code cd /deployment}), its batch ({@code batch}
     * ... {@code run-batch}) and its variables between the calls, like the CLI console does.
     *
     * @param commandLine
     *            the command, e.g. {@code "deploy target/myapp.war"} or {@code ":read-attribute(name=server-state)"}
     *
     * @return the console output of the command, as the CLI console would have shown it
     *
     * @throws WildFlyCliException
     *             if the command failed; the message carries the output produced so far
     */
    public String execute(final String commandLine) {
        final var output = new ByteArrayOutputStream();
        try (final var captured = new PrintStream(output, true, StandardCharsets.UTF_8)) {
            context.captureOutput(captured);
            try {
                context.handle(commandLine);
            } finally {
                context.releaseOutput();
            }
        } catch (CommandLineException e) {
            throw new WildFlyCliException(String.format("CLI command '%s' on %s:%d failed - output so far: %s",
                    commandLine, host, port, output.toString(StandardCharsets.UTF_8)), e);
        }
        return output.toString(StandardCharsets.UTF_8);
    }

    /**
     * The embedded CLI context behind this session, for everything the {@link WildFlyCli} API does not cover: building
     * and executing raw operations ({@code buildRequest}, {@code execute}), batch managers, variables, ...
     */
    public CommandContext context() {
        return context;
    }

    /** The host of the management interface this session is connected to. */
    public String getHost() {
        return host;
    }

    /** The management port of the server this session is connected to. */
    public int getPort() {
        return port;
    }

    /**
     * Disconnects the session and releases everything the embedded CLI holds. Closing twice is safe; a session the
     * extension injected is closed by the extension after every test method, so a test only has to close the sessions
     * it opened itself - try-with-resources does that.
     */
    @Override
    public void close() {
        try {
            context.terminateSession();
        } catch (RuntimeException e) {
            // A session that cannot be closed cleanly must not mask what the test reported.
            _LOGGER.info(() -> "Could not close the WildFly CLI session of " + host + ":" + port + ": " + e);
        }
    }
}
