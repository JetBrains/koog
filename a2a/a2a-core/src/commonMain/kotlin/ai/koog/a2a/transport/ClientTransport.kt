package ai.koog.a2a.transport

import ai.koog.a2a.exceptions.A2AClientException
import ai.koog.a2a.exceptions.A2AException
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.CancelTaskRequest
import ai.koog.a2a.model.DeleteTaskPushNotificationConfigRequest
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.GetExtendedAgentCardRequest
import ai.koog.a2a.model.GetTaskPushNotificationConfigRequest
import ai.koog.a2a.model.GetTaskRequest
import ai.koog.a2a.model.ListTaskPushNotificationConfigsRequest
import ai.koog.a2a.model.ListTaskPushNotificationConfigsResponse
import ai.koog.a2a.model.ListTasksRequest
import ai.koog.a2a.model.ListTasksResponse
import ai.koog.a2a.model.ResponseEvent
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskPushNotificationConfig
import kotlinx.coroutines.flow.Flow

/**
 * Client transport making requests to [A2A protocol methods](https://a2a-protocol.org/v1.0.1/specification/#31-core-operations)
 * and handling responses from the server.
 *
 * A client transport throws only these two types:
 * - [A2AException] for a protocol error returned by the server, preserving the [A2AException.errorCode] received from
 *   the [ServerTransport];
 * - [A2AClientException] for every other failure (network, timeout, unexpected HTTP status, malformed response), with
 *   the original failure as its cause.
 *
 * Cancellation is never wrapped.
 */
public interface ClientTransport : AutoCloseable {
    /**
     * Calls [GetExtendedAgentCard](https://a2a-protocol.org/v1.0.1/specification/#3111-get-extended-agent-card).
     *
     * @throws A2AException If the server returned an error.
     */
    public suspend fun getExtendedAgentCard(
        request: GetExtendedAgentCardRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): AgentCard

    /**
     * Calls [SendMessage](https://a2a-protocol.org/v1.0.1/specification/#311-send-message).
     *
     * @throws A2AException If the server returned an error.
     */
    public suspend fun sendMessage(
        request: SendMessageRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): ResponseEvent

    /**
     * Calls [SendStreamingMessage](https://a2a-protocol.org/v1.0.1/specification/#312-send-streaming-message).
     *
     * The returned flow is cold: each collection sends a new request. It completes when the server ends the stream,
     * and cancelling its collection releases the connection.
     *
     * @throws A2AException If the server returned an error.
     */
    public fun sendMessageStreaming(
        request: SendMessageRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): Flow<Event>

    /**
     * Calls [GetTask](https://a2a-protocol.org/v1.0.1/specification/#313-get-task).
     *
     * @throws A2AException If the server returned an error.
     */
    public suspend fun getTask(
        request: GetTaskRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): Task

    /**
     * Calls [ListTasks](https://a2a-protocol.org/v1.0.1/specification/#314-list-tasks).
     *
     * @throws A2AException If the server returned an error.
     */
    public suspend fun listTasks(
        request: ListTasksRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): ListTasksResponse

    /**
     * Calls [CancelTask](https://a2a-protocol.org/v1.0.1/specification/#315-cancel-task).
     *
     * @throws A2AException If the server returned an error.
     */
    public suspend fun cancelTask(
        request: CancelTaskRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): Task

    /**
     * Calls [SubscribeToTask](https://a2a-protocol.org/v1.0.1/specification/#316-subscribe-to-task).
     *
     * The returned flow is cold: each collection sends a new request. It completes when the server ends the stream,
     * and cancelling its collection releases the connection.
     *
     * @throws A2AException If the server returned an error.
     */
    public fun subscribeToTask(
        request: SubscribeToTaskRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): Flow<Event>

    /**
     * Calls [CreateTaskPushNotificationConfig](https://a2a-protocol.org/v1.0.1/specification/#317-create-push-notification-config).
     *
     * @throws A2AException If the server returned an error.
     */
    public suspend fun createTaskPushNotificationConfig(
        request: TaskPushNotificationConfig,
        ctx: ClientCallContext = ClientCallContext.Default
    ): TaskPushNotificationConfig

    /**
     * Calls [GetTaskPushNotificationConfig](https://a2a-protocol.org/v1.0.1/specification/#318-get-push-notification-config).
     *
     * @throws A2AException If the server returned an error.
     */
    public suspend fun getTaskPushNotificationConfig(
        request: GetTaskPushNotificationConfigRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): TaskPushNotificationConfig

    /**
     * Calls [ListTaskPushNotificationConfigs](https://a2a-protocol.org/v1.0.1/specification/#319-list-push-notification-configs).
     *
     * @throws A2AException If the server returned an error.
     */
    public suspend fun listTaskPushNotificationConfigs(
        request: ListTaskPushNotificationConfigsRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): ListTaskPushNotificationConfigsResponse

    /**
     * Calls [DeleteTaskPushNotificationConfig](https://a2a-protocol.org/v1.0.1/specification/#3110-delete-push-notification-config).
     *
     * @throws A2AException If the server returned an error.
     */
    public suspend fun deleteTaskPushNotificationConfig(
        request: DeleteTaskPushNotificationConfigRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    )
}

/**
 * Represents the client context of a call.
 *
 * Its [state] is an untyped map for passing arbitrary user-defined data to custom transport logic, e.g., user
 * information to authorize particular requests. Prefer the typed accessors [getFromState] and [getFromStateOrNull]
 * for reading it.
 *
 * The type of a [StateKey] and of its value must match when populating [state]; otherwise the accessors throw
 * [IllegalStateException].
 *
 * Example usage:
 * ```kotlin
 * // User-defined data class
 * data class User(val id: String)
 *
 * // Collection of user-defined state keys
 * object StateKeys {
 *     val USER_KEY = StateKey<User>("42")
 * }
 *
 * // On the caller side - create a context and provide user data
 * val client: A2AClient = ...
 * val user = User("42")
 * val ctx = ClientCallContext(state = mapOf(StateKeys.USER_KEY to user))
 * client.sendMessage(SendMessageRequest(...), ctx)
 *
 * // Inside a custom ClientTransport/A2AClient override
 *
 * // Extending existing client transport to add custom logic
 * class CustomClientTransport(agentInterface: AgentInterface) : HttpJsonRpcClientTransport(agentInterface) {
 *     override suspend fun request(
 *         request: JsonRpcRequest,
 *         ctx: ClientCallContext
 *     ): JsonRpcResponse {
 *         val user: User = ctx.getFromState(StateKeys.USER_KEY)
 *         // Use retrieved information to customize the request: adding headers, etc.
 *         return super.request(request, ctx.copy(headers = ctx.headers + ("X-User-Id" to listOf(user.id))))
 *     }
 * }
 * ```
 *
 * @property headers Headers associated with the call.
 * @property state Arbitrary user-defined values associated with the call, keyed by [StateKey].
 */
public class ClientCallContext(
    public val headers: Map<String, List<String>> = emptyMap(),
    public val state: Map<StateKey<*>, Any> = emptyMap(),
) {

    /**
     * Returns the value of type [T] stored in [state] under [key], or `null` if there is none.
     *
     * Type arguments of [T] are not checked.
     *
     * @throws IllegalStateException If the stored value is not of type [T].
     */
    public inline fun <reified T> getFromStateOrNull(key: StateKey<T>): T? {
        return state[key]?.let {
            it as? T ?: throw IllegalStateException("State value for key $key is not of expected type ${T::class}")
        }
    }

    /**
     * Returns the value of type [T] stored in [state] under [key].
     *
     * Type arguments of [T] are not checked.
     *
     * @throws NoSuchElementException If [state] has no value for [key].
     * @throws IllegalStateException If the stored value is not of type [T].
     */
    public inline fun <reified T> getFromState(key: StateKey<T>): T {
        return getFromStateOrNull(key) ?: throw NoSuchElementException("State key $key not found or null")
    }

    /**
     * Creates a copy of this [ClientCallContext], optionally replacing [headers] or [state].
     */
    public fun copy(
        headers: Map<String, List<String>> = this.headers,
        state: Map<StateKey<*>, Any> = this.state,
    ): ClientCallContext = ClientCallContext(headers, state)

    /**
     * Contexts are equal if their [headers] and [state] are.
     */
    override fun equals(other: Any?): Boolean =
        this === other || other is ClientCallContext && headers == other.headers && state == other.state

    override fun hashCode(): Int = 31 * headers.hashCode() + state.hashCode()

    @Suppress("MissingKDocForPublicAPI")
    public companion object {
        public val Default: ClientCallContext = ClientCallContext()
    }
}
