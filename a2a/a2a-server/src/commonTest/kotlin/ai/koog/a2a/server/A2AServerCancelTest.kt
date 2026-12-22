package ai.koog.a2a.server

import ai.koog.a2a.exceptions.A2AContentTypeNotSupportedException
import ai.koog.a2a.exceptions.A2ATaskNotCancelableException
import ai.koog.a2a.exceptions.A2ATaskNotFoundException
import ai.koog.a2a.exceptions.A2AUnsupportedOperationException
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.CancelTaskRequest
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.GetTaskRequest
import ai.koog.a2a.model.SendMessageConfiguration
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskEvent
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.model.TaskStatusUpdateEvent
import ai.koog.a2a.server.exceptions.InvalidEventException
import ai.koog.a2a.server.exceptions.TurnNotActiveException
import ai.koog.a2a.server.notifications.GatedPushNotificationSender
import ai.koog.a2a.server.notifications.InMemoryPushNotificationConfigStorage
import ai.koog.a2a.server.notifications.pushConfig
import ai.koog.a2a.server.tasks.InMemoryTaskStorage
import ai.koog.a2a.server.tasks.TaskStorage
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.genericFailureMessage
import ai.koog.a2a.transport.ServerCallContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * CancelTask at the [A2AServer] level: the executor's cancellation, the server-forced CANCELED state, and the effect on
 * subscribers and on the requester of the cancelled turn.
 */
class A2AServerCancelTest {
    private companion object {
        /**
         * Marks the coroutine of a CancelTask call whose task reads are recorded, see [CancelReadRecorder].
         */
        private val CANCEL_CALL = CoroutineName("cancel-call")
    }

    /**
     * Records the task reads made in [CANCEL_CALL] coroutines, i.e. by CancelTask, not by the agent or the turn, as the
     * tenant of the request and the call context.
     */
    private class CancelReadRecorder(private val delegate: TaskStorage) : TaskStorage by delegate {
        val readers = mutableSetOf<Pair<String?, ServerCallContext>>()

        override suspend fun get(request: GetTaskRequest, callContext: ServerCallContext): Task? =
            delegate.get(request, callContext).also {
                if (currentCoroutineContext()[CoroutineName] == CANCEL_CALL) readers += request.tenant to callContext
            }
    }

    private lateinit var taskStorage: InMemoryTaskStorage
    private lateinit var cancelReads: CancelReadRecorder
    private lateinit var pushConfigStorage: InMemoryPushNotificationConfigStorage
    private lateinit var pushSender: GatedPushNotificationSender

    @BeforeTest
    fun setUp() {
        taskStorage = InMemoryTaskStorage()
        cancelReads = CancelReadRecorder(taskStorage)
        pushConfigStorage = InMemoryPushNotificationConfigStorage()
        pushSender = GatedPushNotificationSender()
    }

    private fun newServer(
        scripts: Map<String, AgentScript>,
        cancelHandler: CancelHandler?,
        scope: CoroutineScope,
        storage: TaskStorage = cancelReads,
        streamDelivery: StreamDeliveryConfig = StreamDeliveryConfig.Evict(),
    ) = A2AServer(
        agentExecutor = ScriptedAgentExecutor(scripts, cancelHandler),
        agentCard = testAgentCard(AgentCapabilities(streaming = true, pushNotifications = true)),
        taskStorage = storage,
        pushConfigStorage = pushConfigStorage,
        pushSender = pushSender,
        idGenerator = FixedIdGenerator(messageId = "generated-message-id"),
        coroutineScope = scope,
        streamDelivery = streamDelivery,
    )

    private fun TestScope.createServer(
        scripts: Map<String, AgentScript>,
        cancelHandler: CancelHandler?,
        streamDelivery: StreamDeliveryConfig = StreamDeliveryConfig.Evict(),
    ) = newServer(scripts, cancelHandler, backgroundScope, streamDelivery = streamDelivery)

    /**
     * The context of the CancelTask callers of the tests that check which tenant the server reads with.
     */
    private val callerCtx = ServerCallContext(tenant = "tenant-1")

    private val callerReaders = setOf<Pair<String?, ServerCallContext>>(callerCtx.tenant to callerCtx)

    /**
     * Cancels the task as [callerCtx], recording its task reads in [cancelReads]. The request's own tenant must not be
     * used.
     */
    private suspend fun A2AServer.cancelRecordingReads(): Task =
        withContext(CANCEL_CALL) { onCancelTask(CancelTaskRequest(TASK_ID, tenant = "wire-tenant"), callerCtx) }

    /**
     * Creates the task and leaves it waiting for input; the turn ends.
     */
    private val idleScript = AgentScript { _, processor ->
        processor.sendTaskEvent(task(TaskState.TASK_STATE_SUBMITTED))
        processor.sendTaskEvent(statusUpdate(TaskState.TASK_STATE_INPUT_REQUIRED, text = null))
    }

    private val doNothingOnCancel = CancelHandler { _, _ -> }

    private val canceledByExecutor = statusUpdate(TaskState.TASK_STATE_CANCELED, "canceled by executor")

    private val cancelingExecutor = CancelHandler { processor, agentJob ->
        agentJob?.cancelAndJoin()
        processor.sendTaskEvent(canceledByExecutor)
    }

    private class RunningTask {
        val started = CompletableDeferred<Unit>()
        val interrupted = CompletableDeferred<Unit>()

        val script = AgentScript { _, processor ->
            processor.sendTaskEvent(task(TaskState.TASK_STATE_WORKING))
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                interrupted.complete(Unit)
            }
        }
    }

    private fun forcedCancellation(event: Event): TaskStatusUpdateEvent {
        assertIs<TaskStatusUpdateEvent>(event)
        // The timestamp is taken by the server's clock.
        assertEquals(statusUpdate(TaskState.TASK_STATE_CANCELED, text = null, timestamp = event.status.timestamp), event)
        assertNotNull(event.status.timestamp)
        return event
    }

    /**
     * Runs the `start` script, which leaves the task idle, and subscribes to it.
     */
    private suspend fun TestScope.idleTaskWithSubscriber(server: A2AServer): Pair<Task, Subscription> {
        server.onSendMessage(request("start"), ctx)
        val stored = assertNotNull(taskStorage.read(TASK_ID))
        return stored to subscribe(server).also { it.firstEvent.await() }
    }

    @Test
    fun testCancelIdleInputRequiredTaskForcesCanceledAndClosesSubscribers() = runTest(timeout = TEST_TIMEOUT) {
        val server = createServer(mapOf("start" to idleScript), doNothingOnCancel)
        val (stored, subscription) = idleTaskWithSubscriber(server)

        val canceled = server.onCancelTask(CancelTaskRequest(TASK_ID), ctx)
        subscription.job.join()

        val forced = forcedCancellation(subscription.events.last())
        assertEquals(listOf<Event>(stored, forced), subscription.events)
        assertEquals(
            stored.copy(status = forced.status, history = null),
            canceled,
        )
        assertEquals(canceled, taskStorage.get(GetTaskRequest(TASK_ID, historyLength = 0), ctx))
    }

    @Test
    fun testCancelRequestCancelledDuringForcedCanceledFanOutStillDeliversItToEverySubscriber() = runTest(timeout = TEST_TIMEOUT) {
        val server = createServer(mapOf("start" to idleScript), doNothingOnCancel, StreamDeliveryConfig.Suspend())
        server.onSendMessage(request("start"), ctx)
        val stored = assertNotNull(taskStorage.read(TASK_ID))

        // The stalled subscriber holds the snapshot and doesn't receive further; it is registered first.
        val stalledGate = CompletableDeferred<Unit>()
        val stalled = subscribe(server) { stalledGate.await() }.also { it.firstEvent.await() }
        val other = subscribe(server).also { it.firstEvent.await() }

        // E.g. the CancelTask client times out while the forced CANCELED waits for the stalled subscriber.
        val cancelRequest = launch { server.onCancelTask(CancelTaskRequest(TASK_ID), ctx) }
        advanceUntilIdle()
        cancelRequest.cancel()
        advanceUntilIdle()

        // The CANCELED is stored, so the cancelled request still delivers it to every subscriber.
        assertFalse(cancelRequest.isCompleted)
        assertFalse(other.job.isCompleted)

        stalledGate.complete(Unit)
        cancelRequest.join()
        stalled.job.join()
        other.job.join()

        val forced = forcedCancellation(other.events.last())
        assertEquals(listOf<Event>(stored, forced), other.events)
        assertEquals(listOf<Event>(stored, forced), stalled.events)
        assertEquals(stored.copy(status = forced.status), taskStorage.read(TASK_ID))
    }

    @Test
    fun testCancelIdleTaskWithExecutorCancellationSendsNoDuplicateCanceled() = runTest(timeout = TEST_TIMEOUT) {
        val server = createServer(mapOf("start" to idleScript), cancelingExecutor)
        val (stored, subscription) = idleTaskWithSubscriber(server)

        val canceled = server.onCancelTask(CancelTaskRequest(TASK_ID), ctx)
        subscription.job.join()

        assertEquals(listOf<Event>(stored, canceledByExecutor), subscription.events)
        assertEquals(stored.copy(status = canceledByExecutor.status, history = null), canceled)
    }

    @Test
    fun testCancelRunningTaskEndsRequesterWithCanceledTaskWhenExecutorCancels() = runTest(timeout = TEST_TIMEOUT) {
        val running = RunningTask()
        val server = createServer(mapOf("run" to running.script), cancelingExecutor)
        val response = async { server.onSendMessage(request("run"), ctx) }
        running.started.await()
        val subscription = subscribe(server)
        subscription.firstEvent.await()

        val canceled = server.onCancelTask(CancelTaskRequest(TASK_ID), ctx)
        subscription.job.join()

        assertEquals(canceledByExecutor.status, canceled.status)
        // The requester's blocking call ends with the canceled task, not with an exception.
        assertEquals<Event?>(taskStorage.read(TASK_ID), response.await())
        assertEquals(1, subscription.events.count { it is TaskStatusUpdateEvent && it.status.state == TaskState.TASK_STATE_CANCELED })
    }

    @Test
    fun testCancelRunningTaskForcesCanceledAndInterruptsAgentWhenExecutorDoesNothing() = runTest(timeout = TEST_TIMEOUT) {
        val running = RunningTask()
        val server = createServer(mapOf("run" to running.script), doNothingOnCancel)
        val response = async { server.onSendMessage(request("run"), ctx) }
        running.started.await()

        val canceled = server.onCancelTask(CancelTaskRequest(TASK_ID), ctx)

        running.interrupted.await()
        assertEquals(TaskState.TASK_STATE_CANCELED, canceled.status.state)
        assertEquals(null, canceled.status.message)
        assertEquals<Event?>(taskStorage.read(TASK_ID), response.await())
        assertEquals(TaskState.TASK_STATE_CANCELED, assertNotNull(taskStorage.read(TASK_ID)).status.state)
    }

    @Test
    fun testForcedCancelOfRunningFollowUpDoesNotPersistItsUserMessage() = runTest(timeout = TEST_TIMEOUT) {
        val followUpStarted = CompletableDeferred<Unit>()
        // A follow-up turn whose agent sends nothing until it is cancelled.
        val waitScript = AgentScript { _, _ ->
            followUpStarted.complete(Unit)
            awaitCancellation()
        }
        val server = createServer(mapOf("start" to idleScript, "wait" to waitScript), doNothingOnCancel)
        server.onSendMessage(request("start"), ctx)
        val idle = assertNotNull(taskStorage.read(TASK_ID))

        val followUpRequest = request("wait").let { it.copy(message = it.message.copy(taskId = TASK_ID)) }
        val response = async { server.onSendMessage(followUpRequest, ctx) }
        followUpStarted.await()

        val canceled = server.onCancelTask(CancelTaskRequest(TASK_ID), ctx)

        // The requester of the follow-up still gets the canceled task.
        assertEquals(TaskState.TASK_STATE_CANCELED, assertIs<Task>(response.await()).status.state)
        assertEquals(idle.copy(status = canceled.status), taskStorage.read(TASK_ID))
    }

    @Test
    fun testForcedCanceledOfIdleTaskIsPushed() = runTest(timeout = TEST_TIMEOUT) {
        val server = createServer(mapOf("start" to idleScript), doNothingOnCancel)
        server.onSendMessage(request("start"), ctx)
        runCurrent()
        pushConfigStorage.save(pushConfig(TASK_ID, "c1"), ctx)

        val canceled = server.onCancelTask(CancelTaskRequest(TASK_ID), ctx)
        runCurrent()

        assertEquals(listOf<Pair<String, Event>>("c1" to statusUpdate(TaskState.TASK_STATE_CANCELED, text = null).copy(status = canceled.status)), pushSender.sent)
    }

    @Test
    fun testForcedCanceledOfRunningTaskIsPushed() = runTest(timeout = TEST_TIMEOUT) {
        val running = RunningTask()
        val server = createServer(mapOf("run" to running.script), doNothingOnCancel)
        val response = async { server.onSendMessage(request("run"), ctx) }
        running.started.await()
        runCurrent()
        pushConfigStorage.save(pushConfig(TASK_ID, "c1"), ctx)

        val canceled = server.onCancelTask(CancelTaskRequest(TASK_ID), ctx)
        response.await()
        runCurrent()

        assertEquals(listOf<Pair<String, Event>>("c1" to statusUpdate(TaskState.TASK_STATE_CANCELED, text = null).copy(status = canceled.status)), pushSender.sent)
    }

    /**
     * A running agent that reaches [finalState] on its own once the executor's cancellation has started, i.e. after
     * CancelTask read the task as running. The executor then tries to send CANCELED through the closed processor.
     */
    private suspend fun TestScope.cancelRacingAgentThatReaches(finalState: TaskState): Pair<Result<Task>, Event> {
        val started = CompletableDeferred<Unit>()
        val finishNow = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val script = AgentScript { _, processor ->
            processor.sendTaskEvent(task(TaskState.TASK_STATE_WORKING))
            started.complete(Unit)
            finishNow.await()
            processor.sendTaskEvent(statusUpdate(finalState, text = null))
            finished.complete(Unit)
        }
        val lateCancel = CancelHandler { processor, _ ->
            finishNow.complete(Unit)
            finished.await()
            processor.sendTaskEvent(canceledByExecutor)
        }
        val server = createServer(mapOf("run" to script), lateCancel)
        val response = async { server.onSendMessage(request("run"), ctx) }
        started.await()

        val result = runCatching { server.onCancelTask(CancelTaskRequest(TASK_ID), ctx) }

        return result to response.await()
    }

    @Test
    fun testCancelRacingWithTurnReachingCompletedFailsWithNotCancelable() = runTest(timeout = TEST_TIMEOUT) {
        val (result, response) = cancelRacingAgentThatReaches(TaskState.TASK_STATE_COMPLETED)

        assertIs<A2ATaskNotCancelableException>(result.exceptionOrNull())
        assertEquals(TaskState.TASK_STATE_COMPLETED, assertIs<Task>(response).status.state)
        assertEquals(response, taskStorage.read(TASK_ID))
    }

    /**
     * Completes [completedStored] once a COMPLETED status update is stored.
     */
    private class CompletionSignallingStorage(private val delegate: TaskStorage) : TaskStorage by delegate {
        val completedStored = CompletableDeferred<Unit>()

        override suspend fun update(event: TaskEvent, callContext: ServerCallContext) {
            delegate.update(event, callContext)
            if (event is TaskStatusUpdateEvent && event.status.state == TaskState.TASK_STATE_COMPLETED) {
                completedStored.complete(Unit)
            }
        }
    }

    @Test
    fun testCancelRacingWithCompletedTurnWaitingForSlowSubscriberFailsWithNotCancelable() = runTest(timeout = TEST_TIMEOUT) {
        val storage = CompletionSignallingStorage(taskStorage)
        val started = CompletableDeferred<Unit>()
        val finishNow = CompletableDeferred<Unit>()
        val completed = statusUpdate(TaskState.TASK_STATE_COMPLETED, text = null)
        val script = AgentScript { _, processor ->
            processor.sendTaskEvent(task(TaskState.TASK_STATE_WORKING))
            started.complete(Unit)
            finishNow.await()
            processor.sendTaskEvent(completed)
        }
        // Stops the agent while the delivery of its stored COMPLETED waits for the slow subscriber, then cancels.
        val lateCancel = CancelHandler { processor, agentJob ->
            finishNow.complete(Unit)
            storage.completedStored.await()
            agentJob?.cancelAndJoin()
            processor.sendTaskEvent(canceledByExecutor)
        }
        val server = newServer(
            mapOf("run" to script),
            lateCancel,
            backgroundScope,
            storage,
            StreamDeliveryConfig.Suspend(),
        )
        val response = async { server.onSendMessage(request("run"), ctx) }
        started.await()
        val running = assertNotNull(taskStorage.read(TASK_ID))
        val slow = subscribe(server) { if (it is Task) delay(10.seconds) }.also { it.firstEvent.await() }

        val result = runCatching { server.onCancelTask(CancelTaskRequest(TASK_ID), ctx) }
        slow.job.join()

        assertIs<A2ATaskNotCancelableException>(result.exceptionOrNull())
        val stored = running.copy(status = completed.status)
        assertEquals(stored, taskStorage.read(TASK_ID))
        assertEquals<Event>(stored, response.await())
        assertEquals(listOf<Event>(running, completed), slow.events)
    }

    @Test
    fun testCancelRacingWithTurnReachingCanceledReturnsCanceledTask() = runTest(timeout = TEST_TIMEOUT) {
        val (result, response) = cancelRacingAgentThatReaches(TaskState.TASK_STATE_CANCELED)

        assertEquals(TaskState.TASK_STATE_CANCELED, assertIs<Task>(response).status.state)
        assertEquals(response.copy(history = null), result.getOrThrow())
    }

    /**
     * A running agent whose invalid event is rejected, failing its job, while CancelTask holds the turn: the cancellation
     * (by the executor if [executorCancels], else forced by the server) reaches the requester before the turn ends.
     *
     * @return The CancelTask result and the requester's response.
     */
    private suspend fun TestScope.cancelAfterRejectedEvent(executorCancels: Boolean): Pair<Task, Event> {
        val started = CompletableDeferred<Unit>()
        val rejectNow = CompletableDeferred<Unit>()
        val script = AgentScript { _, processor ->
            processor.sendTaskEvent(task(TaskState.TASK_STATE_WORKING))
            started.complete(Unit)
            rejectNow.await()
            // Another task's id: rejected, and the agent lets the exception fail its job.
            processor.sendTaskEvent(statusUpdate(TaskState.TASK_STATE_WORKING, text = null, taskId = "other-task"))
        }
        val cancelAfterRejection = CancelHandler { processor, agentJob ->
            rejectNow.complete(Unit)
            assertIs<InvalidEventException>(runCatching { assertNotNull(agentJob).await() }.exceptionOrNull())
            if (executorCancels) processor.sendTaskEvent(canceledByExecutor)
        }
        val server = createServer(mapOf("run" to script), cancelAfterRejection)
        val response = async { server.onSendMessage(request("run"), ctx) }
        started.await()

        val canceled = server.onCancelTask(CancelTaskRequest(TASK_ID), ctx)

        return canceled to response.await()
    }

    @Test
    fun testRequesterGetsCanceledTaskWhenExecutorCancelsAfterRejectedEvent() = runTest(timeout = TEST_TIMEOUT) {
        val (canceled, response) = cancelAfterRejectedEvent(executorCancels = true)

        assertEquals(canceledByExecutor.status, canceled.status)
        assertEquals<Event?>(taskStorage.read(TASK_ID), response)
    }

    @Test
    fun testRequesterGetsCanceledTaskWhenServerForcesCancelAfterRejectedEvent() = runTest(timeout = TEST_TIMEOUT) {
        val (canceled, response) = cancelAfterRejectedEvent(executorCancels = false)

        assertEquals(TaskState.TASK_STATE_CANCELED, canceled.status.state)
        assertEquals<Event?>(taskStorage.read(TASK_ID), response)
    }

    @Test
    fun testRequesterGetsCanceledTaskWhenFollowUpAgentThrowsA2AErrorDuringCancel() = runTest(timeout = TEST_TIMEOUT) {
        val followUpStarted = CompletableDeferred<Unit>()
        val failNow = CompletableDeferred<Unit>()
        val failingScript = AgentScript { _, _ ->
            followUpStarted.complete(Unit)
            failNow.await()
            throw A2AContentTypeNotSupportedException("Unsupported content type")
        }
        // Lets the agent fail before its first event, then leaves the cancellation to the server.
        val failAgentFirst = CancelHandler { _, agentJob ->
            failNow.complete(Unit)
            assertIs<A2AContentTypeNotSupportedException>(runCatching { assertNotNull(agentJob).await() }.exceptionOrNull())
        }
        val server = createServer(mapOf("start" to idleScript, "fail" to failingScript), failAgentFirst)
        server.onSendMessage(request("start"), ctx)
        val followUpRequest = request("fail").let { it.copy(message = it.message.copy(taskId = TASK_ID)) }
        val response = async { server.onSendMessage(followUpRequest, ctx) }
        followUpStarted.await()

        val canceled = server.onCancelTask(CancelTaskRequest(TASK_ID), ctx)

        // The forced CANCELED reaches the requester before the turn ends, so it wins over the agent's error.
        assertEquals(TaskState.TASK_STATE_CANCELED, canceled.status.state)
        assertEquals<Event?>(taskStorage.read(TASK_ID), response.await())
    }

    @Test
    fun testCancelOfIdleTaskByExecutorReadsTaskForCaller() = runTest(timeout = TEST_TIMEOUT) {
        val server = createServer(emptyMap(), cancelingExecutor)
        // An idle task: no turn is running.
        val idle = task(TaskState.TASK_STATE_INPUT_REQUIRED)
        taskStorage.update(idle, ctx)

        val canceled = server.cancelRecordingReads()

        assertEquals(idle.copy(status = canceledByExecutor.status), canceled)
        assertEquals(callerReaders, cancelReads.readers)
    }

    @Test
    fun testCancelOfRunningTaskByExecutorReadsTaskForCaller() = runTest(timeout = TEST_TIMEOUT) {
        val running = RunningTask()
        val server = createServer(mapOf("run" to running.script), cancelingExecutor)
        val response = async { server.onSendMessage(request("run"), ctx) }
        running.started.await()

        val canceled = server.cancelRecordingReads()

        assertEquals(canceledByExecutor.status, canceled.status)
        assertEquals(callerReaders, cancelReads.readers)
        response.await()
    }

    @Test
    fun testForcedCancelOfIdleTaskReadsTaskForCaller() = runTest(timeout = TEST_TIMEOUT) {
        val server = createServer(emptyMap(), doNothingOnCancel)
        // An idle task: no turn is running.
        taskStorage.update(task(TaskState.TASK_STATE_INPUT_REQUIRED), ctx)

        val canceled = server.cancelRecordingReads()

        assertEquals(TaskState.TASK_STATE_CANCELED, canceled.status.state)
        assertEquals(callerReaders, cancelReads.readers)
    }

    @Test
    fun testForcedCancelOfRunningTaskReadsTaskForCaller() = runTest(timeout = TEST_TIMEOUT) {
        val running = RunningTask()
        val server = createServer(mapOf("run" to running.script), doNothingOnCancel)
        val response = async { server.onSendMessage(request("run"), ctx) }
        running.started.await()

        val canceled = server.cancelRecordingReads()

        assertEquals(TaskState.TASK_STATE_CANCELED, canceled.status.state)
        assertEquals(callerReaders, cancelReads.readers)
        response.await()
    }

    @Test
    fun testExecutorCancelThatStopsAgentAndThrowsMarksTaskFailed() = runTest(timeout = TEST_TIMEOUT) {
        val running = RunningTask()
        val cancelFailure = IllegalStateException("cleanup failed")
        val failingCancel = CancelHandler { _, agentJob ->
            assertNotNull(agentJob).cancelAndJoin()
            throw cancelFailure
        }
        val server = createServer(mapOf("run" to running.script), failingCancel)
        val response = async { server.onSendMessage(request("run"), ctx) }
        running.started.await()
        val working = assertNotNull(taskStorage.read(TASK_ID))

        val failure = assertFailsWith<IllegalStateException> { server.onCancelTask(CancelTaskRequest(TASK_ID), ctx) }

        assertSame(cancelFailure, failure)
        val stored = assertNotNull(taskStorage.read(TASK_ID))
        // The timestamp is taken by the server's clock.
        assertNotNull(stored.status.timestamp)
        val failedStatus = TaskStatus(
            state = TaskState.TASK_STATE_FAILED,
            message = FixedIdGenerator(messageId = "generated-message-id").genericFailureMessage(TASK_ID, CONTEXT_ID),
            timestamp = stored.status.timestamp,
        )
        assertEquals(working.copy(status = failedStatus), stored)
        // The requester's blocking call ends with the failed task.
        assertEquals<Event>(stored, response.await())
    }

    @Test
    fun testExecutorCancelThatAwaitsCancelledAgentJobMarksTaskFailed() = runTest(timeout = TEST_TIMEOUT) {
        val running = RunningTask()
        // Rethrows the agent job's CancellationException while the caller itself is not cancelled.
        val awaitingCancel = CancelHandler { _, agentJob ->
            assertNotNull(agentJob).cancel()
            agentJob.await()
        }
        val server = createServer(mapOf("run" to running.script), awaitingCancel)
        val response = async { server.onSendMessage(request("run"), ctx) }
        running.started.await()
        val working = assertNotNull(taskStorage.read(TASK_ID))

        val failure = assertFailsWith<Exception> { server.onCancelTask(CancelTaskRequest(TASK_ID), ctx) }

        assertIs<CancellationException>(failure.cause)
        assertFalse(failure is CancellationException)
        val stored = assertNotNull(taskStorage.read(TASK_ID))
        // The timestamp is taken by the server's clock.
        assertNotNull(stored.status.timestamp)
        val failedStatus = TaskStatus(
            state = TaskState.TASK_STATE_FAILED,
            message = FixedIdGenerator(messageId = "generated-message-id").genericFailureMessage(TASK_ID, CONTEXT_ID),
            timestamp = stored.status.timestamp,
        )
        assertEquals(working.copy(status = failedStatus), stored)
        // The requester's blocking call ends with the failed task.
        assertEquals<Event>(stored, response.await())
    }

    /**
     * A running agent whose cleanup after its cancellation waits for [cleanupDone].
     */
    private class SlowCleanupTask {
        val started = CompletableDeferred<Unit>()
        val cleanupDone = CompletableDeferred<Unit>()

        val script = AgentScript { _, processor ->
            processor.sendTaskEvent(task(TaskState.TASK_STATE_WORKING))
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { cleanupDone.await() }
            }
        }
    }

    /**
     * The outcome of [cancelFromCallerCancelledDuringAgentCleanup].
     */
    private class CallerCancelledOutcome(
        val working: Task,
        val stored: Task,
        val response: Event,
        val events: List<Event>,
        val subscriberClosed: Boolean,
    )

    /**
     * Cancels a running task with [cancelHandler] and cancels the CancelTask caller (e.g. a client timeout) while the
     * cancelled agent is still cleaning up, i.e. before the final state is published.
     */
    private suspend fun TestScope.cancelFromCallerCancelledDuringAgentCleanup(cancelHandler: CancelHandler): CallerCancelledOutcome {
        val running = SlowCleanupTask()
        val server = createServer(mapOf("run" to running.script), cancelHandler)
        val response = async { server.onSendMessage(request("run"), ctx) }
        running.started.await()
        val working = assertNotNull(taskStorage.read(TASK_ID))
        val subscription = subscribe(server).also { it.firstEvent.await() }

        val cancelRequest = launch { server.onCancelTask(CancelTaskRequest(TASK_ID), ctx) }
        advanceUntilIdle()
        cancelRequest.cancel()
        advanceUntilIdle()
        running.cleanupDone.complete(Unit)
        cancelRequest.join()
        // The turn has ended once the agent has stopped.
        val responded = response.await()
        advanceUntilIdle()

        val subscriberClosed = subscription.job.isCompleted
        subscription.job.cancel()
        return CallerCancelledOutcome(working, assertNotNull(taskStorage.read(TASK_ID)), responded, subscription.events, subscriberClosed)
    }

    @Test
    fun testExecutorCancelWhoseCallerIsCancelledAfterAgentJobStillEndsTaskCanceled() = runTest(timeout = TEST_TIMEOUT) {
        // The caller is cancelled during the executor's join, before it sends CANCELED.
        val outcome = cancelFromCallerCancelledDuringAgentCleanup(cancelingExecutor)

        val forced = forcedCancellation(outcome.events.last())
        assertEquals(outcome.working.copy(status = forced.status), outcome.stored)
        assertEquals(listOf<Event>(outcome.working, forced), outcome.events)
        assertTrue(outcome.subscriberClosed)
        assertEquals<Event>(outcome.stored, outcome.response)
    }

    @Test
    fun testForcedCancelWhoseCallerIsCancelledDuringAgentJoinStillEndsTaskCanceled() = runTest(timeout = TEST_TIMEOUT) {
        // The caller is cancelled during the server's join of the agent it cancelled.
        val outcome = cancelFromCallerCancelledDuringAgentCleanup(doNothingOnCancel)

        val forced = forcedCancellation(outcome.events.last())
        assertEquals(outcome.working.copy(status = forced.status), outcome.stored)
        assertEquals(listOf<Event>(outcome.working, forced), outcome.events)
        assertTrue(outcome.subscriberClosed)
        assertEquals<Event>(outcome.stored, outcome.response)
    }

    @Test
    fun testExecutorCancelThatStopsAgentAndThrowsWhoseCallerIsCancelledStillMarksTaskFailed() = runTest(timeout = TEST_TIMEOUT) {
        // The caller is cancelled during the server's join of the agent before it marks the task failed.
        val outcome = cancelFromCallerCancelledDuringAgentCleanup(
            CancelHandler { _, agentJob ->
                assertNotNull(agentJob).cancel()
                throw IllegalStateException("cleanup failed")
            }
        )

        // The timestamp is taken by the server's clock.
        val failedStatus = TaskStatus(
            state = TaskState.TASK_STATE_FAILED,
            message = FixedIdGenerator(messageId = "generated-message-id").genericFailureMessage(TASK_ID, CONTEXT_ID),
            timestamp = assertNotNull(outcome.stored.status.timestamp),
        )
        assertEquals(outcome.working.copy(status = failedStatus), outcome.stored)
        assertEquals(TaskState.TASK_STATE_FAILED, assertIs<TaskStatusUpdateEvent>(outcome.events.last()).status.state)
        assertTrue(outcome.subscriberClosed)
        assertEquals<Event>(outcome.stored, outcome.response)
    }

    /**
     * Suspends the [stalledRead]th task read of a CancelTask call (a [CANCEL_CALL] coroutine) until [release].
     */
    private class StallingCancelReadStorage(private val delegate: TaskStorage, private val stalledRead: Int) :
        TaskStorage by delegate {
        val stalled = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        private var reads = 0

        override suspend fun get(request: GetTaskRequest, callContext: ServerCallContext): Task? {
            if (currentCoroutineContext()[CoroutineName] == CANCEL_CALL && ++reads == stalledRead) {
                stalled.complete(Unit)
                release.await()
            }
            return delegate.get(request, callContext)
        }
    }

    @Test
    fun testExecutorCancelThatOnlyCancelsAgentJobWhoseCallerIsCancelledStillEndsTaskCanceled() = runTest(timeout = TEST_TIMEOUT) {
        val running = RunningTask()
        // The second read is the one after the executor has returned.
        val storage = StallingCancelReadStorage(cancelReads, stalledRead = 2)
        val cancelOnly = CancelHandler { _, agentJob -> assertNotNull(agentJob).cancel() }
        val server = newServer(mapOf("run" to running.script), cancelOnly, backgroundScope, storage)
        val response = async { server.onSendMessage(request("run"), ctx) }
        running.started.await()
        val working = assertNotNull(taskStorage.read(TASK_ID))

        val cancelRequest = launch { withContext(CANCEL_CALL) { server.onCancelTask(CancelTaskRequest(TASK_ID), ctx) } }
        storage.stalled.await()
        cancelRequest.cancel()
        storage.release.complete(Unit)
        cancelRequest.join()

        val stored = assertNotNull(taskStorage.read(TASK_ID))
        // The timestamp is taken by the server's clock.
        val canceledStatus = TaskStatus(state = TaskState.TASK_STATE_CANCELED, timestamp = assertNotNull(stored.status.timestamp))
        assertEquals(working.copy(status = canceledStatus), stored)
        assertEquals<Event>(stored, response.await())
    }

    @Test
    fun testUnsupportedExecutorCancelLeavesAgentRunning() = runTest(timeout = TEST_TIMEOUT) {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        val completed = statusUpdate(TaskState.TASK_STATE_COMPLETED, text = null)
        val script = AgentScript { _, processor ->
            processor.sendTaskEvent(task(TaskState.TASK_STATE_WORKING))
            started.complete(Unit)
            finish.await()
            processor.sendTaskEvent(completed)
        }
        // The default AgentExecutor.cancel, which doesn't support cancellation.
        val server = createServer(mapOf("run" to script), cancelHandler = null)
        val response = async { server.onSendMessage(request("run"), ctx) }
        started.await()
        val working = assertNotNull(taskStorage.read(TASK_ID))

        assertFailsWith<A2ATaskNotCancelableException> { server.onCancelTask(CancelTaskRequest(TASK_ID), ctx) }
        assertEquals(working, taskStorage.read(TASK_ID))
        finish.complete(Unit)

        val stored = working.copy(status = completed.status)
        assertEquals<Event>(stored, response.await())
        assertEquals(stored, taskStorage.read(TASK_ID))
    }

    @Test
    fun testCancelTerminalOrUnknownTaskFails() = runTest(timeout = TEST_TIMEOUT) {
        val server = createServer(emptyMap(), cancelingExecutor)
        val completed = task(TaskState.TASK_STATE_COMPLETED)
        taskStorage.update(completed, ctx)

        assertFailsWith<A2ATaskNotCancelableException> { server.onCancelTask(CancelTaskRequest(TASK_ID), ctx) }
        assertFailsWith<A2ATaskNotFoundException> { server.onCancelTask(CancelTaskRequest("unknown"), ctx) }
        assertEquals(completed, taskStorage.read(TASK_ID))
    }

    @Test
    fun testFollowUpStartedDuringIdleCancelIsRejectedAndNeverRuns() = runTest(timeout = TEST_TIMEOUT) {
        val cancelEntered = CompletableDeferred<Unit>()
        val releaseCancel = CompletableDeferred<Unit>()
        val gatedCancel = CancelHandler { _, _ ->
            cancelEntered.complete(Unit)
            releaseCancel.await()
        }
        var followUpRan = false
        val server = createServer(mapOf("finish" to AgentScript { _, _ -> followUpRan = true }), gatedCancel)
        // An idle task: no turn is running.
        taskStorage.update(task(TaskState.TASK_STATE_INPUT_REQUIRED), ctx)

        /*
         * The cancellation of the idle task is in progress when the follow-up arrives: it waits for the cancellation
         * to finish to validate the task and start its turn.
         */
        val cancel = async { server.onCancelTask(CancelTaskRequest(TASK_ID), ctx) }
        cancelEntered.await()
        val followUpRequest = request("finish").let { it.copy(message = it.message.copy(taskId = TASK_ID)) }
        val followUp = async { runCatching { server.onSendMessage(followUpRequest, ctx) } }
        runCurrent()
        assertEquals(false, followUp.isCompleted)

        releaseCancel.complete(Unit)
        val canceled = cancel.await()

        assertIs<A2AUnsupportedOperationException>(followUp.await().exceptionOrNull())
        assertEquals(false, followUpRan)
        assertEquals(TaskState.TASK_STATE_CANCELED, canceled.status.state)
        assertEquals(canceled, taskStorage.get(GetTaskRequest(TASK_ID, historyLength = 0), ctx))
    }

    @Test
    fun testCancelOfRunningTurnRejectsFollowUpWaitingForIt() = runTest(timeout = TEST_TIMEOUT) {
        val running = RunningTask()
        var followUpRan = false
        val server = createServer(
            mapOf("run" to running.script, "finish" to AgentScript { _, _ -> followUpRan = true }),
            doNothingOnCancel,
        )
        val response = async { server.onSendMessage(request("run"), ctx) }
        running.started.await()

        // The follow-up waits for the running turn to end; the cancellation doesn't wait for the follow-up.
        val followUpRequest = request("finish").let {
            it.copy(
                message = it.message.copy(taskId = TASK_ID),
                configuration = SendMessageConfiguration(
                    taskPushNotificationConfig = TaskPushNotificationConfig(url = "https://example.com/hook"),
                ),
            )
        }
        val followUp = async { runCatching { server.onSendMessage(followUpRequest, ctx) } }
        runCurrent()
        assertEquals(false, followUp.isCompleted)

        val canceled = server.onCancelTask(CancelTaskRequest(TASK_ID), ctx)

        assertEquals(
            A2AUnsupportedOperationException::class to "Task '$TASK_ID' is in terminal state TASK_STATE_CANCELED and can't accept messages",
            followUp.await().exceptionOrNull()?.let { it::class to it.message }
        )
        // Neither the follow-up's agent ran, nor its user message or inline config were saved.
        val stored = canceled.copy(history = listOf(request("run").message.copy(taskId = TASK_ID)))
        assertEquals(stored, taskStorage.read(TASK_ID))
        assertEquals<Event?>(stored, response.await())
        assertEquals(false, followUpRan)
        assertEquals(emptyList(), pushConfigStorage.getAll(TASK_ID))
    }

    @Test
    fun testProcessorLeakedByFailedIdleCancelRejectsEventsAfterCancelReturns() = runTest(timeout = TEST_TIMEOUT) {
        var leaked: TurnEventProcessor? = null
        val leakingCancel = CancelHandler { processor, agentJob ->
            assertEquals(null, agentJob)
            leaked = processor
            // Fails before anything ends the task, so nothing closes the processor on a terminal state.
            throw IllegalStateException("cancel failed")
        }
        val server = createServer(emptyMap(), leakingCancel)
        // An idle task: the executor gets a standalone processor.
        val idle = task(TaskState.TASK_STATE_INPUT_REQUIRED)
        taskStorage.update(idle, ctx)

        assertFailsWith<IllegalStateException> {
            server.onCancelTask(CancelTaskRequest(TASK_ID), ctx)
        }

        val processor = assertNotNull(leaked)
        assertFailsWith<TurnNotActiveException> {
            processor.sendTaskEvent(statusUpdate(TaskState.TASK_STATE_WORKING, text = null))
        }
        assertEquals(idle, taskStorage.read(TASK_ID))
    }

    /**
     * An executor that keeps the processor of its `start` turn ([idleScript]) and cancels by sending CANCELED through
     * it, after the turn has closed it.
     */
    private inner class StaleProcessorExecutor {
        var kept: TurnEventProcessor? = null

        val startScript = AgentScript { context, processor ->
            kept = processor
            idleScript.run(context, processor)
        }

        val cancel = CancelHandler { processor, _ ->
            val stale = assertNotNull(kept)
            assertNotSame(stale, processor)
            stale.sendTaskEvent(canceledByExecutor)
        }
    }

    @Test
    fun testCancelThroughStaleProcessorOfIdleTaskForcesCanceled() = runTest(timeout = TEST_TIMEOUT) {
        val executor = StaleProcessorExecutor()
        val server = createServer(mapOf("start" to executor.startScript), executor.cancel)
        val (stored, subscription) = idleTaskWithSubscriber(server)

        val canceled = server.onCancelTask(CancelTaskRequest(TASK_ID), ctx)
        subscription.job.join()

        val forced = forcedCancellation(subscription.events.last())
        assertEquals(listOf<Event>(stored, forced), subscription.events)
        assertEquals(stored.copy(status = forced.status, history = null), canceled)
        assertEquals(stored.copy(status = forced.status), taskStorage.read(TASK_ID))
    }

    @Test
    fun testCancelThroughStaleProcessorOfRunningFollowUpForcesCanceledAndInterruptsAgent() = runTest(timeout = TEST_TIMEOUT) {
        val executor = StaleProcessorExecutor()
        val followUp = RunningTask()
        val waitScript = AgentScript { _, _ ->
            followUp.started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                followUp.interrupted.complete(Unit)
            }
        }
        val server = createServer(mapOf("start" to executor.startScript, "wait" to waitScript), executor.cancel)
        server.onSendMessage(request("start"), ctx)
        val idle = assertNotNull(taskStorage.read(TASK_ID))
        val followUpRequest = request("wait").let { it.copy(message = it.message.copy(taskId = TASK_ID)) }
        val response = async { server.onSendMessage(followUpRequest, ctx) }
        followUp.started.await()

        val canceled = server.onCancelTask(CancelTaskRequest(TASK_ID), ctx)

        // Cancelled and joined by the server before the forced CANCELED.
        assertEquals(true, followUp.interrupted.isCompleted)
        // The forced CANCELED: no status message.
        assertEquals(TaskStatus(state = TaskState.TASK_STATE_CANCELED, timestamp = canceled.status.timestamp), canceled.status)
        assertEquals(idle.copy(status = canceled.status), taskStorage.read(TASK_ID))
        assertEquals(TaskState.TASK_STATE_CANCELED, assertIs<Task>(response.await()).status.state)
    }

    /**
     * Sends [event] through [leaked] right after the first read made once [agentJob] is cancelled, returning the task as
     * read: the server's forced CANCELED then comes after [event] has ended the task.
     */
    private class EndingTaskBeforeForcedCancelStorage(
        private val delegate: TaskStorage,
        private val event: TaskEvent,
    ) : TaskStorage by delegate {
        var agentJob: Deferred<Unit>? = null
        var leaked: TurnEventProcessor? = null

        override suspend fun get(request: GetTaskRequest, callContext: ServerCallContext): Task? {
            val task = delegate.get(request, callContext)
            if (agentJob?.isCancelled == true) {
                agentJob = null
                assertNotNull(leaked).sendTaskEvent(event)
            }
            return task
        }
    }

    /**
     * Cancels a running task whose agent leaked its processor, which ends the task with [event] right before the
     * server's forced CANCELED is published (see [EndingTaskBeforeForcedCancelStorage]).
     */
    private suspend fun TestScope.cancelWhileLeakedSendEndsTask(event: TaskEvent): Pair<Result<Task>, Event> {
        val storage = EndingTaskBeforeForcedCancelStorage(taskStorage, event)
        val running = RunningTask()
        val leakingScript = AgentScript { context, processor ->
            storage.leaked = processor
            running.script.run(context, processor)
        }
        val recordingCancel = CancelHandler { _, agentJob -> storage.agentJob = agentJob }
        val server = newServer(mapOf("run" to leakingScript), recordingCancel, backgroundScope, storage)
        val response = async { server.onSendMessage(request("run"), ctx) }
        running.started.await()

        val result = runCatching { server.onCancelTask(CancelTaskRequest(TASK_ID), ctx) }

        return result to response.await()
    }

    @Test
    fun testCompletedSentBeforeForcedCanceledFailsWithNotCancelable() = runTest(timeout = TEST_TIMEOUT) {
        val completed = statusUpdate(TaskState.TASK_STATE_COMPLETED, text = null)
        val (result, response) = cancelWhileLeakedSendEndsTask(completed)

        assertIs<A2ATaskNotCancelableException>(result.exceptionOrNull())
        val stored = assertNotNull(taskStorage.read(TASK_ID))
        assertEquals(completed.status, stored.status)
        assertEquals<Event>(stored, response)
    }

    @Test
    fun testCanceledSentBeforeForcedCanceledIsReturned() = runTest(timeout = TEST_TIMEOUT) {
        val (result, response) = cancelWhileLeakedSendEndsTask(canceledByExecutor)

        val stored = assertNotNull(taskStorage.read(TASK_ID))
        assertEquals(canceledByExecutor.status, stored.status)
        assertEquals(stored.copy(history = null), result.getOrThrow())
        assertEquals<Event>(stored, response)
    }

    /**
     * Hides every task once [isHidden] is set.
     */
    private class HidingStorage(private val delegate: TaskStorage) : TaskStorage by delegate {
        var isHidden = false

        override suspend fun get(request: GetTaskRequest, callContext: ServerCallContext): Task? =
            if (isHidden) null else delegate.get(request, callContext)
    }

    @Test
    fun testCancelThroughStaleProcessorOfVanishedTaskFailsWithNotFound() = runTest(timeout = TEST_TIMEOUT) {
        val storage = HidingStorage(taskStorage)
        val executor = StaleProcessorExecutor()
        val hidingCancel = CancelHandler { processor, agentJob ->
            assertEquals(null, agentJob)
            storage.isHidden = true
            executor.cancel.cancel(processor, agentJob)
        }
        val server = newServer(mapOf("start" to executor.startScript), hidingCancel, backgroundScope, storage)
        server.onSendMessage(request("start"), ctx)
        // Lets the start turn end, closing its processor.
        runCurrent()

        assertFailsWith<A2ATaskNotFoundException> { server.onCancelTask(CancelTaskRequest(TASK_ID), ctx) }
    }

    @Test
    fun testStandaloneCancelProcessorRejectsMessage() = runTest(timeout = TEST_TIMEOUT) {
        var messageFailure: Throwable? = null
        val messagingCancel = CancelHandler { processor, _ ->
            val reply = agentMessage("bye", taskId = null, messageId = "agent-reply")
            messageFailure = runCatching { processor.sendMessage(reply) }.exceptionOrNull()
        }
        val server = createServer(emptyMap(), messagingCancel)
        // An idle task: the executor gets a standalone processor.
        taskStorage.update(task(TaskState.TASK_STATE_INPUT_REQUIRED), ctx)

        val canceled = server.onCancelTask(CancelTaskRequest(TASK_ID), ctx)

        // The task exists, so a Message is invalid; the server still forces the cancellation.
        assertIs<InvalidEventException>(messageFailure)
        assertEquals(TaskState.TASK_STATE_CANCELED, canceled.status.state)
    }

    @Test
    fun testCancelRacingWithFollowUpTurnEndsInOneConsistentTerminalState() = runTest(timeout = TEST_TIMEOUT) {
        // Real concurrency: the cancellation and the follow-up turn run on different threads.
        withContext(Dispatchers.Default) {
            repeat(50) { attempt ->
                val storage = InMemoryTaskStorage()
                val finishScript = AgentScript { _, processor ->
                    processor.sendTaskEvent(statusUpdate(TaskState.TASK_STATE_WORKING, text = null))
                    processor.sendTaskEvent(statusUpdate(TaskState.TASK_STATE_COMPLETED, text = null))
                }
                val server = newServer(
                    mapOf("start" to idleScript, "finish" to finishScript),
                    doNothingOnCancel,
                    CoroutineScope(SupervisorJob() + Dispatchers.Default),
                    storage,
                )
                server.onSendMessage(request("start"), ctx)
                val followUp = request("finish").let { it.copy(message = it.message.copy(taskId = TASK_ID, messageId = "finish-")) }

                val results = listOf(
                    async { runCatching { server.onSendMessage(followUp, ctx) } },
                    async { runCatching { server.onCancelTask(CancelTaskRequest(TASK_ID), ctx) } },
                ).map { it.await() }

                val finalState = assertNotNull(storage.read(TASK_ID)).status.state
                assertEquals(true, finalState.terminal, "attempt : ")
                // The cancellation succeeds only if the task ended up canceled.
                val cancelResult = results[1]
                assertEquals(finalState == TaskState.TASK_STATE_CANCELED, cancelResult.isSuccess, "attempt : ")
            }
        }
    }
}
