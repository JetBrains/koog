---
status: beta
---

# Calls and streaming

--8<-- "versioning-snippets.md:beta"

This page describes the operations of an [`A2AClient`](api:a2a-client::ai.koog.a2a.client.A2AClient):
how to send messages, read the results, follow a task with a stream, and manage tasks and push notifications.
It assumes that you have a client, see [A2A client](index.md).

| Operation                          | Method                                                                                            | Result                      |
|------------------------------------|---------------------------------------------------------------------------------------------------|-----------------------------|
| SendMessage                        | `sendMessage`                                                                                     | `Message` or `Task`         |
| SendStreamingMessage               | `sendMessageStreaming`                                                                            | `Flow<Event>`               |
| SubscribeToTask                    | `subscribeToTask`                                                                                 | `Flow<Event>`               |
| GetTask, ListTasks, CancelTask     | `getTask`, `listTasks`, `cancelTask`                                                              | `Task`, `ListTasksResponse` |
| Push notification configs          | `createTaskPushNotificationConfig`, `getTaskPushNotificationConfig`, `listTaskPushNotificationConfigs`, `deleteTaskPushNotificationConfig` | `TaskPushNotificationConfig` |
| GetExtendedAgentCard               | `getExtendedAgentCard`                                                                            | `AgentCard`                 |

Every method takes an optional [call context](index.md#call-context) as its last argument.

## Send a message

`sendMessage` sends a `SendMessageRequest` with a `Message` of the user, and returns a `ResponseEvent`:
either a `Message`, if the agent answers directly, or a `Task`, if the agent works with a task.
Handle both.

* By default, the call is blocking: the server responds when the task reaches a terminal state or an interrupted state
  (`TASK_STATE_INPUT_REQUIRED` or `TASK_STATE_AUTH_REQUIRED`), or when the turn ends.
  The call can last as long as the agent works, so mind the [timeouts](index.md#timeouts).
* With `returnImmediately = true` in the `configuration` of the request, the server responds with the task
  as soon as it creates it, and the agent goes on working.
  Then follow the task with a [stream](#subscribe-to-a-task), with [GetTask](#get-list-and-cancel-tasks),
  or with [push notifications](#push-notification-configs).
* `historyLength` in the `configuration` limits the messages of the history in a returned task,
  see [History length](../server/streaming.md#history-length).

<!--- INCLUDE
import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.SendMessageConfiguration
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TextPart
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

-->
```kotlin
@OptIn(ExperimentalUuidApi::class)
fun userRequest(text: String, contextId: String? = null, taskId: String? = null) = SendMessageRequest(
    message = Message(
        messageId = Uuid.random().toString(),
        role = Role.ROLE_USER,
        parts = listOf(TextPart(text)),
        contextId = contextId,
        taskId = taskId,
    )
)

suspend fun ask(client: A2AClient, text: String) {
    when (val response = client.sendMessage(userRequest(text))) {
        // The agent answered directly, without a task
        is Message -> println("Message: ${response.parts}")

        // The agent works with a task: read its state and its results
        is Task -> {
            println("Task ${response.id} is ${response.status.state}")
            response.status.message?.let { println("Status message: ${it.parts}") }
            response.artifacts?.forEach { println("Artifact ${it.artifactId}: ${it.parts}") }
        }
    }
}

suspend fun startTask(client: A2AClient, text: String): String {
    val request = userRequest(text).copy(
        configuration = SendMessageConfiguration(returnImmediately = true)
    )

    return when (val response = client.sendMessage(request)) {
        is Task -> response.id
        is Message -> error("The agent answered with a message, so there is no task to follow")
    }
}
```
<!--- KNIT example-agent-to-agent-client-calls-01.kt -->

### Continue a conversation

A `contextId` groups the messages and tasks of one conversation.
The agent assigns it to a new task, and the response carries it.
To continue the conversation, send it in the next message.

* If a task is in an interrupted state, answer it by sending a message with the `taskId` of the task.
  The agent continues the same task.
* If a task is terminal, it cannot be continued: the server rejects a message to it.
  Send a new message with the `contextId` and without the `taskId` to start a new task in the same conversation.

<!--- INCLUDE
import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TextPart
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
fun userRequest(text: String, contextId: String? = null, taskId: String? = null) = SendMessageRequest(
    message = Message(
        messageId = Uuid.random().toString(),
        role = Role.ROLE_USER,
        parts = listOf(TextPart(text)),
        contextId = contextId,
        taskId = taskId,
    )
)
-->
```kotlin
suspend fun answerQuestion(client: A2AClient, task: Task, answer: String) {
    // The task waits in TASK_STATE_INPUT_REQUIRED: the answer continues it
    if (task.status.state == TaskState.TASK_STATE_INPUT_REQUIRED) {
        client.sendMessage(userRequest(answer, contextId = task.contextId, taskId = task.id))
    }
}
```
<!--- KNIT example-agent-to-agent-client-calls-02.kt -->

## Stream a message

`sendMessageStreaming` sends a message like `sendMessage` does, and returns the events of the turn as they happen.
The agent must declare the `streaming` capability in its card.

The returned `Flow<Event>` is cold: every collection sends a new request,
and cancelling the collection releases the connection.
An event is one of the following:

* `Task`: a snapshot of the task. The stream begins with it for a task.
* `Message`: a message of the agent. It ends the stream.
* `TaskStatusUpdateEvent`: a new state of the task, with an optional message.
* `TaskArtifactUpdateEvent`: an artifact, or a chunk of it.
  A chunk with `append = true` continues the artifact with the same `artifactId` that came before.
  `lastChunk = true` marks its last chunk.

When the stream ends, and how, depends on the server, see [SendStreamingMessage](../server/streaming.md#sendstreamingmessage).
In short, it ends at a `Message`, at a terminal state, or at the end of the turn.
The state of the task at the end of the turn is not always terminal, so do not rely on the stream alone
if you need the outcome.

<!--- INCLUDE
import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskArtifactUpdateEvent
import ai.koog.a2a.model.TaskStatusUpdateEvent
import ai.koog.a2a.model.TextPart
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
fun userRequest(text: String, contextId: String? = null, taskId: String? = null) = SendMessageRequest(
    message = Message(
        messageId = Uuid.random().toString(),
        role = Role.ROLE_USER,
        parts = listOf(TextPart(text)),
        contextId = contextId,
        taskId = taskId,
    )
)
-->
```kotlin
fun describe(event: Event): String = when (event) {
    is Task -> "Task ${event.id}: ${event.status.state}"
    is TaskStatusUpdateEvent -> "Status: ${event.status.state}"
    is TaskArtifactUpdateEvent -> "Artifact ${event.artifact.artifactId}: ${event.artifact.parts}"
    is Message -> "Message: ${event.parts}"
}

suspend fun stream(client: A2AClient, text: String) {
    client.sendMessageStreaming(userRequest(text)).collect { event -> println(describe(event)) }
}
```
<!--- KNIT example-agent-to-agent-client-calls-03.kt -->

An error in the request, such as an unsupported operation, makes the collection throw before the first event.
An error after the first event, such as a shutdown or a slow client, makes it throw after the events that came before.
See [Errors](#errors).

## Subscribe to a task

`subscribeToTask` follows a task that you did not start, or resumes following one.
It also requires the `streaming` capability.

* The stream begins with the current `Task`, and then delivers every later event.
* It follows the task across turns, and ends at a terminal state.
  Unlike `sendMessageStreaming`, it does not end at the end of a turn.
* The call fails if the task does not exist, or is already terminal.

<!--- INCLUDE
import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskArtifactUpdateEvent
import ai.koog.a2a.model.TaskStatusUpdateEvent

fun describe(event: Event): String = when (event) {
    is Task -> "Task ${event.id}: ${event.status.state}"
    is TaskStatusUpdateEvent -> "Status: ${event.status.state}"
    is TaskArtifactUpdateEvent -> "Artifact ${event.artifact.artifactId}: ${event.artifact.parts}"
    is Message -> "Message: ${event.parts}"
}
-->
```kotlin
suspend fun follow(client: A2AClient, taskId: String) {
    client.subscribeToTask(SubscribeToTaskRequest(id = taskId)).collect { event -> println(describe(event)) }
}
```
<!--- KNIT example-agent-to-agent-client-calls-04.kt -->

## Recover from an ended stream

A stream can end before you know the outcome of the task:

* The turn ended in an interrupted state, or the server ended the stream for another reason.
* The network cut the connection. The transport cannot tell it from a normal end,
  so the flow completes as if the server had ended the stream.
* The server evicted a slow reader, and the collection threw an internal error (`-32603`)
  with an `ErrorInfo` detail of the reason `SLOW_CONSUMER`.
  See [Slow clients](../server/streaming.md#slow-clients).
* The server could not store an event, and the collection threw the same error
  with the reason `STREAM_INTERRUPTED`.

In all these cases, the task itself is not affected.
Read it with `getTask`, and if it is still running, follow it again with `subscribeToTask`.
The example below does this, and treats the two errors above like an end of the stream.
In a real application, also limit the number of attempts.

<!--- INCLUDE
import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.exceptions.A2AException
import ai.koog.a2a.exceptions.A2AInternalErrorException
import ai.koog.a2a.exceptions.ErrorInfo
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.GetTaskRequest
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskArtifactUpdateEvent
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatusUpdateEvent
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

fun describe(event: Event): String = when (event) {
    is Task -> "Task ${event.id}: ${event.status.state}"
    is TaskStatusUpdateEvent -> "Status: ${event.status.state}"
    is TaskArtifactUpdateEvent -> "Artifact ${event.artifact.artifactId}: ${event.artifact.parts}"
    is Message -> "Message: ${event.parts}"
}
-->
```kotlin
private fun A2AException.endsStream(): Boolean = this is A2AInternalErrorException &&
    details.filterIsInstance<ErrorInfo>().any { it.reason == "SLOW_CONSUMER" || it.reason == "STREAM_INTERRUPTED" }

private fun TaskState.isRunning(): Boolean =
    this == TaskState.TASK_STATE_SUBMITTED || this == TaskState.TASK_STATE_WORKING

suspend fun streamToCompletion(client: A2AClient, request: SendMessageRequest): Task? {
    var taskId: String? = null

    try {
        client.sendMessageStreaming(request).collect { event ->
            taskId = event.taskId ?: taskId
            println(describe(event))
        }
    } catch (e: A2AException) {
        if (!e.endsStream()) throw e
    }

    // The stream sent no task, for example, because the agent answered with a message
    val id = taskId ?: return null

    // Read the task as it is now, and follow it until it stops
    var task = client.getTask(GetTaskRequest(id = id))
    while (task.status.state.isRunning()) {
        delay(1.seconds)
        try {
            client.subscribeToTask(SubscribeToTaskRequest(id = id)).collect { event -> println(describe(event)) }
        } catch (e: A2AException) {
            if (!e.endsStream()) throw e
        }
        task = client.getTask(GetTaskRequest(id = id))
    }

    return task
}
```
<!--- KNIT example-agent-to-agent-client-calls-05.kt -->

## Get, list, and cancel tasks

* `getTask` returns a task by its ID. A task that does not exist, or that is not visible to the caller,
  fails with `A2ATaskNotFoundException`. Use `historyLength` to limit its history.
* `listTasks` returns a page of tasks, most recently updated first.
  Filter them by `contextId`, `status`, or `statusTimestampAfter`.
  The history is limited by `historyLength`, and artifacts are returned only with `includeArtifacts = true`.
  The page size is 50 by default, and 100 at most.
  Pass the `nextPageToken` of a response as the `pageToken` of the next request, until it is empty.
* `cancelTask` asks the agent to cancel a task, and returns the task.
  It fails with `A2ATaskNotCancelableException` if the task is terminal,
  or if the agent finishes it in a state other than canceled.

<!--- INCLUDE
import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.model.CancelTaskRequest
import ai.koog.a2a.model.GetTaskRequest
import ai.koog.a2a.model.ListTasksRequest
import ai.koog.a2a.model.Task

-->
```kotlin
suspend fun manageTasks(client: A2AClient, taskId: String, contextId: String) {
    // Read a task with its last 5 messages
    val task = client.getTask(GetTaskRequest(id = taskId, historyLength = 5))
    println("Task ${task.id} is ${task.status.state}")

    // Read all the tasks of a conversation, page by page, without their history
    val tasks = mutableListOf<Task>()
    var pageToken: String? = null
    do {
        val page = client.listTasks(
            ListTasksRequest(contextId = contextId, pageToken = pageToken, historyLength = 0)
        )
        tasks += page.tasks
        pageToken = page.nextPageToken.ifEmpty { null }
    } while (pageToken != null)
    println("Tasks of the conversation: ${tasks.size}")

    // Cancel the task
    val canceled = client.cancelTask(CancelTaskRequest(id = taskId))
    println("Task ${canceled.id} is ${canceled.status.state}")
}
```
<!--- KNIT example-agent-to-agent-client-calls-06.kt -->

## Push notification configs

Instead of a stream, a client can register a webhook that the server calls when a task changes.
The agent must declare the `pushNotifications` capability in its card, and the server must have a storage and a sender,
see [Push notifications](../server/push-notifications.md).

* `createTaskPushNotificationConfig` registers a config for an existing task.
  The `taskId` and the `url` are required. The `token` and `authentication` are what the server sends to your webhook
  so that it can check the call. If you set no `id`, the server assigns one.
* `getTaskPushNotificationConfig` and `deleteTaskPushNotificationConfig` take the `taskId` and the `id` of the config.
* `listTaskPushNotificationConfigs` returns the configs of a task. It has `pageSize` and `pageToken` for paging,
  which a server may ignore.

To register a config before the task exists, set it in the `configuration` of a message request,
without the `taskId`: the server attaches it to the task that the request creates or continues.

<!--- INCLUDE
import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.model.AuthenticationInfo
import ai.koog.a2a.model.DeleteTaskPushNotificationConfigRequest
import ai.koog.a2a.model.GetTaskPushNotificationConfigRequest
import ai.koog.a2a.model.ListTaskPushNotificationConfigsRequest
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.SendMessageConfiguration
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.model.TextPart
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@OptIn(ExperimentalUuidApi::class)
fun userRequest(text: String) = SendMessageRequest(
    message = Message(
        messageId = Uuid.random().toString(),
        role = Role.ROLE_USER,
        parts = listOf(TextPart(text)),
    )
)
-->
```kotlin
suspend fun managePushConfigs(client: A2AClient, taskId: String) {
    val created = client.createTaskPushNotificationConfig(
        TaskPushNotificationConfig(
            taskId = taskId,
            url = "https://client.example.com/a2a/webhook",
            token = "webhook-token",
            authentication = AuthenticationInfo(scheme = "Bearer", credentials = "webhook-credentials"),
        )
    )
    val configId = checkNotNull(created.id)

    val config = client.getTaskPushNotificationConfig(
        GetTaskPushNotificationConfigRequest(taskId = taskId, id = configId)
    )
    val configs = client.listTaskPushNotificationConfigs(ListTaskPushNotificationConfigsRequest(taskId = taskId))
    println("${config.url}: ${configs.configs.size} config(s)")

    client.deleteTaskPushNotificationConfig(DeleteTaskPushNotificationConfigRequest(taskId = taskId, id = configId))
}

suspend fun sendWithWebhook(client: A2AClient, text: String) {
    val request = userRequest(text).copy(
        configuration = SendMessageConfiguration(
            taskPushNotificationConfig = TaskPushNotificationConfig(url = "https://client.example.com/a2a/webhook")
        )
    )

    client.sendMessage(request)
}
```
<!--- KNIT example-agent-to-agent-client-calls-07.kt -->

## Extended agent card

An agent can offer a more detailed card to authenticated clients, see
[Extended agent card](../server/index.md#extended-agent-card).
`getExtendedAgentCard` returns it, and the card of the client stays unchanged.
Pass the credentials in the call context, so the result can differ between callers.
The call requires the `extendedAgentCard` capability in the card of the client.

To use the extended card, for example, to see its skills or extensions, create another client from it.
Pick the interface again from the extended card.
Sharing one HTTP client between the transports keeps the clients cheap.

<!--- INCLUDE
import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.model.GetExtendedAgentCardRequest
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.transport.ClientCallContext
import ai.koog.a2a.transport.client.jsonrpc.http.HttpJsonRpcClientTransport
import ai.koog.a2a.validation.hasMajorVersion
import io.ktor.client.HttpClient
-->
```kotlin
suspend fun connectWithExtendedCard(
    client: A2AClient,
    ctx: ClientCallContext,
    httpClient: HttpClient,
): A2AClient {
    val extendedCard = client.getExtendedAgentCard(GetExtendedAgentCardRequest(), ctx)
    val agentInterface = extendedCard.supportedInterfaces.first {
        it.protocolBinding == TransportProtocol.JSONRPC && hasMajorVersion(it.protocolVersion, major = 1)
    }

    return A2AClient(extendedCard, HttpJsonRpcClientTransport(agentInterface, httpClient))
}
```
<!--- KNIT example-agent-to-agent-client-calls-08.kt -->

To refresh the extended card later, call `getExtendedAgentCard` on the client that you built from the public card:
a client built from an extended card may not declare the capability.

## Capability checks

The client reads the capabilities of its card and throws before it sends any request, if the agent does not support
an operation:

| Capability           | Operations                                                    | Exception                                  |
|----------------------|---------------------------------------------------------------|--------------------------------------------|
| `streaming`          | `sendMessageStreaming`, `subscribeToTask`                     | `A2AUnsupportedOperationException`         |
| `pushNotifications`  | the four push notification config operations                  | `A2APushNotificationNotSupportedException` |
| `extendedAgentCard`  | `getExtendedAgentCard`                                        | `A2AUnsupportedOperationException`         |

The streaming operations throw when you call them, not when you collect the flow.

## Errors

A call throws one of two types:

* `A2AException` for a protocol error that the server returned, and for the failed capability checks above.
  The client restores the subclass from the error code, so you can catch, for example, `A2ATaskNotFoundException`.
* `A2AClientException` for every other failure, such as a network error, a timeout, or a malformed response.

Cancellation is never wrapped.
For the error codes and the handling of errors, see [Errors](../errors.md#how-the-client-reports-errors).
