---
status: beta
---

# A2A server

--8<-- "versioning-snippets.md:beta"

The A2A server exposes your agent through the A2A protocol.
It receives requests from A2A clients, runs your agent logic, tracks the tasks that your agent works on,
and streams the results back.
It implements the [A2A protocol specification](https://a2a-protocol.org/v1.0.1/specification/) version 1.0.

To try a minimal server first, see [Getting started](../getting-started.md).

## Dependencies

A2A dependencies are **not** included in `koog-agents`. To use the A2A server, add the following dependencies
to your `build.gradle.kts`:

```kotlin
dependencies {
    // A2A server and its in-memory storages
    implementation("ai.koog:a2a-server:$koogVersion")

    // HTTP JSON-RPC transport and Ktor routes
    // (to use another server framework, depend on a2a-transport-core-jsonrpc instead)
    implementation("ai.koog:a2a-transport-server-jsonrpc-http:$koogVersion")

    // Ktor server engine (choose one that fits your needs) and Server-Sent Events for streaming
    implementation("io.ktor:ktor-server-cio:$ktorVersion")
    implementation("io.ktor:ktor-server-sse:$ktorVersion")
}
```

<!--- CLEAR -->

## How the server works

The server connects a transport to your agent logic:

```mermaid
flowchart LR
    Client["A2A client"] --> Transport["Server transport"]
    Transport --> Server["A2AServer"]
    Server -->|"one turn per message"| Executor["AgentExecutor"]
    Executor -->|"events"| Processor["TurnEventProcessor"]
    Processor --> Storage[("TaskStorage")]
    Processor --> Streams["Streams of the task"]
    Processor --> Push["Push notifications"]
```

<!--- CLEAR -->

* The **server transport** receives requests from clients, passes them to the server,
  and sends the responses back. Koog provides the JSON-RPC transport, which you serve over HTTP
  with Ktor routes or another framework. See [HTTP transport](transport.md).
* [`A2AServer`](api:a2a-server::ai.koog.a2a.server.A2AServer) validates every request and implements
  the A2A operations: sending messages, reading, listing, and cancelling tasks, subscribing to a task,
  and managing push notification configs.
* A message that starts or continues a task starts a **turn**:
  the server calls your [`AgentExecutor`](api:a2a-server::ai.koog.a2a.server.agent.AgentExecutor) once.
  The server runs the turns of a task one at a time.
  See [Agent executor](agent-executor.md).
* The executor sends events through a [`TurnEventProcessor`](api:a2a-server::ai.koog.a2a.server.turn.TurnEventProcessor).
  The processor checks the events, saves them in the task storage,
  and delivers them to every client that follows the task.

## Complete server setup

The following example runs an A2A server from scratch. The executor creates a task, works for a second,
and completes the task.

<!--- INCLUDE
import ai.koog.a2a.consts.A2APaths
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.AgentSkill
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.model.TransportProtocol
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
import kotlinx.coroutines.delay

-->
```kotlin
fun main() {
    // 1. Create the agent executor with the logic of your agent
    val agentExecutor = object : AgentExecutor {
        override suspend fun execute(
            context: RequestContext<SendMessageRequest>,
            eventProcessor: TurnEventProcessor
        ) {
            // Create the task; the server adds the user message to its history
            eventProcessor.sendTask(TaskState.TASK_STATE_WORKING)

            // Simulate some work
            delay(1000)

            // Complete the task with a reply
            eventProcessor.sendStatusUpdate(
                TaskState.TASK_STATE_COMPLETED,
                eventProcessor.agentMessage(listOf(TextPart("Task completed successfully!"))),
            )
        }
    }

    // 2. Describe the agent with an agent card
    val agentCard = AgentCard(
        name = "Worker Agent",
        description = "An agent that completes a task after some work",
        version = "1.0.0",
        supportedInterfaces = listOf(
            AgentInterface(
                url = "http://localhost:8080/a2a",
                protocolBinding = TransportProtocol.JSONRPC,
                protocolVersion = "1.0",
            )
        ),
        capabilities = AgentCapabilities(streaming = true),
        defaultInputModes = listOf("text/plain"),
        defaultOutputModes = listOf("text/plain"),
        skills = listOf(
            AgentSkill(
                id = "work",
                name = "Work",
                description = "Completes a task",
                tags = listOf("work"),
            )
        ),
    )

    // 3. Create the A2A server (or your extended version of it)
    val a2aServer = A2AServer(agentExecutor, agentCard)

    // 4. Create the JSON-RPC transport over the server
    val transport = JsonRpcServerTransport(a2aServer)

    // 5. Serve the transport and the agent card with Ktor
    embeddedServer(CIO, port = 8080) {
        install(SSE) // Required for streaming support

        routing {
            a2aJsonRpcTransportRoute("/a2a", transport)
            a2aAgentCardRoute(A2APaths.AGENT_CARD_WELL_KNOWN_PATH, agentCard)
        }
    }.start(wait = true)
}
```
<!--- KNIT example-agent-to-agent-server-01.kt -->

To serve the agent in an existing Ktor application, mount the same routes into its `routing` block.

Ktor is not required. `JsonRpcServerTransport` does not depend on any HTTP framework,
so you can serve the agent with another framework, such as Spring,
see [Use another server framework](transport.md#use-another-server-framework).

!!! note

    `A2AServer` does not authenticate or authorize requests. Before you expose an agent to untrusted clients,
    add authentication and authorization as described in [Security](security.md).

## Server parameters

Apart from the required `agentExecutor` and `agentCard`, `A2AServer` has the following optional parameters:

| Parameter             | Default                           | Purpose                                                                                                                                                         |
|-----------------------|-----------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `agentCardExtended`   | `null`                            | The extended agent card for clients that ask for it. See [Extended agent card](#extended-agent-card).                                                           |
| `taskStorage`         | `InMemoryTaskStorage()`           | Where the server stores tasks, their history, and artifacts. The in-memory storage is meant for development and testing. See [Storage and tenants](storage.md). |
| `pushConfigStorage`   | `null`                            | Storage of push notification configs. Push notifications work only if it and `pushSender` are set and the card declares `pushNotifications`. See [Push notifications](push-notifications.md). |
| `pushSender`          | `null`                            | Sends the push notifications, for example, `SimplePushNotificationSender`. See [Push notifications](push-notifications.md#send-notifications).                  |
| `pushDelivery`        | `PushDeliveryConfig.Resync()`     | How push notifications queue up for a webhook that falls behind. See [Slow webhooks](push-notifications.md#slow-webhooks).                                      |
| `streamDelivery`      | `StreamDeliveryConfig.Evict()`    | What the server does when the client of a stream does not read events fast enough. See [Slow clients](streaming.md#slow-clients).                               |
| `idGenerator`         | `UuidIdGenerator`                 | Generates the IDs of the tasks, contexts, push notification configs, and messages that the server creates. The default generates random UUIDs. See [Task storage](storage.md#task-storage). |
| `coroutineScope`      | `CoroutineScope(SupervisorJob())` | The scope of the turns, agent jobs, and event processing. A failing agent does not cancel it.                                                                   |
| `loadReferencedTasks` | `false`                           | Whether the server reads the tasks listed in `referenceTaskIds` of a message before the turn starts and passes them as `RequestContext.referencedTasks`.        |

For the full contract of every parameter, see the [`A2AServer`](api:a2a-server::ai.koog.a2a.server.A2AServer) API reference.

## Agent card

The agent card is a JSON document that describes your agent to its clients.
Clients usually fetch it from the well-known path, `/.well-known/agent-card.json`,
which you serve with the `a2aAgentCardRoute` route. See [Agent card route](transport.md#agent-card-route).

An [`AgentCard`](api:a2a-core::ai.koog.a2a.model.AgentCard) has the following main fields:

| Field                  | Purpose                                                                                                                                         |
|------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------|
| `name`, `description`, `version` | Identity of the agent. The version format is up to you.                                                                               |
| `supportedInterfaces`  | Where and how to reach the agent. Every entry has a `url`, a `protocolBinding`, a `protocolVersion`, and an optional `tenant`. The first entry is preferred. |
| `capabilities`         | Optional features of the agent: `streaming`, `pushNotifications`, `extendedAgentCard`, and `extensions`.                                        |
| `securitySchemes`, `securityRequirements` | How clients authenticate. See the example below.                                                                             |
| `defaultInputModes`, `defaultOutputModes` | MIME types that the agent accepts and produces by default.                                                                   |
| `skills`               | The things the agent can do. Every skill has an `id`, a `name`, a `description`, and `tags`.                                                    |
| `provider`, `iconUrl`, `documentationUrl` | Optional information about the provider and the agent.                                                                       |

The following card declares a JSON-RPC interface for protocol version 1.0 that is scoped to a tenant,
streaming support, a required extension, and bearer token authentication:

<!--- INCLUDE
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentExtension
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.AgentProvider
import ai.koog.a2a.model.AgentSkill
import ai.koog.a2a.model.HTTPAuthSecurityScheme
import ai.koog.a2a.model.SecurityRequirement
import ai.koog.a2a.model.StringList
import ai.koog.a2a.model.TransportProtocol

-->
```kotlin
val agentCard = AgentCard(
    // Identity
    name = "Recipe Assistant",
    description = "An agent that gives cooking advice and generates recipes",
    version = "2.1.0",

    // How to reach the agent
    supportedInterfaces = listOf(
        AgentInterface(
            url = "https://api.example.com/a2a",
            protocolBinding = TransportProtocol.JSONRPC,
            protocolVersion = "1.0",
            tenant = "kitchen", // Optional: clients send it in the `tenant` field of every request
        )
    ),

    // Optional features
    capabilities = AgentCapabilities(
        streaming = true,
        pushNotifications = false,
        extendedAgentCard = false,
        extensions = listOf(
            AgentExtension(
                uri = "https://example.com/extensions/units/v1",
                description = "Converts the units of the recipes",
                required = true,
            )
        ),
    ),

    // Content types
    defaultInputModes = listOf("text/plain", "image/jpeg"),
    defaultOutputModes = listOf("text/plain", "application/json"),

    // Authentication: the key of a scheme is the name that the requirements refer to
    securitySchemes = mapOf(
        "bearer" to HTTPAuthSecurityScheme(
            scheme = "Bearer",
            bearerFormat = "JWT",
            description = "JWT token authentication",
        )
    ),
    securityRequirements = listOf(
        SecurityRequirement(schemes = mapOf("bearer" to StringList(listOf("read", "write"))))
    ),

    // Skills
    skills = listOf(
        AgentSkill(
            id = "recipe-generation",
            name = "Recipe generation",
            description = "Generates recipes from ingredients and dietary restrictions",
            tags = listOf("cooking", "recipes"),
            examples = listOf("Create a vegan pasta recipe with mushrooms"),
        )
    ),

    // Branding
    iconUrl = "https://example.com/agent-icon.png",
    documentationUrl = "https://docs.example.com/recipe-agent",
    provider = AgentProvider(organization = "CookingAI Inc.", url = "https://cookingai.com"),
)
```
<!--- KNIT example-agent-to-agent-server-02.kt -->

The card that you pass to `A2AServer` is not only a description, because the server enforces what it declares:

* If `capabilities.streaming` is not `true`, the server rejects SendStreamingMessage and SubscribeToTask requests with
  an unsupported operation error. See [Responses and streaming](streaming.md).
* Push notifications work only if `capabilities.pushNotifications` is `true` and the server has both a push
  notification config storage and a sender.
* Extended card requests work only if `capabilities.extendedAgentCard` is `true`.
* The server rejects requests that don't activate all the extensions that the card marks as `required`.
  See [Extensions](transport.md#extensions).

Make sure that the card you serve to clients and the card you pass to `A2AServer` are the same.
The `securitySchemes` and `securityRequirements` fields only describe the authentication to clients,
the server does not enforce them. See [Security](security.md).

### Extended agent card

An agent can offer a more detailed card to authenticated clients, for example, with additional skills
that are not for the public.
To enable it, set `capabilities.extendedAgentCard` to `true` in the card, and pass the extended card to the server
as `agentCardExtended`.
Clients then get it with the GetExtendedAgentCard operation.

<!--- INCLUDE
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.AgentSkill
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor

val agentExecutor = object : AgentExecutor {
    override suspend fun execute(context: RequestContext<SendMessageRequest>, eventProcessor: TurnEventProcessor) {}
}

val agentCard = AgentCard(
    name = "Recipe Assistant",
    description = "An agent that gives cooking advice and generates recipes",
    version = "2.1.0",
    supportedInterfaces = listOf(AgentInterface("http://localhost:8080/a2a", TransportProtocol.JSONRPC, "1.0")),
    capabilities = AgentCapabilities(streaming = true),
    defaultInputModes = listOf("text/plain"),
    defaultOutputModes = listOf("text/plain"),
    skills = listOf(AgentSkill("recipes", "Recipes", "Generates recipes", listOf("cooking"))),
)

-->
```kotlin
// The card that clients discover advertises that an extended card exists
val publicCard = agentCard.copy(
    capabilities = agentCard.capabilities.copy(extendedAgentCard = true)
)

val extendedCard = publicCard.copy(
    skills = publicCard.skills + AgentSkill(
        id = "meal-planning",
        name = "Meal planning",
        description = "Plans the meals of a week for subscribed users",
        tags = listOf("cooking", "planning"),
    )
)

val a2aServer = A2AServer(
    agentExecutor = agentExecutor,
    agentCard = publicCard,
    agentCardExtended = extendedCard,
)
```
<!--- KNIT example-agent-to-agent-server-03.kt -->

The server fails GetExtendedAgentCard in the following cases:

* The card does not declare `extendedAgentCard`: the request fails as an unsupported operation.
* The card declares it, but `agentCardExtended` is not set: the request fails with an
  "extended agent card not configured" error.

By default, the server returns the extended card to everyone who can call the server.
To restrict it to authenticated clients, authorize `GetExtendedAgentCard` in `checkRequest`,
see [Security](security.md#authorize-the-operations).
Unlike the other operations, GetExtendedAgentCard does not require the extensions that the card marks as required,
so that a client can learn from the extended card which extensions to activate.

## Extending A2AServer

`A2AServer` is an `open` class that you can customize on two levels:

* [Hooks](#hooks) are `protected open` members for behavior that is shared by many operations.
* [Protocol methods](#protocol-methods): every operation that `A2AServer` implements is `open` too,
  so you can customize a single operation.

### Hooks

The hooks and the two public `open` methods that stop the server are:

| Member                                                                        | What it is for                                                                                                                              |
|-------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------|
| `checkRequest(method, ctx)`                                                   | Runs before every operation. Use it to authorize requests, see [Security](security.md). The default checks the required extensions, so call `super` to keep the check. |
| `failureMessage(taskId, contextId, error)`                                    | Builds the status message of a task that the server marks as failed. See [Failures](agent-executor.md#failures).                            |
| `validatePushNotificationConfig(config, ctx)`                                 | Rejects unwanted push notification configs, for example, webhook URLs that are not on an allow-list. See [Validate the configs](push-notifications.md#validate-the-configs). |
| `shutdown(gracePeriod)` and `cancel(cause)`                                   | Stop the server. An override must call `super`, because only `super` stops the turns and the acceptance of requests. See [Shutdown](shutdown.md).                        |

<!--- INCLUDE
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.transport.A2AMethod
import ai.koog.a2a.transport.ServerCallContext
import kotlin.time.Duration

-->
```kotlin
class MyA2AServer(
    agentExecutor: AgentExecutor,
    agentCard: AgentCard,
) : A2AServer(agentExecutor, agentCard) {
    override suspend fun checkRequest(method: A2AMethod, ctx: ServerCallContext) {
        super.checkRequest(method, ctx) // Keeps the required extensions check

        // Your checks for every operation, for example, authorization
    }

    override suspend fun shutdown(gracePeriod: Duration) {
        super.shutdown(gracePeriod) // Required: stops the turns and the acceptance of requests

        // Release your own resources
    }
}
```
<!--- KNIT example-agent-to-agent-server-04.kt -->

### Protocol methods

`A2AServer` implements all the methods of the `RequestHandler` interface, which the transport calls for every request,
and each of them is `open`:

| Method                                                                         | Operation                                   |
|--------------------------------------------------------------------------------|---------------------------------------------|
| `onSendMessage(request, ctx)` and `onSendMessageStreaming(request, ctx)`       | SendMessage and SendStreamingMessage        |
| `onGetTask(request, ctx)`, `onListTasks(request, ctx)`                         | GetTask and ListTasks                       |
| `onCancelTask(request, ctx)`                                                   | CancelTask                                  |
| `onSubscribeToTask(request, ctx)`                                              | SubscribeToTask                             |
| `onCreateTaskPushNotificationConfig`, `onGetTaskPushNotificationConfig`, `onListTaskPushNotificationConfigs`, `onDeleteTaskPushNotificationConfig` | The push notification config operations     |
| `onGetExtendedAgentCard(request, ctx)`                                         | GetExtendedAgentCard                        |

Override a method to customize only that operation, for example, to require a user for some operations only,
or to add data to the call context for some operations only.

#### Hook or method

* Use `checkRequest` for a rule that applies to every operation.
  It receives only the operation (`A2AMethod`) and the call context, not the request,
  so it can decide by the method and the context state.
* Override a method when only some operations need the customization,
  when you need the request itself, or when you want to change the call context of an operation
  before the server uses it.

#### What an override must keep

The "Extending" section of the [`A2AServer`](api:a2a-server::ai.koog.a2a.server.A2AServer) API reference
summarizes these rules.

* **Call `super`.**
  The server code in `super` checks that the server is not shut down, calls `checkRequest`, validates the request,
  manages the turns of the task, and reads and writes the data of the call through the storages with the call context.
  If an override does not call `super`, none of this happens: your override replaces the operation completely,
  including the authorization in `checkRequest`.
* **Pass the changed call context to `super`.**
  `ServerCallContext` is immutable, so derive a new one with `copy(state = ctx.state + (key to value))`,
  where `key` is a `StateKey`, see [Call context](transport.md#call-context).
  The context that you pass to `super` is the one that `checkRequest`, the storages,
  and the agent (`RequestContext.callContext`) see.
  Do not change `tenant` unless you mean to: the server and its storages scope the data by it.
* **Your code before `super` runs first.**
  It runs before the shutdown check and `checkRequest`.
* **Reject with A2A exceptions.**
  The transport answers an `A2AException` with its error code.
  Use `A2AUnauthenticatedException` for a missing user and `A2APermissionDeniedException` for a user who may not call
  the operation, see [Security](security.md#authentication-errors) and [Errors](../errors.md).
* **Streaming methods return a cold `Flow`.**
  `onSendMessageStreaming` and `onSubscribeToTask` are not `suspend` functions, and nothing runs until the transport
  collects the flow.
  An error that you throw from the call, or that fails the flow before its first event, becomes a plain error response
  instead of a stream.
  To suspend before the stream starts, build the flow yourself:
  `flow { /* your suspend code */; emitAll(super.onSubscribeToTask(request, ctx)) }`.
* **`onSendMessage` does not call `onSendMessageStreaming`.**
  The two methods share only the server's internal code, so override both to customize both ways of sending a message.

The following example requires an authenticated user only for `onCancelTask`, and adds a value to the call context
of both SendMessage methods, so that the agent can read it.
The user comes from the state that the route puts into the context, see [Security](security.md#pass-the-user-to-the-server).

<!--- INCLUDE
import ai.koog.a2a.exceptions.A2AUnauthenticatedException
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.CancelTaskRequest
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.ResponseEvent
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.agentMessage
import ai.koog.a2a.transport.ServerCallContext
import ai.koog.a2a.transport.StateKey
import kotlinx.coroutines.flow.Flow

data class AuthenticatedUser(val id: String)

val UserKey = StateKey<AuthenticatedUser>("authenticated_user")

fun planOf(user: AuthenticatedUser?): String = if (user == null) "free" else "pro"

-->
```kotlin
// The plan of the caller, which the server adds to the call context for the agent
val PlanKey = StateKey<String>("plan")

class PlanA2AServer(
    agentExecutor: AgentExecutor,
    agentCard: AgentCard,
) : A2AServer(agentExecutor, agentCard) {
    // Only cancelling a task requires a user, the other operations stay open
    override suspend fun onCancelTask(request: CancelTaskRequest, ctx: ServerCallContext): Task {
        if (ctx.getFromStateOrNull(UserKey) == null) {
            throw A2AUnauthenticatedException("Authentication required to cancel a task")
        }
        return super.onCancelTask(request, ctx) // Keeps the validation, the turns, and the storage scoping
    }

    // Both ways of sending a message get the plan in their call context
    override suspend fun onSendMessage(request: SendMessageRequest, ctx: ServerCallContext): ResponseEvent =
        super.onSendMessage(request, ctx.withPlan())

    override fun onSendMessageStreaming(request: SendMessageRequest, ctx: ServerCallContext): Flow<Event> =
        super.onSendMessageStreaming(request, ctx.withPlan())

    private fun ServerCallContext.withPlan(): ServerCallContext =
        copy(state = state + (PlanKey to planOf(getFromStateOrNull(UserKey))))
}

class PlanAwareAgentExecutor : AgentExecutor {
    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        // Read the value that the server added
        val plan = context.callContext.getFromState(PlanKey)

        eventProcessor.sendMessage(
            eventProcessor.agentMessage(listOf(TextPart("Your plan: $plan")), taskId = null)
        )
    }
}
```
<!--- KNIT example-agent-to-agent-server-05.kt -->

## What's next

* Mount the server in Ktor and configure the routes in [HTTP transport](transport.md).
* Implement the logic of your agent in [Agent executor](agent-executor.md).
* Protect the server with [Security](security.md), and stop it gracefully with [Shutdown](shutdown.md).
* Serve a Koog agent over A2A in [A2A and Koog integration](../a2a-koog-integration.md).
* See the error codes that clients get in [Errors](../errors.md).
* Call your server with the [A2A client](../client/index.md).
