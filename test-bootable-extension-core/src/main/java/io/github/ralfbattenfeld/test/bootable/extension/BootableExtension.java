package io.github.ralfbattenfeld.test.bootable.extension;

import org.junit.jupiter.api.extension.ExtendWith;

import java.lang.annotation.*;

@Retention(RetentionPolicy.RUNTIME)
@Target({ ElementType.TYPE, ElementType.METHOD })
@Documented
@Inherited
@ExtendWith(BootableJunit5Runner.class)
public @interface BootableExtension {

    String bootableJar() default "";

    String deployment() default "";

    String cliScript() default "";

    String propertiesFile() default "";

    String jvmArgs() default "";

    String installDir() default "";

    String bindAddress() default "";

    String javaHome() default "";

    int portOffset() default 0;

    int managementPort() default 9990;

    int debugPort() default 0;

    int startupTimeout() default 30;

    int shutdownTimeout() default 1;

    /** Leaves the server running on teardown, so that a following test class reuses it. */
    boolean skipShutdown() default false;

    boolean continueIfStarted() default false;

    boolean shutdownIfStarted() default false;

    boolean shutdownOnly() default false;

    boolean isReloading() default false;

    boolean isParallel() default false;

    /**
     * The JUnit life cycle the server is bound to.
     * <p>
     * {@link TestLifeCycle#BeforeAll} (default): the runner starts the server in {@code beforeAll} of the test class
     * and stops it in {@code afterAll} of the same test class. <br>
     * {@link TestLifeCycle#AfterAll}: the runner does not start a server; the test starts it and the runner stops it on
     * the teardown of the test instance.
     */
    TestLifeCycle boundTo() default TestLifeCycle.BeforeAll;

    enum TestLifeCycle {
        BeforeAll, AfterAll,
    }
}
