package io.github.ralfbattenfeld.test.bootable.extension;

/**
 * Signals that a {@link WildFlyCli} session could not be established (no management interface to connect to) or that a
 * CLI command executed by the session failed. It wraps the {@code CommandLineException} of the embedded WildFly CLI so
 * that a test only ever sees one exception type from the CLI.
 */
public class WildFlyCliException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public WildFlyCliException(String message, Throwable cause) {
        super(message, cause);
    }
}
