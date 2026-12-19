package ai.koog.a2a.server.tasks

import ai.koog.a2a.exceptions.A2AInvalidParamsException
import ai.koog.a2a.model.GetTaskRequest
import ai.koog.a2a.model.ListTasksRequest
import ai.koog.a2a.model.ListTasksResponse
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskEvent
import ai.koog.a2a.server.exceptions.TaskOperationException
import ai.koog.a2a.transport.ServerCallContext

/**
 * Storage of tasks.
 *
 * - Scoping: storages may scope every method that takes a [ServerCallContext] by it, e.g. by an owner in
 *   [ServerCallContext.state] and by [ServerCallContext.tenant]. A task not visible to the caller is reported as not
 *   found.
 * - Tenant: read it from the [ServerCallContext], not from a request's `tenant`.
 * - Visibility: a task stays visible to the context that created or updated it, at least for the rest of that turn
 *   or cancellation.
 *
 * ### Server guarantees
 *
 * - Writes of one task are serialized: the server calls [update] and [appendHistory] for a task one at a time.
 * - The server calls them under the task's lock, and [update] isn't cancellable, so a slow storage stalls that task's
 *   publishing, subscriptions and turn ends.
 * - A read with the context of a write returns that write.
 *
 * Reads, e.g. GetTask, and operations on other tasks still run concurrently with a write: implementations must ensure
 * concurrency safety.
 *
 * ### Errors
 *
 * - [TaskOperationException]: only for an event that can't be applied. The server reports the event as an invalid agent
 *   response.
 * - Any other exception reaches the agent, and fails the turn as an internal error unless the agent handles it.
 *
 * Let a [kotlinx.coroutines.CancellationException] escape only for the caller's own cancellation; wrap an internal
 * timeout, e.g. of [kotlinx.coroutines.withTimeout], in an ordinary exception.
 */
public interface TaskStorage {
    /**
     * Serves `GetTask`, and the server's reads of a task for a caller: follow-ups, cancellation, subscriptions, the
     * blocking SendMessage result, referenced tasks.
     *
     * The storage applies [GetTaskRequest.historyLength] to the returned task: its history holds at most that many of
     * the most recent messages.
     *
     * @return The task, or `null` if it doesn't exist or isn't visible to [callContext].
     */
    public suspend fun get(request: GetTaskRequest, callContext: ServerCallContext): Task?

    /**
     * The server's own reads of a task that need only part of it, e.g. to check that the task exists.
     *
     * The default reads it with [get] and trims it with [project]; override it to apply [projection] in the query.
     *
     * @return The task, or `null` if it doesn't exist or isn't visible to [callContext].
     */
    public suspend fun get(taskId: String, projection: TaskProjection, callContext: ServerCallContext): Task? {
        val request = GetTaskRequest(id = taskId, historyLength = projection.historyLength, tenant = callContext.tenant)
        return get(request, callContext)?.project(projection)
    }

    /**
     * Serves `ListTasks`.
     *
     * The tasks must be ordered by status timestamp, newest first, with the tasks that have none last, and
     * `statusTimestampAfter` must filter by that timestamp, see [ai.koog.a2a.model.TaskStatus.timestamp]. The storage
     * applies [ListTasksRequest.historyLength] and [ListTasksRequest.includeArtifacts] to the returned tasks.
     *
     * @return The requested page of the tasks visible to [callContext].
     * @throws A2AInvalidParamsException If the page token is invalid.
     */
    public suspend fun list(request: ListTasksRequest, callContext: ServerCallContext): ListTasksResponse

    /**
     * Persists an event of a turn, or the cancellation forced by CancelTask. A [Task] for a missing task creates it.
     * An event for a stored task must have the effect of [Task.apply]: a later read returns what `task.apply(event)`
     * returns for the stored task, up to the trimming allowed below. Its metadata merges are shallow: the event's
     * top-level keys replace those of the stored metadata.
     *
     * A storage may trim or redact what it keeps, provided reads still return the id, contextId and status state as
     * last written, and kept messages keep their messageId.
     *
     * Task ids are unique across all scopes, so a storage should reject a [Task] event that would create a task whose
     * id it already holds under another scope (owner or tenant).
     *
     * ### Failures
     *
     * Throw [TaskOperationException] only if the event was not applied. Any other exception means the outcome is
     * unknown: the server ends the task's streams with an error telling clients to resync (with GetTask or
     * SubscribeToTask), and doesn't send the push notification for the event.
     *
     * A storage that can tell whether a failed write committed, e.g. by reading it back, should resolve it and return
     * normally if it did.
     *
     * @param callContext The context of the turn or the CancelTask. An owner-aware storage records the owner only when
     * a [Task] event creates the task: later events and the cancellation may carry the context of another authorized
     * caller.
     * @throws TaskOperationException If the event can't be applied: a non-[Task] event for a missing task, an event
     * that [Task.apply] rejects, or a [Task] event that would create a task whose id is held under another scope.
     */
    public suspend fun update(event: TaskEvent, callContext: ServerCallContext)

    /**
     * Persists the user message of a follow-up turn, before its first status or artifact update: unless a message
     * with its messageId is in the history, moves the status message into the history, appends [message] and clears
     * the status message. Does nothing if the task doesn't exist or isn't visible to [callContext].
     */
    public suspend fun appendHistory(taskId: String, message: Message, callContext: ServerCallContext)
}
