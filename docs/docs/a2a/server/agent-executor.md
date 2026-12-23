---
status: beta
---

# Agent executor

--8<-- "versioning-snippets.md:beta"

The [`AgentExecutor`](api:a2a-server::ai.koog.a2a.server.agent.AgentExecutor) interface is where you implement
the logic of your agent.
It is the bridge between the A2A protocol and your agent: the server calls it, and it reports back with events.

An executor has two methods:

* `execute` handles one message from a client. This is the only method that you must implement.
* `cancel` handles a request to cancel a task. It is optional: by default, the server rejects the cancellation
  with a "task not cancelable" error.

<!--- INCLUDE
import ai.koog.a2a.model.CancelTaskRequest
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import kotlinx.coroutines.Deferred

-->
```kotlin
class MyAgentExecutor : AgentExecutor {
    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        // Agent logic here
    }

    override suspend fun cancel(
        context: RequestContext<CancelTaskRequest>,
        eventProcessor: TurnEventProcessor,
        agentJob: Deferred<Unit>?
    ) {
        // Cancel the agent here, optional
    }
}
```
<!--- KNIT example-agent-to-agent-agent-executor-01.kt -->

## Turns

A **turn** is one call of `execute`: the server starts a turn for every SendMessage and SendStreamingMessage request.
`execute` reads the request, sends events, and returns when it has finished its work for this message or needs
the client to continue.
Returning from `execute` is what ends the turn.

The server runs the turns of one task one at a time.
A message for a task that has a running turn waits for that turn to end, without a time limit,
whether or not the client asked to return immediately.

!!! warning

    Do not send a message to your own task from `execute`, for example, through a client of this server.
    That message waits for the current turn to end, and the turn waits for the message, so they wait forever.

A message that continues a task in a terminal state fails with an unsupported operation error,
because the task cannot continue.

For what the client gets while a turn runs, see [Responses and streaming](streaming.md).

## Request context

`execute` gets a [`RequestContext`](api:a2a-server::ai.koog.a2a.server.turn.RequestContext) that describes the request:

* `params`: the `SendMessageRequest`. The message has the resolved `taskId` and `contextId`,
  even if the client left them out.
* `contextId` and `taskId`: the IDs of the context and the task of this turn.
  If the client did not provide them, the server generates them, and your agent must use them
  when it replies in a new context or creates a task.
* `task`: the stored task if the message continues an existing task, otherwise `null`.
  It is the task as of the start of the turn, with its full history and artifacts,
  and without the message of this request, which is in `params`.
* `referencedTasks`: the tasks that the message refers to in `referenceTaskIds`.
  The server reads them only if you create `A2AServer` with `loadReferencedTasks = true`.
  Otherwise, the list is `null`.
* `callContext`: the headers of the request, the extensions and the tenant,
  and the custom state. See [Call context](transport.md#call-context).
  An `A2AServer` can add to the state for particular operations, see [Protocol methods](index.md#protocol-methods).

## Send events

The agent sends its results to the client through a
[`TurnEventProcessor`](api:a2a-server::ai.koog.a2a.server.turn.TurnEventProcessor).
The processor checks every event, saves it in the task storage, and delivers it to the client of the request
and to every client that is subscribed to the task.
When a send call returns, the event is saved.

The simplest way to build and send events is with the following helpers,
which fill in the task ID, the context ID, and the timestamps of the turn:

| Helper                                         | What it does                                                                                                      |
|------------------------------------------------|-------------------------------------------------------------------------------------------------------------------|
| `sendTask(state, message)`                     | Creates the task of this turn. It is the first event of a turn that creates a task.                               |
| `sendStatusUpdate(state, message)`             | Changes the state of the task and optionally sets a status message.                                               |
| `sendArtifact(parts, artifactId, ...)`         | Sends an artifact, or a chunk of an artifact: the output of the task, such as a document.                         |
| `agentMessage(parts, taskId = ...)`            | Builds a message of the agent. It sends nothing: pass the result to the helpers above or to `sendMessage`.       |

If you need a field that the helpers do not set, build the event yourself and send it with `sendTaskEvent(event)`
for task events, or `sendMessage(message)` for a message.

### Reply with a message

For a simple, chat-style agent, reply with a message.
The reply is not a part of any task and is delivered only to the client of the request.
The server does not store it.
Pass `taskId = null` to `agentMessage`, because the reply does not belong to a task.

<!--- INCLUDE
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.agentMessage

-->
```kotlin
class SimpleAgentExecutor : AgentExecutor {
    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        eventProcessor.sendMessage(
            eventProcessor.agentMessage(listOf(TextPart("Hello from the agent!")), taskId = null)
        )
    }
}
```
<!--- KNIT example-agent-to-agent-agent-executor-02.kt -->

### Work with a task

If the work of your agent takes several steps or time, or produces results that clients may want to get later,
use a task. A task has a state, a history of messages, and artifacts.
The first event for a new task must be the task itself, which you send with `sendTask`.
After that, send status and artifact updates.

The following executor creates a task, sends a report as an artifact in two chunks, and completes the task:

<!--- INCLUDE
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.agentMessage
import ai.koog.a2a.server.turn.sendArtifact
import ai.koog.a2a.server.turn.sendStatusUpdate
import ai.koog.a2a.server.turn.sendTask

-->
```kotlin
class ReportAgentExecutor : AgentExecutor {
    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        // Create the task; the server adds the user message to its history
        eventProcessor.sendTask(
            TaskState.TASK_STATE_WORKING,
            eventProcessor.agentMessage(listOf(TextPart("Writing the report...")))
        )

        // Send one artifact in chunks: all chunks share the artifact ID
        eventProcessor.sendArtifact(
            parts = listOf(TextPart("Introduction. ")),
            artifactId = "report",
            name = "Report",
        )
        eventProcessor.sendArtifact(
            parts = listOf(TextPart("Conclusion.")),
            artifactId = "report",
            append = true, // Append to the artifact that was sent earlier
            lastChunk = true,
        )

        // Complete the task
        eventProcessor.sendStatusUpdate(TaskState.TASK_STATE_COMPLETED)
    }
}
```
<!--- KNIT example-agent-to-agent-agent-executor-03.kt -->

A status update has no `final` flag.
A turn ends when `execute` returns, and a terminal state ends the task.

### Ask the client for more input

A task can wait for the client. Send the `TASK_STATE_INPUT_REQUIRED` state (or `TASK_STATE_AUTH_REQUIRED`)
with a message that tells the client what the agent needs, and return from `execute`.
The client then sends a follow-up message with the task ID, which starts a new turn.
In that turn, `context.task` is the stored task, and the new message is in `context.params`.

For a follow-up, the agent can send status and artifact updates right away, without sending the `Task` again.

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
class ClarifyingAgentExecutor : AgentExecutor {
    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        if (context.task == null) {
            // A new task: ask for the details and end the turn
            eventProcessor.sendTask(
                TaskState.TASK_STATE_INPUT_REQUIRED,
                eventProcessor.agentMessage(listOf(TextPart("What should the joke be about?")))
            )
        } else {
            // A follow-up to the task: the answer of the client is in the message of the request
            val topic = context.params.message.parts.filterIsInstance<TextPart>().joinToString(" ") { it.text }
            eventProcessor.sendStatusUpdate(
                TaskState.TASK_STATE_COMPLETED,
                eventProcessor.agentMessage(listOf(TextPart("A joke about $topic...")))
            )
        }
    }
}
```
<!--- KNIT example-agent-to-agent-agent-executor-04.kt -->

### Build events yourself

The helpers cover the common cases.
If you need more, for example, a task that already has artifacts, build the event and send it with `sendTaskEvent`.
In this case, you fill in the task ID, the context ID, and the timestamp yourself.

<!--- INCLUDE
import ai.koog.a2a.model.Artifact
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import kotlin.time.Clock

-->
```kotlin
class DraftAgentExecutor : AgentExecutor {
    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        eventProcessor.sendTaskEvent(
            Task(
                id = context.taskId,
                contextId = context.contextId,
                status = TaskStatus(TaskState.TASK_STATE_WORKING, timestamp = Clock.System.now()),
                artifacts = listOf(Artifact(artifactId = "draft", parts = listOf(TextPart("Draft")))),
            )
        )

        // ...
    }
}
```
<!--- KNIT example-agent-to-agent-agent-executor-05.kt -->

### Event rules

The processor validates every event that your agent sends, and rejects the invalid ones:

* **A turn handles either a message or task events, never both.**
  A turn can send only one message, after which the processor closes.
* **A turn on an existing task sends only task events.** It can send status and artifact updates right away,
  and cannot reply with a message.
* **Every event has the IDs of the turn.** The context ID of all events and the task ID of task events must be
  the `contextId` and `taskId` of the processor. The helpers do this for you.
* **A terminal state closes the processor.** Events that the agent sends after that are rejected.
* **A `Task` event for an existing task is ignored.** The server logs it and neither saves nor delivers it.
  To change an existing task, send status and artifact updates.
* **The processor closes when `execute` returns.**

Send events only from the `execute` or `cancel` call that received the processor, including its child coroutines.
Sending from elsewhere, for example, through a processor that you stored, is not supported.

For the full contract, see the
[`TurnEventProcessor`](api:a2a-server::ai.koog.a2a.server.turn.TurnEventProcessor) API reference.

## End the turn in a final state

Before `execute` returns, send the state that the task should be in:
a terminal state, such as `TASK_STATE_COMPLETED` or `TASK_STATE_FAILED`,
or an interrupted state, such as `TASK_STATE_INPUT_REQUIRED` or `TASK_STATE_AUTH_REQUIRED`.

If a turn ends in another state, for example, `TASK_STATE_WORKING`, a blocking SendMessage returns
a task that is not finished, which does not follow the A2A specification.
A streaming request ends without a state that the client can act on, and the client must call GetTask or
SubscribeToTask to find out what happened. See [SendStreamingMessage](streaming.md#sendstreamingmessage).

## History

The server adds the user message of the request to the task history itself, so the agent does not need to do it:

* For a new task, it adds the message to the first `Task` that the agent sends.
* For a follow-up, it adds the message right before the first status or artifact update of the turn.
  The previous status message of the task moves into the history before the user message.
  If the agent sends no such update, the message is not saved.

## Failures

The server handles an exception that `execute` throws as follows
(for the error codes that clients see, see [Errors](../errors.md)):

* **An `A2AException` thrown before the first event** rejects the request: the client gets that error,
  and the task, if it exists, does not change.
  Use it to reject invalid input.
* **Any other exception, or any exception after the first event,** fails the turn.
  The server moves a task that is not terminal to `TASK_STATE_FAILED`, with a generic status message,
  and notifies all streams of the task.

<!--- INCLUDE
import ai.koog.a2a.exceptions.A2AContentTypeNotSupportedException
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.sendTask

-->
```kotlin
class TextOnlyAgentExecutor : AgentExecutor {
    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        if (context.params.message.parts.none { it is TextPart }) {
            // Nothing was sent yet, so the task keeps its state and the client gets the error
            throw A2AContentTypeNotSupportedException("Only text input is supported")
        }

        eventProcessor.sendTask(TaskState.TASK_STATE_COMPLETED)
    }
}
```
<!--- KNIT example-agent-to-agent-agent-executor-06.kt -->

An exception that the agent throws on its own, including a `CancellationException` (for example, from `withTimeout`),
is a failure too. Only a cancellation that comes from the server, for example, from CancelTask or from a shutdown,
does not fail the task.

### Customize the failure message

Clients see the status message of a failed task.
To change it, extend `A2AServer` and override `failureMessage`.
The server sets the task ID, the context ID, and the role of the returned message itself.

<!--- INCLUDE
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.agent.AgentExecutor
import kotlinx.coroutines.TimeoutCancellationException

-->
```kotlin
class MyA2AServer(
    agentExecutor: AgentExecutor,
    agentCard: AgentCard
) : A2AServer(agentExecutor, agentCard) {
    override suspend fun failureMessage(taskId: String, contextId: String, error: Throwable): Message =
        Message(
            messageId = idGenerator.generateMessageId(taskId, contextId),
            role = Role.ROLE_AGENT,
            parts = listOf(
                TextPart(
                    if (error is TimeoutCancellationException) {
                        "The agent took too long to answer."
                    } else {
                        "The agent failed to answer."
                    }
                )
            )
        )
}
```
<!--- KNIT example-agent-to-agent-agent-executor-07.kt -->

Keep `failureMessage` short, and do not put exception details in the message unless they are meant for the client:

* The server calls it after the agent job has completed and before the turn ends.
  Until it returns, follow-up requests to the same task wait.
* If it throws, the server uses the default message, "Task failed due to an internal error".

## Cancel a task

A CancelTask request calls `AgentExecutor.cancel`. By default, it throws a "task not cancelable" error.
To support cancellation, override `cancel`.
It should stop the agent and move the task to `TASK_STATE_CANCELED`:

<!--- INCLUDE
import ai.koog.a2a.model.CancelTaskRequest
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.agentMessage
import ai.koog.a2a.server.turn.sendStatusUpdate
import ai.koog.a2a.server.turn.sendTask
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay

-->
```kotlin
class CancellableAgentExecutor : AgentExecutor {
    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        eventProcessor.sendTask(TaskState.TASK_STATE_WORKING)
        delay(60_000) // Long work
        eventProcessor.sendStatusUpdate(TaskState.TASK_STATE_COMPLETED)
    }

    override suspend fun cancel(
        context: RequestContext<CancelTaskRequest>,
        eventProcessor: TurnEventProcessor,
        agentJob: Deferred<Unit>?
    ) {
        // Cancel the running agent, if there is one, and wait until it stops
        agentJob?.cancelAndJoin()

        // Mark the task as canceled, with a custom message
        eventProcessor.sendStatusUpdate(
            TaskState.TASK_STATE_CANCELED,
            eventProcessor.agentMessage(listOf(TextPart("The task was canceled by the user")))
        )
    }
}
```
<!--- KNIT example-agent-to-agent-agent-executor-08.kt -->

How cancellation works:

* The server rejects a request for an unknown task, and for a task that is already terminal, before it calls `cancel`.
* `cancel` runs synchronously with the request, so it should finish quickly.
* `agentJob` is the job of the running turn, or `null` if no turn is running.
* The `eventProcessor` of `cancel` is the processor of the running turn, if there is one.
  It stays open until `cancel` returns, even after you cancel `agentJob`, so the turn cannot end before the cancellation is done.
  Its events reach every stream of the task.
* If `cancel` returns normally, but the task is not terminal, the server cancels the running agent job and sets
  `TASK_STATE_CANCELED` itself, without a status message.
* If `cancel` throws, the exception reaches the client that sent CancelTask.
  If it has cancelled `agentJob` before that, the server also moves the task to `TASK_STATE_FAILED`,
  unless it is terminal.
* A server shutdown also cancels the running agents, see [Shutdown](shutdown.md). A shutdown ends the turn without waiting for the agent,
  so events that the agent sends while it is being cancelled, for example, from a `finally` block, may be rejected.
  Tasks keep their last saved state.

## Conversation memory

The A2A server stores tasks, but not the conversation of an agent. A reply with a message is not stored at all,
and the history of a task contains only the messages of that task.
If your agent needs memory across messages, it has to keep it itself.

For this, the `a2a-server` module has an optional ready-made abstraction.
The server never reads or writes it: your executor binds it and uses it.

* [`MessageStorage`](api:a2a-server::ai.koog.a2a.server.messages.MessageStorage) is an interface of a storage
  of messages grouped by context. Every call gets the `ServerCallContext` of the request,
  so that an implementation can scope the messages, for example, by the user and the tenant.
* [`InMemoryMessageStorage`](api:a2a-server::ai.koog.a2a.server.messages.InMemoryMessageStorage) is the in-memory
  implementation for development and testing. It ignores the call context, so every caller sees all messages.
* [`ContextMessageStorage`](api:a2a-server::ai.koog.a2a.server.messages.ContextMessageStorage) is a view of a
  `MessageStorage` that is bound to one context and one call context.
  It checks that messages have the bound context ID, and passes the call context to every call.
  It has `save`, `getAll`, `deleteAll`, and `replaceAll`.

Create the view in `execute`, with the context of the current turn:

<!--- INCLUDE
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.messages.ContextMessageStorage
import ai.koog.a2a.server.messages.InMemoryMessageStorage
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.agentMessage

-->
```kotlin
class ChatAgentExecutor : AgentExecutor {
    // Keeps the messages of all contexts between turns
    private val messageStorage = InMemoryMessageStorage()

    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        // Bind the storage to the context of the current turn
        val contextMessages = ContextMessageStorage(context.contextId, context.callContext, messageStorage)

        // The earlier messages of the conversation, then the new one
        val earlierMessages = contextMessages.getAll()
        contextMessages.save(context.params.message)

        val reply = eventProcessor.agentMessage(
            listOf(TextPart("I remember ${earlierMessages.size} earlier messages.")),
            taskId = null,
        )

        // Keep the reply in the memory too, then answer the client
        contextMessages.save(reply)
        eventProcessor.sendMessage(reply)
    }
}
```
<!--- KNIT example-agent-to-agent-agent-executor-09.kt -->

A client can send any context ID, so for a production agent, implement `MessageStorage` yourself
and partition the messages by the owner in `ServerCallContext.state` and by `ServerCallContext.tenant`
(see [Tenants](storage.md#tenants)).
An implementation must be safe for concurrent use: the server serializes turns per task, not per context,
so turns of the same context can run at the same time.
Let a `CancellationException` escape only if the caller itself was cancelled.
If your storage has an internal timeout, wrap it in an ordinary exception.
