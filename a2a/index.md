# A2A protocol

Beta

This feature is part of a beta module (`1.5.0-beta`). The API may change in future releases. See [module versioning](../module-versioning/) for details.

This page provides an overview of the A2A (Agent-to-Agent) protocol and its implementation in the Koog agentic framework.

## What is the A2A protocol?

The A2A (Agent-to-Agent) protocol is a standardized communication protocol that enables AI agents to interact with each other and with client applications. It defines a set of methods, message formats, and behaviors that allow for consistent and interoperable agent communication. For more information and a detailed specification of the A2A protocol, see the official [A2A Protocol website](https://a2a-protocol.org/latest/).

## Key concepts

- **Agent card**: a JSON document that describes an agent: its name, skills, capabilities, supported protocol interfaces, and security requirements. Clients discover an agent by fetching its card, usually from the well-known path `/.well-known/agent-card.json`.
- **Message**: a single turn of communication between a client and an agent. It has a role (user or agent) and one or more parts, such as text, files, or structured data.
- **Task**: a unit of work that an agent tracks over time. A task moves through a lifecycle of states. Some states are terminal (completed, failed, canceled, rejected), and some are interrupted, when the agent waits for the client (input required, auth required).
- **Artifact**: an output that an agent produces for a task, such as a document or a file. An artifact consists of parts.
- **Context**: an identifier that groups related messages and tasks into one conversation.
- **Getting results**: a client can send a message and wait for the result, send a message and receive a stream of updates, or register a push notification endpoint to be called when a task changes.
- **Extensions**: optional protocol additions that an agent declares in its card and a client activates per request.
- **Tenants**: an optional scope that lets one server host several isolated sets of agents and tasks.

## How Koog implements A2A

Koog provides two layers:

- The **A2A SDK** is a client and a server library for the A2A protocol. It can be used independently of Koog agents.
  - The [A2A server](server/) is an agent or agentic system that exposes an endpoint implementing the A2A protocol. It receives requests from clients, processes tasks, and returns results or status updates.
  - The [A2A client](client/) is a client application or agent that initiates communication with an A2A server.
- The **Koog integration** is a set of agent features and converters that simplify the integration of A2A with Koog agents. See [A2A Koog integration](a2a-koog-integration/).

### Modules

**Important**: A2A dependencies are **not** included by default in the `koog-agents` meta-dependency. You must explicitly add the A2A modules you need to your project.

| Module                              | Purpose                                                                                                                                                                                                                                 |
| ----------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `a2a-core`                          | Protocol models, errors, and transport interfaces. Included by the client and server modules.                                                                                                                                           |
| `a2a-client`                        | The A2A client and agent card resolvers.                                                                                                                                                                                                |
| `a2a-server`                        | The A2A server, the `AgentExecutor` interface, and in-memory storages.                                                                                                                                                                  |
| `a2a-transport-core-jsonrpc`        | Common JSON-RPC client and server transport logic, independent of the HTTP framework. Use it to implement your own transport on a different framework, such as Spring instead of Ktor. Included by the HTTP JSON-RPC transport modules. |
| `a2a-transport-client-jsonrpc-http` | HTTP JSON-RPC client transport (Ktor client).                                                                                                                                                                                           |
| `a2a-transport-server-jsonrpc-http` | HTTP JSON-RPC server transport and Ktor routes (Ktor server).                                                                                                                                                                           |
| `agents-features-a2a-server`        | Koog agent feature that gives agents access to the A2A request they are serving.                                                                                                                                                        |
| `agents-features-a2a-client`        | Koog agent feature that gives agents access to A2A clients of remote agents.                                                                                                                                                            |
| `agents-features-a2a-core`          | Converters between A2A messages and Koog messages. Included by the two feature modules.                                                                                                                                                 |

To build a minimal server and client, see [Getting started](getting-started/).

For the dependency blocks of each use case, see the [A2A server](server/#dependencies), [A2A client](client/#dependencies), and [A2A Koog integration](a2a-koog-integration/#dependencies) pages.

## Protocol versions

Koog supports two versions of the A2A protocol. They use different artifacts and packages, so they can be told apart in your dependencies and imports.

| Version | Status     | Artifacts                                  | Packages                                      | Documentation                                                                                                                    |
| ------- | ---------- | ------------------------------------------ | --------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------- |
| 1.0     | Current    | `a2a-*`, `agents-features-a2a-*`           | `ai.koog.a2a`, `ai.koog.agents.a2a`           | [Getting started](getting-started/), [A2A server](server/), [A2A client](client/), [A2A Koog integration](a2a-koog-integration/) |
| 0.3     | Deprecated | `a2a-v0_3-*`, `agents-features-a2a-v0_3-*` | `ai.koog.a2a.v0_3`, `ai.koog.agents.a2a.v0_3` | [A2A 0.3 SDK](v0_3/), [Migrating from 0.3](migration-from-v0_3/)                                                                 |

The two versions do not talk to each other over the wire: a 1.0 server answers 0.3 requests with the "version not supported" error (`-32009`), and a 1.0 client cannot call a 0.3 server. To move an application from 0.3 to 1.0, or to keep using 0.3 for now, see [Migrating from 0.3](migration-from-v0_3/).

## Examples

For more examples, follow the [examples](https://github.com/JetBrains/koog/tree/develop/examples/simple-examples/src/main/kotlin/ai/koog/agents/example/a2a)
