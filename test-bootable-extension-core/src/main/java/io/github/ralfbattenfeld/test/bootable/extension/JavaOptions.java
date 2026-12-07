package io.github.ralfbattenfeld.test.bootable.extension;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Turns the {@code jvmArgs} of a {@link BootableExtension} / {@link BootableJarConfig} into the list of JVM arguments
 * the server process receives.
 * <p>
 * The split is required, not cosmetic: the launcher's {@code addJavaOption(String)} / {@code setJavaOptions(String)}
 * take a {@code String} and pass it to the JVM as ONE argument. A space-separated {@code jvmArgs} such as
 * {@code -Dfoo=1 -Dbar=2} therefore arrives as the single argument {@code "-Dfoo=1 -Dbar=2"}, which the JVM parses as
 * the property {@code foo} with the value {@code "1 -Dbar=2"}: every argument after the first is swallowed by the value
 * of the first one and silently stops existing as a property.
 * <p>
 * Arguments are separated by whitespace; an argument whose own value contains whitespace must be given through the
 * {@code List}-valued configuration instead, as no quoting rule is applied here.
 */
final class JavaOptions {

    private JavaOptions() {
    }

    /**
     * The {@code jvmArgs} string as one argument per whitespace-separated token; empty tokens dropped, so a
     * {@code null} / blank / whitespace-only value yields an empty list.
     */
    static List<String> split(final String jvmArgs) {
        if (jvmArgs == null) {
            return List.of();
        }
        return Arrays.stream(jvmArgs.split("\\s+")).filter(token -> !token.isEmpty()).collect(Collectors.toList());
    }
}
