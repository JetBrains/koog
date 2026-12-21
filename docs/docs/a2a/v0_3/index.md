---
status: deprecated
---

# A2A 0.3 SDK

--8<-- "a2a-snippets.md:v0_3-deprecated"

--8<-- "versioning-snippets.md:beta"

Koog includes a frozen implementation of the A2A (Agent-to-Agent) protocol version 0.3, published as separate
`a2a-v0_3-*` and `agents-features-a2a-v0_3-*` modules.
It is kept so that existing applications can keep working while they move to the current A2A SDK.
The 0.3 SDK is deprecated and receives no new features.

To migrate to the current SDK, see [Migrating from 0.3](../migration-from-v0_3.md).
For the protocol itself, see the [A2A overview](../index.md).

## What is different in the 0.3 SDK

- Packages are `ai.koog.a2a.v0_3.*` and `ai.koog.agents.a2a.v0_3.*`.
- Artifacts are `a2a-v0_3-*` and `agents-features-a2a-v0_3-*`.
- The Koog message metadata key is `a2a_0_3_metadata`.
- The documentation pages in this section describe the 0.3 API. Their code snippets are compiled with the documentation
  build, with the deprecation warnings suppressed.

## Documentation

- [A2A server](a2a-server.md): expose agents through the A2A protocol.
- [A2A client](a2a-client.md): communicate with A2A-compliant agents.
- [A2A and Koog integration](a2a-koog-integration.md): expose Koog agents as A2A servers and connect Koog agents to
  other A2A agents.

For runnable examples, see the
[0.3 examples](https://github.com/JetBrains/koog/tree/develop/examples/simple-examples/src/main/kotlin/ai/koog/agents/example/a2a/v0_3).
Their Gradle run tasks have the `V0_3` suffix, for example `runExampleSimpleJokeAgentServerV0_3`.
