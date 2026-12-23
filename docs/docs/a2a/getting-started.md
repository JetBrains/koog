---
status: beta
---

# Getting started with A2A

--8<-- "versioning-snippets.md:beta"

This page walks you through the smallest working A2A setup: an echo agent served over HTTP, and a client that calls it.
It uses the current A2A SDK (protocol version 1.0).
To read about the protocol first, see the [A2A overview](index.md).

## Dependencies

A2A dependencies are **not** included in `koog-agents`. Add the modules you need to your `build.gradle.kts`.

For the server:

```kotlin
dependencies {
    // A2A server and its in-memory storages
    implementation("ai.koog:a2a-server:$koogVersion")

    // HTTP JSON-RPC transport and Ktor routes
    implementation("ai.koog:a2a-transport-server-jsonrpc-http:$koogVersion")

    // Ktor server engine (choose one that fits your needs) and Server-Sent Events for streaming
    implementation("io.ktor:ktor-server-cio:$ktorVersion")
    implementation("io.ktor:ktor-server-sse:$ktorVersion")
}
```

<!--- CLEAR -->

For the client:

```kotlin
dependencies {
    // A2A client and agent card resolvers
    implementation("ai.koog:a2a-client:$koogVersion")

    // HTTP JSON-RPC transport
    implementation("ai.koog:a2a-transport-client-jsonrpc-http:$koogVersion")

    // Ktor client engine (choose one that fits your needs)
    implementation("io.ktor:ktor-client-cio:$ktorVersion")
}
```

<!--- CLEAR -->

## Create an echo server

An A2A server has four parts:

* An **agent executor** with the logic of your agent.
* An **agent card** that describes the agent to its clients.
* An **A2A server** that connects the agent executor, the card, and the storages.
* A **transport** that serves the A2A server over HTTP.

### Implement the agent executor

An [`AgentExecutor`](api:a2a-server::ai.koog.a2a.server.agent.AgentExecutor) handles one turn of a conversation
each time a client sends a message.
It reports progress by sending events through a `TurnEventProcessor`.

The executor below creates a task, then completes it with a message that repeats the text it received.
Every turn must end in a terminal state, such as `TASK_STATE_COMPLETED`,
or in an interrupted state, such as `TASK_STATE_INPUT_REQUIRED`.

<!--- INCLUDE
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.agentMessage
import ai.koog.a2a.server.turn.sendStatusUpdate
import ai.koog.a2a.server.turn.sendTask

-->
```kotlin
class EchoAgentExecutor : AgentExecutor {
    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        val text = context.params.message.parts
            .filterIsInstance<TextPart>()
            .joinToString(" ") { it.text }

        // Create the task; the server adds the user message to its history
        eventProcessor.sendTask(TaskState.TASK_STATE_WORKING)

        // Complete the task with a reply
        eventProcessor.sendStatusUpdate(
            TaskState.TASK_STATE_COMPLETED,
            eventProcessor.agentMessage(listOf(TextPart("Echo: $text")))
        )
    }
}
```
<!--- KNIT example-agent-to-agent-getting-started-01.kt -->

The `sendTask`, `sendStatusUpdate`, and `agentMessage` helpers fill in the task and context IDs of the turn,
so you do not need to build the events by hand.

### Describe the agent with an agent card

The agent card is a JSON document that clients use to discover your agent.
Each entry in `supportedInterfaces` tells clients where to send requests and which protocol binding and version to use.

<!--- INCLUDE
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.AgentSkill
import ai.koog.a2a.model.TransportProtocol

-->
```kotlin
val agentCard = AgentCard(
    name = "Echo Agent",
    description = "An agent that repeats what you say",
    version = "1.0.0",
    supportedInterfaces = listOf(
        AgentInterface(
            url = "http://localhost:9999/a2a",
            protocolBinding = TransportProtocol.JSONRPC,
            protocolVersion = "1.0",
        )
    ),
    capabilities = AgentCapabilities(
        streaming = true,
        pushNotifications = false,
        extendedAgentCard = false,
    ),
    defaultInputModes = listOf("text/plain"),
    defaultOutputModes = listOf("text/plain"),
    skills = listOf(
        AgentSkill(
            id = "echo",
            name = "Echo",
            description = "Repeats the text of the message",
            tags = listOf("echo"),
        )
    ),
)
```
<!--- KNIT example-agent-to-agent-getting-started-02.kt -->

### Serve the agent over HTTP

Create an [`A2AServer`](api:a2a-server::ai.koog.a2a.server.A2AServer) from the executor and the card,
wrap it in a `JsonRpcServerTransport`, and mount it in a Ktor application with two routes:

* `a2aJsonRpcTransportRoute` serves the A2A JSON-RPC endpoint at the URL from the agent card.
* `a2aAgentCardRoute` serves the agent card at the well-known path, so that clients can discover the agent.

The transport streams events with Server-Sent Events, so the application must install the Ktor `SSE` plugin.

<!--- INCLUDE
import ai.koog.a2a.consts.A2APaths
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport
import ai.koog.a2a.transport.server.jsonrpc.http.a2aAgentCardRoute
import ai.koog.a2a.transport.server.jsonrpc.http.a2aJsonRpcTransportRoute
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE

class EchoAgentExecutor : AgentExecutor {
    override suspend fun execute(context: RequestContext<SendMessageRequest>, eventProcessor: TurnEventProcessor) {}
}

val agentCard: AgentCard = TODO()

-->
```kotlin
fun main() {
    val a2aServer = A2AServer(
        agentExecutor = EchoAgentExecutor(),
        agentCard = agentCard,
    )
    val transport = JsonRpcServerTransport(a2aServer)

    embeddedServer(CIO, port = 9999) {
        install(SSE) // Required for streaming

        routing {
            a2aJsonRpcTransportRoute("/a2a", transport)
            a2aAgentCardRoute(A2APaths.AGENT_CARD_WELL_KNOWN_PATH, agentCard)
        }
    }.start(wait = true)
}
```
<!--- KNIT example-agent-to-agent-getting-started-03.kt -->

!!! note

    `A2AServer` does not authenticate or authorize requests. Before you expose an agent to untrusted clients,
    add authentication and authorization as described in [Security](server/security.md).

## Call the agent from a client

An A2A client takes the following steps to call an agent:

1. Fetch the agent card with an `AgentCardResolver`.
2. Select the interface that the client supports from the card.
3. Create a transport for that interface.
4. Create an [`A2AClient`](api:a2a-client::ai.koog.a2a.client.A2AClient) from the card and the transport.

`UrlAgentCardResolver` fetches the card from the well-known path by default.
The client picks an interface from `supportedInterfaces`, which lists them in the agent's order of preference:
here, the first JSON-RPC interface with protocol version 1.x.
See [Select an interface](client/index.md#select-an-interface) for why the version matters.

<!--- INCLUDE
import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.client.UrlAgentCardResolver
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.transport.client.jsonrpc.http.HttpJsonRpcClientTransport
import ai.koog.a2a.validation.hasMajorVersion
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

-->
```kotlin
@OptIn(ExperimentalUuidApi::class)
suspend fun main() {
    // Discover the agent
    val agentCard = UrlAgentCardResolver(baseUrl = "http://localhost:9999").use { it.resolve() }

    // Pick the first JSON-RPC interface of protocol version 1.x
    val agentInterface = agentCard.supportedInterfaces.first {
        it.protocolBinding == TransportProtocol.JSONRPC && hasMajorVersion(it.protocolVersion, major = 1)
    }

    // Connect to it
    val transport = HttpJsonRpcClientTransport(agentInterface)

    // The client owns the transport and closes it
    A2AClient(card = agentCard, transport = transport).use { client ->
        val request = SendMessageRequest(
            message = Message(
                messageId = Uuid.random().toString(),
                role = Role.ROLE_USER,
                parts = listOf(TextPart("Hello, A2A!")),
            )
        )

        // Waits until the task reaches a terminal or an interrupted state
        when (val response = client.sendMessage(request)) {
            is Message -> println("Message: ${response.parts}")
            is Task -> println("Task ${response.status.state}: ${response.status.message?.parts}")
        }
    }
}
```
<!--- KNIT example-agent-to-agent-getting-started-04.kt -->

`sendMessage` returns a `Message` if the agent answers directly, or a `Task` if the agent works with a task.
The echo agent above creates a task, so you get a `Task` in the `TASK_STATE_COMPLETED` state
with the reply in its status message.

!!! tip

    While the server is running, open `http://localhost:9999/.well-known/agent-card.json` in a browser
    to see the agent card that clients discover.

## Examples

For complete examples that serve a Koog LLM-powered joke agent and a client chat over A2A,
see the [A2A examples](https://github.com/JetBrains/koog/tree/develop/examples/simple-examples/src/main/kotlin/ai/koog/agents/example/a2a)
(`simplejoke` and `advancedjoke`).

## What's next

* Read the [A2A overview](index.md) to learn the protocol concepts and how Koog supports them.
* Learn how to configure the server in [A2A server](server/index.md), and how to implement your agent logic in
  [Agent executor](server/agent-executor.md).
* Learn how to connect a client in [A2A client](client/index.md), and how to send messages, stream results, and manage
  tasks in [Calls and streaming](client/calls.md).
* Serve a Koog agent over A2A, or call A2A agents from a Koog agent, in [A2A and Koog integration](a2a-koog-integration.md).
* Secure the server with [Security](server/security.md), and read about [errors](errors.md).
* If you use the deprecated 0.3 SDK, see [Migrating from 0.3](migration-from-v0_3.md).
