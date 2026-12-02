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

## Usage

Run the bootable JAR directly:

```bash
java -jar target/test-bootable-extension-runtime-bootable.jar
```

or reference it from a test in the core module's runner via `@BootableExtension(bootableJar = ...)`.
