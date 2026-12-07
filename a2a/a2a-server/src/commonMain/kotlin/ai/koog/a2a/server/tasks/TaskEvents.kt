package ai.koog.a2a.server.tasks

import ai.koog.a2a.model.Artifact
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskArtifactUpdateEvent
import ai.koog.a2a.model.TaskEvent
import ai.koog.a2a.model.TaskStatusUpdateEvent
import ai.koog.a2a.server.exceptions.TaskOperationException
import kotlinx.serialization.json.JsonObject

/**
 * Whether this event is a [Task] or [TaskStatusUpdateEvent] with a [terminal][ai.koog.a2a.model.TaskState.terminal]
 * state.
 */
internal fun Event.isTerminal(): Boolean = when (this) {
    is Task -> status.state.terminal
    is TaskStatusUpdateEvent -> status.state.terminal
    else -> false
}

/**
 * Returns this task with [event] applied: how [TaskStorage.update] folds an event into a stored task.
 *
 * - A [Task] replaces the task.
 * - A [TaskStatusUpdateEvent] replaces the status. The replaced status message moves into the history, unless a
 *   message with its [Message.messageId] is already there. The event's metadata is merged into the task's metadata.
 * - A [TaskArtifactUpdateEvent] with `append` unset or `false` adds its artifact, or replaces the artifact with the
 *   same [Artifact.artifactId].
 * - A [TaskArtifactUpdateEvent] with `append = true` appends its parts to the artifact with the same
 *   [Artifact.artifactId], and merges its artifact's metadata into that artifact's metadata. The event's own metadata
 *   isn't kept.
 *
 * Metadata merges are shallow, and the event wins: its top-level keys replace those of the same name.
 *
 * @throws TaskOperationException If [event] is a [Task] with another contextId, or appends to an artifact the task
 * doesn't have.
 * @throws IllegalArgumentException If [event] is for another task.
 */
public fun Task.apply(event: TaskEvent): Task {
    require(event.taskId == id) { "Event for task '${event.taskId}' can't be applied to task '$id'" }

    return when (event) {
        is Task -> {
            if (event.contextId != contextId) {
                throw TaskOperationException("Cannot change context for existing task: $id")
            }
            event
        }

        is TaskStatusUpdateEvent -> copy(
            status = event.status,
            history = status.message?.let { history.plusIfAbsent(it) } ?: history,
            metadata = metadata.mergedWith(event.metadata),
        )

        is TaskArtifactUpdateEvent -> copy(artifacts = artifacts.orEmpty().applyArtifact(event))
    }
}

/**
 * Returns this history with [message] appended, unless a message with the same [Message.messageId] is already in it.
 */
internal fun List<Message>?.plusIfAbsent(message: Message): List<Message> {
    val current = this.orEmpty()
    return if (current.any { it.messageId == message.messageId }) current else current + message
}

/**
 * These artifacts with the artifact update [event] applied, by the rules of [apply].
 */
private fun List<Artifact>.applyArtifact(event: TaskArtifactUpdateEvent): List<Artifact> {
    val chunk = event.artifact
    val index = indexOfFirst { it.artifactId == chunk.artifactId }

    return when {
        event.append != true && index < 0 -> this + chunk
        event.append != true -> mapIndexed { i, artifact -> if (i == index) chunk else artifact }
        index < 0 -> throw TaskOperationException(
            "Cannot append to non-existing artifact '${chunk.artifactId}' of task: ${event.taskId}"
        )
        else -> mapIndexed { i, artifact ->
            if (i == index) {
                artifact.copy(
                    parts = artifact.parts + chunk.parts,
                    metadata = artifact.metadata.mergedWith(chunk.metadata),
                )
            } else {
                artifact
            }
        }
    }
}

/**
 * Shallow merge, [other] wins.
 */
private fun JsonObject?.mergedWith(other: JsonObject?): JsonObject? =
    if (this == null || other == null) other ?: this else JsonObject(this + other)
