package ai.koog.a2a.server.turn

import ai.koog.a2a.model.Message
import ai.koog.a2a.model.TaskPushNotificationConfig
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Generates unique IDs for new contexts, tasks, push notification configs, and messages created by the server.
 *
 * The server generates the context ID and the task ID of an incoming message that lacks them before the agent runs,
 * so concurrent turns don't race for them. The agent must use them when it replies in a new context or creates a task
 * for such a message.
 */
public interface IdGenerator {
    /**
     * Generates a unique context ID for [message], which has none.
     */
    public suspend fun generateContextId(message: Message): String

    /**
     * Generates a unique task ID for [message], which has none.
     */
    public suspend fun generateTaskId(message: Message): String

    /**
     * Generates a unique ID for a push notification [config] being created with a null or blank `id`.
     *
     * Defaults to a random UUID.
     */
    @OptIn(ExperimentalUuidApi::class)
    public suspend fun generatePushNotificationConfigId(config: TaskPushNotificationConfig): String =
        Uuid.random().toString()

    /**
     * Generates a unique ID for a message of task [taskId] in context [contextId] created by the server itself, e.g.
     * the status message of a task the server marks as failed because the agent crashed.
     *
     * Defaults to a random UUID.
     */
    @OptIn(ExperimentalUuidApi::class)
    public suspend fun generateMessageId(taskId: String, contextId: String): String =
        Uuid.random().toString()
}

/**
 * An [IdGenerator] that generates random UUIDs.
 *
 * [generateContextId] and [generateTaskId] throw [IllegalArgumentException] if the message already has a context ID
 * or a task ID, respectively.
 */
@OptIn(ExperimentalUuidApi::class)
public object UuidIdGenerator : IdGenerator {
    override suspend fun generateContextId(message: Message): String {
        require(message.contextId == null) {
            "Can't generate contextId for message with existing contextId"
        }

        return Uuid.random().toString()
    }

    override suspend fun generateTaskId(message: Message): String {
        require(message.taskId == null) {
            "Can't generate taskId for message with existing taskId"
        }

        return Uuid.random().toString()
    }
}
