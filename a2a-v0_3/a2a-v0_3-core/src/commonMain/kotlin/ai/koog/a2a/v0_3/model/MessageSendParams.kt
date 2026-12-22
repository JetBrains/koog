package ai.koog.a2a.v0_3.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlin.jvm.JvmOverloads

/**
 * Defines the parameters for a request to send a message to an agent. This can be used
 * to create a new task, continue an existing one, or restart a task.
 *
 * @property message The message object being sent to the agent.
 * @property configuration Optional configuration for the send request.
 * @property metadata Optional metadata for extensions.
 */
@Serializable
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public data class MessageSendParams @JvmOverloads constructor(
    public val message: Message,
    public val configuration: MessageSendConfiguration? = null,
    public val metadata: JsonObject? = null,
)

/**
 * Defines configuration options for a `message/send` or `message/stream` request.
 *
 * @property acceptedOutputModes A list of output MIME types the client is prepared to accept in the response.
 * @property historyLength The number of most recent messages from the task's history to retrieve in the response.
 * @property pushNotificationConfig Configuration for the agent to send push notifications for updates after the initial response.
 * @property blocking If true, the client will wait for the task to complete. The server may reject this if the task is long-running.
 */
@Serializable
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public data class MessageSendConfiguration @JvmOverloads constructor(
    public val blocking: Boolean? = null,
    public val acceptedOutputModes: List<String>? = null,
    public val historyLength: Int? = null,
    public val pushNotificationConfig: PushNotificationConfig? = null,
)
