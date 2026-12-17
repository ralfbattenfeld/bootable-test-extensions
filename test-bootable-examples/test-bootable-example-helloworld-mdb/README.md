# Example: remote-helloworld-mdb on a bootable JAR with an embedded Artemis broker

The [WildFly quickstart `remote-helloworld-mdb`](https://github.com/wildfly/quickstart/tree/main/remote-helloworld-mdb)
- a servlet that sends five messages to a JMS queue or a topic, and message-driven beans that consume them - as a
single `mvn verify`: no Docker broker, no managed server, no manual CLI step.

## The modules

| Module | Content |
| --- | --- |
| `remote-helloworld-mdb` | The quickstart application, sources unchanged: the servlet, the two MDBs, the WAR of the quickstart. |
| `remote-helloworld-mdb-harness` | The bootable JAR harness and the integration test `HelloWorldMdbRemoteBrokerIT`. |

## How the manual steps of the quickstart map to the test

The quickstart reaches its remote-broker state by hand: a Docker Artemis broker on port 61616, a live WildFly
server, and `configure-remote-broker.cli` against it. The example replaces those three steps one for one:

1. **The broker** — the integration test starts the embedded Artemis broker of `test-bootable-library-artemis` in
   the JVM of the test and pins its port to 61616 (the port the quickstart script hardcodes); it pre-creates
   `HelloWorldMDBQueue` / `HelloWorldMDBTopic` — the script's factory runs with `enable-amq1-prefix=false`, so the
   MDB lookups resolve against the broker itself. The broker runs in the test JVM rather than in the server's
   deployment because the WildFly deployment classloader cannot load `sun.misc.Unsafe`, which jctools — the queue
   library of the broker — needs; started inside a deployment, every queue creation would fail.
2. **The server configuration** — the galleon layers of the bootable JAR (`cdi`, `web-server`, `deployment-scanner`,
   `management`, `ejb`, `messaging-activemq`, `remote-activemq`) provision what the script's first three steps
   produce: the outbound socket binding to localhost:61616 and the `artemis` remote connector, and no internal
   broker at all. The test replays the remaining steps through the injected `WildFlyCli` — the pooled connection
   factory `RemoteConnectionFactory` and the two defaults (EJB resource adapter, JMS connection factory) — and then
   deploys the quickstart WAR with `cli.execute("deploy ...")`.
3. **The verification** — the quickstart's own `BasicRuntimeIT` checks (the servlet's response lines) plus what the
   quickstart leaves to the server log: the integration test polls the server log for the MDB consumption lines
   (`Received Message from queue/topic: This is message 5`).

## Run it

```bash
mvn clean verify -pl test-bootable-examples/test-bootable-example-helloworld-mdb -am
```

or, from this directory:

```bash
mvn clean verify
```

The harness module provisions a WildFly server, packages it into
`remote-helloworld-mdb-harness/target/remote-helloworld-mdb-harness-bootable.jar`, starts it on the management port
9990 and the HTTP port 8080, and runs the integration test against it. Ports 8080, 9990 and 61616 must be free.