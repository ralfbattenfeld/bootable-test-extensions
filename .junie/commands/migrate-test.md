---
description: Migrates an application (or a WildFly quickstart) to integration testing on a WildFly bootable JAR, following the bootable-test skill workflow.
allowPromptArgument: true
---

Read `.agents/skills/bootable-test/SKILL.md` and follow its workflow step by step to migrate the application
described below to integration testing on a WildFly bootable JAR.

Target: $prompt

Follow the skill's five steps: gather the facts about the application (which Jakarta EE features it uses), pick
the minimal Galleon layers (`references/layer-selection.md`), scaffold the two modules from the skill's `assets/`
templates, write the `*IT` (skeleton `assets/ExampleIT.java`), wire test-resource libraries
(`references/libraries.md`) only if the test needs a broker / database / stub, then run the build and verify.
Obey the pitfalls list in the skill, and keep the module consistent with the conventions of the existing
modules under `test-bootable-examples/` and with the recipe in `AGENTS.md`.