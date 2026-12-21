---
status: beta
---

# Migrating from A2A 0.3

--8<-- "versioning-snippets.md:beta"

Koog supports two versions of the A2A protocol.
The current SDK implements protocol version 1.0.
The previous SDK, which implements protocol version 0.3, is deprecated and kept as a frozen copy
in separate artifacts and packages.
Its documentation is in the [A2A 0.3 SDK](v0_3/index.md) section.

This page covers three situations:

* [Keep 0.3 for now](#keep-03-for-now): you stay on the 0.3 SDK, and only update the artifacts and imports.
* [Move to 1.0](#move-to-10): you rewrite the code for the current SDK.
* [Run both versions during a transition](#run-both-versions-during-a-transition): you serve or call agents
  of both versions from one application.

## Keep 0.3 for now

The 0.3 SDK is the same code as before, with new artifact IDs and packages.
Its behavior and its wire format did not change.
It is deprecated and receives no new features.

### Artifacts

Every `a2a-*` and `agents-features-a2a-*` artifact of the 0.3 SDK got a `v0_3` infix.
The `a2a-*` and `agents-features-a2a-*` IDs now belong to the current SDK, and keep the same version as other Koog
modules.

| 0.3 artifact                                | Current (1.0) artifact                |
|---------------------------------------------|---------------------------------------|
| `a2a-v0_3-core`                             | `a2a-core`                            |
| `a2a-v0_3-client`                           | `a2a-client`                          |
| `a2a-v0_3-server`                           | `a2a-server`                          |
| `a2a-v0_3-test`                             | `a2a-test`                            |
| `a2a-v0_3-transport-core-jsonrpc`           | `a2a-transport-core-jsonrpc`          |
| `a2a-v0_3-transport-client-jsonrpc-http`    | `a2a-transport-client-jsonrpc-http`   |
| `a2a-v0_3-transport-server-jsonrpc-http`    | `a2a-transport-server-jsonrpc-http`   |
| `agents-features-a2a-v0_3-core`             | `agents-features-a2a-core`            |
| `agents-features-a2a-v0_3-client`           | `agents-features-a2a-client`          |
| `agents-features-a2a-v0_3-server`           | `agents-features-a2a-server`          |

For example, to keep a 0.3 server, change the dependencies as follows:

```kotlin
dependencies {
    // Before: ai.koog:a2a-server and ai.koog:a2a-transport-server-jsonrpc-http
    implementation("ai.koog:a2a-v0_3-server:$koogVersion")
    implementation("ai.koog:a2a-v0_3-transport-server-jsonrpc-http:$koogVersion")
}
```

<!--- CLEAR -->

### Packages

The packages got a `v0_3` segment. The classes and functions keep their names.

| 0.3 package prefix                        | Replaces                          |
|-------------------------------------------|-----------------------------------|
| `ai.koog.a2a.v0_3`                        | `ai.koog.a2a`                     |
| `ai.koog.agents.a2a.v0_3`                 | `ai.koog.agents.a2a`              |

For example, `ai.koog.a2a.server.A2AServer` became `ai.koog.a2a.v0_3.server.A2AServer`,
and `ai.koog.agents.a2a.server.feature.A2AAgentServer` became
`ai.koog.agents.a2a.v0_3.server.feature.A2AAgentServer`.
Update the imports, and the code compiles as before.

### Deprecation warnings

Every public declaration of the 0.3 modules is marked `@Deprecated` with the warning level and the message
"The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a."
The annotation has no `ReplaceWith`, because the 1.0 API is not a rename of the 0.3 API.
See [Move to 1.0](#move-to-10) for the differences.

If your build treats warnings as errors, suppress the deprecation warnings until you migrate.
An `import` of a 0.3 class gets the warning too, and `@Suppress("DEPRECATION")` on a function does not cover it:
the annotation covers only the usages inside the declaration it is on.
Suppress the warning for the whole file with `@file:Suppress("DEPRECATION")`, which also covers the imports.
Put it before the `package` line:

```kotlin
@file:Suppress("DEPRECATION")

package com.example.agents

import ai.koog.a2a.v0_3.client.UrlAgentCardResolver

val resolver = UrlAgentCardResolver("http://localhost:8080")
```
<!--- KNIT example-agent-to-agent-migration-suppress-own-package-01.kt -->

You can also turn the warning off for the whole module with the compiler option
`-Xwarning-level=DEPRECATION:disabled`, which the 0.3 modules themselves use.

### Message metadata key and feature storage keys

Some persisted names changed in the 0.3 feature modules, so that they cannot clash with the 1.0 modules
on one classpath:

| Name                                     | 0.3 value                          | 1.0 value                        |
|------------------------------------------|------------------------------------|----------------------------------|
| Key of `MessageA2AMetadata` in the metadata of a Koog message (`MESSAGE_A2A_METADATA_KEY`) | `a2a_0_3_metadata` | `a2a_metadata` |
| Storage key of the `A2AAgentServer` feature | `agents-features-a2a-v0_3-server` | `agents-features-a2a-server`     |
| Storage key of the `A2AAgentClient` feature | `agents-features-a2a-v0_3-client` | `agents-features-a2a-client`     |

The metadata key matters if you persist Koog messages that were converted from A2A messages,
for example, a chat history in a database:

* The 0.3 features read and write only `a2a_0_3_metadata`.
  A message that was stored under the earlier key `a2a_metadata` has no A2A metadata for the 0.3 features:
  `getA2AMetadata()` returns `null`, and `toA2AMessage()` gives the message a new random `messageId`
  and no `contextId`, `taskId`, `referenceTaskIds`, `extensions`, or `metadata`.
  To keep the metadata, copy the value of the old key to the new key in your stored messages.
* The 1.0 features read and write only `a2a_metadata`.
  The 1.0 `MessageA2AMetadata` has the same fields as the 0.3 one and one more optional field, `parts`,
  so the JSON that was written under `a2a_metadata` by the 0.3 SDK before the relocation decodes without changes.
  JSON under `a2a_0_3_metadata` is ignored by the 1.0 features: rename the key when you move stored messages to 1.0.

The feature storage keys are internal names of the agent pipeline.
They matter only if you install both versions of a feature in the same agent, which is allowed because the keys differ.

### Examples

The 0.3 examples are in the
[`v0_3` directory](https://github.com/JetBrains/koog/tree/develop/examples/simple-examples/src/main/kotlin/ai/koog/agents/example/a2a/v0_3)
of the A2A examples.
Their Gradle run tasks have the `V0_3` suffix:

* `runExampleSimpleJokeAgentServerV0_3` and `runExampleSimpleJokeAgentClientV0_3`
* `runExampleAdvancedJokeAgentServerV0_3` and `runExampleAdvancedJokeAgentClientV0_3`

## Move to 1.0

The 1.0 SDK is not source compatible with the 0.3 SDK, because the A2A protocol changed in a breaking way,
and the SDK follows the protocol.
Plan to review every place that touches an A2A type.
Start with [Getting started](getting-started.md): it builds a server and a client with the 1.0 API.

### Protocol changes

The list below covers the changes that affect the code of an SDK user.
For the complete protocol, read the [A2A specification, version 1.0.1](https://a2a-protocol.org/v1.0.1/specification/).

* **Method names.** JSON-RPC methods are named after the operations.

    | 0.3                                    | 1.0                                  |
    |----------------------------------------|--------------------------------------|
    | `message/send`                         | `SendMessage`                        |
    | `message/stream`                       | `SendStreamingMessage`               |
    | `tasks/get`                            | `GetTask`                            |
    | `tasks/cancel`                         | `CancelTask`                         |
    | `tasks/resubscribe`                    | `SubscribeToTask`                    |
    | `tasks/pushNotificationConfig/set`     | `CreateTaskPushNotificationConfig`   |
    | `tasks/pushNotificationConfig/get`     | `GetTaskPushNotificationConfig`      |
    | `tasks/pushNotificationConfig/list`    | `ListTaskPushNotificationConfigs`    |
    | `tasks/pushNotificationConfig/delete`  | `DeleteTaskPushNotificationConfig`   |
    | `agent/getAuthenticatedExtendedCard`   | `GetExtendedAgentCard`               |
    | (none)                                 | `ListTasks`                          |

* **Protocol version header.** Every request must carry the `A2A-Version` header.
  A request without it is treated as a version 0.3 request.
  The 0.3 header `X-A2A-Extensions` is now `A2A-Extensions`.
* **No `kind` discriminator.** Messages, tasks, parts, and events no longer have a `kind` field.
  `SendMessage` returns an object with either a `task` or a `message` member, and every stream event is
  an object with one member: `task`, `message`, `statusUpdate`, or `artifactUpdate`.
* **No `final` flag.** A status update does not say that it is the last one.
  A client reads the state of the task: a terminal state ends the task, and an interrupted state, such as
  `TASK_STATE_INPUT_REQUIRED`, pauses it.
* **Enum values.** Task states and roles are `TASK_STATE_*` and `ROLE_*`, for example `TASK_STATE_COMPLETED`
  and `ROLE_USER`, and each enum has an `UNSPECIFIED` value.
* **Blocking by default.** `SendMessage` waits until the task reaches a terminal or an interrupted state.
  The `blocking` option of the configuration is replaced with `returnImmediately`, which has the inverse meaning.
  Without `blocking`, a 0.3 server returned the first event of the turn.
* **Streams.** The first event of a task stream is the `Task` snapshot, and a stream of a message-only reply
  has one message.
  `SubscribeToTask` also starts with the snapshot, and is rejected for a task in a terminal state.
* **Agent card.** `supportedInterfaces` replaces `url`, `preferredTransport`, `additionalInterfaces`, and
  `protocolVersion`: each interface has its own `url`, `protocolBinding`, `protocolVersion`, and an optional `tenant`.
  `security` became `securityRequirements`, `supportsAuthenticatedExtendedCard` became
  `capabilities.extendedAgentCard`, and `stateTransitionHistory` was removed.
  An API key scheme has `location` instead of `in`.
* **Parts.** A file part is either `raw` (bytes) or `url`, and every part can have a `filename` and a `mediaType`.
* **Tenants.** Requests have an optional `tenant`, which the client takes from the agent interface of the card.
* **Push notifications.** A push notification config is a flat object with `url`, `token`, and `authentication`,
  and a webhook receives the same stream response objects as a stream.
* **Errors.** The error codes are mostly the same.
  The code `-32007` is now "extended agent card not configured", and the codes `-32008`
  (extension support required) and `-32009` (version not supported) are new.
  Errors of the protocol carry an `ErrorInfo` entry in their details.
  See [Errors](errors.md).

### API mapping

The tables below map the 0.3 API of Koog to the 1.0 API.
The class names of the 0.3 API are in the `ai.koog.a2a.v0_3` packages.

#### Client

| 0.3                                                                          | 1.0                                                                                                           |
|------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------|
| `A2AClient(transport, agentCardResolver)`, then `connect()`                  | `A2AClient(card, transport)`. Resolve the card first, there is no `connect()`.                                |
| `cachedAgentCard()`, `getAgentCard()`                                        | `client.card` is the card the client is bound to. Resolve a new card with the `AgentCardResolver`.            |
| `HttpJSONRPCClientTransport(url = ...)`                                      | `HttpJsonRpcClientTransport(agentInterface)`, with the interface picked from `card.supportedInterfaces`.      |
| `UrlAgentCardResolver(baseUrl, path, httpClient)`                            | `UrlAgentCardResolver(baseUrl, path, baseHttpClient)`, which is `AutoCloseable`.                              |
| `Request(data = params)` and `Response<T>` wrappers                          | None. Pass the request object, and get the result object.                                                     |
| `MessageSendParams`, `MessageSendConfiguration`                              | `SendMessageRequest`, `SendMessageConfiguration`                                                              |
| `TaskQueryParams(id)`, `TaskIdParams(id)`                                    | `GetTaskRequest(id)`, `CancelTaskRequest(id)`, `SubscribeToTaskRequest(id)`                                   |
| `sendMessage` returns `Response<CommunicationEvent>` (`Message` or `Task`)   | `sendMessage` returns `ResponseEvent` (`Message` or `Task`).                                                  |
| `sendMessageStreaming` returns `Flow<Response<Event>>`                       | `sendMessageStreaming` returns `Flow<Event>`.                                                                 |
| `resubscribeTask`                                                            | `subscribeToTask`                                                                                             |
| `getAuthenticatedExtendedAgentCard`, which replaces the cached card          | `getExtendedAgentCard`, which returns the extended card and keeps `card` unchanged.                           |
| `setTaskPushNotificationConfig`, `listTaskPushNotificationConfig`            | `createTaskPushNotificationConfig`, `listTaskPushNotificationConfigs`                                         |
| (none)                                                                       | `listTasks`                                                                                                   |
| `A2AClient` is not closeable                                                 | `A2AClient` is `AutoCloseable` and owns the transport: `close()` closes it.                                   |
| `Role.User`, `Role.Agent`                                                    | `Role.ROLE_USER`, `Role.ROLE_AGENT`                                                                           |
| `TaskState.Working`, `Completed`, `InputRequired`, ...                       | `TaskState.TASK_STATE_WORKING`, `TASK_STATE_COMPLETED`, `TASK_STATE_INPUT_REQUIRED`, ...                      |
| `TaskEvent.final`, `event.kind`                                              | `event.status.state.terminal`. There is no `kind`: match the event by its type.                               |
| `FilePart(FileWithBytes)`, `FilePart(FileWithUri)`                           | `FileBytesPart`, `FileUrlPart`; `filename` and `mediaType` are on every part.                                 |
| `blocking = true` in the configuration                                       | The default. Set `returnImmediately = true` for the old default behavior.                                     |

For the details of the 1.0 client, see [A2A client](client/index.md) and [Calls and streaming](client/calls.md).

The example below sends a message and reads the stream, the way a 0.3 client did
with `Request`, `response.data`, and `event.final`:

<!--- INCLUDE
import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.client.UrlAgentCardResolver
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskStatusUpdateEvent
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.transport.client.jsonrpc.http.HttpJsonRpcClientTransport
import ai.koog.a2a.validation.hasMajorVersion
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

-->
```kotlin
@OptIn(ExperimentalUuidApi::class)
suspend fun askAgent(baseUrl: String, text: String) {
    // 0.3: val client = A2AClient(HttpJSONRPCClientTransport(url), UrlAgentCardResolver(baseUrl)); client.connect()
    val card = UrlAgentCardResolver(baseUrl).use { it.resolve() }
    // The URL comes from the card: pick the first JSON-RPC interface of protocol version 1.x
    val agentInterface = card.supportedInterfaces.first {
        it.protocolBinding == TransportProtocol.JSONRPC && hasMajorVersion(it.protocolVersion, major = 1)
    }
    val transport = HttpJsonRpcClientTransport(agentInterface)

    A2AClient(card, transport).use { client ->
        // 0.3: Request(data = MessageSendParams(Message(role = Role.User, ...)))
        val request = SendMessageRequest(
            message = Message(
                messageId = Uuid.random().toString(),
                role = Role.ROLE_USER,
                parts = listOf(TextPart(text)),
            )
        )

        // 0.3: response.data
        when (val response = client.sendMessage(request)) {
            is Message -> println("Message: ${response.parts}")
            is Task -> println("Task ${response.status.state}")
        }

        // 0.3: Flow<Response<Event>>, with event.final to find the last update
        client.sendMessageStreaming(request).collect { event ->
            when (event) {
                is Message -> println("Message: ${event.parts}")
                is TaskStatusUpdateEvent -> if (event.status.state.terminal) println("The task is finished")
                else -> Unit
            }
        }
    }
}
```
<!--- KNIT example-agent-to-agent-migration-01.kt -->

#### Server

| 0.3                                                                                  | 1.0                                                                                                                           |
|--------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------------------------------------------------|
| `AgentExecutor.execute(RequestContext<MessageSendParams>, SessionEventProcessor)`    | `AgentExecutor.execute(RequestContext<SendMessageRequest>, TurnEventProcessor)`                                               |
| `ai.koog.a2a.v0_3.server.session` package                                            | `ai.koog.a2a.server.turn` package                                                                                             |
| `AgentExecutor.cancel(RequestContext<TaskIdParams>, ...)`                            | `AgentExecutor.cancel(RequestContext<CancelTaskRequest>, ...)`                                                                |
| `SessionEventProcessor.sendMessage`, `sendTaskEvent`, `close`                        | `TurnEventProcessor.sendMessage`, `sendTaskEvent`, and the helpers `sendTask`, `sendStatusUpdate`, `sendArtifact`, `agentMessage`. There is no `close`. |
| Last status update with `final = true`                                               | Send a terminal or an interrupted state with `sendStatusUpdate`, and return from `execute`. The turn ends when `execute` returns. |
| A reply message with `taskId = context.taskId`                                       | A message reply is not a part of a task: `taskId = null`, for example `agentMessage(parts, taskId = null)`.                   |
| `context.messageStorage` (`ContextMessageStorage`), `context.taskStorage`            | Removed. `A2AServer` has no `messageStorage` parameter. Use `context.task` and `context.referencedTasks`, and the optional `MessageStorage` helpers: see [Conversation memory](server/agent-executor.md#conversation-memory). |
| `A2AServer(agentExecutor, agentCard, ..., messageStorage, ...)`                      | `A2AServer(agentExecutor, agentCard, ...)` with the new parameters `pushDelivery`, `streamDelivery`, and `loadReferencedTasks`. See [A2A server](server/index.md#server-parameters). |
| `TaskStorage`, `PushNotificationConfigStorage` implementations                       | The interfaces changed. Rewrite custom storages: see [Storage and tenants](server/storage.md).                                |
| `AgentCard(protocolVersion, url, preferredTransport, additionalInterfaces, security, supportsAuthenticatedExtendedCard, ...)` | `AgentCard(supportedInterfaces = listOf(AgentInterface(url, protocolBinding, protocolVersion)), securityRequirements, ...)` and `capabilities.extendedAgentCard`. See [Agent card](server/index.md#agent-card). |
| `HttpJSONRPCServerTransport(server).start(engineFactory, port, path, wait, agentCard, agentCardPath)`, `stop()` | The standalone server is removed. Mount routes into your Ktor application: `a2aJsonRpcTransportRoute` and `a2aAgentCardRoute`. See [HTTP transport](server/transport.md). |
| `transport.transportRoutes(route, path)`                                             | `route.a2aJsonRpcTransportRoute(path, transport, heartbeatPeriod, customizeCallContext)`                                      |
| `A2AConsts.AGENT_CARD_WELL_KNOWN_PATH`                                               | `A2APaths.AGENT_CARD_WELL_KNOWN_PATH`                                                                                         |
| `JSONRPCServerTransport`                                                             | `JsonRpcServerTransport`, which rejects unsupported `A2A-Version` values.                                                     |
| `JSONRPCJson`                                                                        | `A2AJson`, the `Json` configuration for A2A models on the wire.                                                               |
| `ai.koog.a2a.transport.jsonrpc.A2AMethod`                                            | `ai.koog.a2a.transport.A2AMethod`                                                                                             |
| Authentication, extensions, and shutdown: no dedicated API                           | See [Security](server/security.md), [HTTP transport](server/transport.md#extensions), and [Shutdown](server/shutdown.md).     |

For the details of the 1.0 server, see [A2A server](server/index.md) and [Agent executor](server/agent-executor.md).

The example below shows an executor that ends its turn the 1.0 way, and the Ktor application that replaces
`transport.start(...)`:

<!--- INCLUDE
import ai.koog.a2a.consts.A2APaths
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.agentMessage
import ai.koog.a2a.server.turn.sendStatusUpdate
import ai.koog.a2a.server.turn.sendTask
import ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport
import ai.koog.a2a.transport.server.jsonrpc.http.a2aAgentCardRoute
import ai.koog.a2a.transport.server.jsonrpc.http.a2aJsonRpcTransportRoute
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE

-->
```kotlin
class MigratedAgentExecutor : AgentExecutor {
    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        // 0.3: sendTaskEvent(TaskStatusUpdateEvent(..., state = Working, final = false))
        eventProcessor.sendTask(TaskState.TASK_STATE_WORKING)

        // 0.3: sendTaskEvent(TaskStatusUpdateEvent(..., state = Completed, final = true))
        eventProcessor.sendStatusUpdate(
            TaskState.TASK_STATE_COMPLETED,
            eventProcessor.agentMessage(listOf(TextPart("Done"))),
        )
    }
}

// 0.3: HttpJSONRPCServerTransport(server).start(CIO, port = 9999, path = "/a2a", wait = true, agentCard = agentCard)
fun startServer(agentCard: AgentCard) {
    val transport = JsonRpcServerTransport(A2AServer(MigratedAgentExecutor(), agentCard))

    embeddedServer(CIO, port = 9999) {
        install(SSE) // Required for streaming

        routing {
            a2aJsonRpcTransportRoute("/a2a", transport)
            a2aAgentCardRoute(A2APaths.AGENT_CARD_WELL_KNOWN_PATH, agentCard)
        }
    }.start(wait = true)
}
```
<!--- KNIT example-agent-to-agent-migration-02.kt -->

#### Koog agent features

The two features keep their names, their `Config`, and the `a2aAgentServer()`, `withA2AAgentServer`,
`a2aAgentClient()`, `withA2AAgentClient`, and `a2aClientOrThrow` accessors.
The feature nodes are removed.

| 0.3                                                                                | 1.0                                                                                                                       |
|------------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------|
| `A2AAgentServer(context: RequestContext<MessageSendParams>, eventProcessor: SessionEventProcessor)` | `A2AAgentServer(context: RequestContext<SendMessageRequest>, eventProcessor: TurnEventProcessor)`              |
| `nodeA2ARespondMessage`, `nodeA2ARespondTaskEvent`                                 | Removed. Write a node that calls `eventProcessor.sendMessage`, `sendStatusUpdate`, or `sendArtifact` inside `withA2AAgentServer`. |
| `nodeA2AMessageStorageSave`, `nodeA2AMessageStorageLoad`, `nodeA2AMessageStorageReplace` | Removed, with `context.messageStorage`. Bind a `ContextMessageStorage` in the executor, and use it in your node.   |
| `nodeA2ATaskGet`, `nodeA2ATaskGetAll`, `A2ATaskGetParams`, `A2ATaskGetAllParams`   | Removed. Read `context.task` and `context.referencedTasks` with `withA2AAgentServer`.                                     |
| `A2AAgentClient(a2aClients: Map<String, A2AClient>)`                               | Same, with the 1.0 `A2AClient`.                                                                                           |
| The 13 `nodeA2AClient*` nodes, `A2AClientRequest`, `A2AClientAgentInfo`            | Removed. Write a node that calls `a2aClientOrThrow(agentId)` inside `withA2AAgentClient`.                                 |
| `toKoogMessage`, `toA2AMessage`, `toKoogPart`, `toA2APart`                         | Same names. See [Convert messages](a2a-koog-integration.md#convert-messages) for the 1.0 part mapping.                    |
| `MessageA2AMetadata` under `a2a_0_3_metadata`                                      | `MessageA2AMetadata` under `a2a_metadata`, with the new optional `parts`. See [the metadata key](#message-metadata-key-and-feature-storage-keys). |

The features themselves are thin by design, so a node is a few lines of code.
See [Write your own nodes](a2a-koog-integration.md#write-your-own-nodes) for node factories that replace the removed nodes.

### Wire compatibility

The 0.3 and 1.0 SDKs cannot talk to each other:

* A 1.0 server answers a request of a 0.3 client with the "version not supported" error (`-32009`).
  A 0.3 client sends no `A2A-Version` header, which the specification treats as version `0.3`,
  and the server checks the version before it looks at the method name, so a 0.3 method name
  such as `message/send` gets this error too. A request with a version that the server does not accept
  gets it as well.
* A 0.3 client cannot read the card of a 1.0 server, because the 1.0 card has no `url`.
* A 1.0 client cannot use the card of a 0.3 server, because the 0.3 card has no `supportedInterfaces`.
  A 1.0 client also calls `SendMessage`, which a 0.3 server does not know.

Adding `0.3` to `supportedVersions` of `JsonRpcServerTransport` does not change this: it only lets requests
without the version header pass the version check.

To migrate without downtime, run both versions side by side, as described below, and move the clients one by one.

## Run both versions during a transition

The two SDKs can be on one classpath, because they use different artifacts and packages.
A 0.3 server and a 1.0 server can also run in one Ktor application on different paths.
This was verified by running both servers in one application, calling each of them with a client of its own version,
including streaming, with and without a `ContentNegotiation` plugin in the application.

Keep the following in mind:

* **Dependencies.** Add the artifacts of both versions, for example `a2a-server` and `a2a-v0_3-server`.
  Import the 0.3 classes from `ai.koog.a2a.v0_3`, and suppress the [deprecation warnings](#deprecation-warnings).
* **Paths.** Mount each transport on its own path, for example `/a2a` for 1.0 and `/v0_3/agent` for 0.3.
  Each card points to the path of its own transport: `url` in the 0.3 card, and `supportedInterfaces` in the 1.0 card.
* **Agent cards.** Only one card can be served at the well-known path, `/.well-known/agent-card.json`.
  Serve the 1.0 card there, because the 1.0 clients look for it by default, and serve the 0.3 card at another path.
  The 0.3 clients must then pass that path to `UrlAgentCardResolver(baseUrl, path)`.
  A 0.3 client that fetches the 1.0 card at the well-known path fails to read it.
* **The `SSE` plugin.** Both transports require it. Install it once, in the application.
* **The `ContentNegotiation` plugin.** The 1.0 routes do not install it, and the 0.3 `transportRoutes` installs it
  for its own route.
  If your application installs `ContentNegotiation` itself, install it in the `routing { }` block.
  Installing it on the application, next to the 0.3 route, fails at startup
  with a `DuplicatePluginException`.
* **0.3 card route.** `transportRoutes` does not serve the card. Serve it yourself, for example with `get(...)`.

The example below uses the deprecated 0.3 API, so the documentation build compiles it with the deprecation warnings
suppressed. In your own code, suppress them as described in [Deprecation warnings](#deprecation-warnings).
It assumes that `transport10`, `agentCard10`, `transport03`, and `agentCard03` are created as described
in [A2A server](server/index.md) and in the [0.3 documentation](v0_3/a2a-server.md).

<!--- INCLUDE
import ai.koog.a2a.consts.A2APaths
import ai.koog.a2a.model.AgentCard as AgentCard10
import ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport
import ai.koog.a2a.transport.server.jsonrpc.http.a2aAgentCardRoute
import ai.koog.a2a.transport.server.jsonrpc.http.a2aJsonRpcTransportRoute
import ai.koog.a2a.v0_3.model.AgentCard
import ai.koog.a2a.v0_3.transport.jsonrpc.model.JSONRPCJson
import ai.koog.a2a.v0_3.transport.server.jsonrpc.http.HttpJSONRPCServerTransport
import io.ktor.http.ContentType
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE

val transport10: JsonRpcServerTransport get() = TODO()
val agentCard10: AgentCard10 get() = TODO()
val transport03: HttpJSONRPCServerTransport get() = TODO()
val agentCard03: AgentCard get() = TODO()

fun main() {
-->
<!--- SUFFIX
}
-->
```kotlin
embeddedServer(CIO, port = 8080) {
    install(SSE)

    routing {
        // 1.0: the endpoint and the card at the well-known path
        a2aJsonRpcTransportRoute("/a2a", transport10)
        a2aAgentCardRoute(A2APaths.AGENT_CARD_WELL_KNOWN_PATH, agentCard10)

        // 0.3: the endpoint and the card at another path
        route("/v0_3") {
            transport03.transportRoutes(this, "/agent") // HttpJSONRPCServerTransport
            get("/agent-card.json") {
                call.respondText(
                    JSONRPCJson.encodeToString(AgentCard.serializer(), agentCard03),
                    ContentType.Application.Json,
                )
            }
        }
    }
}.start(wait = true)
```
<!--- KNIT example-agent-to-agent-legacy-migration-01.kt -->

A 0.3 client then reads the card with `UrlAgentCardResolver(baseUrl = "http://localhost:8080", path = "/v0_3/agent-card.json")`,
and a 1.0 client reads it with `UrlAgentCardResolver(baseUrl = "http://localhost:8080")`.

When the last 0.3 client has moved to 1.0, remove the 0.3 routes and artifacts.
