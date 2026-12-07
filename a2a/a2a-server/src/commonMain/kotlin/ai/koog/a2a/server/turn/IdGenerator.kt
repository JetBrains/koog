package ai.koog.a2a.server.turn

import ai.koog.a2a.model.Message
import ai.koog.a2a.model.TaskPushNotificationConfig
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Generates the IDs of new contexts, tasks, push notification configs, and messages created by the server.
 *
 * The server generates the context ID and the task ID of an incoming message that lacks them before the agent runs,
 * so concurrent turns don't race for them. The agent must use them when it replies in a new context or creates a task
 * for such a message.
 */
public interface IdGenerator {
    /**
     * Generates a context ID for [message], which has none.
     *
     * The ID must be unique across all tenants and owners, never reused, and never derived from client input, so a
     * generated ID never puts a new message into an existing context.
     */
    public suspend fun generateContextId(message: Message): String

    /**
     * Generates a task ID for [message], which has none.
     *
     * The ID must be unique across all tenants and owners, never reused, and never derived from client input, since
     * the server keys its in-process state by the bare task ID.
     */
    public suspend fun generateTaskId(message: Message): String

    /**
     * Generates an ID for a push notification [config] being created with a null or blank `id`. The ID must be unique
     * among the push notification configs of its task.
     */
    public suspend fun generatePushNotificationConfigId(config: TaskPushNotificationConfig): String

    /**
     * Generates an ID for a message of task [taskId] in context [contextId] created by the server itself, e.g. the
     * status message of a task the server marks as failed because the agent crashed. The ID must be unique among the
     * messages of its task.
     */
    public suspend fun generateMessageId(taskId: String, contextId: String): String
}

/**
 * An [IdGenerator] that generates random UUIDs for all IDs.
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

    override suspend fun generatePushNotificationConfigId(config: TaskPushNotificationConfig): String =
        Uuid.random().toString()

    override suspend fun generateMessageId(taskId: String, contextId: String): String = Uuid.random().toString()
}
