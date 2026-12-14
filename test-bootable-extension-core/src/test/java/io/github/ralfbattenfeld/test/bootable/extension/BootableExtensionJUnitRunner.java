package io.github.ralfbattenfeld.test.bootable.extension;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.TestInstancePostProcessor;

/**
 * A simple JUnit 5 extension that can be used as a runner for bootable extension tests. This extension provides setup
 * and cleanup functionality for test execution.
 * <p>
 * The System.out writes are the point of the class - it exists to make the extension lifecycle visible on the console
 * of a test run, and a test observer that routed its lines through a logger would hide exactly that - so the PMD
 * SystemPrintln rule (config/pmd-ruleset.xml) is suppressed here and nowhere else.
 */
@SuppressWarnings("PMD.SystemPrintln")
public class BootableExtensionJUnitRunner implements TestInstancePostProcessor, BeforeEachCallback, AfterEachCallback {

    private static final String RUNNER_NAME = "BootableExtensionJUnitRunner";

    public BootableExtensionJUnitRunner() {
        System.out.println("Initializing " + RUNNER_NAME);
    }

    @Override
    public void postProcessTestInstance(Object testInstance, ExtensionContext context) {
        System.out.println("Post-processing test instance: " + testInstance.getClass().getSimpleName());
    }

    @Override
    public void beforeEach(ExtensionContext context) {
        System.out.println("Before each test execution: " + context.getDisplayName());
    }

    @Override
    public void afterEach(ExtensionContext context) {
        System.out.println("After each test execution: " + context.getDisplayName());
    }
}
