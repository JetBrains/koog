@file:OptIn(ExperimentalUuidApi::class)

package ai.koog.a2a.server.turn

import ai.koog.a2a.model.Artifact
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Part
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskArtifactUpdateEvent
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.model.TaskStatusUpdateEvent
import ai.koog.a2a.server.exceptions.InvalidEventException
import ai.koog.a2a.server.exceptions.TaskOperationException
import ai.koog.a2a.server.exceptions.TurnNotActiveException
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/*
 * Helpers for the events an agent sends: they fill in the turn's ids and the status timestamp, so the agent
 * needn't build the events by hand.
 */

/**
 * Sends a [Task] for this turn: the first event of a turn that creates a task.
 *
 * The task has the turn's [TurnEventProcessor.taskId] and [TurnEventProcessor.contextId], and a status with [state],
 * [message], and the current time as its timestamp. The server adds the request's user message to the task history,
 * see [TurnEventProcessor.sendTaskEvent].
 *
 * @param state The initial state of the task.
 * @param message The status message, e.g. one built with [agentMessage].
 * @param metadata Optional metadata for extensions.
 * @throws InvalidEventException If the event is invalid, e.g. [message] has another context id.
 * @throws TurnNotActiveException If the processor is closed.
 * @throws TaskOperationException If the storage didn't apply the event, see
 * [ai.koog.a2a.server.tasks.TaskStorage.update].
 * @throws Exception Any other exception of the storage, see [TurnEventProcessor.sendTaskEvent].
 */
public suspend fun TurnEventProcessor.sendTask(
    state: TaskState = TaskState.TASK_STATE_SUBMITTED,
    message: Message? = null,
    metadata: JsonObject? = null,
) {
    sendTaskEvent(
        Task(
            id = taskId,
            contextId = contextId,
            status = TaskStatus(state = state, message = message, timestamp = Clock.System.now()),
            metadata = metadata,
        )
    )
}

/**
 * Sends a [TaskStatusUpdateEvent] for this turn's task, with a status of [state], [message], and the current time as
 * its timestamp.
 *
 * A status update of a task the turn creates must follow its [sendTask]. Send a terminal [state], or an interrupted
 * one, before the turn ends, see [ai.koog.a2a.server.agent.AgentExecutor.execute].
 *
 * @param state The new state of the task.
 * @param message The status message, e.g. one built with [agentMessage].
 * @param metadata Optional metadata for extensions.
 * @throws InvalidEventException If the event is invalid, e.g. [message] has another context id.
 * @throws TurnNotActiveException If the processor is closed, or the task is already in a terminal state.
 * @throws TaskOperationException If the storage didn't apply the event, see
 * [ai.koog.a2a.server.tasks.TaskStorage.update].
 * @throws Exception Any other exception of the storage, see [TurnEventProcessor.sendTaskEvent].
 */
public suspend fun TurnEventProcessor.sendStatusUpdate(
    state: TaskState,
    message: Message? = null,
    metadata: JsonObject? = null,
) {
    sendTaskEvent(
        TaskStatusUpdateEvent(
            taskId = taskId,
            contextId = contextId,
            status = TaskStatus(state = state, message = message, timestamp = Clock.System.now()),
            metadata = metadata,
        )
    )
}

/**
 * Sends a [TaskArtifactUpdateEvent] for this turn's task, with an [Artifact] of [parts].
 *
 * To stream an artifact in chunks, send every chunk with the same [artifactId], set [append] for all chunks but the
 * first, and [lastChunk] for the last one.
 *
 * @param parts The content of the artifact, or of the chunk.
 * @param artifactId The artifact id; a random UUID by default. Must be unique among the artifacts of the task.
 * @param name An optional, human-readable name of the artifact.
 * @param description An optional, human-readable description of the artifact.
 * @param append Whether [parts] are appended to the previously sent artifact with the same [artifactId].
 * @param lastChunk Whether this is the final chunk of the artifact.
 * @param metadata Optional metadata for extensions.
 * @throws InvalidEventException If the event is invalid.
 * @throws TurnNotActiveException If the processor is closed, or the task is already in a terminal state.
 * @throws TaskOperationException If the storage didn't apply the event, see
 * [ai.koog.a2a.server.tasks.TaskStorage.update].
 * @throws Exception Any other exception of the storage, see [TurnEventProcessor.sendTaskEvent].
 */
public suspend fun TurnEventProcessor.sendArtifact(
    parts: List<Part>,
    artifactId: String = Uuid.random().toString(),
    name: String? = null,
    description: String? = null,
    append: Boolean? = null,
    lastChunk: Boolean? = null,
    metadata: JsonObject? = null,
) {
    sendTaskEvent(
        TaskArtifactUpdateEvent(
            taskId = taskId,
            contextId = contextId,
            artifact = Artifact(artifactId = artifactId, name = name, description = description, parts = parts),
            append = append,
            lastChunk = lastChunk,
            metadata = metadata,
        )
    )
}

/**
 * Builds a [Message] of the agent for this turn, with [Role.ROLE_AGENT] and the turn's
 * [TurnEventProcessor.contextId]. It sends nothing.
 *
 * It serves both uses of an agent message:
 * - **Status message**: pass it to [sendTask] or [sendStatusUpdate]. It has the turn's [TurnEventProcessor.taskId] by
 *   default.
 * - **Direct reply**: pass it to [TurnEventProcessor.sendMessage] to answer without a task. Pass `taskId = null`,
 *   since the reply isn't part of a task.
 *
 * @param parts The content of the message.
 * @param messageId The message id; a random UUID by default.
 * @param taskId The task the message belongs to: the turn's task by default, `null` for none.
 * @param metadata Optional metadata for extensions.
 */
public fun TurnEventProcessor.agentMessage(
    parts: List<Part>,
    messageId: String = Uuid.random().toString(),
    taskId: String? = this.taskId,
    metadata: JsonObject? = null,
): Message = Message(
    messageId = messageId,
    role = Role.ROLE_AGENT,
    parts = parts,
    taskId = taskId,
    contextId = contextId,
    metadata = metadata,
)
