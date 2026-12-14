package ai.koog.a2a.transport

import ai.koog.a2a.consts.A2AHeaders
import ai.koog.a2a.consts.A2AVersions
import ai.koog.a2a.exceptions.A2AException
import ai.koog.a2a.exceptions.A2AInternalErrorException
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
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.ResponseEvent
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskArtifactUpdateEvent
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.model.TaskStatusUpdateEvent
import ai.koog.a2a.validation.normalizeVersion
import kotlinx.coroutines.flow.Flow

/**
 * Server transport processing raw requests made to [A2A protocol methods](https://a2a-protocol.org/v1.0.1/specification/#31-core-operations)
 * and delegating the processing to [RequestHandler].
 *
 * A server transport must:
 * - respond with an appropriate [A2AException] for errors while processing the request (e.g., method not found or
 *   invalid method parameters);
 * - handle [A2AException] thrown by the [RequestHandler] methods;
 * - convert any other exception to [A2AInternalErrorException] with an appropriate message;
 * - convert an [A2AException] to the response data format (e.g., a JSON error object), preserving the
 *   [A2AException.errorCode] so that the [ClientTransport] can handle it.
 */
public interface ServerTransport {
    /**
     * Handler responsible for processing parsed A2A requests.
     */
    public val requestHandler: RequestHandler
}

/**
 * Handler responsible for processing parsed A2A requests, implementing
 * [A2A protocol methods](https://a2a-protocol.org/v1.0.1/specification/#31-core-operations).
 *
 * ### Streaming
 *
 * The streaming methods, [onSendMessageStreaming] and [onSubscribeToTask], return a [Flow] of events that the
 * transport sends to the client. Implementations must follow these rules:
 * - The flow is cold: calling the method starts no work, and the transport collects the flow once.
 * - Errors of the request are thrown from the call or fail the flow before its first element. The transport waits for
 *   the first element before it responds, so such an error becomes a plain error response rather than a stream.
 * - The first element is either a [Message], after which the flow completes, or a [Task]: the new task, or, for a
 *   follow-up and for SubscribeToTask, the stored task as it is right before the next event.
 * - Every later element is a [TaskStatusUpdateEvent] or [TaskArtifactUpdateEvent] of that task; a [Task] is never
 *   emitted twice.
 * - The flow completes when the stream must close: after the [Message], at a terminal task state, or, for
 *   SendStreamingMessage only, at an interrupted one (e.g. input required). The transport closes the stream then.
 * - The flow must not be empty.
 * - A failure after the first element is sent as the last event of the stream. Anything other than [A2AException]
 *   becomes [A2AInternalErrorException].
 * - The transport cancels the collection when the client disconnects. This must not cancel the task, which continues
 *   independently of any stream.
 * - Events are emitted in order, and the transport must not reorder them.
 */
public interface RequestHandler {
    /**
     * Handles [GetExtendedAgentCard](https://a2a-protocol.org/v1.0.1/specification/#3111-get-extended-agent-card).
     *
     * @throws A2AException If there is an error processing the request.
     */
    public suspend fun onGetExtendedAgentCard(
        request: GetExtendedAgentCardRequest,
        ctx: ServerCallContext
    ): AgentCard

    /**
     * Handles [SendMessage](https://a2a-protocol.org/v1.0.1/specification/#311-send-message).
     *
     * @throws A2AException If there is an error processing the request.
     */
    public suspend fun onSendMessage(
        request: SendMessageRequest,
        ctx: ServerCallContext
    ): ResponseEvent

    /**
     * Handles [SendStreamingMessage](https://a2a-protocol.org/v1.0.1/specification/#312-send-streaming-message).
     *
     * Errors are reported as described in the streaming rules of [RequestHandler].
     */
    public fun onSendMessageStreaming(
        request: SendMessageRequest,
        ctx: ServerCallContext
    ): Flow<Event>

    /**
     * Handles [GetTask](https://a2a-protocol.org/v1.0.1/specification/#313-get-task).
     *
     * @throws A2AException If there is an error processing the request.
     */
    public suspend fun onGetTask(
        request: GetTaskRequest,
        ctx: ServerCallContext
    ): Task

    /**
     * Handles [ListTasks](https://a2a-protocol.org/v1.0.1/specification/#314-list-tasks).
     *
     * @throws A2AException If there is an error processing the request.
     */
    public suspend fun onListTasks(
        request: ListTasksRequest,
        ctx: ServerCallContext
    ): ListTasksResponse

    /**
     * Handles [CancelTask](https://a2a-protocol.org/v1.0.1/specification/#315-cancel-task).
     *
     * @throws A2AException If there is an error processing the request.
     */
    public suspend fun onCancelTask(
        request: CancelTaskRequest,
        ctx: ServerCallContext
    ): Task

    /**
     * Handles [SubscribeToTask](https://a2a-protocol.org/v1.0.1/specification/#316-subscribe-to-task).
     *
     * Errors are reported as described in the streaming rules of [RequestHandler].
     */
    public fun onSubscribeToTask(
        request: SubscribeToTaskRequest,
        ctx: ServerCallContext
    ): Flow<Event>

    /**
     * Handles [CreateTaskPushNotificationConfig](https://a2a-protocol.org/v1.0.1/specification/#317-create-push-notification-config).
     *
     * @throws A2AException If there is an error processing the request.
     */
    public suspend fun onCreateTaskPushNotificationConfig(
        request: TaskPushNotificationConfig,
        ctx: ServerCallContext
    ): TaskPushNotificationConfig

    /**
     * Handles [GetTaskPushNotificationConfig](https://a2a-protocol.org/v1.0.1/specification/#318-get-push-notification-config).
     *
     * @throws A2AException If there is an error processing the request.
     */
    public suspend fun onGetTaskPushNotificationConfig(
        request: GetTaskPushNotificationConfigRequest,
        ctx: ServerCallContext
    ): TaskPushNotificationConfig

    /**
     * Handles [ListTaskPushNotificationConfigs](https://a2a-protocol.org/v1.0.1/specification/#1049-listtaskpushnotificationconfigs).
     *
     * @throws A2AException If there is an error processing the request.
     */
    public suspend fun onListTaskPushNotificationConfigs(
        request: ListTaskPushNotificationConfigsRequest,
        ctx: ServerCallContext
    ): ListTaskPushNotificationConfigsResponse

    /**
     * Handles [DeleteTaskPushNotificationConfig](https://a2a-protocol.org/v1.0.1/specification/#3110-delete-push-notification-config).
     *
     * @throws A2AException If there is an error processing the request.
     */
    public suspend fun onDeleteTaskPushNotificationConfig(
        request: DeleteTaskPushNotificationConfigRequest,
        ctx: ServerCallContext
    )
}

/**
 * Represents the server context of a call.
 *
 * Its [state] is an untyped map for storing arbitrary user-defined data, e.g., user information to authorize
 * particular requests. Prefer the typed accessors [getFromState] and [getFromStateOrNull] for reading it.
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
 * // On the handler side - copying supplied context and populating state
 * override suspend fun onSendMessage(
 *     request: SendMessageRequest,
 *     ctx: ServerCallContext
 * ): ResponseEvent {
 *    val user = ctx.headers.getValue("user-id").let { User(it) }
 *    val newCtx = ctx.copy(state = ctx.state + (StateKeys.USER_KEY to user))
 *
 *    super.onSendMessage(request, newCtx)
 * }
 *
 * // On the business logic side - retrieving user data from context
 * val user = ctx.getFromState(StateKeys.USER_KEY)
 * ```
 *
 * @property headers Headers associated with the call. Transports are expected to provide them with
 * case-insensitive name lookup, see [withCaseInsensitiveNames]; [requestedVersion] and [requestedExtensions] always
 * look the headers up case-insensitively.
 * @property state Arbitrary user-defined values associated with the call, keyed by [StateKey].
 * @property requestedVersion A2A protocol version requested by the client, as `Major.Minor`. Defaults to the value
 * of the `A2A-Version` header, and to [A2AVersions.VERSION_0_3] if the header is missing or empty, as required by
 * the spec.
 * @property requestedExtensions URIs of the extensions the client requested to activate. Defaults to the URIs from
 * all `A2A-Extensions` header values: comma-separated, trimmed, with empty entries ignored.
 * @property tenant The tenant of the call. The JSON-RPC server transport sets it from the request's `tenant` field,
 * if present, for every method, before its call context customizer runs, and the customizer may change it.
 * The server and its storages scope data by this value, not by the requests' own `tenant` fields, which are kept
 * only as wire fields. This way the tenant is known on every storage call, including those that receive no request.
 */
public class ServerCallContext(
    public val headers: Map<String, List<String>> = emptyMap(),
    public val state: Map<StateKey<*>, Any> = emptyMap(),
    public val requestedVersion: String = requestedVersionFrom(headers),
    public val requestedExtensions: Set<String> = requestedExtensionsFrom(headers),
    public val tenant: String? = null,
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
     * Creates a copy of this [ServerCallContext].
     *
     * If [headers] are replaced and [requestedVersion] or [requestedExtensions] are not given, they are derived from
     * the new headers; otherwise they are kept.
     */
    public fun copy(
        headers: Map<String, List<String>> = this.headers,
        state: Map<StateKey<*>, Any> = this.state,
        requestedVersion: String = if (headers === this.headers) this.requestedVersion else requestedVersionFrom(headers),
        requestedExtensions: Set<String> =
            if (headers === this.headers) this.requestedExtensions else requestedExtensionsFrom(headers),
        tenant: String? = this.tenant,
    ): ServerCallContext = ServerCallContext(headers, state, requestedVersion, requestedExtensions, tenant)

    /**
     * Contexts are equal if all their properties are.
     */
    override fun equals(other: Any?): Boolean =
        this === other ||
            other is ServerCallContext &&
            headers == other.headers &&
            state == other.state &&
            requestedVersion == other.requestedVersion &&
            requestedExtensions == other.requestedExtensions &&
            tenant == other.tenant

    override fun hashCode(): Int {
        var result = headers.hashCode()
        result = 31 * result + state.hashCode()
        result = 31 * result + requestedVersion.hashCode()
        result = 31 * result + requestedExtensions.hashCode()
        result = 31 * result + (tenant?.hashCode() ?: 0)
        return result
    }
}

private fun requestedVersionFrom(headers: Map<String, List<String>>): String =
    normalizeVersion(headers.withCaseInsensitiveNames()[A2AHeaders.A2A_VERSION]?.firstOrNull())

private fun requestedExtensionsFrom(headers: Map<String, List<String>>): Set<String> =
    headers.withCaseInsensitiveNames()[A2AHeaders.A2A_EXTENSIONS]
        .orEmpty()
        .flatMap { it.split(',') }
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toSet()
