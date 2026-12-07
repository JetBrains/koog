package ai.koog.a2a.server.tasks

import ai.koog.a2a.model.Artifact
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskArtifactUpdateEvent
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.model.TaskStatusUpdateEvent
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.ctx
import ai.koog.a2a.server.exceptions.TaskOperationException
import ai.koog.a2a.server.read
import ai.koog.a2a.transport.ServerCallContext
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Instant

class InMemoryTaskStorageTest {
    private lateinit var storage: InMemoryTaskStorage

    @BeforeTest
    fun setUp() {
        storage = InMemoryTaskStorage()
    }

    @Test
    fun testGetNonExistentTask() = runTest {
        val result = storage.read("non-existent-id")
        assertNull(result)
    }

    @Test
    fun testStoreAndRetrieveTask() = runTest {
        val task = createTask(id = "task-1", contextId = "context-1")

        storage.update(task, ctx)

        assertEquals(task, storage.read("task-1"))
    }

    @Test
    fun testGetWithProjectionTrimsTask() = runTest {
        val history = listOf(
            createUserMessage("user-1", "context-1", "Hello"),
            createUserMessage("user-2", "context-1", "Again"),
        )
        val task = createTask(
            id = "task-1",
            contextId = "context-1",
            history = history,
            artifacts = listOf(Artifact(artifactId = "artifact-1", parts = listOf(TextPart("content")))),
        )
        storage.update(task, ctx)

        assertEquals(
            listOf(task, task.copy(history = history.takeLast(1), artifacts = null), null),
            listOf(
                storage.get("task-1", TaskProjection(), ctx),
                storage.get("task-1", TaskProjection(historyLength = 1, includeArtifacts = false), ctx),
                storage.get("missing", TaskProjection(), ctx),
            ),
        )
    }

    @Test
    fun testGetAllReturnsFullTasksInOrderOfIdsSkippingMissingOnes() = runTest {
        val first = createTask(
            id = "task-1",
            contextId = "context-1",
            history = listOf(createUserMessage("user-1", "context-1", "Hello")),
            artifacts = listOf(Artifact(artifactId = "artifact-1", parts = listOf(TextPart("content")))),
        )
        val second = createTask(id = "task-2", contextId = "context-2")
        storage.update(first, ctx)
        storage.update(second, ctx)

        assertEquals(listOf(second, first), storage.getAll(listOf("task-2", "missing", "task-1")))
    }

    @Test
    fun testDeleteAllIsIdempotent() = runTest {
        val kept = createTask(id = "task-3", contextId = "context-1")
        storage.update(createTask(id = "task-1", contextId = "context-1"), ctx)
        storage.update(createTask(id = "task-2", contextId = "context-1"), ctx)
        storage.update(kept, ctx)

        storage.deleteAll(listOf("task-1", "task-2", "missing"))
        storage.deleteAll(listOf("task-1"))

        assertEquals(listOf(kept), storage.getAll(listOf("task-1", "task-2", "task-3")))
    }

    @Test
    fun testTaskStatusUpdateEvent() = runTest {
        // Create and store initial task with metadata
        val initialMetadata = buildJsonObject {
            put("initialKey", JsonPrimitive("initialValue"))
            put("sharedKey", JsonPrimitive("originalValue"))
        }
        val task = createTask(id = "task-1", contextId = "context-1", metadata = initialMetadata)
        storage.update(task, ctx)

        // Create a status update event with additional metadata
        val updateMetadata = buildJsonObject {
            put("newKey", JsonPrimitive("newValue"))
            put("sharedKey", JsonPrimitive("updatedValue"))
        }
        val newMessage = createUserMessage("status-msg", "context-1", "Task completed successfully")
        val newStatus = TaskStatus(
            state = TaskState.TASK_STATE_COMPLETED,
            message = newMessage,
            timestamp = Instant.parse("2023-01-01T12:00:00Z")
        )
        val statusUpdateEvent = TaskStatusUpdateEvent(
            taskId = "task-1",
            contextId = "context-1",
            status = newStatus,
            metadata = updateMetadata
        )

        // Update task status
        storage.update(statusUpdateEvent, ctx)

        // Verify the status was updated and metadata was merged
        val retrieved = storage.read("task-1")
        assertEquals(newStatus, retrieved?.status)

        // Verify metadata merging: original + new with updates overriding
        val expectedMetadata = buildJsonObject {
            put("initialKey", JsonPrimitive("initialValue")) // preserved from original
            put("sharedKey", JsonPrimitive("updatedValue")) // updated from event
            put("newKey", JsonPrimitive("newValue")) // added from event
        }
        assertEquals(expectedMetadata, retrieved?.metadata)
    }

    @Test
    fun testTaskStatusUpdateEventForNonExistentTask() = runTest {
        val statusUpdateEvent = TaskStatusUpdateEvent(
            taskId = "non-existent",
            contextId = "context-1",
            status = TaskStatus(state = TaskState.TASK_STATE_COMPLETED)
        )

        assertFailsWith<TaskOperationException> {
            storage.update(statusUpdateEvent, ctx)
        }
    }

    @Test
    fun testTaskArtifactUpdateEventNewArtifact() = runTest {
        // Create and store initial task
        val task = createTask(id = "task-1", contextId = "context-1")
        storage.update(task, ctx)

        // Create artifact update event with new artifact
        val artifact = Artifact(
            artifactId = "artifact-1",
            parts = listOf(TextPart("Initial content"))
        )
        val artifactUpdateEvent = TaskArtifactUpdateEvent(
            taskId = "task-1",
            contextId = "context-1",
            artifact = artifact,
            append = false
        )

        // Update task with artifact
        storage.update(artifactUpdateEvent, ctx)

        // Verify the artifact was added
        val retrieved = storage.read("task-1")
        assertEquals(listOf(artifact), retrieved?.artifacts)
    }

    @Test
    fun testTaskArtifactUpdateEventReplaceExisting() = runTest {
        // Create and store initial task with artifact
        val initialArtifact = Artifact(
            artifactId = "artifact-1",
            parts = listOf(TextPart("Initial content"))
        )
        val task = createTask(id = "task-1", contextId = "context-1", artifacts = listOf(initialArtifact))
        storage.update(task, ctx)

        // Create artifact update event to replace existing artifact
        val newArtifact = Artifact(
            artifactId = "artifact-1",
            parts = listOf(TextPart("Replaced content"))
        )
        val artifactUpdateEvent = TaskArtifactUpdateEvent(
            taskId = "task-1",
            contextId = "context-1",
            artifact = newArtifact,
            append = false
        )

        // Update task with new artifact
        storage.update(artifactUpdateEvent, ctx)

        // Verify the artifact was replaced
        val retrieved = storage.read("task-1")
        assertEquals(listOf(newArtifact), retrieved?.artifacts)
    }

    @Test
    fun testTaskArtifactUpdateEventAppendToExisting() = runTest {
        // Create and store initial task with artifact
        val initialArtifact = Artifact(
            artifactId = "artifact-1",
            parts = listOf(TextPart("Initial content"))
        )
        val task = createTask(id = "task-1", contextId = "context-1", artifacts = listOf(initialArtifact))
        storage.update(task, ctx)

        // Create artifact update event to append to existing artifact
        val appendArtifact = Artifact(
            artifactId = "artifact-1",
            parts = listOf(TextPart(" Additional content"))
        )
        val artifactUpdateEvent = TaskArtifactUpdateEvent(
            taskId = "task-1",
            contextId = "context-1",
            artifact = appendArtifact,
            append = true
        )

        val resultingArtifact = initialArtifact.copy(parts = initialArtifact.parts + appendArtifact.parts)

        // Update task with appended artifact
        storage.update(artifactUpdateEvent, ctx)

        // Verify the content was appended
        val retrieved = storage.read("task-1")
        assertEquals(listOf(resultingArtifact), retrieved?.artifacts)
    }

    @Test
    fun testTaskArtifactUpdateEventForNonExistentTask() = runTest {
        val artifact = Artifact(
            artifactId = "artifact-1",
            parts = listOf(TextPart("Content"))
        )
        val artifactUpdateEvent = TaskArtifactUpdateEvent(
            taskId = "non-existent",
            contextId = "context-1",
            artifact = artifact,
            append = false
        )

        assertFailsWith<TaskOperationException> {
            storage.update(artifactUpdateEvent, ctx)
        }
    }

    @Test
    fun testTaskStatusHistoryPreservation() = runTest {
        // Initial task with no message in status
        val initialTask = createTask(
            id = "task-1",
            contextId = "context-1"
        )
        storage.update(initialTask, ctx)

        // Verify initial task - should have the initial status message but no history yet
        val initialTaskFromStorage = storage.read("task-1")
        assertNotNull(initialTaskFromStorage)
        assertNull(initialTaskFromStorage.history)

        // Update status with a new message - history is still empty
        val firstUpdateMessage = createUserMessage("update-msg-1", "context-1", "Making progress")
        val firstUpdateStatus = TaskStatus(
            state = TaskState.TASK_STATE_WORKING,
            message = firstUpdateMessage,
            timestamp = Instant.parse("2023-01-01T11:00:00Z")
        )
        val firstUpdate = TaskStatusUpdateEvent(
            taskId = "task-1",
            contextId = "context-1",
            status = firstUpdateStatus
        )

        storage.update(firstUpdate, ctx)

        val afterFirstUpdate = storage.read("task-1")
        assertNotNull(afterFirstUpdate)
        assertEquals(firstUpdateStatus, afterFirstUpdate.status)
        assertNull(afterFirstUpdate.history)

        // Second status update - this should add the previous status message to history
        val secondUpdateMessage = createUserMessage("update-msg-2", "context-1", "Almost done")
        val secondUpdateStatus = TaskStatus(
            state = TaskState.TASK_STATE_WORKING,
            message = secondUpdateMessage,
            timestamp = Instant.parse("2023-01-01T12:00:00Z")
        )
        val secondUpdate = TaskStatusUpdateEvent(
            taskId = "task-1",
            contextId = "context-1",
            status = secondUpdateStatus
        )
        storage.update(secondUpdate, ctx)

        // Verify second update
        val afterSecondUpdate = storage.read("task-1")
        assertNotNull(afterSecondUpdate)
        assertEquals(secondUpdateStatus, afterSecondUpdate.status)
        assertEquals(listOf(firstUpdateMessage), afterSecondUpdate.history)

        // Final status update
        val completionMessage = createUserMessage("completion-msg", "context-1", "Task completed successfully")
        val completionStatus = TaskStatus(
            state = TaskState.TASK_STATE_COMPLETED,
            message = completionMessage,
            timestamp = Instant.parse("2023-01-01T13:00:00Z")
        )
        val completionUpdate = TaskStatusUpdateEvent(
            taskId = "task-1",
            contextId = "context-1",
            status = completionStatus
        )
        storage.update(completionUpdate, ctx)

        // Verify final update
        val finalTask = storage.read("task-1")
        assertNotNull(finalTask)
        assertEquals(completionStatus, finalTask.status)
        assertEquals(listOf(firstUpdateMessage, secondUpdateMessage), finalTask.history)
    }

    /**
     * Delegates everything but [appendHistory], so it runs the default implementation of [TaskStorage].
     */
    private class DefaultAppendHistoryStorage(delegate: TaskStorage) : TaskStorage by delegate {
        override suspend fun appendHistory(taskId: String, message: Message, callContext: ServerCallContext) =
            super<TaskStorage>.appendHistory(taskId, message, callContext)
    }

    /**
     * The in-memory override and the default implementation must behave the same.
     */
    private fun appendHistoryStorages(): List<TaskStorage> =
        listOf(InMemoryTaskStorage(), DefaultAppendHistoryStorage(InMemoryTaskStorage()))

    private val agentPrompt = Message(
        messageId = "prompt",
        role = Role.ROLE_AGENT,
        parts = listOf(TextPart("Which file?")),
        contextId = "context-1",
    )

    private fun inputRequiredTask() = createTask(
        id = "task-1",
        contextId = "context-1",
        status = TaskStatus(
            state = TaskState.TASK_STATE_INPUT_REQUIRED,
            message = agentPrompt,
            timestamp = Instant.parse("2023-01-01T10:00:00Z"),
        ),
        history = listOf(createUserMessage("user-1", "context-1", "Summarize a file")),
        artifacts = listOf(Artifact(artifactId = "artifact-1", parts = listOf(TextPart("draft")))),
        metadata = buildJsonObject { put("key", JsonPrimitive("value")) },
    )

    @Test
    fun testAppendHistoryMovesStatusMessageIntoHistoryAndAppendsMessage() = runTest {
        appendHistoryStorages().forEach { storage ->
            val task = inputRequiredTask()
            storage.update(task, ctx)
            val followUp = createUserMessage("user-2", "context-1", "README.md")

            storage.appendHistory("task-1", followUp, ctx)

            val expected = task.copy(
                status = task.status.copy(message = null),
                history = task.history.orEmpty() + agentPrompt + followUp,
            )
            assertEquals(expected, storage.read("task-1"))
        }
    }

    @Test
    fun testAppendHistoryDoesNotDuplicateStatusMessageAlreadyInHistory() = runTest {
        appendHistoryStorages().forEach { storage ->
            val task = inputRequiredTask().let { it.copy(history = it.history.orEmpty() + agentPrompt) }
            storage.update(task, ctx)
            val followUp = createUserMessage("user-2", "context-1", "README.md")

            storage.appendHistory("task-1", followUp, ctx)

            val expected = task.copy(
                status = task.status.copy(message = null),
                history = task.history.orEmpty() + followUp,
            )
            assertEquals(expected, storage.read("task-1"))
        }
    }

    @Test
    fun testAppendHistoryLeavesTaskUnchangedWhenMessageIsAlreadyInHistory() = runTest {
        appendHistoryStorages().forEach { storage ->
            val task = inputRequiredTask()
            storage.update(task, ctx)

            storage.appendHistory("task-1", task.history.orEmpty().single(), ctx)

            assertEquals(task, storage.read("task-1"))
        }
    }

    @Test
    fun testAppendHistoryForNonExistentTaskDoesNothing() = runTest {
        appendHistoryStorages().forEach { storage ->
            storage.appendHistory("non-existent-id", createUserMessage("user-1", "context-1", "Hello"), ctx)

            assertNull(storage.read("non-existent-id"))
        }
    }

    private fun createUserMessage(
        messageId: String,
        contextId: String,
        content: String
    ) = Message(
        messageId = messageId,
        role = Role.ROLE_USER,
        parts = listOf(TextPart(content)),
        contextId = contextId
    )

    private fun createTask(
        id: String,
        contextId: String,
        status: TaskStatus = TaskStatus(state = TaskState.TASK_STATE_SUBMITTED),
        history: List<Message>? = null,
        artifacts: List<Artifact>? = null,
        metadata: JsonObject? = null
    ) = Task(
        id = id,
        contextId = contextId,
        status = status,
        history = history,
        artifacts = artifacts,
        metadata = metadata
    )
}
