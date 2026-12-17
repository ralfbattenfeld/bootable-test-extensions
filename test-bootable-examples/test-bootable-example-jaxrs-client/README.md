# Example: jaxrs-client on two bootable servers bootstrapped from one JAR

The [WildFly quickstart `jaxrs-client`](https://github.com/wildfly/quickstart/tree/main/jaxrs-client)
- a Jakarta REST application that stores contacts in an in-memory repository - as a
single `mvn verify` on **two** bootable WildFly servers: no managed server, no manual CLI step,
and the second server comes from the very same bootable JAR as the first one.

## The modules

| Module | Content |
| --- | --- |
| `jaxrs-client` | The quickstart application, sources unchanged: the contact resource, the contact model, the Jakarta REST application, the WAR of the quickstart. |
| `jaxrs-client-harness` | The bootable JAR harness and the integration test `JaxRsClientTwoServersIT`. |

## How the manual steps of the quickstart map to the test

The quickstart reaches its running state by hand: a provisioned server of the wildfly-maven-plugin,
started with `wildfly:start`, the WAR deployed onto it, and the quickstart's own ITs driving the REST
endpoints with a RESTEasy client. The example replaces those steps one for one:

1. **The two servers** — the integration test class carries two `@BootableExtension` entries in one
   `@BootableExtensions` annotation: the same `jaxrs-client-harness-bootable.jar` twice, the first
   extracted into `target/bootable-install-a` on the default ports (management 9990, HTTP 8080), the
   second into `target/bootable-install-b` with a port offset of 100 (management 10090, HTTP 8180 —
   the port offset shifts every socket binding). The runner starts both servers in the class's
   `beforeAll` — keyed by JAR + install dir + management port — and stops both in its `afterAll`.
   This is the two-server bootstrapping the example demonstrates: one provisioned server, two running
   instances from one JAR.
2. **The deployment** — the unmodified quickstart WAR deploys onto BOTH servers in the `beforeAll`,
   through `cli.execute("deploy ...")`, one CLI session per management port.
3. **The verification** — the quickstart's own IT flow (add a contact, fetch it by id, delete it,
   list them all, delete them all — the assertions of its `AbstractContactsRestClientIT`) runs
   against each server, plus what a second server adds: the independence of the two in-memory contact
   repositories (a contact created on one server does not show up on the other) and an asynchronous
   round trip on both, the flavor the quickstart's `AsyncContactsRestClientIT` demonstrates. The
   client is the JDK `HttpClient` driving JSON bodies; the quickstart's ITs use a RESTEasy client for
   the same endpoints.

## Run it

```bash
mvn clean verify -pl test-bootable-examples/test-bootable-example-jaxrs-client -am
```

or, from this directory:

```bash
mvn clean verify
```

The harness module provisions a WildFly server, packages it into
`jaxrs-client-harness/target/jaxrs-client-harness-bootable.jar`, and the integration test starts two
instances of it — on the management ports 9990 and 10090 and the HTTP ports 8080 and 8180 — and runs
the contact round trips against both. Ports 8080, 8180, 9990 and 10090 must be free.