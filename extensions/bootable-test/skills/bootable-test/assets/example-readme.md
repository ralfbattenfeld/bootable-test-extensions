<!--
    The module README of a new example: test-bootable-examples/test-bootable-example-@name@/README.md.
    Tokens: @name@ = the quickstart name in kebab-case, @Name@ = in PascalCase, @summary@ = one sentence.
-->
# Example: @name@ on a bootable JAR

The [WildFly quickstart `@name@`](@quickstart-url@) - @summary@ - as a single `mvn verify`: no Docker, no managed
server, no manual CLI step.

## The modules

| Module | Content |
| --- | --- |
| `@name@` | The quickstart application, sources unchanged. |
| `@name@-harness` | The bootable JAR harness and the integration test `@Name@IT` that runs the quickstart on it. |

## How the manual steps of the quickstart map to the test

<!-- One numbered entry per manual step of the quickstart README / CLI script: the server, the configuration,
     the deployment, the verification. Mirror the style of the ha-singleton-deployment README. -->

1. **The server** — the bootable JAR provisions the layers the quickstart needs: @layers@.
2. **The deployment** — the unmodified quickstart archive deploys through `cli.execute("deploy ...")`, the same
   command the jboss-cli console runs.
3. **The verification** — the checks of the quickstart's own README: @checks@.

## Run it

```bash
mvn clean verify -pl :@name@,:@name@-harness -am
```

or, from this directory:

```bash
mvn clean verify
```

The harness module provisions a WildFly server, packages it into
`@name@-harness/target/@name@-harness-bootable.jar`, starts it on the management port 9990 and the HTTP port 8080,
and runs the integration test against it. Ports 8080 and 9990 must be free.