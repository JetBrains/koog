package ai.koog.a2a.test.tck

import ai.koog.a2a.model.CancelTaskRequest
import ai.koog.a2a.model.DataPart
import ai.koog.a2a.model.FileBytesPart
import ai.koog.a2a.model.FileUrlPart
import ai.koog.a2a.model.Part
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.agentMessage
import ai.koog.a2a.server.turn.sendArtifact
import ai.koog.a2a.server.turn.sendStatusUpdate
import ai.koog.a2a.server.turn.sendTask
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.seconds

/**
 * Agent of the TCK system under test. The TCK selects the behavior by the prefix of the message id
 * (`tck-<scenario>-<session>`), see [Scenario].
 *
 * For a new task the first event is the [ai.koog.a2a.model.Task]; for an existing task only status and artifact updates are sent.
 * Every scenario reaches a terminal or an interrupted state, so that no stream stays open.
 */
class TckAgentExecutor : AgentExecutor {
    private enum class Scenario(val prefix: String) {
        COMPLETE_TASK("tck-complete-task"),
        INPUT_REQUIRED("tck-input-required"),
        ARTIFACT_TEXT("tck-artifact-text"),
        ARTIFACT_FILE("tck-artifact-file"),
        ARTIFACT_FILE_URL("tck-artifact-file-url"),
        ARTIFACT_DATA("tck-artifact-data"),
        MESSAGE_RESPONSE("tck-message-response"),
        REJECT_TASK("tck-reject-task"),
        STREAM_COMPLETE("tck-stream-002"),
        STREAM_001("tck-stream-001"),
        STREAM_003("tck-stream-003"),
        STREAM_ORDERING("tck-stream-ordering-001"),
        STREAM_ARTIFACT_TEXT("tck-stream-artifact-text"),
        STREAM_ARTIFACT_FILE("tck-stream-artifact-file"),
        STREAM_ARTIFACT_CHUNKED("tck-stream-artifact-chunked"),
        RESUBSCRIBE("test-resubscribe-message-id"),
    }

    // Longest prefix first, so that `tck-artifact-file-url` wins over `tck-artifact-file`.
    private val scenarios = Scenario.entries.sortedByDescending { it.prefix.length }

    override suspend fun execute(
        context: RequestContext<SendMessageRequest>,
        eventProcessor: TurnEventProcessor
    ) {
        val messageId = context.params.message.messageId
        val scenario = scenarios.firstOrNull { messageId.startsWith(it.prefix) }

        if (scenario == Scenario.MESSAGE_RESPONSE) {
            eventProcessor.sendMessage(
                eventProcessor.agentMessage(listOf(TextPart("Direct message response")), taskId = null)
            )
            return
        }

        val events = Events(eventProcessor)

        if (context.task == null) {
            eventProcessor.sendTask()
        }

        when (scenario) {
            Scenario.INPUT_REQUIRED -> events.status(TaskState.TASK_STATE_INPUT_REQUIRED)

            Scenario.ARTIFACT_TEXT -> {
                events.artifact(TextPart("Generated text content"))
                events.status(TaskState.TASK_STATE_COMPLETED)
            }

            Scenario.ARTIFACT_FILE -> {
                events.artifact(FileBytesPart(raw = "tck".encodeToByteArray(), filename = "output.txt", mediaType = "text/plain"))
                events.status(TaskState.TASK_STATE_COMPLETED)
            }

            Scenario.ARTIFACT_FILE_URL -> {
                events.artifact(
                    FileUrlPart(url = "https://example.com/output.txt", filename = "output.txt", mediaType = "text/plain")
                )
                events.status(TaskState.TASK_STATE_COMPLETED)
            }

            Scenario.ARTIFACT_DATA -> {
                events.artifact(
                    DataPart(
                        buildJsonObject {
                            put("key", "value")
                            put("count", 42)
                        }
                    )
                )
                events.status(TaskState.TASK_STATE_COMPLETED)
            }

            Scenario.REJECT_TASK -> events.status(TaskState.TASK_STATE_REJECTED)

            Scenario.STREAM_COMPLETE -> events.status(TaskState.TASK_STATE_COMPLETED)

            Scenario.STREAM_001,
            Scenario.STREAM_003,
            Scenario.STREAM_ORDERING,
            Scenario.STREAM_ARTIFACT_TEXT,
            Scenario.STREAM_ARTIFACT_FILE -> {
                events.status(TaskState.TASK_STATE_WORKING)
                events.artifact(TextPart("Generated text content"))
                events.status(TaskState.TASK_STATE_COMPLETED)
            }

            Scenario.STREAM_ARTIFACT_CHUNKED -> {
                events.status(TaskState.TASK_STATE_WORKING)
                events.artifact(TextPart("chunk-1 "), append = false, lastChunk = false)
                events.artifact(TextPart("chunk-2"), append = true, lastChunk = true)
                events.status(TaskState.TASK_STATE_COMPLETED)
            }

            Scenario.RESUBSCRIBE -> {
                events.status(TaskState.TASK_STATE_WORKING)
                // Two times the TCK streaming timeout, so that a client can resubscribe to the running task.
                delay(4.seconds)
                events.status(TaskState.TASK_STATE_COMPLETED)
            }

            Scenario.COMPLETE_TASK -> events.status(TaskState.TASK_STATE_COMPLETED, "Hello from TCK")

            // Unknown prefixes complete the task as well, so that the TCK never waits on an open stream.
            else -> events.status(TaskState.TASK_STATE_COMPLETED, "Unhandled messageId prefix: $messageId")
        }
    }

    override suspend fun cancel(
        context: RequestContext<CancelTaskRequest>,
        eventProcessor: TurnEventProcessor,
        agentJob: Deferred<Unit>?
    ) {
        agentJob?.cancelAndJoin()
        eventProcessor.sendStatusUpdate(
            TaskState.TASK_STATE_CANCELED,
            eventProcessor.agentMessage(listOf(TextPart("Task canceled"))),
        )
    }

    private class Events(private val eventProcessor: TurnEventProcessor) {
        suspend fun status(state: TaskState, text: String? = null) = eventProcessor.sendStatusUpdate(
            state,
            text?.let { eventProcessor.agentMessage(listOf(TextPart(it))) },
        )

        suspend fun artifact(part: Part, append: Boolean? = null, lastChunk: Boolean? = null) =
            eventProcessor.sendArtifact(
                parts = listOf(part),
                artifactId = "tck-artifact",
                name = "tck-artifact",
                append = append,
                lastChunk = lastChunk,
            )
    }
}
