---
status: beta
---

# Responses and streaming

--8<-- "versioning-snippets.md:beta"

A client can get the results of a message in three ways: as one response (SendMessage),
as a stream of events (SendStreamingMessage and SubscribeToTask), or as push notifications.
This page describes what the server sends in the first two cases, and what happens to a client that reads a stream too
slowly. For push notifications, see [Push notifications](push-notifications.md).

The contract is in the API reference of
[`A2AServer.onSendMessage`](api:a2a-server::ai.koog.a2a.server.A2AServer.onSendMessage),
[`onSendMessageStreaming`](api:a2a-server::ai.koog.a2a.server.A2AServer.onSendMessageStreaming), and
[`onSubscribeToTask`](api:a2a-server::ai.koog.a2a.server.A2AServer.onSubscribeToTask).

## SendMessage

SendMessage starts a [turn](agent-executor.md#turns) and responds with one of the following:

* The `Message` that the agent sends, whatever the request asks for.
* If the client sets `returnImmediately` to `true`: the task after the first task event of the turn.
* Otherwise, the task at the first state that is terminal or interrupted (`TASK_STATE_INPUT_REQUIRED` or
  `TASK_STATE_AUTH_REQUIRED`), or when the turn ends, whichever comes first.
  This blocking mode is the default.

The task in the response is read from the task storage, as GetTask reads it.
The agent keeps running after the response is returned.

If the server is shut down before the response is ready, the request fails with an internal error.
See [Shutdown](shutdown.md).

## History length

The `historyLength` field limits the history of the tasks that the server returns:
`null` (unset) means no limit, `0` drops the history, and `N` keeps the `N` most recent messages.
A negative value is rejected with an invalid params error.

It is accepted by GetTask, ListTasks, and the `configuration` of SendMessage and SendStreamingMessage.
In a stream, it limits the history of every `Task` event, including the first one.
SubscribeToTask has no `historyLength`: its first event is the task with its full history.

The server does not trim the task itself. The [`TaskStorage`](storage.md#task-storage) applies the limit when it reads
the task, so a custom storage must do so too.

## SendStreamingMessage

SendStreamingMessage runs a turn like SendMessage does, and streams its events instead of waiting for them.
The client needs the `streaming` capability in the card, and the application needs the Ktor `SSE` plugin.
See [Mount the transport in Ktor](transport.md#mount-the-transport-in-ktor).

* For a message to an existing task, the stream begins with the task as it is stored before the turn.
  For a new task, it begins with the first event of the agent: a `Task`, or a `Message`.
* The stream ends at the first of these:
    * the `Message` of the agent;
    * a terminal state of the task, including the `TASK_STATE_FAILED` and `TASK_STATE_CANCELED` that the server sets;
    * the end of the turn, whatever the state of the task is then.
* An interrupted state does not end the stream while the turn goes on.
  To end the stream when the agent waits for the client, end the turn in that state,
  as described in [Agent executor](agent-executor.md#end-the-turn-in-a-final-state).
  A stream that ended in another state leaves the client without a state to act on, so it has to call GetTask or
  SubscribeToTask.
* An error of the request, such as an unsupported operation, is a plain JSON-RPC response, not a stream.
  An error after the first event, such as a shutdown, is the last event of the stream.
  See [Errors](../errors.md).

A client that disconnects does not cancel the task: the agent goes on, and its events are still stored.

## SubscribeToTask

SubscribeToTask lets a client follow a task that it did not start, or resume following one.

* The stream begins with the current task, and then delivers every later event of the task.
* Unlike SendStreamingMessage, it does not end at the end of a turn or at an interrupted state.
  It follows the task across turns, and ends at a terminal state.
  It works also when no turn is running, for example, for a task that waits for input.
* The request fails before the stream starts if the task does not exist, or is already in a terminal state.

## Slow clients

Every stream has its own queue of events. When the agent sends an event, the server stores it,
and puts it into the queue of every stream of the task, so that all streams get the events in the same order.
A client that does not read fast enough fills its queue.
What the server then does is up to the `streamDelivery` parameter of `A2AServer`:

| Config                                | What happens when a queue is full                                                                                              |
|---------------------------------------|--------------------------------------------------------------------------------------------------------------------------------|
| `StreamDeliveryConfig.Evict` (default) | The agent waits for `timeout`, and then the server ends the streams that are still full with an error. The task goes on.      |
| `StreamDeliveryConfig.Suspend`        | The agent waits until the client reads. No event is ever dropped.                                                              |

<!--- INCLUDE
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.StreamDeliveryConfig
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import kotlin.time.Duration.Companion.seconds

val agentExecutor = object : AgentExecutor {
    override suspend fun execute(context: RequestContext<SendMessageRequest>, eventProcessor: TurnEventProcessor) {}
}

val agentCard = AgentCard(
    name = "Report Agent",
    description = "An agent that writes reports",
    version = "1.0.0",
    supportedInterfaces = listOf(AgentInterface("http://localhost:8080/a2a", TransportProtocol.JSONRPC, "1.0")),
    capabilities = AgentCapabilities(streaming = true),
    defaultInputModes = listOf("text/plain"),
    defaultOutputModes = listOf("text/plain"),
    skills = emptyList(),
)

-->
```kotlin
// Wait 10 seconds for a client to catch up, with up to 128 queued events per stream
val evictingServer = A2AServer(
    agentExecutor = agentExecutor,
    agentCard = agentCard,
    streamDelivery = StreamDeliveryConfig.Evict(capacity = 128, timeout = 10.seconds),
)

// Never drop an event: the agent waits for the clients that fall behind
val suspendingServer = A2AServer(
    agentExecutor = agentExecutor,
    agentCard = agentCard,
    streamDelivery = StreamDeliveryConfig.Suspend(capacity = 16),
)
```
<!--- KNIT example-agent-to-agent-streaming-01.kt -->

### Evict

`Evict(capacity = 64, timeout = 30.seconds)` is the default.
The timeout is per event and shared by all streams: however many streams are stalled, sending one event waits at most
`timeout`, and every stream that is still full then is evicted.

The client of an evicted stream still receives the events that were queued before, in order.
Then the stream fails with an internal error (`-32603`) "Stream closed because the client is not reading events fast
enough; resubscribe with SubscribeToTask or call GetTask".
The error has a `google.rpc.ErrorInfo` detail with the reason `SLOW_CONSUMER` and the ID of the task in the `taskId`
key of its metadata.
The task, the agent, and the other streams of the task are not affected.

An eviction can cut off the terminal event of a task, so after it the client can find out the final state only with
GetTask or SubscribeToTask.
The same error, with the reason `STREAM_INTERRUPTED`, ends the streams of a task when the storage fails to write
an event of the task and the server cannot tell whether the write was applied.

### Suspend

`Suspend(capacity = 0)` never drops an event.
With the default capacity of 0, the agent waits for every client on every event.
A client that stays connected but stops reading pauses its whole task until it reads, disconnects, or the server shuts
down. The pause affects:

* the agent and every other stream of the task;
* CancelTask, follow-up messages, and new SubscribeToTask requests for the task;
* the end of the turn.

Other tasks are not affected.
Use `Suspend` only if the clients are trusted to read, or if losing a stream is worse than pausing a task.

### Recover on the client

A client recovers from an evicted or interrupted stream with GetTask, which reads the current task,
or with SubscribeToTask, which starts again with the current task.
The client can tell the case from the error details.
For an example that follows the task until it stops, see
[Recover from an ended stream](../client/calls.md#recover-from-an-ended-stream).

<!--- INCLUDE
import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.exceptions.A2AInternalErrorException
import ai.koog.a2a.exceptions.ErrorInfo
import ai.koog.a2a.model.GetTaskRequest
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.Task

-->
```kotlin
suspend fun sendAndReadTask(client: A2AClient, request: SendMessageRequest): Task? {
    var taskId: String? = null

    try {
        client.sendMessageStreaming(request).collect { event ->
            taskId = event.taskId ?: taskId
            println("Received an event of the task $taskId")
        }
    } catch (e: A2AInternalErrorException) {
        val isSlowConsumer = e.details.filterIsInstance<ErrorInfo>().any { it.reason == "SLOW_CONSUMER" }
        if (!isSlowConsumer) throw e
    }

    // The stream may end before the task is terminal, or be evicted: read the task as it is now
    return taskId?.let { client.getTask(GetTaskRequest(id = it)) }
}
```
<!--- KNIT example-agent-to-agent-streaming-02.kt -->

## What is not affected

* A SendMessage request, blocking or with `returnImmediately`, is never evicted:
  the server reads its events in-process and always waits for them, whatever `streamDelivery` says.
* Push notifications have their own queues, and never wait for streams, or the other way round.
  See [Push notifications](push-notifications.md#delivery).

## Detect disconnected clients

The server notices that a client of a stream has gone away only when a write to it fails.
To release idle streams, enable the SSE heartbeat, see [SSE heartbeat](transport.md#sse-heartbeat).
