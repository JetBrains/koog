package ai.koog.a2a.server.turn

import ai.koog.a2a.model.Artifact
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskArtifactUpdateEvent
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.model.TaskStatusUpdateEvent
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.CONTEXT_ID
import ai.koog.a2a.server.TASK_ID
import ai.koog.a2a.server.TEST_TIMEOUT
import ai.koog.a2a.server.ctx
import ai.koog.a2a.server.tasks.InMemoryTaskStorage
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class TurnEventsTest {
    private lateinit var stream: TaskEventStream
    private lateinit var processor: TurnEventProcessor

    private val parts = listOf(TextPart("Hello"))

    @BeforeTest
    fun setUp() {
        stream = TaskEventStream(TASK_ID, InMemoryTaskStorage(), UuidIdGenerator)
        processor = TurnEventProcessor(contextId = CONTEXT_ID, taskId = TASK_ID, stream = stream, callContext = ctx)
    }

    /**
     * Returns the events [block] sends, as the turn's requester receives them.
     */
    private suspend fun TestScope.eventsOf(block: suspend () -> Unit): List<Event> {
        val view = async { stream.openTurnViewChannel().toList() }
        testScheduler.runCurrent()
        block()
        stream.endTurn(CONTEXT_ID, outcome = TurnOutcome.Completed(rejection = null), callContext = ctx)
        return view.await()
    }

    @Test
    fun testSendTaskSendsTaskWithTurnIds() = runTest(timeout = TEST_TIMEOUT) {
        val sent = eventsOf { processor.sendTask() }.single() as Task

        val timestamp = assertNotNull(sent.status.timestamp)
        val expected = Task(
            id = TASK_ID,
            contextId = CONTEXT_ID,
            status = TaskStatus(TaskState.TASK_STATE_SUBMITTED, timestamp = timestamp),
        )
        assertEquals(expected, sent)
    }

    @Test
    fun testSendTaskWithStateAndMessage() = runTest(timeout = TEST_TIMEOUT) {
        val message = processor.agentMessage(parts)
        val sent = eventsOf {
            processor.sendTask(TaskState.TASK_STATE_WORKING, message)
        }.single() as Task

        val timestamp = assertNotNull(sent.status.timestamp)
        val expected = Task(
            id = TASK_ID,
            contextId = CONTEXT_ID,
            status = TaskStatus(TaskState.TASK_STATE_WORKING, message, timestamp),
        )
        assertEquals(expected, sent)
    }

    @Test
    fun testSendStatusUpdateSendsStampedStatusUpdate() = runTest(timeout = TEST_TIMEOUT) {
        val message = processor.agentMessage(parts)
        val sent = eventsOf {
            processor.sendTask()
            processor.sendStatusUpdate(TaskState.TASK_STATE_COMPLETED, message)
        }.last() as TaskStatusUpdateEvent

        val timestamp = assertNotNull(sent.status.timestamp)
        val expected = TaskStatusUpdateEvent(
            taskId = TASK_ID,
            contextId = CONTEXT_ID,
            status = TaskStatus(TaskState.TASK_STATE_COMPLETED, message, timestamp),
        )
        assertEquals(expected, sent)
    }

    @Test
    fun testSendArtifactGeneratesIdAndFillsTurnIds() = runTest(timeout = TEST_TIMEOUT) {
        val sent = eventsOf {
            processor.sendTask()
            processor.sendArtifact(parts, name = "result", lastChunk = true)
            processor.sendArtifact(parts)
        }.drop(1).map { it as TaskArtifactUpdateEvent }

        val (first, second) = sent
        val expected = TaskArtifactUpdateEvent(
            taskId = TASK_ID,
            contextId = CONTEXT_ID,
            artifact = Artifact(artifactId = first.artifact.artifactId, name = "result", parts = parts),
            lastChunk = true,
        )
        assertEquals(expected, first)
        assertNotEquals(first.artifact.artifactId, second.artifact.artifactId)
    }

    @Test
    fun testSendArtifactUsesOverriddenId() = runTest(timeout = TEST_TIMEOUT) {
        val sent = eventsOf {
            processor.sendTask()
            processor.sendArtifact(parts, artifactId = "my-artifact")
            processor.sendArtifact(parts, artifactId = "my-artifact", append = true)
        }.last()

        val expected = TaskArtifactUpdateEvent(
            taskId = TASK_ID,
            contextId = CONTEXT_ID,
            artifact = Artifact(artifactId = "my-artifact", parts = parts),
            append = true,
        )
        assertEquals(expected, sent)
    }

    @Test
    fun testAgentMessageIsStatusMessageOfTheTurnsTask() {
        val message = processor.agentMessage(parts)

        val expected = Message(
            messageId = message.messageId,
            role = Role.ROLE_AGENT,
            parts = parts,
            taskId = TASK_ID,
            contextId = CONTEXT_ID,
        )
        assertEquals(expected, message)
        assertNotEquals(message.messageId, processor.agentMessage(parts).messageId)
    }

    @Test
    fun testAgentMessageWithoutTaskIdIsDirectReply() = runTest(timeout = TEST_TIMEOUT) {
        val reply = processor.agentMessage(parts, messageId = "my-message", taskId = null)

        val sent = eventsOf { processor.sendMessage(reply) }.single()

        assertNull((sent as Message).taskId)
        assertEquals(Message("my-message", Role.ROLE_AGENT, parts, contextId = CONTEXT_ID), sent)
    }
}
