package ai.koog.a2a.server.turn

import ai.koog.a2a.model.Event
import ai.koog.a2a.model.GetTaskRequest
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.server.CONTEXT_ID
import ai.koog.a2a.server.StreamDeliveryConfig
import ai.koog.a2a.server.TASK_ID
import ai.koog.a2a.server.TEST_TIMEOUT
import ai.koog.a2a.server.ctx
import ai.koog.a2a.server.exceptions.TurnNotActiveException
import ai.koog.a2a.server.read
import ai.koog.a2a.server.statusUpdate
import ai.koog.a2a.server.task
import ai.koog.a2a.server.tasks.InMemoryTaskStorage
import ai.koog.a2a.server.userMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The internal mechanisms of the turn layer: the turn slot, the turn gate, the teardown order, and the isolation of
 * tasks. What the server does with a turn is covered by the `A2AServer*Test` classes.
 */
class TurnManagerTest {
    private lateinit var taskStorage: InMemoryTaskStorage

    private val contextId = CONTEXT_ID
    private val taskId = TASK_ID

    @BeforeTest
    fun setUp() {
        taskStorage = InMemoryTaskStorage()
    }

    /**
     * The task as stored when the agent created it in a turn started with [start]: the server adds the user message
     * of the request to its history.
     */
    private fun Task.withUserMessage() =
        copy(history = listOf(userMessage("Hello", taskId = id, messageId = "user-msg")))

    /**
     * Starts a turn of [taskId] with a user message "Hello" in [contextId], as the server does: a turn continuing the
     * task if it is stored, otherwise a turn of a new task.
     */
    private suspend fun TurnManager.start(
        taskId: String,
        contextId: String,
        messageId: String = "user-msg",
        block: suspend (TurnEventProcessor) -> Unit,
    ): Turn {
        val isFollowUp = taskStorage.read(taskId) != null
        return startTurn(
            request = SendMessageRequest(userMessage("Hello", taskId.takeIf { isFollowUp }, contextId, messageId)),
            ctx = ctx,
            taskId = taskId,
        ) { _, _, processor -> block(processor) }
    }

    /**
     * Back-pressured delivery by default, so a stalled collector holds up its task.
     */
    private fun TestScope.createManager(
        streamDelivery: StreamDeliveryConfig = StreamDeliveryConfig.Suspend(),
    ) = TurnManager(
        coroutineScope = backgroundScope,
        taskStorage = taskStorage,
        idGenerator = FixedMessageIdGenerator,
        streamDelivery = streamDelivery,
    )

    /**
     * The events of a turn are delivered with back-pressure by default, so the requester's view must be consumed for
     * the agent to make progress.
     */
    private fun TestScope.drain(turn: Turn): Deferred<List<Event>> = async { turn.events.toList() }

    private suspend fun storeTask(
        taskId: String = this.taskId,
        contextId: String = this.contextId,
        state: TaskState = TaskState.TASK_STATE_INPUT_REQUIRED,
    ): Task = task(state, taskId = taskId, contextId = contextId).also { taskStorage.update(it, ctx) }

    @Test
    fun testFollowUpsWaitForRunningTurnAndStartOneAfterAnotherInArrivalOrder() = runTest(timeout = TEST_TIMEOUT) {
        val turnManager = createManager()
        storeTask()
        val release = CompletableDeferred<Unit>()
        val log = mutableListOf<String>()

        val running = turnManager.start(taskId, contextId) { release.await() }
        drain(running)
        val followUps = (1..3).map { i ->
            async {
                turnManager.start(taskId, contextId, messageId = "user-$i") {
                    log += "start $i"
                    delay(100) // a turn running concurrently would interleave here
                    log += "end $i"
                }.also { it.events.toList() }
            }.also { runCurrent() }
        }

        // None of them starts while the turn runs.
        assertEquals(emptyList(), log)
        assertEquals(listOf(false, false, false), followUps.map { it.isCompleted })
        assertSame(running, turnManager.getTurn(taskId))

        release.complete(Unit)
        followUps.awaitAll().forEach { it.join() }

        assertEquals(listOf("start 1", "end 1", "start 2", "end 2", "start 3", "end 3"), log)
    }

    @Test
    fun testFollowUpCancelledWhileWaitingNeverStartsAndDoesNotBlockNextOne() = runTest(timeout = TEST_TIMEOUT) {
        val turnManager = createManager()
        storeTask()
        val release = CompletableDeferred<Unit>()
        val started = mutableListOf<String>()

        val running = turnManager.start(taskId, contextId) { release.await() }
        drain(running)
        val cancelled = async {
            turnManager.start(taskId, contextId, messageId = "user-1") { started += "follow-up 1" }
        }
        runCurrent()
        val next = async {
            turnManager.start(taskId, contextId, messageId = "user-2") { started += "follow-up 2" }
                .also { it.events.toList() }
        }
        runCurrent()

        // The client of the first follow-up goes away while it waits.
        cancelled.cancelAndJoin()
        // Waiting pins nothing: only the running turn holds the task stream.
        assertEquals(1, turnManager.activeStreams())

        release.complete(Unit)
        next.await().join()

        assertTrue(cancelled.isCancelled)
        assertEquals(listOf("follow-up 2"), started)
    }

    @Test
    fun testTurnOfOtherTaskDoesNotWaitForBusyTask() = runTest(timeout = TEST_TIMEOUT) {
        val turnManager = createManager()
        storeTask("task-a", "context-a")

        // Task A has a turn that never ends on its own, and a follow-up waiting for it.
        val running = turnManager.start("task-a", "context-a") { awaitCancellation() }
        drain(running)
        val waiting = async { turnManager.start("task-a", "context-a") {}.also { drain(it) } }
        runCurrent()

        val reply = userMessage("Hello B", contextId = "context-b", messageId = "msg-b")
        val otherTask = async {
            turnManager.start("task-b", "context-b") { it.sendMessage(reply) }.events.toList()
        }
        runCurrent()

        assertEquals(true, otherTask.isCompleted)
        assertEquals(listOf<Event>(reply), otherTask.await())
        assertEquals(false, waiting.isCompleted)

        running.agentJob.cancelAndJoin()
        waiting.await().join()
    }

    /**
     * A scope with a plain, non-supervisor job, like `CoroutineScope(Dispatchers.IO)`.
     */
    private fun TestScope.nonSupervisorScope(): CoroutineScope =
        CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))

    @Test
    fun testCancellingNonSupervisorScopeCancelsRunningAgent() = runTest(timeout = TEST_TIMEOUT) {
        val scope = nonSupervisorScope()
        val turnManager = TurnManager(coroutineScope = scope, taskStorage = taskStorage)
        val agentStarted = CompletableDeferred<Unit>()

        val turn = turnManager.start(taskId, contextId) {
            agentStarted.complete(Unit)
            awaitCancellation()
        }
        drain(turn)
        agentStarted.await()

        scope.cancel()
        turn.join()

        assertFailsWith<CancellationException> { turn.agentJob.await() }
        assertNull(turnManager.getTurn(taskId))
    }

    @Test
    fun testWithTaskProcessorReadsTaskUnderGate() = runTest(timeout = TEST_TIMEOUT) {
        val turnManager = createManager()
        storeTask()
        val working = task(TaskState.TASK_STATE_WORKING)
        val releaseFirst = CompletableDeferred<Unit>()

        val first = launch {
            turnManager.withTaskProcessor(GetTaskRequest(taskId), ctx) { _, _, _, _ ->
                releaseFirst.await()
                taskStorage.update(working, ctx)
            }
        }
        runCurrent()
        // Waits for the gate held by the first block, so it reads the task the first block left.
        val second = async {
            turnManager.withTaskProcessor(GetTaskRequest(taskId), ctx) { task, processor, _, _ ->
                task to processor.contextId
            }
        }
        runCurrent()

        releaseFirst.complete(Unit)
        first.join()

        assertEquals(working to contextId, second.await())
    }

    @Test
    fun testTurnProcessorIsClosedAfterTurnEnds() = runTest(timeout = TEST_TIMEOUT) {
        val turnManager = createManager()
        val task = task()
        var leaked: TurnEventProcessor? = null

        val turn = turnManager.start(taskId, contextId) { processor ->
            leaked = processor
            processor.sendTaskEvent(task)
        }
        val events = drain(turn)
        turn.join()

        assertFailsWith<TurnNotActiveException> {
            assertNotNull(leaked).sendTaskEvent(statusUpdate(TaskState.TASK_STATE_COMPLETED))
        }
        assertEquals(listOf<Event>(task.withUserMessage()), events.await())
        assertEquals(task.withUserMessage(), taskStorage.read(taskId))
    }

    @Test
    fun testJoinReturnsOnlyAfterTurnTeardown() = runTest(timeout = TEST_TIMEOUT) {
        val turnManager = createManager()
        storeTask()
        val blockEntered = CompletableDeferred<Unit>()
        val releaseBlock = CompletableDeferred<Unit>()

        // The agent completes only once the block below holds the turn gate.
        val turn = turnManager.start(taskId, contextId) { blockEntered.await() }
        val events = drain(turn)
        // Holds the turn gate, so the turn can't end after its agent job has completed.
        val block = launch {
            turnManager.withTaskProcessor(GetTaskRequest(taskId), ctx) { _, _, _, _ ->
                blockEntered.complete(Unit)
                releaseBlock.await()
            }
        }
        blockEntered.await()
        val join = launch { turn.join() }
        runCurrent()

        assertEquals(true, turn.agentJob.isCompleted)
        assertEquals(false, join.isCompleted)
        assertSame(turn, turnManager.getTurn(taskId))

        releaseBlock.complete(Unit)
        join.join()

        assertNull(turnManager.getTurn(taskId))
        assertEquals(emptyList(), events.await())
        block.join()
    }

    @Test
    fun testServerPublishAfterWithTaskProcessorReturnsFails() = runTest(timeout = TEST_TIMEOUT) {
        val turnManager = createManager()
        val inputRequired = storeTask()

        val leaked = turnManager.withTaskProcessor(GetTaskRequest(taskId), ctx) { _, _, _, publish -> publish }

        assertFailsWith<IllegalStateException> {
            leaked(statusUpdate(TaskState.TASK_STATE_CANCELED))
        }
        assertEquals(inputRequired, taskStorage.read(taskId))
    }

    /**
     * Makes the stream of [taskId] stuck: the stream lock is held by a fan-out waiting for a subscriber that doesn't
     * consume. Returns the job of the stuck subscriber; cancelling it unblocks the fan-out.
     */
    private fun TestScope.stickStream(turnManager: TurnManager, taskId: String, contextId: String): Job {
        val stuck = launch {
            turnManager.subscribe(SubscribeToTaskRequest(taskId), ctx).collect {
                CompletableDeferred<Unit>().await() // never consumes anything more
            }
        }
        runCurrent()

        launch {
            turnManager.withTaskProcessor(GetTaskRequest(taskId), ctx) { _, processor, _, _ ->
                processor.sendTaskEvent(statusUpdate(TaskState.TASK_STATE_WORKING, taskId = taskId, contextId = contextId))
            }
        }
        runCurrent()

        return stuck
    }

    @Test
    fun testStuckFanOutOfOneTaskDoesNotBlockOtherTasks() = runTest(timeout = TEST_TIMEOUT) {
        val turnManager = createManager()
        val taskA = "task-a"
        val contextA = "context-a"
        val taskB = "task-b"
        val contextB = "context-b"
        storeTask(taskA, contextA)
        storeTask(taskB, contextB)

        val stuck = stickStream(turnManager, taskA, contextA)

        // A follow-up turn for A has to wait for A's stuck stream (whose publisher holds A's turn gate).
        val completedA = statusUpdate(TaskState.TASK_STATE_COMPLETED, taskId = taskA, contextId = contextA)
        val startA = async {
            turnManager.start(taskA, contextA) { processor ->
                processor.sendTaskEvent(completedA)
            }
        }
        runCurrent()
        assertEquals(false, startA.isCompleted)

        // The turn of A isn't visible until its view is registered.
        assertNull(turnManager.getTurn(taskA))

        // Everything for the other task, and the registry queries, go through while A is stuck.
        val completedB = statusUpdate(TaskState.TASK_STATE_COMPLETED, taskId = taskB, contextId = contextB)
        val operationsB = async {
            val subscriptionB = turnManager.subscribe(SubscribeToTaskRequest(taskB), ctx).first()
            val turnB = turnManager.start(taskB, contextB) { processor ->
                processor.sendTaskEvent(completedB)
            }
            val turnLookup = turnManager.getTurn(taskB)
            val eventsB = turnB.events.toList()
            turnB.join()

            listOf(subscriptionB, turnLookup === turnB, eventsB, turnManager.activeTurns())
        }
        runCurrent()

        assertEquals(true, operationsB.isCompleted)
        assertEquals(
            listOf(
                task(TaskState.TASK_STATE_INPUT_REQUIRED, taskId = taskB, contextId = contextB),
                true,
                listOf<Event>(completedB),
                0, // B has ended, and A is still starting
            ),
            operationsB.await()
        )
        assertEquals(false, startA.isCompleted)

        // Unblocking A lets everything finish.
        stuck.cancelAndJoin()
        val turnA = startA.await()
        assertSame(turnA, turnManager.getTurn(taskA))
        val eventsA = drain(turnA)
        turnA.join()

        assertEquals(listOf<Event>(completedA), eventsA.await())
        assertEquals(TaskState.TASK_STATE_COMPLETED, taskStorage.read(taskA)?.status?.state)
    }

    @Test
    fun testCancelledStartTurnReleasesReservation() = runTest(timeout = TEST_TIMEOUT) {
        val turnManager = createManager()
        storeTask()
        val stuck = stickStream(turnManager, taskId, contextId)

        var agentStarted = false
        val start = async {
            turnManager.start(taskId, contextId) { agentStarted = true }
        }
        runCurrent()
        assertEquals(false, start.isCompleted)
        assertNull(turnManager.getTurn(taskId))

        // The caller goes away while the turn is waiting to register its view.
        start.cancelAndJoin()

        assertNull(turnManager.getTurn(taskId))

        // The task can start a new turn, and the cancelled one never ran.
        stuck.cancelAndJoin()
        val turn = turnManager.start(taskId, contextId) { processor ->
            processor.sendTaskEvent(statusUpdate(TaskState.TASK_STATE_COMPLETED))
        }
        drain(turn)
        turn.join()

        assertEquals(false, agentStarted)
    }
}
