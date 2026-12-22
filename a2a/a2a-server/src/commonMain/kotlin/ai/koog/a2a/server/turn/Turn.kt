package ai.koog.a2a.server.turn

import ai.koog.a2a.exceptions.A2AException
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.Task
import ai.koog.a2a.server.exceptions.InvalidEventException
import ai.koog.a2a.server.exceptions.TaskOperationException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow

/**
 * One turn of a task: a single [ai.koog.a2a.server.agent.AgentExecutor.execute] call, started with
 * [TurnManager.startTurn]. Its [events] cover only this turn; [TurnManager.subscribe] follows a task across turns.
 *
 * @property taskId The id of the turn's task, which may not exist yet (or ever, if the agent replies with a message).
 * @property agentJob The job running the agent. A [CancellationException] the agent throws itself is rethrown from it
 * as a failure.
 * @param monitor Waits for the agent job, or for a server shutdown, and then ends the turn.
 * @param taskSnapshot The stored task as of right before the turn's first event, with the request's history limit;
 * `null` for a new task.
 * @param outcome Completed before [events] completes, so a consumer of [events] can tell why the turn ended without a
 * terminal update.
 */
internal class Turn(
    val taskId: String,
    val contextId: String,
    val agentJob: Deferred<Unit>,
    internal val eventProcessor: TurnEventProcessor,
    private val view: ReceiveChannel<Event>,
    private val viewShutdownHandle: DisposableHandle,
    private val monitor: Job,
    internal val taskSnapshot: Task?,
    internal val outcome: Deferred<TurnOutcome>,
) {
    /**
     * Every event of the task while the turn runs, including those of a concurrent cancellation, plus the agent's
     * [ai.koog.a2a.model.Message], if any. Completes at the end of the turn or a terminal state; fails with
     * [ServerShutdownException] on shutdown, or after its queued events if evicted. Collect it **only once**, and
     * cancel the collection when the consumer goes away: a full queue holds up the agent.
     */
    val events: Flow<Event> = view.consumeAsFlow()

    /**
     * Stops [events] for a consumer that won't collect it (any more), so deliveries to it don't wait.
     */
    internal fun cancelEvents() {
        viewShutdownHandle.dispose()
        view.cancel()
    }

    /**
     * Suspends until the turn has fully ended and its resources are released. On server shutdown, waits for the monitor
     * only: the cancelled agent may still run after this returns.
     */
    suspend fun join() {
        monitor.join()
    }
}

/**
 * How a [Turn] ended, decided by [TurnManager] once the agent job has completed, or at once on server shutdown.
 */
internal sealed interface TurnOutcome {
    /**
     * The agent returned, or its job was cancelled (e.g. by CancelTask or a server shutdown).
     *
     * @property rejection The first rejection of one of the turn's events, if the agent went on despite it.
     */
    data class Completed(val rejection: Exception?) : TurnOutcome

    /**
     * The agent failed with the rejection of one of its events: [InvalidEventException], or [TaskOperationException]
     * from the storage. A non-terminal task is marked failed, but the requester gets an error instead of that update.
     */
    data class Rejected(val cause: Exception) : TurnOutcome

    /**
     * The agent failed with an [A2AException] before any event of the turn counted as published: the task is left as
     * it was, and the requester gets [cause].
     */
    data class RequestError(val cause: A2AException) : TurnOutcome

    /**
     * The agent failed otherwise: a non-terminal task is marked failed, and [Turn.events] ends with that update.
     */
    data class Failed(val cause: Throwable) : TurnOutcome

    companion object {
        /**
         * Decides the outcome of a turn.
         *
         * @param failure The exception the agent job ended with, or `null` if it returned.
         * @param rejection The first rejection of one of the turn's events, if any.
         * @param isEventPublished Whether an event of the turn reached the task stream: one that was stored, or one
         * whose publishing failed there, a storage rejection ([TaskOperationException]) included. Events failing the
         * processor's own checks and ignored [Task]s don't count.
         */
        fun of(failure: Throwable?, rejection: Exception?, isEventPublished: Boolean): TurnOutcome = when (failure) {
            null, is CancellationException -> Completed(rejection)
            is InvalidEventException -> Rejected(failure)
            is TaskOperationException -> Rejected(failure)
            is A2AException -> if (isEventPublished) Failed(failure) else RequestError(failure)
            else -> Failed(failure)
        }
    }
}
