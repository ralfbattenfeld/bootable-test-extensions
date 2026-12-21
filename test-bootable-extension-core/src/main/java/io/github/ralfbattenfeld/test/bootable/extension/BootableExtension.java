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

    /**
     * Rebuilds the bootable JAR before the start when it is stale - when it does not exist, or when an input of its
     * module (the module POM, its {@code src/main} sources) is newer than the JAR. The rebuild forks
     * {@code mvn package -DskipTests} in the module directory of the JAR. On request only: the system property
     * {@code bootable.rebuild=true} enables the check for every server of the JVM, this attribute opts a single test
     * class in without the property.
     */
    boolean rebuild() default false;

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
