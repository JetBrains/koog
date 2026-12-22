---
status: beta
---

# Shutdown

--8<-- "versioning-snippets.md:beta"

`A2AServer` has two ways to stop:

* `shutdown(gracePeriod)` is the graceful one. It is a `suspend` function that waits for the work in flight for at most
  `gracePeriod`, and returns once the server is shut down. The default period is zero, which shuts down at once.
* `cancel()` shuts down immediately, without waiting, as `shutdown()` without a grace period does.

The contract is in the API reference of
[`A2AServer.shutdown`](api:a2a-server::ai.koog.a2a.server.A2AServer.shutdown) and
[`A2AServer.cancel`](api:a2a-server::ai.koog.a2a.server.A2AServer.cancel).

## Grace period

From the start of the grace period, the server accepts no new work:
SendMessage, SendStreamingMessage, and new SubscribeToTask requests fail with the internal error (`-32603`)
"Server is shutting down". This includes a message that waits for the running turn of its task.
The other operations, such as GetTask, ListTasks, CancelTask, and the push notification config operations,
are still accepted.

During the grace period, the server waits for the following, in this order:

1. Every running turn, that is, every `AgentExecutor.execute` call, to end, so that its client gets the usual response.
2. Every pending [push notification](push-notifications.md) to be sent.

It does not wait for the open SubscribeToTask streams: they stay open, and keep receiving the events of the running
turns.

## When the server shuts down

When both waits are over, or the grace period has passed, whichever comes first, the server shuts down as `cancel()`
does:

* **Open streams end.**
  A stream that has already delivered the terminal state of its task ends normally.
  Any other stream gets the internal error "Server is shut down" as its last event,
  and a blocking SendMessage that is still waiting fails with it.
  If the waits were over in time, every stream first receives the events that are still queued for it
  (see [Slow clients](streaming.md#slow-clients)); at the deadline, and on `cancel()`, those events are dropped.
  The shutdown errors have a `google.rpc.ErrorInfo` detail with the reason `SERVER_SHUTDOWN`, see [Errors](../errors.md#error-details).
* **The running agents are cancelled.**
  Tasks keep their last stored state: they are not moved to `TASK_STATE_FAILED` or `TASK_STATE_CANCELED`.
* **Pending push notifications are dropped.**

After that, every request fails with the internal error "Server is shut down".

`shutdown` can be called concurrently and repeatedly: all the calls wait for the same shutdown,
and the earliest deadline wins.
Calling `cancel()`, or cancelling the coroutine that waits in `shutdown`, shuts the server down at once,
and the waiting calls return.
Cancelling the `coroutineScope` that you passed to `A2AServer` from outside also counts as a shutdown,
while `shutdown` and `cancel` never cancel that scope.

## Stop the application

Call `a2aServer.shutdown(...)` **before** you stop the Ktor server.
If the HTTP server stops first, the connections of the clients are cut while the agents keep running,
and the clients see a broken connection instead of the final events.

<!--- INCLUDE
import ai.koog.a2a.consts.A2APaths
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport
import ai.koog.a2a.transport.server.jsonrpc.http.a2aAgentCardRoute
import ai.koog.a2a.transport.server.jsonrpc.http.a2aJsonRpcTransportRoute
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import kotlin.time.Duration.Companion.seconds

-->
```kotlin
suspend fun runAgent(a2aServer: A2AServer, transport: JsonRpcServerTransport, agentCard: AgentCard) {
    val server = embeddedServer(CIO, port = 8080) {
        install(SSE)

        routing {
            a2aJsonRpcTransportRoute("/a2a", transport)
            a2aAgentCardRoute(A2APaths.AGENT_CARD_WELL_KNOWN_PATH, agentCard)
        }
    }.startSuspend(wait = false)

    // Later, when the application stops:
    a2aServer.shutdown(gracePeriod = 30.seconds) // Drain the turns first
    server.stopSuspend(gracePeriodMillis = 1_000, timeoutMillis = 5_000) // Then stop the HTTP server
}
```
<!--- KNIT example-agent-to-agent-shutdown-01.kt -->

If you use `SimplePushNotificationSender`, close it after the shutdown.

## What can delay the shutdown

The shutdown is bounded, except for a few things that it cannot interrupt:

* An agent that ignores cancellation may keep running after the shutdown.
* Storage writes that the server makes non-cancellable, such as storing an event or saving an inline push
  notification config: a slow storage delays the shutdown.
* A running `AgentExecutor.cancel` of a CancelTask request: the turns of that task cannot end until it returns.

## Override shutdown

`shutdown` and `cancel` are `open`, so that you can release your own resources.
An override must always call `super`: only `super` stops the turns and stops the server from accepting requests.
Without it, the running agents and open streams are left alone, and requests are still accepted.
See [Extending A2AServer](index.md#extending-a2aserver) for an example.

The server checks its state before every operation, before `checkRequest` runs.
So your own checks in `checkRequest` do not need to care about the shutdown, and the `super` call there keeps only
the check of the required extensions.
