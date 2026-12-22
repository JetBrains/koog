---
status: beta
---

# Push notifications

--8<-- "versioning-snippets.md:beta"

A client that does not want to keep a stream open can register a **webhook**.
The server then calls it with every change of the task, after the client has got its initial response.
This page describes how to enable push notifications, how the server manages the webhook configs,
and what happens when a delivery fails.
For the other ways to get results, see [Responses and streaming](streaming.md).

## Enable push notifications

Push notifications work only if all of the following are true. Otherwise, every push notification operation,
and a SendMessage request with an inline config, fails with a "push notification not supported" error (`-32003`).

* The agent card declares `capabilities.pushNotifications = true`.
* `A2AServer` has a `pushConfigStorage`, a [`PushNotificationConfigStorage`](api:a2a-server::ai.koog.a2a.server.notifications.PushNotificationConfigStorage)
  that stores the configs.
* `A2AServer` has a `pushSender`, a [`PushNotificationSender`](api:a2a-server::ai.koog.a2a.server.notifications.PushNotificationSender)
  that calls the webhooks.

<!--- INCLUDE
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.notifications.InMemoryPushNotificationConfigStorage
import ai.koog.a2a.server.notifications.PushDeliveryConfig
import ai.koog.a2a.server.notifications.SimplePushNotificationSender
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import kotlin.time.Duration.Companion.seconds

val agentExecutor = object : AgentExecutor {
    override suspend fun execute(context: RequestContext<SendMessageRequest>, eventProcessor: TurnEventProcessor) {}
}

-->
```kotlin
// The card must declare the capability
val agentCard = AgentCard(
    name = "Report Agent",
    description = "An agent that writes reports",
    version = "1.0.0",
    supportedInterfaces = listOf(AgentInterface("http://localhost:8080/a2a", TransportProtocol.JSONRPC, "1.0")),
    capabilities = AgentCapabilities(streaming = true, pushNotifications = true),
    defaultInputModes = listOf("text/plain"),
    defaultOutputModes = listOf("text/plain"),
    skills = emptyList(),
)

// The sender owns an HTTP client: close it after the server is shut down
val pushSender = SimplePushNotificationSender(timeout = 10.seconds)

val a2aServer = A2AServer(
    agentExecutor = agentExecutor,
    agentCard = agentCard,
    pushConfigStorage = InMemoryPushNotificationConfigStorage(),
    pushSender = pushSender,
    pushDelivery = PushDeliveryConfig.Resync(capacity = 32),
)
```
<!--- KNIT example-agent-to-agent-push-notifications-01.kt -->

`InMemoryPushNotificationConfigStorage` is meant for development and testing.
For production, implement `PushNotificationConfigStorage` with your database.
See [Storage and tenants](storage.md).

## Manage the configs

A push notification config holds the `url` of the webhook, and optionally an `id`, a `token`,
and `authentication` details (a scheme and credentials) that the sender uses when it calls the webhook.
Clients manage the configs of a task with the CreateTaskPushNotificationConfig, GetTaskPushNotificationConfig,
ListTaskPushNotificationConfigs, and DeleteTaskPushNotificationConfig operations.

* A config belongs to an existing task. The operations fail with a task not found error for a task that does not exist,
  or is not visible to the caller.
* The `url` must not be blank.
* If the client sends no `id`, the server generates one with the `IdGenerator` of the server.
  Saving a config with an existing `id` of the task replaces that config.
* The server sets the tenant of the config to the tenant of the call.

A client can also register a config in the `configuration` of a SendMessage or SendStreamingMessage request,
which is the only way to do it before the task exists:

* The server saves the config before the agent starts.
  If the config has no `id`, the ID of the task is used, so sending the same config again replaces it.
* The config is not saved if the turn does not start, and the server deletes it if the turn creates no task.

### Validate the configs

The server does not check where the webhook is. A client chooses the URL, so a malicious client can make the server
call an internal address (SSRF).
Override `validatePushNotificationConfig` of `A2AServer` to reject unwanted configs, for example, webhook URLs that are
not on an allow-list.
It runs for both the operation and the inline config, after the server has set the task ID and the ID of the config.
Throw an `A2AException`, such as `A2AInvalidParamsException`, to reject the config: the request then fails with
that error.

<!--- INCLUDE
import ai.koog.a2a.exceptions.A2AInvalidParamsException
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.notifications.PushNotificationConfigStorage
import ai.koog.a2a.server.notifications.PushNotificationSender
import ai.koog.a2a.transport.ServerCallContext
import io.ktor.http.Url
import io.ktor.http.URLProtocol

-->
```kotlin
class AllowListA2AServer(
    agentExecutor: AgentExecutor,
    agentCard: AgentCard,
    pushConfigStorage: PushNotificationConfigStorage,
    pushSender: PushNotificationSender,
    private val allowedHosts: Set<String>,
) : A2AServer(
    agentExecutor = agentExecutor,
    agentCard = agentCard,
    pushConfigStorage = pushConfigStorage,
    pushSender = pushSender,
) {
    override suspend fun validatePushNotificationConfig(config: TaskPushNotificationConfig, ctx: ServerCallContext) {
        val url = runCatching { Url(config.url) }.getOrNull()

        if (url == null || url.protocol != URLProtocol.HTTPS || url.host !in allowedHosts) {
            throw A2AInvalidParamsException("The webhook URL is not allowed")
        }
    }
}
```
<!--- KNIT example-agent-to-agent-push-notifications-02.kt -->

## Delivery

The server pushes every task event that it stores to every config of the task:
status and artifact updates of the agent, and the updates that the server makes itself, such as the failed or canceled
state.
It does not push a `Message` reply, a `Task` event that is ignored because the task exists, or the user message
that the server adds to the history.

The delivery has the following properties:

* **Push notifications are sent in the background.** The agent and the streams of the task never wait for webhooks.
* **Every config has its own queue.** A slow webhook does not delay the other webhooks of its task.
  A config receives the events of its task in the order in which they were stored.
* **The server reads the configs of a task when the turn of an event in the queue comes,** not when it stores the event.
  A config that is created during a turn may get the events that were stored before it, and a config that was deleted
  after the last event may still get that event.
* **A notification is not sent for an event if the storage failed to write it** reliably.

### Slow webhooks

The `pushDelivery` parameter of `A2AServer` decides what happens when the queue of a webhook grows:

* `PushDeliveryConfig.Resync(capacity = 64)` is the default. When the queue of a config holds `capacity` events and
  another one arrives, the server drops the queued events and the new one, and sends the current task instead.
  The webhook may miss intermediate events, but it always gets the latest state of the task, including the terminal one.
  Events that follow the task may repeat the state that it already holds.
  If the server cannot read the task, it sends nothing in its place.
* `PushDeliveryConfig.Unbounded` never drops an event, so the memory of the server grows with the backlog of a slow
  webhook.

### Failures

The sender throws an exception if it fails to deliver a notification. The server logs it,
and does not retry: it moves on to the next event of that config.
If you need retries, or want to record the failures, wrap the sender in another `PushNotificationSender`.
A graceful shutdown waits for the pending notifications, see [Shutdown](shutdown.md).

## Send notifications

[`SimplePushNotificationSender`](api:a2a-server::ai.koog.a2a.server.notifications.SimplePushNotificationSender)
sends every notification with an HTTP `POST` to the URL of the config:

* The body is the event as a `StreamResponse`, for example, `{"task": {...}}`.
  The content type is `application/json`, which deviates from the `application/a2a+json` that the specification
  recommends, because receivers commonly accept only the former.
* If the config has `authentication` with credentials, the sender sets the header `Authorization: <scheme> <credentials>`.
* If the config has a `token`, the sender sends it in the `X-A2A-Notification-Token` header.
  This is a convention of the Python A2A SDK, not a part of the specification.
* The request is bound by `timeout`, 15 seconds by default.
  It fails with an exception for an HTTP status of 300 or above, a timeout, or a connection error.

The sender does not validate the URL. See [Validate the configs](#validate-the-configs).

The sender creates and owns an HTTP client by default, and closes it in `close()`.
If you pass your own `baseHttpClient`, the sender derives its client from it and never closes yours.
The derived client keeps all the plugins and defaults of your client, such as default headers and authentication,
and applies them to webhook requests whose URLs are chosen by remote clients.
So pass a dedicated client, not one that carries your credentials.

### Write your own sender

Implement `PushNotificationSender` to change the request, or to add retries.
Follow these rules in `send`:

* Throw when the notification is not delivered.
* Bound the time that `send` takes, because the later notifications of the same config wait for it, and so does
  a graceful shutdown.
* Let a `CancellationException` propagate: the server cancels a running `send` when it stops.

The following sender retries a failed delivery:

<!--- INCLUDE
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.server.notifications.PushNotificationSender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.seconds

-->
```kotlin
class RetryingPushNotificationSender(
    private val delegate: PushNotificationSender,
    private val attempts: Int = 3,
) : PushNotificationSender {
    override suspend fun send(config: TaskPushNotificationConfig, event: Event) {
        repeat(attempts - 1) {
            try {
                return delegate.send(config, event)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                delay(1.seconds)
            }
        }

        // The last attempt throws its failure to the server, which logs it
        delegate.send(config, event)
    }
}
```
<!--- KNIT example-agent-to-agent-push-notifications-03.kt -->
