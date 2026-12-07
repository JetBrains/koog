package ai.koog.a2a.server.tasks

import ai.koog.a2a.model.Artifact
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskArtifactUpdateEvent
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.exceptions.TaskOperationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TaskEventsTest {
    private val artifact = Artifact(
        artifactId = "artifact-1",
        name = "report",
        parts = listOf(TextPart("first")),
        metadata = buildJsonObject {
            put("kept", JsonPrimitive("original"))
            put("shared", JsonPrimitive("original"))
        },
    )

    private val task = Task(
        id = "task-1",
        contextId = "context-1",
        status = TaskStatus(state = TaskState.TASK_STATE_WORKING),
        artifacts = listOf(artifact),
        metadata = buildJsonObject { put("taskKey", JsonPrimitive("taskValue")) },
    )

    private fun artifactUpdate(artifact: Artifact, append: Boolean) = TaskArtifactUpdateEvent(
        taskId = "task-1",
        contextId = "context-1",
        artifact = artifact,
        append = append,
        metadata = buildJsonObject { put("chunkIndex", JsonPrimitive(3)) },
    )

    @Test
    fun testApplyArtifactUpdateDoesNotMergeEventMetadataIntoTask() {
        val added = Artifact(artifactId = "artifact-2", parts = listOf(TextPart("other")))

        val applied = task.apply(artifactUpdate(added, append = false))

        assertEquals(task.copy(artifacts = listOf(artifact, added)), applied)
    }

    @Test
    fun testApplyAppendMergesChunkArtifactMetadataIntoArtifact() {
        val chunk = Artifact(
            artifactId = "artifact-1",
            name = "ignored",
            parts = listOf(TextPart("second")),
            metadata = buildJsonObject {
                put("shared", JsonPrimitive("chunk"))
                put("checksum", JsonPrimitive("abc"))
            },
        )

        val applied = task.apply(artifactUpdate(chunk, append = true))

        val expectedArtifact = artifact.copy(
            parts = listOf(TextPart("first"), TextPart("second")),
            metadata = buildJsonObject {
                put("kept", JsonPrimitive("original"))
                put("shared", JsonPrimitive("chunk"))
                put("checksum", JsonPrimitive("abc"))
            },
        )
        assertEquals(task.copy(artifacts = listOf(expectedArtifact)), applied)
    }

    @Test
    fun testApplyAppendToMissingArtifactIsRejected() {
        val chunk = Artifact(artifactId = "missing", parts = listOf(TextPart("second")))

        assertFailsWith<TaskOperationException> {
            task.apply(artifactUpdate(chunk, append = true))
        }
    }
}
