package ai.koog.a2a.server.turn

import ai.koog.a2a.exceptions.A2AInternalErrorException
import ai.koog.a2a.exceptions.A2AInvalidParamsException
import ai.koog.a2a.exceptions.A2ATaskNotCancelableException
import ai.koog.a2a.exceptions.A2ATaskNotFoundException
import ai.koog.a2a.exceptions.A2AUnsupportedOperationException
import ai.koog.a2a.exceptions.ErrorInfo
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.GetTaskRequest
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskEvent
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.model.TaskStatusUpdateEvent
import ai.koog.a2a.server.StreamDeliveryConfig
import ai.koog.a2a.server.exceptions.TurnNotActiveException
import ai.koog.a2a.server.notifications.PushDeliveryConfig
import ai.koog.a2a.server.notifications.PushNotificationConfigStorage
import ai.koog.a2a.server.notifications.PushNotificationDispatcher
import ai.koog.a2a.server.notifications.PushNotificationSender
import ai.koog.a2a.server.tasks.STATUS_ONLY
import ai.koog.a2a.server.tasks.TaskProjection
import ai.koog.a2a.server.tasks.TaskStorage
import ai.koog.a2a.server.tasks.isTerminal
import ai.koog.a2a.server.tasks.project
import ai.koog.a2a.transport.ServerCallContext
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.annotations.VisibleForTesting
import kotlin.concurrent.Volatile
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration

/**
 * Runs the turns of tasks and owns the per-task event streams that connect the agent to every stream of a task.
 *
 * A turn ([Turn]) is one [ai.koog.a2a.server.agent.AgentExecutor.execute] call, started with [startTurn]; the turns of
 * a task never overlap and start in the order they began to wait. A per-task [TaskEventStream] persists every event of
 * the task and delivers it, in storage order, to the turn's view and every [subscribe] flow. It exists only while the
 * task has a turn (also one waiting to start), a [cancelTask] call, or a subscriber, and is recreated from
 * [TaskStorage] when needed, so idle tasks hold no memory. The lock order is documented at the lock fields below.
 *
 * @param coroutineScope Agent, monitor, and push notification jobs run under a child [SupervisorJob] of its job, so a
 * failing agent cancels nothing else. [shutdown] cancels only that child; cancelling the scope counts as a shutdown.
 * @param idGenerator Generates missing context ids and the ids of messages the server creates.
 * @param failureMessage See [ai.koog.a2a.server.A2AServer.failureMessage]. Called by the turn's monitor with no lock
 * held; if it throws or is cancelled, the generic message is used.
 * @param streamDelivery How events are queued for [subscribe] flows, and for turn views unless [startTurn] says
 * otherwise.
 */
internal class TurnManager(
    coroutineScope: CoroutineScope,
    private val taskStorage: TaskStorage,
    private val pushConfigStorage: PushNotificationConfigStorage? = null,
    pushSender: PushNotificationSender? = null,
    private val idGenerator: IdGenerator = UuidIdGenerator,
    private val failureMessage: suspend (taskId: String, contextId: String, error: Throwable) -> Message =
        { taskId, contextId, _ -> idGenerator.genericFailureMessage(taskId, contextId) },
    private val streamDelivery: StreamDeliveryConfig = StreamDeliveryConfig.Evict(),
    pushDelivery: PushDeliveryConfig = PushDeliveryConfig.Resync(),
) {
    /*
     * Design rule: methods take data, not caller callbacks run under this class's locks, which would carry hidden
     * locking rules (calling back into the turn layer deadlocks). The only exceptions are cancelTask's executorCancel
     * and the test-only withTurnGate block, which run under the gate by design; the agent block and failureMessage run
     * under no lock.
     */

    private companion object {
        private val logger = KotlinLogging.logger {}
    }

    /**
     * The parent of all jobs launched here, isolating their failures from each other and from `coroutineScope`.
     */
    private val supervisor = SupervisorJob(coroutineScope.coroutineContext[Job])

    private val scope: CoroutineScope = CoroutineScope(coroutineScope.coroutineContext + supervisor)

    /**
     * Its cancellation is the switch to [LifecycleState.SHUT_DOWN], with [DrainCompleted] once a graceful drain has
     * completed; its handlers then end the open turn views and [subscribe] channels. The first child of [supervisor],
     * so even a cancellation of `coroutineScope` reaches it before any agent job.
     */
    private val shutdownSignal = Job(supervisor)

    /**
     * Written under [registryMutex], read without it.
     */
    @Volatile
    private var isDraining = false

    /**
     * The turns past the admission check of [startTurn] whose monitor hasn't ended yet. The graceful drain waits for
     * zero, which is final, since no turn is admitted while draining.
     */
    private val admittedTurns = MutableStateFlow(0)

    /**
     * [LifecycleState.SHUT_DOWN] once [shutdownSignal] is cancelled, also when `coroutineScope` is cancelled from
     * outside.
     */
    internal val lifecycleState: LifecycleState
        get() = when {
            !shutdownSignal.isActive -> LifecycleState.SHUT_DOWN
            isDraining -> LifecycleState.DRAINING
            else -> LifecycleState.RUNNING
        }

    private val pushDispatcher: PushNotificationDispatcher? =
        if (pushConfigStorage != null && pushSender != null) {
            PushNotificationDispatcher(scope, pushConfigStorage, taskStorage, pushSender, pushDelivery)
        } else {
            null
        }

    /*
     * Locks, in the order they are taken: a lock is never acquired while holding one that comes later in this list.
     *
     * 1. Turn slot (TaskEntry.turnSlot), per task: one turn at a time. startTurn takes it, and the turn keeps it until
     *    it has ended, so a second SendMessage for the same task waits here, in arrival order, for the running turn.
     *    cancelTask and subscribe never take it: a cancel must reach the running turn, not queue behind it.
     * 2. Turn gate (TaskEntry.turnGate), per task: held while a turn starts and while it ends, and for the whole of
     *    cancelTask. So a cancel either sees the running turn, which can't end until the cancel is done, or sees no
     *    turn, and then no turn starts until the cancel is done; a turn waiting to start then finds the task canceled.
     * 3. Processor lock (TurnEventProcessor), per processor: makes each send's check and publish one step. The agent
     *    takes it without the gate; cancelTask takes it under the gate when the executor sends through a processor.
     * 4. Either the registry lock (one for all tasks; short, never suspends) or the stream lock (per task: storage
     *    write, delivery to every stream, subscriber set), never both, so a task stuck on a slow reader blocks no other
     *    task.
     * 5. The push queue lock (one for all tasks): queue bookkeeping only, taken under the stream lock.
     *
     * Storage I/O runs only under per-task locks (the gate and the stream lock), so slow storage delays only its task.
     */

    /**
     * The in-memory state of one task, kept while a turn (also one waiting to start), a [cancelTask] call, or a
     * subscriber uses it.
     */
    private class TaskEntry(val stream: TaskEventStream) {
        /**
         * Held by a turn from [startTurn] until it has ended. Fair, so waiting turns start in FIFO order.
         */
        val turnSlot = Mutex()

        /**
         * Held while a turn starts, while it ends, and during [cancelTask].
         */
        val turnGate = Mutex()

        /**
         * Number of turns (also those waiting for [turnSlot]), [cancelTask] calls, and subscribers using the entry.
         */
        var holders: Int = 0
    }

    /**
     * Guards [entries], [turns], [isDraining], and the admission check of [startTurn].
     */
    private val registryMutex = Mutex()
    private val entries = mutableMapOf<String, TaskEntry>()

    /**
     * Running turns by task id, added once the turn's view is registered and removed once it has ended, both under the
     * task's turn gate.
     */
    private val turns = mutableMapOf<String, Turn>()

    /**
     * Decides the [Turn.outcome] of one turn. Events are recorded under the processor's lock and read by the monitor
     * under the gate, after the agent job and any [cancelTask] sending through the processor.
     */
    private class TurnOutcomeRecorder {
        val outcome = CompletableDeferred<TurnOutcome>()

        private var rejection: Exception? = null

        /**
         * Read by [endsFailed] without the processor's lock.
         */
        @Volatile
        private var isEventPublished = false

        fun onRejected(e: Exception) {
            if (rejection == null) rejection = e
        }

        fun onPublished() {
            isEventPublished = true
        }

        fun complete(failure: Throwable?): TurnOutcome =
            TurnOutcome.of(failure, rejection, isEventPublished).also { outcome.complete(it) }

        /**
         * Whether [complete] will return [TurnOutcome.Failed] or [TurnOutcome.Rejected] for [failure], checked before
         * the gate. A `false` may be outdated: a [cancelTask] still publishing through the processor turns a
         * [TurnOutcome.RequestError] into [TurnOutcome.Failed]. A `true` is final.
         */
        fun endsFailed(failure: Throwable): Boolean =
            when (TurnOutcome.of(failure, rejection = null, isEventPublished)) {
                is TurnOutcome.Failed, is TurnOutcome.Rejected -> true
                is TurnOutcome.Completed, is TurnOutcome.RequestError -> false
            }
    }

    /**
     * Starts a turn of [taskId] for [request] once the previous turn of the task has ended, running [block] in the
     * scope with a processor bound to the task stream. A continued task is read and checked under the gate, so no
     * event lands between that read and the turn's first event. [Turn.events] is registered before [block] starts.
     *
     * @param inlinePushConfig Saved once the turn is sure to start, before [block]; deleted when the turn ends if it
     * created no task.
     * @param block Gets [request] with the turn's task id and context id, the continued task as read or `null`, and the
     * processor.
     * @throws A2ATaskNotFoundException If the continued task doesn't exist (or isn't visible to the caller).
     * @throws A2AInvalidParamsException If the message's context id differs from the continued task's.
     * @throws A2AUnsupportedOperationException If the continued task is in a terminal state.
     * @throws A2AInternalErrorException If the server isn't [LifecycleState.RUNNING].
     */
    suspend fun startTurn(
        request: SendMessageRequest,
        ctx: ServerCallContext,
        taskId: String,
        inlinePushConfig: TaskPushNotificationConfig? = null,
        viewDelivery: StreamDeliveryConfig = streamDelivery,
        block: suspend (request: SendMessageRequest, task: Task?, processor: TurnEventProcessor) -> Unit,
    ): Turn {
        val message = request.message
        require(message.taskId == null || message.taskId == taskId) {
            "taskId '$taskId' differs from the message's taskId '${message.taskId}'"
        }

        val isFollowUp = message.taskId != null
        val pushStorage = pushConfigStorage
        val savesInlinePushConfig = inlinePushConfig != null && pushStorage != null

        // Pinned while waiting for the slot, so every waiting turn waits for the same slot.
        val entry = acquire(taskId)
        val stream = entry.stream
        var admitted = false
        var started = false

        try {
            // Held until the turn has ended (released by monitorTurn), or released at once if the turn doesn't start.
            entry.turnSlot.lock()
            var view: ReceiveChannel<Event>? = null
            var shutdownHandle: DisposableHandle? = null

            try {
                // Not decisive (see below), but a waiter that proceeds after a shutdown gets the shutdown error.
                lifecycleState.checkAccepting(message.taskId)

                /*
                 * With the slot and the gate, nothing publishes to the task until this turn's agent does, so the task
                 * read here is the snapshot as of right before the turn's first event. The turn becomes visible only
                 * after its view is registered, so a cancelTask either finds it with its view in place or runs entirely
                 * before this read.
                 */
                return entry.turnGate.withLock {
                    val task = if (isFollowUp) getFollowUpTask(request, ctx, taskId) else null
                    val contextId = task?.contextId ?: message.contextId ?: idGenerator.generateContextId(message)
                    val turnRequest = request.copy(message = message.copy(taskId = taskId, contextId = contextId))

                    val viewSubscriber = stream.openTurnView(viewDelivery)
                    val channel = viewSubscriber.events
                    view = channel
                    val viewShutdownHandle = endOnShutdown(viewSubscriber)
                    shutdownHandle = viewShutdownHandle

                    /*
                     * The decisive admission check, under the lock DRAINING is set under and right before the turn's
                     * side effects: no turn is admitted after the switch, so the drain's wait for zero is final.
                     */
                    registryMutex.withLock {
                        lifecycleState.checkAccepting(message.taskId)
                        admittedTurns.update { it + 1 }
                        admitted = true
                    }

                    // The view is registered: from here on, the turn starts even if the caller is cancelled.
                    withContext(NonCancellable) {
                        // If this fails, the turn doesn't start and the config may not be saved; nothing to undo.
                        if (savesInlinePushConfig) pushStorage.save(inlinePushConfig, ctx)

                        val outcomeRecorder = TurnOutcomeRecorder()
                        val processor = TurnEventProcessor(
                            contextId = contextId,
                            taskId = taskId,
                            stream = stream,
                            callContext = ctx,
                            taskExists = isFollowUp,
                            userMessage = turnRequest.message,
                            onRejected = outcomeRecorder::onRejected,
                            onPublished = outcomeRecorder::onPublished,
                        )
                        val agentJob = scope.async { runAgent(processor) { block(turnRequest, task, it) } }

                        /*
                         * Ends the turn under the gate, held until the turn is registered below. ATOMIC: in an already
                         * cancelled scope (shutdown) the agent never runs, but the monitor still ends the turn, so the
                         * view completes, join() doesn't hang, and the slot is released.
                         */
                        @OptIn(DelicateCoroutinesApi::class)
                        val monitor = scope.launch(start = CoroutineStart.ATOMIC) {
                            try {
                                monitorTurn(
                                    agentJob,
                                    processor,
                                    outcomeRecorder,
                                    taskId,
                                    contextId,
                                    entry,
                                    ctx,
                                    viewShutdownHandle,
                                    deletesPushConfigsIfTaskAbsent = savesInlinePushConfig && !isFollowUp,
                                )
                            } finally {
                                // The turn has fully ended, as for Turn.join().
                                admittedTurns.update { it - 1 }
                            }
                        }
                        // The monitor releases the slot and the entry, and ends the admission, from here on.
                        started = true

                        val turn = Turn(
                            taskId = taskId,
                            contextId = contextId,
                            agentJob = agentJob,
                            eventProcessor = processor,
                            view = channel,
                            viewShutdownHandle = viewShutdownHandle,
                            monitor = monitor,
                            taskSnapshot = task?.project(
                                TaskProjection(historyLength = request.configuration?.historyLength)
                            ),
                            outcome = outcomeRecorder.outcome,
                        )

                        registryMutex.withLock { turns[taskId] = turn }

                        turn
                    }
                }
            } catch (e: Throwable) {
                // Nobody collects the view: either the turn didn't start, or the caller can't get it any more.
                shutdownHandle?.dispose()
                view?.let(stream::unsubscribe)
                throw e
            } finally {
                if (!started) {
                    entry.turnSlot.unlock()
                    if (admitted) admittedTurns.update { it - 1 }
                }
            }
        } finally {
            if (!started) release(entry)
        }
    }

    /**
     * Reads the task continued by [request] and checks that it can take a new turn, with the errors of [startTurn].
     */
    private suspend fun getFollowUpTask(request: SendMessageRequest, ctx: ServerCallContext, taskId: String): Task {
        val messageContextId = request.message.contextId
        val task = taskStorage.get(GetTaskRequest(id = taskId, tenant = ctx.tenant), ctx)
            ?: throw A2ATaskNotFoundException("Task '$taskId' not found")

        if (messageContextId != null && task.contextId != null && messageContextId != task.contextId) {
            throw A2AInvalidParamsException(
                "Message contextId '$messageContextId' doesn't match contextId '${task.contextId}' of task '$taskId'"
            )
        }

        if (task.status.state.terminal) {
            throw A2AUnsupportedOperationException(
                "Task '$taskId' is in terminal state ${task.status.state} and can't accept messages"
            )
        }

        return task
    }

    /**
     * Runs the agent [block]. A [CancellationException] that escapes it while the agent job is still active (e.g. from
     * the agent's own `withTimeout`) is a failure, not a cancellation: rethrown as is, it would end the turn without
     * marking the task failed.
     */
    private suspend fun runAgent(processor: TurnEventProcessor, block: suspend (TurnEventProcessor) -> Unit) {
        try {
            block(processor)
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw AgentCancellationFailure(e)
        }
    }

    /**
     * Waits for the turn's agent job to complete, ends the turn, and cleans up. If this monitor is cancelled (server
     * shutdown), it ends the turn at once, while the cancelled agent may still run.
     */
    private suspend fun monitorTurn(
        agentJob: Deferred<Unit>,
        processor: TurnEventProcessor,
        outcomeRecorder: TurnOutcomeRecorder,
        taskId: String,
        contextId: String,
        entry: TaskEntry,
        ctx: ServerCallContext,
        viewShutdownHandle: DisposableHandle,
        deletesPushConfigsIfTaskAbsent: Boolean,
    ) {
        val stream = entry.stream

        // Fails with a CancellationException if this monitor is cancelled, e.g. on server shutdown.
        val failure = try {
            agentJob.await()
            null
        } catch (e: Throwable) {
            e
        }

        if (failure != null && failure !is CancellationException) {
            // The requester may have got its response already, so the failure must not go unnoticed.
            logger.warn(failure) { "Agent execution failed for taskId='$taskId'" }
        }

        // Before the gate, so the caller's code runs under no lock. Null: the generic message.
        val failureMessage = failure
            ?.takeIf(outcomeRecorder::endsFailed)
            ?.let { buildFailureMessage(taskId, contextId, it) }

        try {
            // The turn is ended even if this monitor is cancelled, so its view completes and the turn is removed.
            withContext(NonCancellable) {
                try {
                    /*
                     * The gate waits for any cancelTask still publishing through this processor. On shutdown the
                     * agent may still be sending; its sends are rejected once the processor is closed. The outcome is
                     * decided before the view can complete, and the turn is removed under the gate, so a cancelTask
                     * never gets the closed processor of an ended turn.
                     */
                    entry.turnGate.withLock {
                        processor.close()

                        try {
                            // A FAILED update may wait here for a slow collector, until a shutdown ends its channel.
                            stream.endTurn(contextId, outcomeRecorder.complete(failure), ctx, failureMessage)
                        } finally {
                            // The view is closed: unregister it, so the long-lived shutdownSignal doesn't keep it.
                            viewShutdownHandle.dispose()
                            registryMutex.withLock { turns -= taskId }
                        }
                    }
                } finally {
                    try {
                        /*
                         * Nothing can create the task any more, except, on shutdown, an agent send already past the
                         * processor's check; it may then lose its inline push config and write through the released
                         * stream. Accepted: a shut down server rejects requests, so a second stream is unlikely.
                         */
                        if (deletesPushConfigsIfTaskAbsent) deletePushConfigsIfTaskAbsent(taskId, ctx)
                    } finally {
                        // The next turn of the task may start from here on; it has pinned the entry while waiting.
                        entry.turnSlot.unlock()
                        release(entry)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error(e) { "Failed to finish the turn of taskId='$taskId'" }
        }
    }

    /**
     * Calls [failureMessage] with the agent's own exception, cancellably. Returns `null` if it fails or is cancelled
     * (e.g. on shutdown): the turn must end regardless.
     */
    private suspend fun buildFailureMessage(taskId: String, contextId: String, failure: Throwable): Message? = try {
        failureMessage(taskId, contextId, (failure as? AgentCancellationFailure)?.cause ?: failure)
    } catch (e: Exception) {
        if (e !is CancellationException || currentCoroutineContext().isActive) {
            logger.error(e) { "Failed to build the failure message of taskId='$taskId', using the generic one" }
        }
        null
    }

    /**
     * Deletes the push notification configs of [taskId] if the task was never stored, both with the turn's [ctx].
     * Failures are only logged.
     */
    private suspend fun deletePushConfigsIfTaskAbsent(taskId: String, ctx: ServerCallContext) {
        val pushStorage = pushConfigStorage ?: return

        try {
            if (taskStorage.get(taskId, STATUS_ONLY, ctx) == null) {
                pushStorage.deleteAll(taskId, ctx)
            }
        } catch (e: Exception) {
            logger.error(e) { "Failed to delete push notification configs of task '$taskId', which was not created" }
        }
    }

    /**
     * Streams the task as stored, then every later event of the task across turns, until a terminal state
     * (SubscribeToTask). The snapshot read and the registration are atomic under the stream lock, so no event is missed
     * or repeated. A cold flow; [TaskEventStream.subscribe]'s errors are thrown before the first event.
     */
    fun subscribe(request: SubscribeToTaskRequest, ctx: ServerCallContext): Flow<Event> = flow {
        val entry = acquire(request.id)
        val stream = entry.stream

        try {
            val (snapshot, subscriber) = stream.subscribe(streamDelivery) {
                taskStorage.get(GetTaskRequest(id = request.id, tenant = ctx.tenant), ctx)
            }
            val channel = subscriber.events
            val shutdownHandle = endOnShutdown(subscriber)

            try {
                emit(snapshot)

                // Ends when the channel is closed after a terminal event; fails if it is ended on shutdown or evicted.
                for (event in channel) {
                    emit(event)

                    // The subscription is complete: a shutdown during the emit above must not fail it.
                    if (event.isTerminal()) break
                }
            } finally {
                shutdownHandle.dispose()
                // Cancels the channel without the stream lock, so a delivery waiting for this collector fails.
                stream.unsubscribe(channel)
            }
        } finally {
            release(entry)
        }
    }

    /**
     * Cancels the task (CancelTask) under its turn gate, so no turn ends or starts meanwhile: calls [executorCancel]
     * with the task as read and the running turn's processor and agent job, or a new processor (closed when this
     * returns) and `null`; then, if the task still isn't terminal, cancels and joins the agent job and publishes
     * CANCELED directly. Doesn't take the turn slot: the running turn holds it, and may be the one being cancelled.
     *
     * @param lookup The task to cancel; also the projection of every read, and so of the returned stored task.
     * @param executorCancel May cancel and join the agent job, but must not wait for a turn to end or start.
     * @throws A2ATaskNotFoundException If the task doesn't exist (or isn't visible to the caller).
     * @throws A2ATaskNotCancelableException If the task is terminal already, or ends up terminal but not CANCELED.
     */
    suspend fun cancelTask(
        lookup: GetTaskRequest,
        ctx: ServerCallContext,
        executorCancel: suspend (task: Task, processor: TurnEventProcessor, agentJob: Deferred<Unit>?) -> Unit,
    ): Task {
        val taskId = lookup.id
        val entry = acquire(taskId)

        try {
            return entry.turnGate.withLock {
                val task = taskStorage.get(lookup, ctx) ?: throw A2ATaskNotFoundException("Task '$taskId' not found")

                if (task.status.state.terminal) {
                    throw A2ATaskNotCancelableException(
                        "Task '$taskId' is already in terminal state ${task.status.state}"
                    )
                }

                val turn = registryMutex.withLock { turns[taskId] }
                val processor = turn?.eventProcessor ?: TurnEventProcessor(
                    contextId = task.contextId.orEmpty(),
                    taskId = taskId,
                    stream = entry.stream,
                    callContext = ctx,
                    // The task exists: a Message is rejected like in any turn of an existing task.
                    taskExists = true,
                )

                try {
                    cancelUnderGate(lookup, ctx, task, processor, turn?.agentJob, entry.stream, executorCancel)
                } finally {
                    // Nothing may publish through a standalone processor once the entry may be dropped.
                    if (turn == null) processor.close()
                }
            }
        } finally {
            release(entry)
        }
    }

    /**
     * The part of [cancelTask] run under the turn gate, once the task is known to be cancelable.
     */
    private suspend fun cancelUnderGate(
        lookup: GetTaskRequest,
        ctx: ServerCallContext,
        task: Task,
        eventProcessor: TurnEventProcessor,
        agentJob: Deferred<Unit>?,
        stream: TaskEventStream,
        executorCancel: suspend (task: Task, processor: TurnEventProcessor, agentJob: Deferred<Unit>?) -> Unit,
    ): Task {
        val taskId = lookup.id

        // A running agent may end the task after it was read, closing the turn's processor: report that state below.
        val processorClosed = try {
            executorCancel(task, eventProcessor, agentJob)
            null
        } catch (e: TurnNotActiveException) {
            e
        } catch (e: Exception) {
            if (!currentCoroutineContext().isActive) {
                /*
                 * The caller's cancellation propagates. A cancelled agent job counts as completed, so nothing else
                 * would end the task: finish the cancellation first.
                 */
                if (agentJob?.isCancelled == true) {
                    try {
                        forceCanceled(lookup, ctx, task, eventProcessor, agentJob, stream)
                    } catch (failure: Exception) {
                        if (failure !is CancellationException) {
                            logger.warn(failure) { "Failed to cancel taskId='$taskId' for a cancelled CancelTask caller" }
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
            }
            // Any other exception, even a CancellationException, is a failure.
            val error = if (e is CancellationException) AgentCancellationFailure(e) else e

            /*
             * A cancelled agent job counts as completed, so nothing else would end a task the executor left running,
             * also if the caller is cancelled meanwhile. Joined first, so the agent can't publish after the FAILED
             * update. The generic message, since the failureMessage hook must run under no lock.
             */
            if (agentJob?.isCancelled == true) {
                try {
                    withContext(NonCancellable) {
                        agentJob.join()
                        val stored = taskStorage.get(lookup, ctx)
                        if (stored != null && !stored.status.state.terminal) {
                            val contextId = stored.contextId ?: eventProcessor.contextId
                            stream.publish(
                                TaskStatusUpdateEvent(
                                    taskId = taskId,
                                    contextId = contextId,
                                    status = TaskStatus(
                                        state = TaskState.TASK_STATE_FAILED,
                                        message = idGenerator.genericFailureMessage(taskId, contextId),
                                        timestamp = Clock.System.now(),
                                    ),
                                ),
                                ctx,
                            )
                        }
                    }
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    // E.g. the task became terminal after the read: the caller still gets the executor's exception.
                    error.addSuppressed(failure)
                }
                // A caller cancelled meanwhile gets its cancellation.
                currentCoroutineContext().ensureActive()
            }
            throw error
        }

        // Once the agent job is cancelled, a cancelled caller must not skip the forced cancellation below.
        val readContext = if (agentJob?.isCancelled == true) NonCancellable else EmptyCoroutineContext
        var current = withContext(readContext) { taskStorage.get(lookup, ctx) }
            ?: throw A2ATaskNotFoundException("Task '$taskId' not found")

        if (processorClosed != null && !current.status.state.terminal) {
            // E.g. the executor kept a processor from an earlier call: the task is still cancelable, so force it.
            logger.warn(processorClosed) { "Executor cancel sent through a closed processor for taskId='$taskId'" }
        }

        // The executor may have left the task running: force it to canceled.
        if (!current.status.state.terminal) {
            current = forceCanceled(lookup, ctx, current, eventProcessor, agentJob, stream)
        }

        if (current.status.state != TaskState.TASK_STATE_CANCELED) {
            throw A2ATaskNotCancelableException("Task '$taskId' was not canceled successfully, current state is ${current.status.state}")
        }

        return current
    }

    /**
     * The forced cancellation of [cancelTask]: cancels and joins [agentJob], if any, and publishes CANCELED unless the
     * task is terminal by then; returns the task as stored. Runs under [NonCancellable], so a cancelled CancelTask
     * caller can't leave the task running once its agent job is cancelled.
     *
     * @param task The task as last read; re-read once [agentJob] has stopped.
     */
    private suspend fun forceCanceled(
        lookup: GetTaskRequest,
        ctx: ServerCallContext,
        task: Task,
        eventProcessor: TurnEventProcessor,
        agentJob: Deferred<Unit>?,
        stream: TaskEventStream,
    ): Task = withContext(NonCancellable) {
        val taskId = lookup.id
        var current = task

        // Without an agent, nothing else publishes under the gate, so the task read before is current.
        if (agentJob != null) {
            // Nothing may publish for the task after the forced cancellation.
            agentJob.cancelAndJoin()
            // The agent may have ended the task before it stopped.
            current = taskStorage.get(lookup, ctx) ?: throw A2ATaskNotFoundException("Task '$taskId' not found")
        }

        if (!current.status.state.terminal) {
            val rejected = try {
                // Bypasses the processor, so a running turn's pending user message isn't persisted.
                stream.publish(
                    TaskStatusUpdateEvent(
                        taskId = taskId,
                        contextId = current.contextId ?: eventProcessor.contextId,
                        status = TaskStatus(
                            state = TaskState.TASK_STATE_CANCELED,
                            timestamp = Clock.System.now(),
                        ),
                    ),
                    ctx,
                )
                null
            } catch (e: TurnNotActiveException) {
                e
            }

            // Read back rather than built: the result is the task as stored.
            current = taskStorage.get(lookup, ctx) ?: throw A2ATaskNotFoundException("Task '$taskId' not found")

            // Expected only once the task is terminal (e.g. a send from outside the agent job); else rethrow.
            if (rejected != null && !current.status.state.terminal) throw rejected
        }

        current
    }

    /**
     * Switches to [LifecycleState.DRAINING], waits at most [gracePeriod] for every admitted turn to end and then for
     * the pending push notifications, and shuts down as [shutdown] does. Returns once shut down, also when that happens
     * otherwise meanwhile ([shutdown], an earlier deadline, `coroutineScope` cancelled). A cancelled caller shuts down
     * at once and rethrows.
     */
    suspend fun shutdownGracefully(gracePeriod: Duration) {
        try {
            registryMutex.withLock { isDraining = true }

            val isDrained = withTimeoutOrNull(gracePeriod) {
                coroutineScope {
                    val drain = async { awaitDrained() }
                    select {
                        drain.onAwait { true }
                        /*
                         * Shut down meanwhile: the admitted turns may never be counted out, e.g. after the scope's
                         * cancellation they can still be waiting for storage I/O.
                         */
                        shutdownSignal.onJoin { false }
                    }.also { drain.cancel() }
                }
            } == true

            // The streams get their queued events; a no-op if shut down meanwhile.
            if (isDrained) shutdownSignal.cancel(DrainCompleted())
        } finally {
            shutdown()
        }
    }

    /**
     * Waits for the admitted turns, then for the push notifications.
     */
    private suspend fun awaitDrained() {
        // Final once zero: no turn is admitted while draining.
        admittedTurns.first { it == 0 }
        pushDispatcher?.awaitIdle()
    }

    /**
     * Switches to [LifecycleState.SHUT_DOWN], ends every open turn view and [subscribe] channel with
     * [ServerShutdownException], and cancels every job launched here, but not `coroutineScope`. Takes no lock and
     * doesn't wait, so a stalled task can't hold it up. Idempotent.
     */
    fun shutdown(cause: CancellationException? = null) {
        /*
         * First, so the channels are ended without the stream lock before the jobs delivering to them are cancelled:
         * the delivery of a task event isn't cancellable and would otherwise wait for a stalled collector.
         */
        shutdownSignal.cancel()
        supervisor.cancel(cause)
    }

    /**
     * Ends [subscriber] on shutdown, right away if it is shut down already. Dispose the returned handle once the
     * subscriber is done otherwise. Lock-free: it runs on the thread that shuts down.
     */
    private fun endOnShutdown(subscriber: TaskEventStream.Subscriber): DisposableHandle =
        shutdownSignal.invokeOnCompletion { cause -> subscriber.endOnShutdown(isDrained = cause is DrainCompleted) }

    /**
     * Returns the running turn of the task, if any. A turn still being started by [startTurn] isn't reported until its
     * [Turn.events] is registered.
     */
    suspend fun getTurn(taskId: String): Turn? = registryMutex.withLock {
        turns[taskId]
    }

    /**
     * Returns the number of running turns.
     */
    suspend fun activeTurns(): Int = registryMutex.withLock {
        turns.size
    }

    /**
     * Returns the number of tasks whose entry, and so whose task stream, is held in memory.
     */
    internal suspend fun activeStreams(): Int = registryMutex.withLock {
        entries.size
    }

    /**
     * Runs [block] with the task stream of [taskId] while holding its turn gate, as a turn start, a turn end, or
     * [cancelTask] does. Lets tests hold up the task's turns, or publish under the gate, without a cancellation.
     */
    @VisibleForTesting
    internal suspend fun <T> withTurnGate(taskId: String, block: suspend (stream: TaskEventStream) -> T): T {
        val entry = acquire(taskId)

        try {
            return entry.turnGate.withLock { block(entry.stream) }
        } finally {
            release(entry)
        }
    }

    private suspend fun acquire(taskId: String): TaskEntry = registryMutex.withLock {
        val entry = entries.getOrPut(taskId) {
            val onPersisted: (suspend (TaskEvent, ServerCallContext) -> Unit)? = pushDispatcher?.let { dispatcher ->
                { event, callContext -> dispatcher.enqueue(taskId, event, callContext) }
            }
            TaskEntry(TaskEventStream(taskId, taskStorage, idGenerator, onPersisted))
        }
        entry.holders++

        entry
    }

    private suspend fun release(entry: TaskEntry): Unit = withContext(NonCancellable) {
        registryMutex.withLock {
            entry.holders--

            if (entry.holders == 0) {
                entries -= entry.stream.taskId
            }
        }
    }
}

/**
 * Cancels the turn views and [TurnManager.subscribe] channels on [TurnManager.shutdown], so their consumers can tell a
 * shutdown from their own cancellation (e.g. the client went away).
 */
internal class ServerShutdownException : CancellationException(SHUT_DOWN_MESSAGE) {
    /**
     * The error a stream of task [taskId] ended by the shutdown fails with, as do requests rejected after it.
     */
    fun toA2AException(taskId: String?): A2AInternalErrorException = shutdownError(SHUT_DOWN_MESSAGE, taskId)
}

/**
 * The cause [TurnManager.shutdownGracefully] cancels the shutdown signal with once the drain has completed.
 */
private class DrainCompleted : CancellationException("The graceful shutdown has completed its drain")

private const val SHUT_DOWN_MESSAGE = "Server is shut down"

/**
 * The [ErrorInfo.reason] of the shutdown errors.
 */
internal const val SERVER_SHUTDOWN_REASON = "SERVER_SHUTDOWN"

/**
 * A shutdown error: "Server is shutting down" or "Server is shut down", with an [ErrorInfo] detail whose metadata holds
 * [taskId], if known.
 */
internal fun shutdownError(message: String, taskId: String?): A2AInternalErrorException = A2AInternalErrorException(
    message = message,
    details = listOf(ErrorInfo(reason = SERVER_SHUTDOWN_REASON, metadata = taskId?.let { mapOf("taskId" to it) })),
)

/**
 * A [CancellationException] of the agent or of the executor's cancel that isn't a cancellation of the caller, rethrown
 * as a failure. It keeps the message of the original exception, so the caller gets the same error as for any other
 * crash.
 */
internal class AgentCancellationFailure(cause: CancellationException) : IllegalStateException(cause.message, cause)

/**
 * The lifecycle states of the server, see [TurnManager.lifecycleState].
 */
internal enum class LifecycleState {
    /**
     * Accepting every request.
     */
    RUNNING,

    /**
     * Shutting down gracefully: no new turns or subscriptions, the running turns finish.
     */
    DRAINING,

    /**
     * Shut down: no request is accepted.
     */
    SHUT_DOWN;

    /**
     * Throws the shutdown error unless [RUNNING].
     *
     * @param taskId The task the rejected request refers to, if any.
     * @throws A2AInternalErrorException If [DRAINING] ("Server is shutting down") or [SHUT_DOWN] ("Server is shut
     * down").
     */
    fun checkAccepting(taskId: String? = null) {
        when (this) {
            RUNNING -> Unit
            DRAINING -> throw shutdownError("Server is shutting down", taskId)
            SHUT_DOWN -> throw shutdownError(SHUT_DOWN_MESSAGE, taskId)
        }
    }
}
