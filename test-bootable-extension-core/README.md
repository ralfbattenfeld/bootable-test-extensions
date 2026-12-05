# Test Bootable Extension Core Module

This module contains the core functionality for testing bootable extensions.

## Purpose

This module serves as the core component for validating bootable extension features and functionality.

## Structure

- `src/main/java` - Main Java source code
- `src/test/java` - Test Java source code

## Server life cycle

`BootableJunit5Runner` is registered by `@BootableExtension` / `@BootableExtensions`. The servers it
owns are the `@BootableExtensions` entries with `boundTo = BeforeAll` (the default):

| JUnit phase | what the runner does |
| --- | --- |
| `beforeAll` of a test class | starts every `boundTo = BeforeAll` entry, unless a server for the same `bootableJar` + `installDir` + `managementPort` is already running in this JVM - then that one is reused |
| teardown of a test instance | stops the `boundTo = AfterAll` entries (servers the test started itself); servers bound to `BeforeAll` are left alone, because with the default `PER_METHOD` lifecycle this callback fires after *every* test method |
| `afterAll` of a test class | stops the servers started in `beforeAll`, in the reverse of the start order, and releases their slot so the next test class starts a server of its own |
| `skipShutdown = true` | the server is left running, for the next test class with the same jar / install dir / port to reuse |

`shutdown()` is idempotent: a server that is not running is left alone, so an `@AfterAll` safety net
next to the extension costs nothing.

## Plain (non-JUnit) runner

`BootableRunner` drives the same bootable JAR without JUnit:

```java
var config = BootableJarConfig.builder()
    .bootableJar("target/test-bootable-extension-runtime-bootable.jar")
    .installDir("target/bootable-install")
    .managementPort(9990)
    .startupTimeout(90)
    .shutdownTimeout(5)
    .build();
new BootableRunner().startServer(ServerType.STANDALONE, config);
// ... test against the management interface ...
new BootableRunner().shutdown(config);
```

## Usage

To build this module:
```bash
mvn clean install
```