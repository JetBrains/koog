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
 * [TurnManager.startTurn].
 *
 * Events of the task outside this turn (earlier or later turns, cancellation of an idle task) are not part of
 * [events]; [TurnManager.subscribe] follows a task across turns.
 *
 * @property taskId The id of the turn's task. The task might not exist yet, e.g. when the agent hasn't created it yet
 * or replies with a message instead.
 * @property agentJob The job running the agent; awaiting it propagates the agent's exception, if any. A
 * [CancellationException] thrown by the agent itself (e.g. from its own `withTimeout`) is rethrown as a failure, with
 * the original exception as its cause.
 * @param view This turn's view of the task stream, see [events].
 * @param viewShutdownHandle The registration of [view] with the server shutdown, disposed when [view] is no longer
 * used.
 * @param monitor The job that waits for the agent job, or for a server shutdown, and then ends the turn.
 * @param taskSnapshot For a turn of an existing task: the stored task as of right before the turn's first event, with
 * the request's history limit applied. `null` for a turn of a new task.
 * @param outcome How the turn ended. Completed before the turn's end completes [events], so it tells a consumer of
 * [events] why the turn ended without a terminal update, but not which party sent an update it received.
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
     * This turn's view of the task's event stream: every event the task receives while the turn runs (including
     * events published by a concurrent cancellation), plus the agent's [ai.koog.a2a.model.Message] reply, if any.
     *
     * Completes when the turn ends or the task reaches a terminal state, whichever comes first. Fails instead with:
     * - [ServerShutdownException], a [CancellationException], if the server is shut down before;
     * - an [ai.koog.a2a.exceptions.A2AInternalErrorException] after the queued events, if it is evicted for falling
     *   behind; the turn goes on.
     *
     * A full queue holds up the agent, so the flow must be collected, and the collection cancelled when the consumer
     * goes away. It can be collected **only once**.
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
     * Suspends until the turn has fully ended: the agent job completed, its events were published, the turn was
     * removed, and its resources were released.
     *
     * On server shutdown, waits for the monitor only: the cancelled agent may still run after this returns.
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
     * The agent returned, its job was cancelled (e.g. by CancelTask), or the server was shut down while it ran.
     *
     * @property rejection The rejection of the first event of the turn rejected as invalid, if the agent went on
     * despite it.
     */
    data class Completed(val rejection: Exception?) : TurnOutcome

    /**
     * The agent failed with the exception rejecting one of its events ([InvalidEventException], or
     * [TaskOperationException] from the storage). The task, if it exists and isn't terminal, is marked failed, but that
     * update isn't part of [Turn.events]: the requester gets an error instead.
     */
    data class Rejected(val cause: Exception) : TurnOutcome

    /**
     * The agent failed with an [A2AException] before publishing any event of the turn, so the turn changed nothing:
     * the task is left as it was, and the requester gets [cause] as the error.
     */
    data class RequestError(val cause: A2AException) : TurnOutcome

    /**
     * The agent failed otherwise. The task, if it exists and isn't terminal, is marked failed, and [Turn.events] ends
     * with that update.
     */
    data class Failed(val cause: Throwable) : TurnOutcome

    companion object {
        /**
         * Decides the outcome of a turn.
         *
         * @param failure The exception the agent job ended with, or `null` if it returned.
         * @param rejection The rejection of the first event of the turn rejected as invalid, if any.
         * @param isEventPublished Whether any event of the turn was published, or may have been written to the
         * storage. Rejected events and ignored [Task]s don't count.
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
