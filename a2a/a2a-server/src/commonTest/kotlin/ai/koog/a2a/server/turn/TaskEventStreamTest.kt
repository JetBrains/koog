package ai.koog.a2a.server.turn

import ai.koog.a2a.exceptions.A2AException
import ai.koog.a2a.exceptions.A2AInternalErrorException
import ai.koog.a2a.exceptions.ErrorData
import ai.koog.a2a.exceptions.ErrorInfo
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskEvent
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.server.CONTEXT_ID
import ai.koog.a2a.server.StreamDeliveryConfig
import ai.koog.a2a.server.TASK_ID
import ai.koog.a2a.server.TEST_TIMEOUT
import ai.koog.a2a.server.agentMessage
import ai.koog.a2a.server.ctx
import ai.koog.a2a.server.exceptions.TaskOperationException
import ai.koog.a2a.server.read
import ai.koog.a2a.server.statusUpdate
import ai.koog.a2a.server.task
import ai.koog.a2a.server.tasks.InMemoryTaskStorage
import ai.koog.a2a.server.tasks.TaskStorage
import ai.koog.a2a.server.tasks.isTerminal
import ai.koog.a2a.server.userMessage
import ai.koog.a2a.transport.ServerCallContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class TaskEventStreamTest {
    private val taskId = TASK_ID
    private val contextId = CONTEXT_ID

    private lateinit var taskStorage: InMemoryTaskStorage

    @BeforeTest
    fun setUp() {
        taskStorage = InMemoryTaskStorage()
    }

    private fun createStream() = TaskEventStream(taskId, taskStorage, FixedMessageIdGenerator)

    /**
     * Delivery is back-pressured by default, so a channel must be consumed while events are published.
     */
    private fun TestScope.collect(channel: ReceiveChannel<Event>): Deferred<List<Event>> = async { channel.toList() }

    private suspend fun TaskEventStream.subscribeToStored(
        delivery: StreamDeliveryConfig = StreamDeliveryConfig.Suspend(),
    ): Pair<Task, ReceiveChannel<Event>> =
        subscribe(delivery) { taskStorage.read(taskId) }.let { (task, subscriber) -> task to subscriber.events }

    @Test
    fun testFollowUpMessageAlreadyInHistoryIsNotDuplicated() = runTest(timeout = TEST_TIMEOUT) {
        val stream = createStream()
        val user = userMessage("user-1", taskId)
        val prompt = agentMessage("prompt")
        val stored = task(TaskState.TASK_STATE_INPUT_REQUIRED).copy(
            status = TaskStatus(state = TaskState.TASK_STATE_INPUT_REQUIRED, message = prompt),
            history = listOf(user),
        )
        taskStorage.update(stored, ctx)

        val working = statusUpdate(TaskState.TASK_STATE_WORKING)
        stream.publish(working, followUpMessage = user, callContext = ctx)

        assertEquals(
            stored.copy(status = working.status, history = listOf(user, prompt)),
            taskStorage.read(taskId),
        )
    }

    @Test
    fun testTurnViewOpensOnlyWhenNoOtherTurnViewIsOpen() = runTest(timeout = TEST_TIMEOUT) {
        val stream = createStream()

        val firstView = stream.openTurnViewChannel()
        assertFailsWith<IllegalStateException> { stream.openTurnViewChannel() }
        stream.endTurn(contextId, outcome = TurnOutcome.Completed(rejection = null), callContext = ctx)
        assertEquals(emptyList(), firstView.toList())

        // A view whose consumer has gone away, e.g. of a turn that didn't start, doesn't count.
        stream.openTurnViewChannel().cancel()

        val nextView = collect(stream.openTurnViewChannel())
        val message = agentMessage("reply")
        stream.publish(message, ctx)
        stream.endTurn(contextId, outcome = TurnOutcome.Completed(rejection = null), callContext = ctx)

        assertEquals(listOf<Event>(message), nextView.await())
    }

    @Test
    fun testEndTurnWithFailureKeepsTerminalTaskAndCancellationDoesNotMarkTaskFailed() = runTest(timeout = TEST_TIMEOUT) {
        listOf(
            task(TaskState.TASK_STATE_COMPLETED) to TurnOutcome.Failed(IllegalStateException("boom")),
            task(TaskState.TASK_STATE_WORKING) to TurnOutcome.of(CancellationException("canceled"), rejection = null, isEventPublished = false),
        ).forEach { (stored, outcome) ->
            taskStorage = InMemoryTaskStorage().also { it.update(stored, ctx) }
            val stream = createStream()
            val turnView = stream.openTurnViewChannel()

            stream.endTurn(contextId, outcome = outcome, callContext = ctx)

            assertEquals(stored, taskStorage.read(taskId), stored.status.state.name)
            assertEquals(emptyList(), turnView.toList(), stored.status.state.name)
        }
    }

    @Test
    fun testCancelledPublisherDeliversToEverySubscriberBeforeReleasingStreamLock() = runTest(timeout = TEST_TIMEOUT) {
        val stream = createStream()
        taskStorage.update(task(TaskState.TASK_STATE_WORKING), ctx)

        // The stalled subscriber is registered first, so the publisher waits for it before reaching the other one.
        val (_, stalled) = stream.subscribeToStored()
        val other = collect(stream.subscribeToStored().second)

        val working = statusUpdate(TaskState.TASK_STATE_WORKING)
        val publisher = launch { stream.publish(working, ctx) }
        advanceUntilIdle()
        publisher.cancel()
        advanceUntilIdle()

        // The event is stored, so the cancelled publisher still waits for the stalled reader, holding the stream lock.
        assertFalse(publisher.isCompleted)
        assertEquals(working, stalled.receive())
        publisher.join()

        val completed = statusUpdate(TaskState.TASK_STATE_COMPLETED)
        val stalledRest = collect(stalled)
        stream.publish(completed, ctx)

        assertEquals(listOf(working, completed), other.await())
        assertEquals(listOf(completed), stalledRest.await())
    }

    @Test
    fun testPublisherCancelledDuringTerminalFanOutStillDeliversItToEverySubscriber() = runTest(timeout = TEST_TIMEOUT) {
        val stream = createStream()
        taskStorage.update(task(TaskState.TASK_STATE_WORKING), ctx)

        // The stalled subscriber is registered first, so the publisher waits for it before reaching the other one.
        val (_, stalled) = stream.subscribeToStored()
        val other = collect(stream.subscribeToStored().second)

        val completed = statusUpdate(TaskState.TASK_STATE_COMPLETED)
        val publisher = launch { stream.publish(completed, ctx) }
        advanceUntilIdle()
        publisher.cancel()
        advanceUntilIdle()

        assertFalse(publisher.isCompleted)
        assertFalse(other.isCompleted)
        val stalledEvents = collect(stalled)
        publisher.join()

        assertEquals(completed.status, assertNotNull(taskStorage.read(taskId)).status)
        assertEquals(listOf(completed), other.await())
        assertEquals(listOf(completed), stalledEvents.await())
    }

    @Test
    fun testCommittedEventIsReportedEvenIfPublisherIsCancelledMeanwhile() = runTest(timeout = TEST_TIMEOUT) {
        taskStorage.update(task(TaskState.TASK_STATE_WORKING), ctx)
        lateinit var publisher: Job
        /*
         * Commits the event on another dispatcher while the publisher is cancelled: without protection, returning to
         * the cancelled publisher throws although the event is stored.
         */
        val storage = object : TaskStorage by taskStorage {
            override suspend fun update(event: TaskEvent, callContext: ServerCallContext) =
                withContext(StandardTestDispatcher(testScheduler)) {
                    taskStorage.update(event, callContext)
                    publisher.cancel()
                }
        }
        val persisted = mutableListOf<TaskEvent>()
        val stream = TaskEventStream(taskId, storage, FixedMessageIdGenerator) { event, _ -> persisted += event }
        val completed = statusUpdate(TaskState.TASK_STATE_COMPLETED)

        publisher = launch { stream.publish(completed, ctx) }
        publisher.join()

        assertEquals(task(TaskState.TASK_STATE_WORKING).copy(status = completed.status), taskStorage.read(taskId))
        assertEquals(listOf<TaskEvent>(completed), persisted)
    }

    private val evict = StreamDeliveryConfig.Evict(capacity = 2, timeout = 5.seconds)

    /**
     * What an evicted subscriber fails with, see [StreamDeliveryConfig.Evict].
     */
    private val evicted = Triple(
        A2AInternalErrorException::class,
        "Stream closed because the client is not reading events fast enough; resubscribe with SubscribeToTask or " +
            "call GetTask",
        listOf<ErrorData>(ErrorInfo(reason = "SLOW_CONSUMER", metadata = mapOf("taskId" to TASK_ID))),
    )

    private fun Throwable.described() = Triple(this::class, message, (this as? A2AException)?.details)

    /**
     * Receives everything [channel] still delivers: the events and, if it ends with one, the failure.
     */
    private suspend fun drainChannel(channel: ReceiveChannel<Event>): Pair<List<Event>, Throwable?> {
        val received = mutableListOf<Event>()
        val failure = runCatching { for (event in channel) received += event }.exceptionOrNull()
        return received to failure
    }

    @Test
    fun testEvictedSubscriberGetsQueuedEventsThenErrorWhileOthersGetEverything() = runTest(timeout = TEST_TIMEOUT) {
        val stream = createStream()
        taskStorage.update(task(TaskState.TASK_STATE_WORKING), ctx)
        val updates = List(3) { statusUpdate(TaskState.TASK_STATE_WORKING, "step-$it") }
        val completed = statusUpdate(TaskState.TASK_STATE_COMPLETED)

        val (_, stalled) = stream.subscribeToStored(evict)
        val active = collect(stream.subscribeToStored(evict).second)

        // Two updates fit into the stalled queue; the third waits for the whole timeout, then evicts it.
        val start = currentTime
        updates.forEach { stream.publish(it, ctx) }
        assertEquals(5.seconds.inWholeMilliseconds, currentTime - start)

        // The evicted subscriber no longer holds anybody up.
        stream.publish(completed, ctx)
        assertEquals(5.seconds.inWholeMilliseconds, currentTime - start)

        assertEquals(updates + completed, active.await())
        val (received, failure) = drainChannel(stalled)
        assertEquals(updates.take(2), received)
        assertEquals(evicted, assertNotNull(failure).described())
    }

    @Test
    fun testEvictionDeadlineIsSharedByAllStalledSubscribers() = runTest(timeout = TEST_TIMEOUT) {
        val stream = createStream()
        taskStorage.update(task(TaskState.TASK_STATE_WORKING), ctx)
        val updates = List(3) { statusUpdate(TaskState.TASK_STATE_WORKING, "step-$it") }
        val stalled = List(3) { stream.subscribeToStored(evict).second }

        val start = currentTime
        updates.forEach { stream.publish(it, ctx) }

        // One timeout for the event that found all three queues full, not one per subscriber.
        assertEquals(5.seconds.inWholeMilliseconds, currentTime - start)
        stalled.forEach { channel ->
            val (received, failure) = drainChannel(channel)
            assertEquals(updates.take(2), received)
            assertEquals(evicted, assertNotNull(failure).described())
        }
    }

    @Test
    fun testTerminalEventWaitsForFullQueueLikeAnyOtherAndThenEvicts() = runTest(timeout = TEST_TIMEOUT) {
        val stream = createStream()
        taskStorage.update(task(TaskState.TASK_STATE_WORKING), ctx)
        val updates = List(2) { statusUpdate(TaskState.TASK_STATE_WORKING, "step-$it") }
        val completed = statusUpdate(TaskState.TASK_STATE_COMPLETED)

        val (_, stalled) = stream.subscribeToStored(evict)
        val active = collect(stream.subscribeToStored(evict).second)

        val start = currentTime
        (updates + completed).forEach { stream.publish(it, ctx) }

        assertEquals(5.seconds.inWholeMilliseconds, currentTime - start)
        assertEquals(completed.status, assertNotNull(taskStorage.read(taskId)).status)
        assertEquals(updates + completed, active.await())
        val (received, failure) = drainChannel(stalled)
        assertEquals(updates, received)
        assertEquals(evicted, assertNotNull(failure).described())
    }

    @Test
    fun testCancelledPublisherWaitsForFullQueuesUpToTimeoutAndThenEvicts() = runTest(timeout = TEST_TIMEOUT) {
        val stream = createStream()
        taskStorage.update(task(TaskState.TASK_STATE_WORKING), ctx)
        val updates = List(3) { statusUpdate(TaskState.TASK_STATE_WORKING, "step-$it") }
        val completed = statusUpdate(TaskState.TASK_STATE_COMPLETED)
        val (_, stalled) = stream.subscribeToStored(evict)
        val (_, slow) = stream.subscribeToStored(evict)

        // Two updates fill both queues, so the third one waits for space.
        updates.take(2).forEach { stream.publish(it, ctx) }
        val start = currentTime
        val publisher = launch { stream.publish(updates[2], ctx) }
        runCurrent()
        publisher.cancel()

        // The slow reader catches up only after the cancellation; the stalled one never reads.
        val slowEvents = collect(slow)
        publisher.join()
        stream.publish(completed, ctx)

        assertEquals(5.seconds.inWholeMilliseconds, currentTime - start)
        assertEquals(updates + completed, slowEvents.await())
        val (received, failure) = drainChannel(stalled)
        assertEquals(updates.take(2), received)
        assertEquals(evicted, assertNotNull(failure).described())
    }

    @Test
    fun testEvictWithoutQueueWaitsForSlowReaderAndEvictsStalledOne() = runTest(timeout = TEST_TIMEOUT) {
        val stream = createStream()
        taskStorage.update(task(TaskState.TASK_STATE_WORKING), ctx)
        val updates = List(3) { statusUpdate(TaskState.TASK_STATE_WORKING, "step-$it") }
        val noQueue = StreamDeliveryConfig.Evict(capacity = 0, timeout = 5.seconds)

        // Slower than the publisher, but within the timeout.
        val (_, slowChannel) = stream.subscribeToStored(noQueue)
        val slow = async { slowChannel.consumeAsFlow().onEach { delay(1.seconds) }.toList() }
        // Takes the first event and then stops reading.
        val (_, stalled) = stream.subscribeToStored(noQueue)
        val stalledFirst = async { stalled.receive() }
        runCurrent()

        val start = currentTime
        updates.forEach { stream.publish(it, ctx) }
        stream.publish(statusUpdate(TaskState.TASK_STATE_COMPLETED), ctx)

        // The second update waits the whole timeout for the stalled reader; the slow one only delays the others.
        assertEquals(updates[0], stalledFirst.await())
        val (received, failure) = drainChannel(stalled)
        assertEquals(emptyList(), received)
        assertEquals(evicted, assertNotNull(failure).described())
        assertEquals(updates + statusUpdate(TaskState.TASK_STATE_COMPLETED), slow.await())
        assertEquals(7.seconds.inWholeMilliseconds, currentTime - start)
    }

    @Test
    fun testSuspendWithQueueBuffersAndThenWaitsWithoutDropping() = runTest(timeout = TEST_TIMEOUT) {
        val stream = createStream()
        taskStorage.update(task(TaskState.TASK_STATE_WORKING), ctx)
        val updates = List(3) { statusUpdate(TaskState.TASK_STATE_WORKING, "step-$it") }
        val completed = statusUpdate(TaskState.TASK_STATE_COMPLETED)
        val (_, channel) = stream.subscribeToStored(StreamDeliveryConfig.Suspend(capacity = 2))

        // Two updates fit into the queue; the third waits for the reader however long it takes.
        val publisher = launch { (updates + completed).forEach { stream.publish(it, ctx) } }
        advanceTimeBy(1.hours)
        runCurrent()
        assertTrue(publisher.isActive)
        assertEquals(updates[2].status, assertNotNull(taskStorage.read(taskId)).status)

        assertEquals(updates + completed, channel.toList())
        publisher.join()
    }

    /**
     * What every subscriber fails with after a write that may have been applied fails.
     */
    private val interrupted = Triple(
        A2AInternalErrorException::class,
        "Stream closed because an event of the task could not be stored reliably; resubscribe with SubscribeToTask " +
            "or call GetTask",
        listOf<ErrorData>(ErrorInfo(reason = "STREAM_INTERRUPTED", metadata = mapOf("taskId" to TASK_ID))),
    )

    /**
     * Fails every write of a terminal event with an [IllegalStateException], after applying it if [commits].
     */
    private inner class FailingTerminalWrites(private val commits: Boolean) : TaskStorage by taskStorage {
        override suspend fun update(event: TaskEvent, callContext: ServerCallContext) {
            if (event.isTerminal()) {
                if (commits) taskStorage.update(event, callContext)
                throw IllegalStateException("Connection reset")
            }
            taskStorage.update(event, callContext)
        }
    }

    private suspend fun ReceiveChannel<Event>.drainDescribed() = drainChannel(this).let { (events, failure) ->
        events to failure?.described()
    }

    @Test
    fun testTerminalEventNotStoredByFailingWriteEndsSubscribersButNotTask() = runTest(timeout = TEST_TIMEOUT) {
        taskStorage.update(task(TaskState.TASK_STATE_WORKING), ctx)
        val stream = TaskEventStream(taskId, FailingTerminalWrites(commits = false), FixedMessageIdGenerator)
        val (_, subscriber) = stream.subscribeToStored()
        val working = statusUpdate(TaskState.TASK_STATE_WORKING, "retry")

        assertFailsWith<IllegalStateException> { stream.publish(statusUpdate(TaskState.TASK_STATE_COMPLETED), ctx) }
        // The task isn't terminal, so the stream still accepts events.
        stream.publish(working, ctx)

        assertEquals(task(TaskState.TASK_STATE_WORKING).copy(status = working.status), taskStorage.read(taskId))
        assertEquals(emptyList<Event>() to interrupted, subscriber.drainDescribed())
    }

    @Test
    fun testEventRejectedByStorageKeepsSubscribers() = runTest(timeout = TEST_TIMEOUT) {
        taskStorage.update(task(TaskState.TASK_STATE_WORKING), ctx)
        val rejected = statusUpdate(TaskState.TASK_STATE_CANCELED)
        val storage = object : TaskStorage by taskStorage {
            override suspend fun update(event: TaskEvent, callContext: ServerCallContext) {
                if (event == rejected) throw TaskOperationException("Rejected")
                taskStorage.update(event, callContext)
            }
        }
        val stream = TaskEventStream(taskId, storage, FixedMessageIdGenerator)
        val events = collect(stream.subscribeToStored().second)
        val completed = statusUpdate(TaskState.TASK_STATE_COMPLETED)

        assertFailsWith<TaskOperationException> { stream.publish(rejected, ctx) }
        stream.publish(completed, ctx)

        assertEquals(listOf(completed), events.await())
    }
}
