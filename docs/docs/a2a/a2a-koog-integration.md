---
status: beta
---

# A2A and Koog integration

--8<-- "versioning-snippets.md:beta"

Koog integrates the A2A protocol with Koog agents in two directions:

* **Serve a Koog agent over A2A.** Run a Koog agent inside an A2A [agent executor](server/agent-executor.md),
  so that any A2A client can talk to it.
* **Call A2A agents from a Koog agent.** Give a Koog agent a set of [A2A clients](client/index.md),
  so that its nodes can send messages to remote A2A agents.

The integration consists of two agent features and a set of message converters.
It does not add any nodes: you write the nodes your workflow needs, as described in
[Write your own nodes](#write-your-own-nodes).
This page assumes that you know how to set up an [A2A server](server/index.md) and an [A2A client](client/index.md).
If you do not, start with [Getting started](getting-started.md).

| Module                       | Purpose                                                                                           |
|------------------------------|---------------------------------------------------------------------------------------------------|
| `agents-features-a2a-server` | The `A2AAgentServer` feature: gives the nodes of an agent access to the A2A turn the agent runs in. |
| `agents-features-a2a-client` | The `A2AAgentClient` feature: gives the nodes of an agent access to a set of `A2AClient`s.        |
| `agents-features-a2a-core`   | Converters between A2A messages and Koog messages. Included by both feature modules.              |

## Dependencies

A2A dependencies are **not** included in `koog-agents`. Add the modules for your use case to your `build.gradle.kts`.

To serve a Koog agent over A2A:

```kotlin
dependencies {
    // Koog A2A server integration feature, includes the A2A server and the converters
    implementation("ai.koog:agents-features-a2a-server:$koogVersion")

    // HTTP JSON-RPC transport
    implementation("ai.koog:a2a-transport-server-jsonrpc-http:$koogVersion")

    // Ktor server engine (choose one that fits your needs) and Server-Sent Events for streaming
    implementation("io.ktor:ktor-server-cio:$ktorVersion")
    implementation("io.ktor:ktor-server-sse:$ktorVersion")
}
```

<!--- CLEAR -->

To call A2A agents from a Koog agent:

```kotlin
dependencies {
    // Koog A2A client integration feature, includes the A2A client and the converters
    implementation("ai.koog:agents-features-a2a-client:$koogVersion")

    // HTTP JSON-RPC transport
    implementation("ai.koog:a2a-transport-client-jsonrpc-http:$koogVersion")

    // Ktor client engine (choose one that fits your needs)
    implementation("io.ktor:ktor-client-cio:$ktorVersion")
}
```

<!--- CLEAR -->

## Serve a Koog agent over A2A

The [`A2AAgentServer`](api:agents-features-a2a-server::ai.koog.agents.a2a.server.feature.A2AAgentServer) feature
holds two objects of the A2A turn that the agent runs in:

* `context`: the [`RequestContext`](api:a2a-server::ai.koog.a2a.server.turn.RequestContext) with the request,
  the context and task IDs, and the stored task, if the message continues one.
* `eventProcessor`: the [`TurnEventProcessor`](api:a2a-server::ai.koog.a2a.server.turn.TurnEventProcessor)
  that the agent sends its events to.

Any node of the agent can read them with `withA2AAgentServer { context / eventProcessor }`.
For what the context and the processor offer, see [Agent executor](server/agent-executor.md).

### Install the feature in an executor

A turn is one call of `AgentExecutor.execute`, so the feature must be installed from the executor:
create the agent for each turn, install `A2AAgentServer` with the `context` and the `eventProcessor`
of that turn, and run the agent to completion.
Do not share one agent between turns, because the feature is bound to a single turn.

The example below uses an agent with a graph strategy, which is defined in the next section.

<!--- INCLUDE
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.agents.a2a.server.feature.A2AAgentServer
import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.prompt.executor.clients.openai.OpenAIModels
import ai.koog.prompt.executor.llms.all.simpleOpenAIExecutor

val a2aStrategy = strategy<String, String>("a2a-agent") {
    nodeStart then nodeFinish
}

-->
```kotlin
class KoogAgentExecutor : AgentExecutor {
    private val promptExecutor = simpleOpenAIExecutor(System.getenv("OPENAI_API_KEY"))

    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        // Create the agent for each turn, so that it gets the context and the event processor of this turn
        val agent = AIAgent(
            promptExecutor = promptExecutor,
            llmModel = OpenAIModels.Chat.GPT4o,
            strategy = a2aStrategy,
        ) {
            install(A2AAgentServer) {
                this.context = context
                this.eventProcessor = eventProcessor
            }
        }

        // The turn ends when execute returns, so run the agent to completion
        agent.run(context.params.message.parts.filterIsInstance<TextPart>().joinToString("\n") { it.text })
    }
}
```
<!--- KNIT example-agent-to-agent-koog-integration-01.kt -->

### Send events from nodes

The agent reports its progress to the client by sending events from its nodes.
The rules for the events are the same as for any [executor](server/agent-executor.md#send-events):

* Before the agent finishes, send a terminal task status, such as `TASK_STATE_COMPLETED`,
  or an interrupted one, such as `TASK_STATE_INPUT_REQUIRED`.
* A `Message` reply closes the turn, and is allowed only for a turn that does not continue a task.

A convenient way to send events is a **node factory**: a function that returns a node, so that you can reuse it
in several strategies. The factories below create the task when the agent starts working,
and complete it with the answer of the agent.

<!--- INCLUDE
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.turn.agentMessage
import ai.koog.a2a.server.turn.sendStatusUpdate
import ai.koog.a2a.server.turn.sendTask
import ai.koog.agents.a2a.server.feature.withA2AAgentServer
import ai.koog.agents.core.dsl.builder.AIAgentNodeDelegate
import ai.koog.agents.core.dsl.builder.node

-->
```kotlin
fun nodeStartA2ATask(name: String? = null): AIAgentNodeDelegate<String, String> =
    node(name) { input ->
        withA2AAgentServer {
            eventProcessor.sendTask(TaskState.TASK_STATE_WORKING)
        }
        input
    }

fun nodeCompleteA2ATask(name: String? = null): AIAgentNodeDelegate<String, String> =
    node(name) { answer ->
        withA2AAgentServer {
            eventProcessor.sendStatusUpdate(
                TaskState.TASK_STATE_COMPLETED,
                eventProcessor.agentMessage(listOf(TextPart(answer))),
            )
        }
        answer
    }
```
<!--- KNIT example-agent-to-agent-koog-integration-02.kt -->

Use the factories in a strategy together with the nodes that do the work:

<!--- INCLUDE
import ai.koog.agents.core.dsl.builder.AIAgentNodeDelegate
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.builder.strategy

fun nodeStartA2ATask(name: String? = null): AIAgentNodeDelegate<String, String> = node(name) { it }

fun nodeCompleteA2ATask(name: String? = null): AIAgentNodeDelegate<String, String> = node(name) { it }

-->
```kotlin
val a2aStrategy = strategy<String, String>("a2a-agent") {
    val startTask by nodeStartA2ATask()

    val askLLM by node<String, String> { question ->
        llm.writeSession {
            appendPrompt { user(question) }
            requestLLMWithoutTools().textContent()
        }
    }

    val completeTask by nodeCompleteA2ATask()

    nodeStart then startTask then askLLM then completeTask then nodeFinish
}
```
<!--- KNIT example-agent-to-agent-koog-integration-03.kt -->

### Serve the executor

Pass the executor to an `A2AServer` and serve it over HTTP, exactly as in [Getting started](getting-started.md#serve-the-agent-over-http).
For the options of the server, see [A2A server](server/index.md).

<!--- INCLUDE
import ai.koog.a2a.consts.A2APaths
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
import ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport
import ai.koog.a2a.transport.server.jsonrpc.http.a2aAgentCardRoute
import ai.koog.a2a.transport.server.jsonrpc.http.a2aJsonRpcTransportRoute
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE

class KoogAgentExecutor : AgentExecutor {
    override suspend fun execute(context: RequestContext<SendMessageRequest>, eventProcessor: TurnEventProcessor) {}
}

private val agentCard = AgentCard(
    name = "Koog Agent",
    description = "A Koog agent served over A2A",
    version = "1.0.0",
    supportedInterfaces = listOf(
        AgentInterface(
            url = "http://localhost:9999/a2a",
            protocolBinding = TransportProtocol.JSONRPC,
            protocolVersion = "1.0",
        )
    ),
    capabilities = AgentCapabilities(streaming = true),
    defaultInputModes = listOf("text/plain"),
    defaultOutputModes = listOf("text/plain"),
    skills = listOf(
        AgentSkill(
            id = "answer",
            name = "Answer",
            description = "Answers questions",
            tags = listOf("answer"),
        )
    ),
)

-->
```kotlin
fun main() {
    val a2aServer = A2AServer(
        agentExecutor = KoogAgentExecutor(),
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
<!--- KNIT example-agent-to-agent-koog-integration-04.kt -->

### Keep the conversation

The A2A server does not keep the conversation of an agent, and the feature does not either.
If your agent needs memory across messages, bind a
[`ContextMessageStorage`](api:a2a-server::ai.koog.a2a.server.messages.ContextMessageStorage)
to the context of the turn in the executor, and pass it to your nodes, as the `simplejoke` and `advancedjoke`
[examples](#examples) do.
The converters below turn the stored A2A messages into Koog messages for the prompt.
For the storage itself, see [Conversation memory](server/agent-executor.md#conversation-memory).

<!--- CLEAR -->

## Call A2A agents from a Koog agent

The [`A2AAgentClient`](api:agents-features-a2a-client::ai.koog.agents.a2a.client.feature.A2AAgentClient) feature
holds a map of [`A2AClient`](api:a2a-client::ai.koog.a2a.client.A2AClient)s, keyed by an agent ID of your choice.
Any node of the agent can get a client with `withA2AAgentClient { a2aClientOrThrow(agentId) }`,
which throws `NoSuchElementException` if no client is registered with this ID.

You create and configure the clients yourself, as described in [A2A client](client/index.md),
and you close them: the feature does not close them.
Use the client as described in [Calls and streaming](client/calls.md).

The example below writes a node factory that sends the question to a remote agent and returns the text
of its answer, a strategy that uses it, and an agent that has the client installed.
The remote agent answers either with a `Message` or with a `Task`, so the node handles both.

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
import ai.koog.agents.a2a.client.feature.A2AAgentClient
import ai.koog.agents.a2a.client.feature.a2aClientOrThrow
import ai.koog.agents.a2a.client.feature.withA2AAgentClient
import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.dsl.builder.AIAgentNodeDelegate
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.prompt.executor.clients.openai.OpenAIModels
import ai.koog.prompt.executor.llms.all.simpleOpenAIExecutor
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

-->
```kotlin
@OptIn(ExperimentalUuidApi::class)
fun nodeAskA2AAgent(agentId: String, name: String? = null): AIAgentNodeDelegate<String, String> =
    node(name) { question ->
        withA2AAgentClient {
            val request = SendMessageRequest(
                message = Message(
                    messageId = Uuid.random().toString(),
                    role = Role.ROLE_USER,
                    parts = listOf(TextPart(question)),
                )
            )

            val parts = when (val response = a2aClientOrThrow(agentId).sendMessage(request)) {
                is Message -> response.parts
                is Task -> response.status.message?.parts.orEmpty()
            }

            parts.filterIsInstance<TextPart>().joinToString("\n") { it.text }
        }
    }

val askRemoteStrategy = strategy<String, String>("ask-remote-agent") {
    val askJokeAgent by nodeAskA2AAgent("jokes")

    val retell by node<String, String> { joke ->
        llm.writeSession {
            appendPrompt { user("Retell this joke in one sentence: $joke") }
            requestLLMWithoutTools().textContent()
        }
    }

    nodeStart then askJokeAgent then retell then nodeFinish
}

suspend fun main() {
    val agentCard = UrlAgentCardResolver(baseUrl = "http://localhost:9999").use { it.resolve() }
    val agentInterface = agentCard.supportedInterfaces.first {
        it.protocolBinding == TransportProtocol.JSONRPC && hasMajorVersion(it.protocolVersion, major = 1)
    }
    val transport = HttpJsonRpcClientTransport(agentInterface)

    A2AClient(card = agentCard, transport = transport).use { jokeClient ->
        val agent = AIAgent(
            promptExecutor = simpleOpenAIExecutor(System.getenv("OPENAI_API_KEY")),
            llmModel = OpenAIModels.Chat.GPT4o,
            strategy = askRemoteStrategy,
        ) {
            install(A2AAgentClient) {
                a2aClients = mapOf("jokes" to jokeClient)
            }
        }

        println(agent.run("Tell me a joke about Kotlin"))
    }
}
```
<!--- KNIT example-agent-to-agent-koog-integration-05.kt -->

## Write your own nodes

The features give access to the A2A turn and to the A2A clients, but what a Koog agent does with them
depends on your workflow.
That is why the integration ships no ready-made nodes: write nodes and node factory functions tailored to your agent,
and put the A2A specifics of the agent in them.
If you used the `nodeA2A*` nodes of the 0.3 integration, see [Migrating from 0.3](migration-from-v0_3.md#koog-agent-features).
A node is a regular Koog node, so everything from [custom nodes](../custom-nodes.md) applies.

A node of an A2A-serving agent usually does one of the following:

* Reads the request: `withA2AAgentServer { context.params.message }`,
  or the stored task with `withA2AAgentServer { context.task }`.
* Loads earlier messages into the prompt, converting them with [`toKoogMessage`](#convert-messages).
* Sends events: creates a task, changes its state, sends an artifact, or replies with a message.
* Asks the client for more input, and ends the turn.

The factories below show the last three: load the history of the task, send the result as an artifact,
and ask the client a question.

<!--- INCLUDE
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.turn.agentMessage
import ai.koog.a2a.server.turn.sendArtifact
import ai.koog.a2a.server.turn.sendStatusUpdate
import ai.koog.agents.a2a.core.toKoogMessage
import ai.koog.agents.a2a.server.feature.withA2AAgentServer
import ai.koog.agents.core.dsl.builder.AIAgentNodeDelegate
import ai.koog.agents.core.dsl.builder.node

-->
```kotlin
// Puts the history of the task, if the message continues one, into the prompt
fun nodeLoadA2ATaskHistory(name: String? = null): AIAgentNodeDelegate<String, String> =
    node(name) { input ->
        val task = withA2AAgentServer { context.task }

        if (task != null) {
            val history = (task.history.orEmpty() + listOfNotNull(task.status.message)).map { it.toKoogMessage() }

            llm.writeSession {
                appendPrompt { messages(history) }
            }
        }

        input
    }

// Sends the result as an artifact of the task, and passes it on
fun nodeSendA2AArtifact(artifactId: String, name: String? = null): AIAgentNodeDelegate<String, String> =
    node(name) { result ->
        withA2AAgentServer {
            eventProcessor.sendArtifact(parts = listOf(TextPart(result)), artifactId = artifactId)
        }
        result
    }

// Asks the client a question; the agent must finish after this node, because the turn ends in an interrupted state
fun nodeAskA2AUser(name: String? = null): AIAgentNodeDelegate<String, Unit> =
    node(name) { question ->
        withA2AAgentServer {
            eventProcessor.sendStatusUpdate(
                TaskState.TASK_STATE_INPUT_REQUIRED,
                eventProcessor.agentMessage(listOf(TextPart(question))),
            )
        }
    }
```
<!--- KNIT example-agent-to-agent-koog-integration-06.kt -->

The `advancedjoke` [example](#examples) combines such nodes in a complete graph strategy:
it classifies the request, creates a task, asks for clarification with `TASK_STATE_INPUT_REQUIRED`,
and delivers the joke as an artifact.

<!--- CLEAR -->

## Convert messages

The `agents-features-a2a-core` module converts between A2A messages and Koog messages.
You need it to feed A2A messages into an LLM prompt, and to turn an LLM response into an A2A message.

| Function                                                                                                                | What it does                                                                   |
|-------------------------------------------------------------------------------------------------------------------------|--------------------------------------------------------------------------------|
| [`A2AMessage.toKoogMessage()`](api:agents-features-a2a-core::ai.koog.agents.a2a.core.toKoogMessage)                     | Converts an A2A message to a Koog `Message.User` or `Message.Assistant`.       |
| [`Message.toA2AMessage()`](api:agents-features-a2a-core::ai.koog.agents.a2a.core.toA2AMessage)                          | Converts a Koog `Message.User` or `Message.Assistant` to an A2A message.       |
| [`Part.toKoogPart()`](api:agents-features-a2a-core::ai.koog.agents.a2a.core.toKoogPart)                                 | Converts one A2A part to a Koog content part.                                  |
| [`MessagePart.ContentPart.toA2APart()`](api:agents-features-a2a-core::ai.koog.agents.a2a.core.toA2APart)                | Converts one Koog content part to an A2A part.                                 |

`A2AMessage` is a type alias for `ai.koog.a2a.model.Message`, which avoids a clash with the Koog `Message`.

### Roles

| A2A role          | Koog message        |
|-------------------|---------------------|
| `ROLE_USER`       | `Message.User`      |
| `ROLE_AGENT`      | `Message.Assistant` |
| `ROLE_UNSPECIFIED` | Not converted: `toKoogMessage` throws `IllegalArgumentException` |

`toA2AMessage` throws `IllegalArgumentException` for any Koog message other than `Message.User` and `Message.Assistant`.
It converts only the content parts of a message (text and attachments).

### Parts

Parts are converted one to one and in order.

| A2A part                  | Koog part                                                                                         |
|---------------------------|---------------------------------------------------------------------------------------------------|
| `TextPart`                | `MessagePart.Text`                                                                                |
| `TextPart` with `filename` | `MessagePart.Attachment` with plain text content. The MIME type is `mediaType`, or `text/plain`. |
| `DataPart`                | `MessagePart.Text` with the pretty-printed JSON of the data. Koog has no structured data part.    |
| `FileBytesPart`           | `MessagePart.Attachment` with binary content                                                      |
| `FileUrlPart`             | `MessagePart.Attachment` with URL content                                                         |

For a file, the MIME type is `mediaType`, or `application/octet-stream` if there is none.
The type of the attachment follows the MIME type:

| MIME type       | Attachment source        |
|-----------------|--------------------------|
| `image/*`       | `AttachmentSource.Image` |
| `video/*`       | `AttachmentSource.Video` |
| `audio/*`       | `AttachmentSource.Audio` |
| anything else   | `AttachmentSource.File`  |

An attachment with plain text content is always an `AttachmentSource.File`.
The `format` of the attachment is the extension of the `filename` if it has one,
otherwise the MIME subtype: `image/png` gives `png`.

The reverse conversion maps `MessagePart.Text` to `TextPart`,
an attachment with plain text content to a `TextPart` with the `filename` and `mediaType` of the attachment,
binary content to `FileBytesPart`, and URL content to `FileUrlPart`.

### A2A metadata

A Koog message cannot hold everything that an A2A message has.
The converters keep the rest in a [`MessageA2AMetadata`](api:agents-features-a2a-core::ai.koog.agents.a2a.core.MessageA2AMetadata)
object, which `toKoogMessage` stores in the metadata of the Koog message
under the `MESSAGE_A2A_METADATA_KEY` key (`a2a_metadata`):

| Property           | Content                                                                         |
|--------------------|---------------------------------------------------------------------------------|
| `messageId`        | The ID of the A2A message.                                                      |
| `contextId`, `taskId` | The context and the task of the message.                                     |
| `referenceTaskIds` | The IDs of the tasks that the message references.                               |
| `metadata`         | The metadata of the message.                                                    |
| `extensions`       | The URIs of the extensions of the message.                                      |
| `parts`            | Details of the parts that Koog parts cannot hold, see below.                    |

`parts` is a list aligned with the content parts of the Koog message: `parts[i]` belongs to the i-th part.
An entry is a `PartA2AMetadata` with the `filename`, `mediaType`, and `metadata` that the Koog part cannot hold,
or `null` if there is nothing to store.
For a part that becomes an attachment, only the `metadata` is stored, because the attachment has
a file name and a MIME type of its own.

`toA2AMessage` reads the metadata back and restores it, so a message survives the round trip.
Where both the Koog part and the stored entry have a value, the Koog part wins.
If the number of content parts is different from the size of `parts`, for example because you edited the message,
the stored `parts` are ignored, and the message-level properties are still used.
The structure of the JSON of a `DataPart` is not restored: it comes back as a `TextPart` with the JSON as text.

Read the metadata of a Koog message with `metaInfo.getA2AMetadata()`.
Pass a `MessageA2AMetadata` to `toA2AMessage(a2aMetadata)` to override the stored one,
for example to set the IDs of a reply, as in the example below.
Without any metadata, `toA2AMessage` generates a random `messageId`.

<!--- INCLUDE
import ai.koog.a2a.model.FileUrlPart
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.agents.a2a.core.A2AMessage
import ai.koog.agents.a2a.core.MessageA2AMetadata
import ai.koog.agents.a2a.core.getA2AMetadata
import ai.koog.agents.a2a.core.toA2AMessage
import ai.koog.agents.a2a.core.toKoogMessage
import ai.koog.prompt.message.Message
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

-->
```kotlin
fun convertIncomingMessage() {
    val a2aMessage = A2AMessage(
        messageId = "message-1",
        role = Role.ROLE_USER,
        contextId = "context-1",
        parts = listOf(
            TextPart("What is on this picture?"),
            FileUrlPart(url = "https://example.com/cat.png", filename = "cat.png", mediaType = "image/png"),
        ),
    )

    // Message.User with a text part and an image attachment
    val koogMessage = a2aMessage.toKoogMessage()
    println(koogMessage)

    // MessageA2AMetadata(messageId = "message-1", contextId = "context-1", ...)
    println(koogMessage.metaInfo.getA2AMetadata())

    // The original A2A message
    println(koogMessage.toA2AMessage())
}

@OptIn(ExperimentalUuidApi::class)
suspend fun replyWithLLMResponse(
    response: Message.Assistant,
    context: RequestContext<SendMessageRequest>,
    eventProcessor: TurnEventProcessor
) {
    val reply = response.toA2AMessage(
        a2aMetadata = MessageA2AMetadata(
            messageId = Uuid.random().toString(),
            contextId = context.contextId,
        )
    )

    eventProcessor.sendMessage(reply)
}
```
<!--- KNIT example-agent-to-agent-koog-integration-07.kt -->

## Examples

The [A2A examples](https://github.com/JetBrains/koog/tree/develop/examples/simple-examples/src/main/kotlin/ai/koog/agents/example/a2a)
run Koog agents with LLMs on both sides of A2A.
They use OpenAI, Anthropic, and Google models, so set the `OPENAI_API_KEY`, `ANTHROPIC_API_KEY`,
and `GOOGLE_API_KEY` environment variables before you run them.
Start the server in one terminal and the client in another.

| Example                                                                                                                                                           | What it shows                                                                                                                                                                                 | Run                                                                                                |
|-------------------------------------------------------------------------------------------------------------------------------------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------------------|
| [`simplejoke`](https://github.com/JetBrains/koog/tree/develop/examples/simple-examples/src/main/kotlin/ai/koog/agents/example/a2a/simplejoke)                     | A chat-style joke agent that replies with messages and keeps the conversation of each context in a message storage. It calls an LLM directly and uses the converters, without the features.    | `./gradlew runExampleSimpleJokeAgentServer` (port 9998), then `./gradlew runExampleSimpleJokeAgentClient` |
| [`advancedjoke`](https://github.com/JetBrains/koog/tree/develop/examples/simple-examples/src/main/kotlin/ai/koog/agents/example/a2a/advancedjoke)                 | A task-based joke agent with a graph strategy and the `A2AAgentServer` feature. It asks for clarification, delivers the joke as an artifact, and streams events to the client.                | `./gradlew runExampleAdvancedJokeAgentServer` (port 9999), then `./gradlew runExampleAdvancedJokeAgentClient` |

The examples for the deprecated A2A 0.3 SDK are described in the [A2A 0.3 SDK documentation](v0_3/index.md).
