---
name: bootable-test
description: Migrates a WildFly or Jakarta EE application (or a WildFly quickstart) to integration testing on a WildFly bootable JAR with the bootable-test-extensions JUnit 5 runner — provisioning the server with the minimal Galleon layers, writing the *IT that deploys and asserts, and wiring embedded test resources (broker, database, HTTP stub, LDAP, ...). Also analyses an existing project and lists the test-migration candidates (already bootable-JAR based, embedded-container tests such as openejb-junit that assemble the deployment, and the test-resource libraries they would need). Use when the user wants to test a Jakarta EE deployment without Docker or a managed server, add @BootableExtension tests, provision a bootable JAR, choose Galleon layers, set up embedded test resources for a deployment, or assess which tests are migration candidates.
---

This is a pointer stub. The complete, self-contained `bootable-test` skill lives at
`.agents/skills/bootable-test/` in this repository — read `.agents/skills/bootable-test/SKILL.md` and follow it,
including its `references/` and `assets/` directories. If this repository is not the project root, the canonical
copy is at
<https://github.com/ralfbattenfeld/bootable-test-extensions/tree/main/.agents/skills/bootable-test>.