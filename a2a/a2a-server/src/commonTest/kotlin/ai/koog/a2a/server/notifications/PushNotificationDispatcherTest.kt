package ai.koog.a2a.server.notifications

import ai.koog.a2a.model.DeleteTaskPushNotificationConfigRequest
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.GetTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.model.TaskStatusUpdateEvent
import ai.koog.a2a.server.ctx
import ai.koog.a2a.server.task
import ai.koog.a2a.server.tasks.InMemoryTaskStorage
import ai.koog.a2a.server.tasks.TaskStorage
import ai.koog.a2a.transport.ServerCallContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class PushNotificationDispatcherTest {
    private lateinit var configStorage: InMemoryPushNotificationConfigStorage
    private lateinit var taskStorage: RecordingTaskStorage
    private lateinit var sender: GatedPushNotificationSender

    @BeforeTest
    fun setUp() {
        configStorage = InMemoryPushNotificationConfigStorage()
        taskStorage = RecordingTaskStorage()
        sender = GatedPushNotificationSender()
    }

    /**
     * Records the reads by request.
     */
    private class RecordingTaskStorage(
        private val delegate: TaskStorage = InMemoryTaskStorage(),
    ) : TaskStorage by delegate {
        val reads = mutableListOf<Pair<GetTaskRequest, ServerCallContext>>()

        override suspend fun get(request: GetTaskRequest, callContext: ServerCallContext): Task? {
            reads += request to callContext
            return delegate.get(request, callContext)
        }
    }

    /**
     * Counts the reads of [getAll], which wait for [gate] while it is set.
     */
    private class StallingConfigStorage(
        private val delegate: PushNotificationConfigStorage,
    ) : PushNotificationConfigStorage by delegate {
        var gate: CompletableDeferred<Unit>? = null
        var getAllCalls = 0

        override suspend fun getAll(taskId: String): List<TaskPushNotificationConfig> {
            getAllCalls += 1
            gate?.await()
            return delegate.getAll(taskId)
        }
    }

    /**
     * Whether no router or worker runs: [PushNotificationDispatcher.awaitIdle] returns, in virtual time, before a timeout.
     */
    private suspend fun PushNotificationDispatcher.isIdle(): Boolean =
        withTimeoutOrNull(1.seconds) { awaitIdle() } != null

    private fun event(taskId: String, n: Int) = TaskStatusUpdateEvent(
        taskId = taskId,
        contextId = "context-1",
        status = TaskStatus(state = TaskState.TASK_STATE_WORKING, timestamp = Instant.fromEpochSeconds(n.toLong())),
    )

    private fun TestScope.createDispatcher(
        scope: CoroutineScope = backgroundScope,
        delivery: PushDeliveryConfig = PushDeliveryConfig.Resync(),
        configs: PushNotificationConfigStorage = configStorage,
    ) = PushNotificationDispatcher(scope, configs, taskStorage, sender, delivery)

    private suspend fun saveConfigs(taskId: String, vararg ids: String) {
        ids.forEach { configStorage.save(pushConfig(taskId, it), ctx) }
    }

    private suspend fun PushNotificationDispatcher.enqueue(event: TaskStatusUpdateEvent) =
        enqueue(event.taskId, event, ctx)

    /**
     * The notifications sent to the config [configId], in order.
     */
    private fun sentTo(configId: String) = sender.sent.filter { it.first == configId }

    @Test
    fun testEventsOfTaskAreSentInOrder() = runTest {
        val dispatcher = createDispatcher()
        saveConfigs("task-1", "c1")
        sender.block("c1")
        val events = (1..3).map { event("task-1", it) }

        events.forEach { dispatcher.enqueue(it) }
        runCurrent()

        assertEquals(listOf<Pair<String, Event>>("c1" to events[0]), sender.started)

        sender.release("c1")
        runCurrent()

        assertEquals(listOf<Pair<String, Event>>("c1" to events[0]), sender.sent)
        assertEquals(listOf<Pair<String, Event>>("c1" to events[0], "c1" to events[1]), sender.started)

        sender.unblock("c1")
        runCurrent()

        assertEquals(pushes("c1", events), sender.sent)

        // A drained task gets a new worker for its next event.
        val next = event("task-1", 4)
        dispatcher.enqueue(next)
        runCurrent()

        assertEquals(pushes("c1", events + next), sender.sent)
    }

    @Test
    fun testBlockedConfigDoesNotDelayOtherConfigsOfTask() = runTest {
        val dispatcher = createDispatcher()
        saveConfigs("task-1", "c1", "c2")
        sender.block("c1")
        val events = (1..3).map { event("task-1", it) }

        events.forEach { dispatcher.enqueue(it) }
        runCurrent()

        assertEquals(pushes("c2", events), sender.sent)

        sender.unblock("c1")
        runCurrent()

        assertEquals(pushes("c2", events) + pushes("c1", events), sender.sent)
    }

    @Test
    fun testStuckTaskDoesNotDelayOtherTasks() = runTest {
        val dispatcher = createDispatcher()
        saveConfigs("task-a", "a1")
        saveConfigs("task-b", "b1")
        sender.block("a1")
        val eventsA = (1..2).map { event("task-a", it) }
        val eventsB = (1..2).map { event("task-b", it) }

        eventsA.forEach { dispatcher.enqueue(it) }
        eventsB.forEach { dispatcher.enqueue(it) }
        runCurrent()

        assertEquals(pushes("b1", eventsB), sender.sent)

        sender.unblock("a1")
        runCurrent()

        assertEquals(pushes("b1", eventsB) + pushes("a1", eventsA), sender.sent)
    }

    @Test
    fun testFailingSendDoesNotStopLaterEventsOrOtherConfigs() = runTest {
        val dispatcher = createDispatcher()
        saveConfigs("task-1", "c1", "c2")
        val events = (1..3).map { event("task-1", it) }
        sender.failure = { configId, event ->
            when {
                configId == "c1" && event == events[0] -> IllegalStateException("webhook down")
                // Not a cancellation of the dispatcher: must be treated as a failed send.
                configId == "c2" && event == events[1] -> CancellationException("stray cancellation")
                else -> null
            }
        }

        events.forEach { dispatcher.enqueue(it) }
        runCurrent()

        assertEquals(pushes("c1", events.drop(1)), sentTo("c1"))
        assertEquals(pushes("c2", listOf(events[0], events[2])), sentTo("c2"))
    }

    @Test
    fun testErrorFromSenderIsNotSwallowed() = runTest {
        val uncaught = mutableListOf<Throwable>()
        val scope = CoroutineScope(
            SupervisorJob() + StandardTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, e -> uncaught += e }
        )
        val dispatcher = createDispatcher(scope)
        saveConfigs("task-1", "c1")
        val error = NotImplementedError("sender stub")
        sender.failure = { _, _ -> error }

        dispatcher.enqueue(event("task-1", 1))
        runCurrent()

        assertEquals(listOf<Throwable>(error), uncaught)
        scope.cancel()
    }

    @Test
    fun testDeletedConfigLosesPendingEventsAtNextEvent() = runTest {
        val dispatcher = createDispatcher()
        saveConfigs("task-1", "c1", "c2")
        sender.block("c1")
        sender.block("c2")
        val events = (1..3).map { event("task-1", it) }

        dispatcher.enqueue(events[0])
        dispatcher.enqueue(events[1])
        runCurrent()

        configStorage.delete(DeleteTaskPushNotificationConfigRequest(taskId = "task-1", id = "c2"), ctx)
        dispatcher.enqueue(events[2])
        runCurrent()

        sender.unblock("c1")
        sender.unblock("c2")
        runCurrent()

        // The send running at the delete finishes, but the event queued for c2 is dropped.
        assertEquals(pushes("c1", events), sentTo("c1"))
        assertEquals(pushes("c2", listOf(events[0])), sentTo("c2"))
    }

    @Test
    fun testResyncReplacesOverflowedQueueWithCurrentTask() = runTest {
        val dispatcher = createDispatcher(delivery = PushDeliveryConfig.Resync(capacity = 2))
        saveConfigs("task-1", "c1", "c2")
        val stored = task(TaskState.TASK_STATE_WORKING, taskId = "task-1")
        taskStorage.update(stored, ctx)
        sender.block("c1")
        val events = (1..5).map { event("task-1", it) }
        val contexts = events.indices.map { ServerCallContext(tenant = "tenant-$it") }

        /*
         * events[0] is being sent to c1, events[1..2] fill its queue, events[3] overflows it, and events[4] follows.
         * c2 takes each event before the next one comes.
         */
        events.indices.forEach {
            dispatcher.enqueue("task-1", events[it], contexts[it])
            runCurrent()
        }

        assertEquals(emptyList(), taskStorage.reads)

        sender.unblock("c1")
        runCurrent()

        assertEquals(pushes("c1", listOf(events[0], stored, events[4])), sentTo("c1"))
        assertEquals(pushes("c2", events), sentTo("c2"))
        assertEquals(listOf(GetTaskRequest(id = "task-1", tenant = "tenant-3") to contexts[3]), taskStorage.reads)
    }

    @Test
    fun testResyncBoundsTaskQueueWhileConfigStorageStalls() = runTest {
        val configs = StallingConfigStorage(configStorage)
        val dispatcher = createDispatcher(delivery = PushDeliveryConfig.Resync(capacity = 3), configs = configs)
        saveConfigs("task-1", "c1", "c2")
        val stored = task(TaskState.TASK_STATE_WORKING, taskId = "task-1")
        taskStorage.update(stored, ctx)
        sender.block("c1")
        sender.block("c2")
        val events = (0..11).map { event("task-1", it) }
        val contexts = events.indices.map { ServerCallContext(tenant = "tenant-$it") }

        dispatcher.enqueue("task-1", events[0], contexts[0])
        runCurrent()
        configs.gate = CompletableDeferred()

        /*
         * The router takes events[1] and stalls reading the configs. events[2..4] fill the task's queue, events[5]
         * overflows it, events[6..8] refill it after the resync marker, events[9] overflows it again, and
         * events[10..11] follow.
         */
        (1..11).forEach {
            dispatcher.enqueue("task-1", events[it], contexts[it])
            runCurrent()
        }

        configs.gate?.complete(Unit)
        runCurrent()
        sender.unblock("c1")
        sender.unblock("c2")
        runCurrent()

        // events[0] was being sent; the resync drops events[1], queued for the configs meanwhile.
        val expected = listOf(events[0], stored, events[10], events[11])
        assertEquals(pushes("c1", expected), sentTo("c1"))
        assertEquals(pushes("c2", expected), sentTo("c2"))
        assertEquals(List(2) { GetTaskRequest(id = "task-1", tenant = "tenant-9") to contexts[9] }, taskStorage.reads)
        // One read for events[0], one for events[1], one for the rest.
        assertEquals(3, configs.getAllCalls)
    }

    @Test
    fun testUnboundedBatchesEventsQueuedWhileConfigStorageStalls() = runTest {
        val configs = StallingConfigStorage(configStorage)
        val dispatcher = createDispatcher(delivery = PushDeliveryConfig.Unbounded, configs = configs)
        saveConfigs("task-1", "c1")
        configs.gate = CompletableDeferred()
        // More than the default capacity of Resync.
        val events = (1..100).map { event("task-1", it) }

        events.forEach {
            dispatcher.enqueue(it)
            runCurrent()
        }
        configs.gate?.complete(Unit)
        runCurrent()

        assertEquals(pushes("c1", events), sender.sent)
        // One read for the first event, one for the 99 queued while it stalled.
        assertEquals(2, configs.getAllCalls)
    }

    @Test
    fun testUnboundedKeepsEveryEventOfBlockedConfig() = runTest {
        val dispatcher = createDispatcher(delivery = PushDeliveryConfig.Unbounded)
        saveConfigs("task-1", "c1")
        sender.block("c1")
        // More than the default capacity of Resync.
        val events = (1..100).map { event("task-1", it) }

        events.forEach { dispatcher.enqueue(it) }
        runCurrent()
        sender.unblock("c1")
        runCurrent()

        assertEquals(pushes("c1", events), sender.sent)
    }

    @Test
    fun testResyncRejectsNonPositiveCapacity() {
        assertFailsWith<IllegalArgumentException> { PushDeliveryConfig.Resync(capacity = 0) }
    }

    @Test
    fun testAwaitIdleWaitsForDeliveryWorkers() = runTest {
        val dispatcher = createDispatcher()
        saveConfigs("task-1", "c1")
        sender.block("c1")

        dispatcher.enqueue(event("task-1", 1))
        val idle = launch { dispatcher.awaitIdle() }
        runCurrent()

        // The router is done, the send to c1 isn't.
        assertFalse(idle.isCompleted)

        sender.unblock("c1")
        runCurrent()

        assertTrue(idle.isCompleted)
    }

    @Test
    fun testNoWorkerIsLeftAfterQueuesAreDrained() = runTest {
        val dispatcher = createDispatcher()
        saveConfigs("task-a", "a1")
        saveConfigs("task-b", "b1")
        sender.block("a1")
        sender.failure = { configId, _ -> if (configId == "b1") IllegalStateException("webhook down") else null }

        dispatcher.enqueue(event("task-a", 1))
        dispatcher.enqueue(event("task-b", 1))
        runCurrent()

        // Only the stuck config still has a worker; the routers and the config whose send failed are done.
        assertFalse(dispatcher.isIdle())

        sender.unblock("a1")
        runCurrent()

        assertTrue(dispatcher.isIdle())
    }

    @Test
    fun testCancelledScopeDropsQueuedEventsAndLeavesNoWorker() = runTest {
        val scope = CoroutineScope(backgroundScope.coroutineContext + Job())
        val dispatcher = createDispatcher(scope)
        saveConfigs("task-1", "c1", "c2")
        sender.block("c1")
        sender.block("c2")
        val events = (1..3).map { event("task-1", it) }

        dispatcher.enqueue(events[0])
        dispatcher.enqueue(events[1])
        runCurrent()

        scope.cancel()
        runCurrent()

        assertTrue(dispatcher.isIdle())

        // An event queued after the shutdown doesn't leave a worker behind either.
        dispatcher.enqueue(events[2])
        runCurrent()

        assertEquals(listOf<Pair<String, Event>>("c1" to events[0], "c2" to events[0]), sender.started)
        assertEquals(emptyList(), sender.sent)
        assertTrue(dispatcher.isIdle())
    }
}
