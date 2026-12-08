package ai.koog.a2a.server.turn

import ai.koog.a2a.model.Artifact
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.TaskArtifactUpdateEvent
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.CONTEXT_ID
import ai.koog.a2a.server.StreamDeliveryConfig
import ai.koog.a2a.server.TASK_ID
import ai.koog.a2a.server.TEST_TIMEOUT
import ai.koog.a2a.server.ctx
import ai.koog.a2a.server.exceptions.InvalidEventException
import ai.koog.a2a.server.exceptions.TurnNotActiveException
import ai.koog.a2a.server.read
import ai.koog.a2a.server.statusUpdate
import ai.koog.a2a.server.task
import ai.koog.a2a.server.tasks.InMemoryTaskStorage
import ai.koog.a2a.server.userMessage
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class TurnEventProcessorTest {
    private lateinit var taskStorage: InMemoryTaskStorage
    private lateinit var stream: TaskEventStream
    private val contextId = CONTEXT_ID
    private val taskId = TASK_ID

    @BeforeTest
    fun setUp() {
        taskStorage = InMemoryTaskStorage()
        stream = TaskEventStream(taskId, taskStorage, UuidIdGenerator)
    }

    private fun createProcessor(
        contextId: String,
        taskId: String,
        taskExists: Boolean = false,
    ): TurnEventProcessor = TurnEventProcessor(
        contextId = contextId,
        taskId = taskId,
        stream = stream,
        taskExists = taskExists,
        callContext = ctx,
    )

    /**
     * Starts collecting all events of [channel]. Delivery is back-pressured, so every view must be consumed while
     * events are sent.
     */
    private fun TestScope.collect(channel: ReceiveChannel<Event>): Deferred<List<Event>> = async { channel.toList() }

    /**
     * Ends the turn and returns all events its view received.
     */
    private suspend fun Deferred<List<Event>>.endTurnAndCollect(): List<Event> {
        stream.endTurn(contextId, outcome = TurnOutcome.Completed(rejection = null), callContext = ctx)
        return await()
    }

    private fun Throwable.described() = this::class to message

    @Test
    fun testEventsWithInvalidContextIdAreRejected() = runTest(timeout = TEST_TIMEOUT) {
        val processor = createProcessor(contextId, taskId)

        assertFailsWith<InvalidEventException> {
            processor.sendMessage(userMessage("Hello", contextId = "different-context", messageId = "msg-1"))
        }
        assertFailsWith<InvalidEventException> {
            processor.sendTaskEvent(task(contextId = "different-context"))
        }

        processor.close()
    }

    @Test
    fun testEventsAfterMessageFail() = runTest(timeout = TEST_TIMEOUT) {
        val processor = createProcessor(contextId, taskId)

        processor.sendMessage(userMessage("Hello", messageId = "msg-1"))

        assertFailsWith<TurnNotActiveException> {
            processor.sendMessage(userMessage("World", messageId = "msg-2"))
        }
        assertFailsWith<TurnNotActiveException> {
            processor.sendTaskEvent(task())
        }
    }

    // Task turn tests

    @Test
    fun testSendTaskEventNewTask() = runTest(timeout = TEST_TIMEOUT) {
        val processor = createProcessor(contextId, taskId)
        val task = task()

        // Register the turn view before sending
        val turnView = collect(stream.openTurnViewChannel())

        processor.sendTaskEvent(task)

        assertEquals(task, taskStorage.read(taskId))
        assertEquals(listOf(task), turnView.endTurnAndCollect())
    }

    @Test
    fun testSendTaskEventWithExistingTask() = runTest(timeout = TEST_TIMEOUT) {
        val existingTask = task()
        taskStorage.update(existingTask, ctx)

        val processor = createProcessor(contextId, taskId)

        val statusUpdate = statusUpdate(TaskState.TASK_STATE_WORKING)

        processor.sendTaskEvent(statusUpdate)
        processor.close()

        assertEquals(existingTask.copy(status = statusUpdate.status), taskStorage.read(taskId))
    }

    @Test
    fun testMessageRejectedWhenTaskExists() = runTest(timeout = TEST_TIMEOUT) {
        val existingTask = task(TaskState.TASK_STATE_INPUT_REQUIRED)
        taskStorage.update(existingTask, ctx)

        val processor = createProcessor(contextId, taskId, taskExists = true)
        val turnView = collect(stream.openTurnViewChannel())

        assertFailsWith<InvalidEventException> {
            processor.sendMessage(userMessage("Hello", messageId = "msg-1"))
        }

        // The processor still accepts updates of the existing task without a Task first.
        val statusUpdate = statusUpdate(TaskState.TASK_STATE_WORKING)
        processor.sendTaskEvent(statusUpdate)

        assertEquals(listOf(statusUpdate), turnView.endTurnAndCollect())
        assertEquals(existingTask.copy(status = statusUpdate.status), taskStorage.read(taskId))
    }

    @Test
    fun testTaskEventForExistingTaskIsIgnored() = runTest(timeout = TEST_TIMEOUT) {
        val existingTask = task(TaskState.TASK_STATE_INPUT_REQUIRED)
        taskStorage.update(existingTask, ctx)

        val processor = createProcessor(contextId, taskId, taskExists = true)
        val turnView = collect(stream.openTurnViewChannel())

        // Even a terminal Task is not applied, and doesn't close the processor.
        processor.sendTaskEvent(task(TaskState.TASK_STATE_COMPLETED))

        assertEquals(existingTask, taskStorage.read(taskId))

        val statusUpdate = statusUpdate(TaskState.TASK_STATE_WORKING)
        processor.sendTaskEvent(statusUpdate)

        assertEquals(listOf(statusUpdate), turnView.endTurnAndCollect())
    }

    @Test
    fun testNewTaskGetsUserMessageInHistory() = runTest(timeout = TEST_TIMEOUT) {
        val userMessage = userMessage("Hello", taskId = taskId, messageId = "user-1")
        val processor = TurnEventProcessor(
            contextId = contextId,
            taskId = taskId,
            stream = stream,
            userMessage = userMessage,
            callContext = ctx,
        )
        val turnView = collect(stream.openTurnViewChannel())

        processor.sendTaskEvent(task())

        val expected = task().copy(history = listOf(userMessage))
        assertEquals(expected, taskStorage.read(taskId))
        assertEquals(listOf(expected), turnView.endTurnAndCollect())
    }

    @Test
    fun testSendEventAfterFinalEventFails() = runTest(timeout = TEST_TIMEOUT) {
        val processor = createProcessor(contextId, taskId)
        val task = task()
        val finalStatusUpdate = statusUpdate(TaskState.TASK_STATE_COMPLETED)
        val anotherEvent = TaskArtifactUpdateEvent(
            taskId = taskId,
            contextId = contextId,
            artifact = Artifact(
                artifactId = "artifact-1",
                parts = listOf(TextPart("content"))
            ),
            append = false
        )

        processor.sendTaskEvent(task)
        processor.sendTaskEvent(finalStatusUpdate)

        assertFailsWith<TurnNotActiveException> {
            processor.sendTaskEvent(anotherEvent)
        }
    }

    @Test
    fun testTerminalSendCancelledDuringDeliveryStillClosesProcessorAndKeepsTaskTerminal() = runTest(timeout = TEST_TIMEOUT) {
        taskStorage.update(task(TaskState.TASK_STATE_WORKING), ctx)
        val processor = createProcessor(contextId, taskId, taskExists = true)
        // Starts reading only after the sender has given up.
        val slow = stream.subscribe(StreamDeliveryConfig.Suspend()) { taskStorage.read(taskId) }.second.events
        val slowEvents = async {
            delay(10.seconds)
            slow.toList()
        }
        val completed = statusUpdate(TaskState.TASK_STATE_COMPLETED)

        assertNull(withTimeoutOrNull(5.seconds) { processor.sendTaskEvent(completed) })

        val closed = TurnNotActiveException::class to "Turn event processor is closed, can't send events"
        val resumed = statusUpdate(TaskState.TASK_STATE_WORKING, "resumed")
        assertEquals(closed, assertFailsWith<TurnNotActiveException> { processor.sendTaskEvent(resumed) }.described())
        // Publishing past the processor, as withTaskProcessor's publish does, is rejected by the stream itself.
        val terminal = TurnNotActiveException::class to "Task '$taskId' is in a terminal state, can't publish events"
        val canceled = statusUpdate(TaskState.TASK_STATE_CANCELED)
        assertEquals(terminal, assertFailsWith<TurnNotActiveException> { stream.publish(canceled, ctx) }.described())

        assertEquals(task(TaskState.TASK_STATE_WORKING).copy(status = completed.status), taskStorage.read(taskId))
        assertEquals(listOf<Event>(completed), slowEvents.await())
    }

    @Test
    fun testSendMessageAfterTaskEventFails() = runTest(timeout = TEST_TIMEOUT) {
        val processor = createProcessor(contextId, taskId)
        val task = task()
        val message = userMessage("Hello", messageId = "msg-1")

        processor.sendTaskEvent(task)

        assertFailsWith<InvalidEventException> {
            processor.sendMessage(message)
        }

        processor.close()
    }

    @Test
    fun testCompleteTaskLifecycle() = runTest(timeout = TEST_TIMEOUT) {
        val processor = createProcessor(contextId, taskId)

        val task = task()
        processor.sendTaskEvent(task)

        val workingUpdate = statusUpdate(TaskState.TASK_STATE_WORKING)
        processor.sendTaskEvent(workingUpdate)

        val artifact = Artifact(
            artifactId = "artifact-1",
            parts = listOf(TextPart("result"))
        )
        val artifactEvent = TaskArtifactUpdateEvent(
            taskId = taskId,
            contextId = contextId,
            artifact = artifact,
            append = false
        )
        processor.sendTaskEvent(artifactEvent)

        val completedUpdate = statusUpdate(TaskState.TASK_STATE_COMPLETED)
        processor.sendTaskEvent(completedUpdate)

        processor.close()

        val finalTask = taskStorage.read(taskId)
        assertEquals(TaskState.TASK_STATE_COMPLETED, finalTask?.status?.state)
        assertEquals(listOf(artifact), finalTask?.artifacts)
    }

    // Concurrent scenarios

    @Test
    fun testMessageIsDeliveredOnlyToTurnView() = runTest(timeout = TEST_TIMEOUT) {
        taskStorage.update(task(TaskState.TASK_STATE_INPUT_REQUIRED), ctx)
        val processor = createProcessor(contextId, taskId)
        val message = userMessage("Hello", messageId = "msg-1")

        val turnView = collect(stream.openTurnViewChannel())
        val taskSubscriber = stream.subscribe(StreamDeliveryConfig.Suspend()) { taskStorage.read(taskId) }.second.events

        processor.sendMessage(message)

        assertEquals(listOf(message), turnView.endTurnAndCollect(), "Turn view should receive the message")
        // Delivery would have suspended on the rendezvous channel, so there is nothing pending for the subscriber.
        assertTrue(taskSubscriber.tryReceive().isFailure, "Task subscriber should not receive the message")
    }

    @Test
    fun testClosedProcessorSendMessageFailsAndEventStreamIsEmpty() =
        runTest(timeout = TEST_TIMEOUT) {
            val processor = createProcessor(contextId, taskId)
            val message1 = userMessage("Hello", messageId = "msg-1")
            val message2 = userMessage("World", messageId = "msg-2")

            val turnView = collect(stream.openTurnViewChannel())

            processor.sendMessage(message1)

            processor.close()

            assertFailsWith<TurnNotActiveException>("Should not be possible to send events to closed turn") {
                processor.sendMessage(message2)
            }

            assertEquals(listOf(message1), turnView.endTurnAndCollect(), "Only the first message should be delivered")
        }

    @Test
    fun testClosedProcessorSendTaskEventFailsAndEventStreamIsEmpty() = runTest(timeout = TEST_TIMEOUT) {
        val processor = createProcessor(contextId, taskId)
        val task = task()
        val turnView = collect(stream.openTurnViewChannel())

        processor.sendTaskEvent(task)

        processor.close()

        val workingUpdate = statusUpdate(TaskState.TASK_STATE_WORKING)

        assertFailsWith<TurnNotActiveException>("Should not be possible to send events to closed turn") {
            processor.sendTaskEvent(workingUpdate)
        }

        assertEquals(listOf(task), turnView.endTurnAndCollect(), "Only the first event should be delivered")
        assertEquals(task, taskStorage.read(taskId))
    }
}
