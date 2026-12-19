# Example: helloworld-rs on a bootable JAR with the Jakarta REST stack

The [WildFly quickstart `helloworld-rs`](https://github.com/wildfly/quickstart/tree/main/helloworld-rs)
- a Jakarta REST application whose `/rest/HelloWorld` endpoint answers "Hello World!" -
as a single `mvn verify`: no Docker, no managed server, no manual CLI step.

## The modules

| Module | Content |
| --- | --- |
| `helloworld-rs` | The quickstart application, sources unchanged: the `HelloWorld` JAX-RS resource, the `JakartaRESTActivator` that registers the application under `/rest` and the `index.html` whose meta refresh reaches the endpoint, the WAR of the quickstart. |
| `helloworld-rs-harness` | The bootable JAR harness and the integration test `HelloWorldRsIT` that runs the quickstart on it. |

## How the manual steps of the quickstart map to the test

The quickstart carries no CLI script of its own; its manual steps are the server, the deployment and the check.
The example replaces those steps one for one:

1. **The server** — the bootable JAR provisions the layers the quickstart needs: the Jakarta REST stack
   (RESTEasy with the servlet container that serves the `index.html` of the WAR), the deployment scanner and the
   management interface. The layers are the whole configuration of the quickstart, so there is nothing to replay
   through a CLI session of the test.
2. **The deployment** — the unmodified quickstart WAR deploys through `cli.execute("deploy ...")`, the same command
   the jboss-cli console runs, in place of the quickstart's `mvn wildfly:deploy`; the command blocks until the
   deployment has started and the JAX-RS application is registered under its `/rest` path.
3. **The verification** — the quickstart's own checks: the application answers at
   `http://localhost:8080/helloworld-rs/` (its `index.html`, the page a browser lands on), the `/rest/HelloWorld`
   endpoint answers "Hello World!" — the exact check of the quickstart's own `RESTEndPointIT` — and the deployed WAR
   shows up in the management model of the running server.

## Run it

```bash
mvn clean verify -pl :helloworld-rs,:helloworld-rs-harness -am
```

or, from this directory:

```bash
mvn clean verify
```

The harness module provisions a WildFly server, packages it into
`helloworld-rs-harness/target/helloworld-rs-harness-bootable.jar`, starts it on the management
port 9990 and the HTTP port 8080, and runs the integration test against it. Ports 8080 and 9990 must be free.