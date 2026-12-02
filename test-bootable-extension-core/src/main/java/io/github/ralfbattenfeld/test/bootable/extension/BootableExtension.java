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

	boolean skipShutdown() default false;

	boolean continueIfStarted() default false;

	boolean shutdownIfStarted() default false;

    boolean shutdownOnly() default false;

	boolean isReloading() default false;

	boolean isParallel() default false;

	TestLifeCycle boundTo() default TestLifeCycle.BeforeAll;
	
    enum TestLifeCycle {
        BeforeAll,
        AfterAll,
    }
}
