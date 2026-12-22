---
status: beta
---

# Storage and tenants

--8<-- "versioning-snippets.md:beta"

The A2A server keeps its data in pluggable storages. The `a2a-server` module provides in-memory implementations
for development and testing. For production, implement the storage interfaces on top of your database.

| Storage                                                                                                           | `A2AServer` parameter | Default                 | What it stores                                                                      |
|-------------------------------------------------------------------------------------------------------------------|-----------------------|-------------------------|-------------------------------------------------------------------------------------|
| [`TaskStorage`](api:a2a-server::ai.koog.a2a.server.tasks.TaskStorage)                                             | `taskStorage`         | `InMemoryTaskStorage()` | Tasks with their status, history, and artifacts.                                    |
| [`PushNotificationConfigStorage`](api:a2a-server::ai.koog.a2a.server.notifications.PushNotificationConfigStorage) | `pushConfigStorage`   | `null`                  | Webhook configs of push notifications. See [Push notifications](push-notifications.md). |
| [`MessageStorage`](api:a2a-server::ai.koog.a2a.server.messages.MessageStorage)                                    | none                  | none                    | The conversation memory of an agent. The server does not use it: see [Conversation memory](agent-executor.md#conversation-memory). |

Everything in the in-memory storages is lost when the process stops.
When the server shuts down, tasks keep their last stored state: the server does not move them to a terminal state,
and it does not resume their agents after a restart.
See [Shutdown](shutdown.md).

## Task storage

The server writes to the `TaskStorage` every event that the agent sends, and reads the tasks for the operations
of clients. The contract is in the [`TaskStorage`](api:a2a-server::ai.koog.a2a.server.tasks.TaskStorage) API reference.
The main points are as follows:

* **Writes of one task are serialized.**
  The server calls `update` and `appendHistory` for a task one at a time, under the lock of the task.
  A read with the call context of a write returns that write.
  Reads and operations on other tasks run concurrently with a write, so the storage must be safe for concurrent use.
* **A slow storage stalls its task.**
  `update` cannot be cancelled, and it holds up the publishing of events, the subscriptions, and the end of the turn
  of that task.
* **The storage applies the limits of reads.**
  `get` applies `historyLength`, and `list` applies `historyLength` and `includeArtifacts`
  (see [History length](streaming.md#history-length)).
  `list` returns the tasks ordered by the timestamp of their status, newest first,
  and `statusTimestampAfter` filters by that timestamp.
  The server's own reads that need only a part of a task, such as checking that it exists, use `TaskProjection`:
  the storage can override that `get` to fetch less data.
* **`update` must have the effect of applying the event to the stored task.**
  A `Task` event for a missing task creates it. The storage may trim or redact what it keeps,
  for example, to limit retention, as long as reads still return the task ID, the context ID,
  the state as it was last written, and the IDs of the messages that it keeps.
* **Task IDs are unique across all scopes.**
  A storage should reject a `Task` event that creates a task whose ID it already holds under another owner or tenant.
  The server takes the IDs of new tasks from the [`IdGenerator`](api:a2a-server::ai.koog.a2a.server.turn.IdGenerator)
  parameter of `A2AServer`. The default generates random UUIDs. A custom generator must produce IDs that are unique
  across all tenants and owners, and never derived from client input.

### Storage errors

* Throw `TaskOperationException` from `update` only if the event was not applied, for example, an event for
  a missing task.
  The server reports it to the agent as an invalid agent response.
* Any other exception from `update` means that the storage cannot tell whether the event was applied.
  The server then ends the streams of the task with an error that tells the clients to resync with GetTask or
  SubscribeToTask, and it does not send the push notification for the event.
  If your storage can find out whether the write was committed, for example, by reading it back,
  it should do so, and return normally if the write succeeded.
* Any other exception from a read reaches the agent, and fails the turn as an internal error unless the agent
  handles it.
* Let a `CancellationException` escape only if the caller itself was cancelled.
  If the storage has an internal timeout, for example, from `withTimeout`, wrap it in an ordinary exception.

For how the server reports errors to clients, see [Errors](../errors.md#how-the-server-reports-errors).

## Scope the data

The server passes the [`ServerCallContext`](api:a2a-core::ai.koog.a2a.transport.ServerCallContext) of the request to
every storage method that takes one. The events that the agent sends are written with the context of the request of
its turn.
A custom storage can scope the data by the owner that it reads from `ServerCallContext.state`,
and by `ServerCallContext.tenant`.
The in-memory storages ignore the context, so every caller sees every task.

A task or push notification config that the caller may not see must be reported as **not found**, not as forbidden:
the A2A specification does not allow revealing that a resource exists.
A storage reports such a resource as absent (`null`, an empty list, or a no-op),
and the server turns it into a task not found error.
See [Security](security.md#hide-the-data-of-other-users).

Some rules help to keep the scoping consistent:

* A task stays visible to the context that created or updated it, at least until the end of that turn or cancellation.
* An owner-aware storage records the owner only when a `Task` event creates the task. Later events, and a forced
  cancellation, may come with the context of another caller that is allowed to act on the task.
* For the push notification configs, `getAll(taskId)` is not scoped: the server uses it to send notifications
  to the configs of all callers.

## Tenants

A tenant is an optional scope that lets one server host separate sets of tasks,
for example, one per customer of your product.
The tenant of a call is `ServerCallContext.tenant`, and it comes from the following sources:

1. The transport sets it from the `tenant` field of the JSON-RPC request, if the request has one.
   A client usually gets the tenant from the `tenant` of the `AgentInterface` in the agent card.
2. Then the `customizeCallContext` of the route runs, and it can replace the tenant.
   The server and its storages use the tenant of the context that it returns.

Storages must read the tenant from the `ServerCallContext`, never from the `tenant` field of a request:
the field is only a wire field, and some storage calls have no request.

Do not trust a tenant that the client chooses if it must not cross a security boundary.
In that case, replace it with a value that the server decides on, for example, one that follows from the authenticated
user, or from a header that your gateway sets:

<!--- INCLUDE
import ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport
import ai.koog.a2a.transport.server.jsonrpc.http.a2aJsonRpcTransportRoute
import io.ktor.server.routing.Route

-->
```kotlin
fun Route.tenantRoute(transport: JsonRpcServerTransport) {
    a2aJsonRpcTransportRoute("/a2a", transport) { ctx ->
        // Ignore the tenant of the request and use the one from a header that a trusted gateway sets
        ctx.copy(tenant = request.headers["X-Organization"])
    }
}
```
<!--- KNIT example-agent-to-agent-storage-01.kt -->

For more on the call context, see [Call context](transport.md#call-context).
