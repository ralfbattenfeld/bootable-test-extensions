# Test Bootable Extension Runtime Module

This module is the Jakarta EE 11 (CDI 4.1) runtime part of the test bootable extension project. Its
deployment is packaged together with a provisioned WildFly server into an executable bootable JAR.

## Purpose

The module provides the CDI runtime that runs inside the bootable JAR which the core module's
`@BootableExtension` / `BootableRunner` start around tests.

## Structure

- `src/main/java` - Main Java source code (CDI beans)
- `src/main/resources/META-INF/beans.xml` - CDI bean discovery descriptor

## Bootable JAR build

`wildfly-maven-plugin` provisions a WildFly server from the `wildfly-galleon-pack` (`cdi`, `web-server`,
`deployment-scanner` and `management` layers) and packages this module's deployment into an executable
bootable JAR during the `package` phase:

```bash
mvn package
# produces target/test-bootable-extension-runtime-bootable.jar
```

The `management` layer exposes the HTTP management interface on port 9990, which matches the default
`managementPort` of `@BootableExtension` in the core module.

## Integration test

`src/test/java/.../BootableJarStartIT` starts the bootable JAR built above through the core module's
`BootableJunit5Runner` (registered by `@BootableExtensions`) and asserts that

1. the JAR exists,
2. the management interface reports a running server (`read-attribute server-state` → `running`),
3. this module's deployment is deployed and enabled,
4. the deployment started at boot (WFLYSRV0010 marker in `target/bootable-install/standalone/log/server.log`),
5. a graceful `:shutdown` through `BootableRunner` stops the server.

The test class is named `*IT`, so `maven-failsafe-plugin` runs it in the `integration-test` phase —
after the `package` phase has produced the JAR:

```bash
mvn verify
```

`target/bootable-install` is the server instance the runner installs from the JAR; the server's console
output is streamed to the Maven console, which is why surefire/failsafe use the plain-stream
`SurefireForkNodeFactory` configured in the parent POM.

## Usage

Run the bootable JAR directly:

```bash
java -jar target/test-bootable-extension-runtime-bootable.jar
```

or reference it from a test in the core module's runner via `@BootableExtension(bootableJar = ...)`.
