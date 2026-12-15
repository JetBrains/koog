package ai.koog.a2a.server.turn

import ai.koog.a2a.exceptions.A2AInternalErrorException
import ai.koog.a2a.exceptions.A2ATaskNotFoundException
import ai.koog.a2a.exceptions.A2AUnsupportedOperationException
import ai.koog.a2a.exceptions.ErrorInfo
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskEvent
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.model.TaskStatusUpdateEvent
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.StreamDeliveryConfig
import ai.koog.a2a.server.exceptions.TaskOperationException
import ai.koog.a2a.server.exceptions.TurnNotActiveException
import ai.koog.a2a.server.tasks.STATUS_ONLY
import ai.koog.a2a.server.tasks.TaskStorage
import ai.koog.a2a.server.tasks.isTerminal
import ai.koog.a2a.server.tasks.plusIfAbsent
import ai.koog.a2a.transport.ServerCallContext
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.channels.ClosedSendChannelException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock

/**
 * The per-task event stream: the single place where the events of one task are persisted and delivered to its turn
 * view and task subscribers, each with its own queue ([StreamDeliveryConfig]).
 *
 * It keeps no task state, so [TurnManager] can drop and recreate it at any time, and no call context: every storage
 * call uses the context passed to [publish] or [endTurn]. Closing the turn view under the stream lock after the turn's
 * last event is the in-band end-of-turn marker; closing keeps the queued events, so they still come first.
 *
 * @param onPersisted Called with every stored [TaskEvent] and its publisher's call context, under the stream lock and
 * non-cancellably, so its calls follow storage order; it must return quickly.
 */
internal class TaskEventStream(
    val taskId: String,
    private val taskStorage: TaskStorage,
    private val idGenerator: IdGenerator,
    private val onPersisted: (suspend (TaskEvent, ServerCallContext) -> Unit)? = null,
) {
    private companion object {
        private val logger = KotlinLogging.logger {}
    }

    /**
     * A task subscriber or the turn view. Ended once, by the stream ([close], keeping the queued events) or by the
     * shutdown ([endOnShutdown]), whichever comes first, so a shutdown never drops the queued events of a subscriber
     * ended before, e.g. a buffered terminal event. Its consumer may cancel [events] at any time.
     */
    @OptIn(ExperimentalAtomicApi::class)
    internal class Subscriber(val delivery: StreamDeliveryConfig, val isTurnView: Boolean) {
        private val channel = Channel<Event>(delivery.capacity)

        private val isEnded = AtomicBoolean(false)

        /**
         * The events delivered to this subscriber.
         */
        val events: ReceiveChannel<Event> get() = channel

        /**
         * Whether nothing can be delivered any more, e.g. its consumer has cancelled [events].
         */
        @OptIn(DelicateCoroutinesApi::class)
        val isClosed: Boolean get() = channel.isClosedForSend

        /**
         * Ends the delivery: [events] yields the queued events, then completes, or fails with [cause] if set.
         */
        fun close(cause: Throwable? = null) {
            if (isEnded.compareAndSet(expectedValue = false, newValue = true)) channel.close(cause)
        }

        /**
         * Ends the subscriber with [ServerShutdownException], unless it has been ended already: after its queued
         * events if [isDrained], else at once, dropping them, so no delivery waits for its reader any more. Lock-free.
         */
        fun endOnShutdown(isDrained: Boolean) {
            if (isEnded.compareAndSet(expectedValue = false, newValue = true)) {
                if (isDrained) channel.close(ServerShutdownException()) else channel.cancel(ServerShutdownException())
            }
        }

        fun trySend(event: Event): ChannelResult<Unit> = channel.trySend(event)

        /**
         * Suspends until the consumer accepts [event]. Returns `false` if nobody will ever receive it (the channel is
         * closed or cancelled); throws [CancellationException] only if the caller is cancelled.
         */
        suspend fun deliver(event: Event): Boolean = try {
            channel.send(event)
            true
        } catch (e: CancellationException) {
            /*
             * A channel cancelled by its consumer also fails send() with a CancellationException: tell it apart from
             * the publisher's own cancellation.
             */
            currentCoroutineContext().ensureActive()
            false
        } catch (e: ClosedSendChannelException) {
            false
        }
    }

    /**
     * The stream lock: guards the storage writes of this task, the fan-out, and [subscribers] together, so every
     * subscriber gets the events in storage order and [subscribe]'s snapshot and registration are atomic. Every
     * operation but [unsubscribe] takes it.
     */
    private val mutex = Mutex()

    private val subscribers = mutableListOf<Subscriber>()

    /**
     * Whether the task is known to be terminal: [publish] then rejects every [TaskEvent], so a terminal state is final
     * (a late CANCELED can't overwrite COMPLETED). Guarded by [mutex].
     */
    private var isTerminated = false

    /**
     * The turn gate; [TurnManager] documents what it guards and the lock order.
     */
    val processorGate: Mutex = Mutex()

    /**
     * Atomically reads the current task with [lookup] and registers a task subscriber for every later event.
     *
     * @throws A2ATaskNotFoundException If [lookup] returns `null`.
     * @throws A2AUnsupportedOperationException If the task is in a terminal state.
     */
    suspend fun subscribe(
        delivery: StreamDeliveryConfig,
        lookup: suspend () -> Task?,
    ): Pair<Task, Subscriber> = mutex.withLock {
        val task = lookup() ?: throw A2ATaskNotFoundException("Task '$taskId' not found")

        if (task.status.state.terminal) {
            throw A2AUnsupportedOperationException(
                "Task '$taskId' is in terminal state ${task.status.state} and can't be subscribed to"
            )
        }

        task to register(delivery, isTurnView = false)
    }

    /**
     * Registers the turn view. Must be called before the turn publishes its first event, and after the previous turn
     * of the task has ended.
     */
    suspend fun openTurnView(delivery: StreamDeliveryConfig): Subscriber = mutex.withLock {
        register(delivery, isTurnView = true)
    }

    /**
     * Cancels [channel] without the stream lock: a fan-out waiting for this subscriber holds that lock, and the
     * cancellation fails its delivery at once. The subscriber is removed by the next fan-out, registration, or terminal
     * event.
     */
    fun unsubscribe(channel: ReceiveChannel<Event>) {
        channel.cancel()
    }

    /**
     * Persists a [TaskEvent] and delivers it to every subscriber, or delivers a [Message] to the turn view only. A
     * [Task] for an existing task is ignored; one for a new task gets [userMessage] in its history; any other
     * [TaskEvent] is preceded by appending [followUpMessage] with [TaskStorage.appendHistory].
     *
     * @return `false` if the event was ignored.
     * @throws TurnNotActiveException If [event] is a [TaskEvent] and the task is terminal.
     */
    suspend fun publish(
        event: Event,
        callContext: ServerCallContext,
        userMessage: Message? = null,
        followUpMessage: Message? = null,
    ): Boolean = mutex.withLock {
        if (isTerminated && event is TaskEvent) {
            throw TurnNotActiveException("Task '$taskId' is in a terminal state, can't publish events")
        }

        when (event) {
            is Task -> {
                if (read(callContext) != null) {
                    logger.warn {
                        "Ignoring Task event for taskId='$taskId': the task already exists, send status and artifact " +
                            "updates to change it"
                    }
                    return@withLock false
                }

                val created = if (userMessage == null) {
                    event
                } else {
                    event.copy(history = event.history.plusIfAbsent(userMessage))
                }

                persistAndDeliver(created, callContext)
            }

            is TaskEvent -> {
                if (followUpMessage != null) {
                    taskStorage.appendHistory(taskId, followUpMessage, callContext)
                }

                persistAndDeliver(event, callContext)
            }

            else -> fanOut(event) { it.isTurnView }
        }

        true
    }

    /**
     * Reads the task's status, scoped to [callContext].
     */
    private suspend fun read(callContext: ServerCallContext): Task? = taskStorage.get(taskId, STATUS_ONLY, callContext)

    /**
     * Stores [event], reports it to [onPersisted], and delivers it to every subscriber, closing them after a terminal
     * event. Must be called under the stream lock.
     *
     * Not cancellable: the storage may commit the write and still throw to a cancelled publisher, and a stored event
     * must reach every subscriber and be reported. A [Message] isn't stored, so its delivery stays cancellable.
     */
    private suspend fun persistAndDeliver(event: TaskEvent, callContext: ServerCallContext): Unit =
        withContext(NonCancellable) {
            try {
                taskStorage.update(event, callContext)
            } catch (e: Exception) {
                if (e !is TaskOperationException) interruptAll(event, callContext)
                throw e
            }

            if (event.isTerminal()) isTerminated = true
            onPersisted?.invoke(event, callContext)

            try {
                fanOut(event) { true }
            } finally {
                // Also if the fan-out fails: the task is terminal, so nothing else would close them.
                if (event.isTerminal()) closeAll()
            }
        }

    /**
     * Handles a failed write of [event] that may have been applied anyway: ends every subscriber with
     * [streamInterruptedError], since it may have missed the event, and, for a terminal [event], reads the task to
     * learn whether it is terminal now.
     */
    private suspend fun interruptAll(event: TaskEvent, callContext: ServerCallContext) {
        subscribers.forEach { it.close(streamInterruptedError(taskId)) }
        subscribers.clear()

        if (event.isTerminal()) {
            isTerminated = try {
                read(callContext)?.status?.state?.terminal == true
            } catch (e: Exception) {
                logger.warn(e) { "Failed to read taskId='$taskId' after a failed write, assuming it is not terminal" }
                false
            }
        }
    }

    /**
     * Ends the turn: closes the turn view after its last event. For [TurnOutcome.Failed] and [TurnOutcome.Rejected],
     * first marks a non-terminal task failed; for [TurnOutcome.Rejected], the view is closed before that update.
     *
     * @param contextId The turn's context id, used for the failure status update if the stored task has none.
     * @param failureMessage The status message of the failure update, with its task id, context id, and role replaced
     * by the task's and [Role.ROLE_AGENT]; `null` for the generic one, see [genericFailureMessage].
     */
    suspend fun endTurn(
        contextId: String,
        outcome: TurnOutcome,
        callContext: ServerCallContext,
        failureMessage: Message? = null,
    ): Unit = mutex.withLock {
        try {
            when (outcome) {
                is TurnOutcome.Completed, is TurnOutcome.RequestError -> Unit
                is TurnOutcome.Failed -> markFailed(contextId, callContext, failureMessage)
                is TurnOutcome.Rejected -> {
                    closeTurnView()
                    markFailed(contextId, callContext, failureMessage)
                }
            }
        } finally {
            closeTurnView()
        }
    }

    private suspend fun markFailed(contextId: String, callContext: ServerCallContext, failureMessage: Message?) {
        val task = read(callContext)

        if (task != null && !task.status.state.terminal) {
            val taskContextId = task.contextId ?: contextId
            val message = failureMessage?.copy(taskId = taskId, contextId = taskContextId, role = Role.ROLE_AGENT)
                ?: idGenerator.genericFailureMessage(taskId, taskContextId)
            val failed = TaskStatusUpdateEvent(
                taskId = taskId,
                contextId = taskContextId,
                status = TaskStatus(
                    state = TaskState.TASK_STATE_FAILED,
                    message = message,
                    timestamp = Clock.System.now(),
                ),
            )

            persistAndDeliver(failed, callContext)
        }
    }

    private fun closeTurnView() {
        subscribers.removeAll { subscriber ->
            subscriber.isTurnView.also { if (it) subscriber.close() }
        }
    }

    private fun register(delivery: StreamDeliveryConfig, isTurnView: Boolean): Subscriber {
        // Drop subscribers whose consumers have gone away.
        subscribers.removeAll { it.isClosed }

        check(!isTurnView || subscribers.none { it.isTurnView }) { "Task '$taskId' already has a turn view" }

        return Subscriber(delivery, isTurnView).also { subscribers += it }
    }

    /**
     * Delivers [event] to the subscribers matching [filter], dropping those whose consumer has gone away. Every
     * subscriber gets at most this event in flight, so each one receives the events in publication order.
     */
    private suspend fun fanOut(event: Event, filter: (Subscriber) -> Boolean) {
        val full = mutableListOf<Subscriber>()
        val iterator = subscribers.iterator()

        while (iterator.hasNext()) {
            val subscriber = iterator.next()
            if (!filter(subscriber)) continue

            val isOpen = when (subscriber.delivery) {
                is StreamDeliveryConfig.Suspend -> subscriber.deliver(event)

                is StreamDeliveryConfig.Evict -> {
                    val result = subscriber.trySend(event)
                    if (!result.isSuccess && !result.isClosed) full += subscriber
                    !result.isClosed
                }
            }

            // The consumer has gone away, e.g. its collector was cancelled.
            if (!isOpen) iterator.remove()
        }

        if (full.isNotEmpty()) awaitOrEvict(event, full)
    }

    /**
     * Waits for the full queues of [full] concurrently, so the deadline is shared: publishing [event] waits at most
     * the longest timeout among them, not their sum. Those still full at their deadline are evicted.
     */
    private suspend fun awaitOrEvict(event: Event, full: List<Subscriber>) {
        val timeouts = full.map { (it.delivery as StreamDeliveryConfig.Evict).timeout }
        val results = coroutineScope {
            full.zip(timeouts) { subscriber, timeout ->
                async { withTimeoutOrNull(timeout) { subscriber.deliver(event) } }
            }.awaitAll()
        }

        full.indices.forEach { index ->
            val subscriber = full[index]
            when (results[index]) {
                true -> Unit

                false -> subscribers.remove(subscriber)

                null -> {
                    logger.warn {
                        "Evicting a stream of taskId='$taskId': its reader hasn't taken an event for ${timeouts[index]} " +
                            "with ${subscriber.delivery.capacity} events queued"
                    }
                    subscriber.close(slowConsumerError(taskId))
                    subscribers.remove(subscriber)
                }
            }
        }
    }

    /**
     * Closes and removes every subscriber.
     */
    private fun closeAll() {
        subscribers.forEach { it.close() }
        subscribers.clear()
    }
}

/**
 * The error an evicted subscriber fails with after its queued events, see [StreamDeliveryConfig.Evict]. Not a
 * [CancellationException], so the transport sends it to the client as the stream's last event.
 */
internal fun slowConsumerError(taskId: String): A2AInternalErrorException = A2AInternalErrorException(
    message = "Stream closed because the client is not reading events fast enough; resubscribe with SubscribeToTask " +
        "or call GetTask",
    details = listOf(ErrorInfo(reason = SLOW_CONSUMER_REASON, metadata = mapOf("taskId" to taskId))),
)

/**
 * The [ErrorInfo.reason] of [slowConsumerError].
 */
internal const val SLOW_CONSUMER_REASON = "SLOW_CONSUMER"

/**
 * The error every subscriber of a task fails with after a write of the task that may have been applied failed.
 */
internal fun streamInterruptedError(taskId: String): A2AInternalErrorException = A2AInternalErrorException(
    message = "Stream closed because an event of the task could not be stored reliably; resubscribe with " +
        "SubscribeToTask or call GetTask",
    details = listOf(ErrorInfo(reason = STREAM_INTERRUPTED_REASON, metadata = mapOf("taskId" to taskId))),
)

/**
 * The [ErrorInfo.reason] of [streamInterruptedError].
 */
internal const val STREAM_INTERRUPTED_REASON = "STREAM_INTERRUPTED"

/**
 * The status message of a task marked failed by the server when no custom one is given. Deliberately generic:
 * exception details must not leak to clients.
 */
internal suspend fun IdGenerator.genericFailureMessage(taskId: String, contextId: String): Message = Message(
    messageId = generateMessageId(taskId, contextId),
    role = Role.ROLE_AGENT,
    parts = listOf(TextPart("Task failed due to an internal error")),
    contextId = contextId,
    taskId = taskId,
)
