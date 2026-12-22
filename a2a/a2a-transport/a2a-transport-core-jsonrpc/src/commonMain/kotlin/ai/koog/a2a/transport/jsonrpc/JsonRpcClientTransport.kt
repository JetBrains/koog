package ai.koog.a2a.transport.jsonrpc

import ai.koog.a2a.annotations.InternalA2AApi
import ai.koog.a2a.consts.A2AHeaders
import ai.koog.a2a.exceptions.A2AClientException
import ai.koog.a2a.exceptions.A2AException
import ai.koog.a2a.exceptions.BadRequest
import ai.koog.a2a.exceptions.ErrorData
import ai.koog.a2a.exceptions.ErrorInfo
import ai.koog.a2a.exceptions.GenericErrorData
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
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
import ai.koog.a2a.model.Request
import ai.koog.a2a.model.ResponseEvent
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.serialization.A2AJson
import ai.koog.a2a.serialization.SnakeCaseKeyNormalizer
import ai.koog.a2a.transport.A2AMethod
import ai.koog.a2a.transport.ClientCallContext
import ai.koog.a2a.transport.ClientTransport
import ai.koog.a2a.transport.jsonrpc.model.JSONRPC_VERSION
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcErrorResponse
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcRequest
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcResponse
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcSuccessResponse
import ai.koog.a2a.transport.jsonrpc.model.RequestId
import ai.koog.a2a.validation.hasMajorVersion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.serializer
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Base [ClientTransport] for JSON-RPC: builds JSON-RPC requests, maps JSON-RPC responses to the expected types, and
 * leaves the delivery of requests to the subclasses.
 *
 * Implementations of [request] and [requestStreaming] may throw any exception: everything other than [A2AException]
 * and cancellation reaches the caller wrapped in [A2AClientException].
 *
 * ### Agent interface
 *
 * The transport talks to one [agentInterface] and applies what the A2A specification asks of a client for it:
 * - the `tenant` of a request is set to [AgentInterface.tenant] when the request has none or a blank one; a non-blank
 *   tenant of the request is kept, and a blank [AgentInterface.tenant] counts as unset;
 * - the [A2AHeaders.A2A_VERSION] header is set to [AgentInterface.protocolVersion] unless the call context already has
 *   it (header names are case-insensitive).
 *
 * Pick the interface from [AgentCard.supportedInterfaces]: the first one with the [TransportProtocol.JSONRPC] binding
 * and protocol version 1.x.
 *
 * The [A2AHeaders.A2A_EXTENSIONS] header is not managed by the transport. To activate extensions for a call, pass the
 * header in [ClientCallContext.headers]; it is forwarded as is.
 *
 * @property agentInterface The interface of the agent this transport sends requests to.
 * @throws IllegalArgumentException If the [agentInterface] binding is not [TransportProtocol.JSONRPC] or its protocol
 * version is not 1.x.
 */
public abstract class JsonRpcClientTransport(
    public val agentInterface: AgentInterface,
) : ClientTransport {
    init {
        require(agentInterface.protocolBinding == TransportProtocol.JSONRPC) {
            "A JSON-RPC transport requires a JSONRPC interface, but got '${agentInterface.protocolBinding.value}': " +
                "${agentInterface.url}"
        }
        require(hasMajorVersion(agentInterface.protocolVersion, major = 1)) {
            "A JSON-RPC transport requires an interface with protocol version 1.x, " +
                "but got '${agentInterface.protocolVersion}': ${agentInterface.url}"
        }
    }

    /**
     * Sends [request] and returns the corresponding response.
     */
    protected abstract suspend fun request(
        request: JsonRpcRequest,
        ctx: ClientCallContext,
    ): JsonRpcResponse

    /**
     * Sends [request] and returns the corresponding response stream.
     */
    protected abstract fun requestStreaming(
        request: JsonRpcRequest,
        ctx: ClientCallContext,
    ): Flow<JsonRpcResponse>

    /**
     * Converts a generic [request] to a [JsonRpcRequest] with a random string id.
     *
     * Override to customize the conversion, e.g. the request id generation.
     *
     * @param request The request to convert.
     * @param serializer The serializer for [request].
     * @param method The A2A method the request is sent to.
     */
    @OptIn(ExperimentalUuidApi::class)
    protected open fun <T> toJsonRpcRequest(
        request: T,
        serializer: KSerializer<T>,
        method: A2AMethod,
    ): JsonRpcRequest {
        return JsonRpcRequest(
            id = RequestId.StringId(Uuid.random().toString()),
            method = method.value,
            params = A2AJson.encodeToJsonElement(serializer, request),
            jsonrpc = JSONRPC_VERSION,
        )
    }

    /**
     * Converts a [response] to the generic response type [T].
     *
     * Override to customize the conversion, e.g. the error handling. snake_case keys in the `result` are accepted as
     * well.
     *
     * @param response The response to convert.
     * @param serializer The serializer for the generic response.
     * @throws A2AException If the server returned an error, i.e. [response] is a [JsonRpcErrorResponse].
     * @throws SerializationException If the `result` cannot be decoded to [T].
     */
    @OptIn(InternalA2AApi::class)
    protected open fun <T> toResponse(
        response: JsonRpcResponse,
        serializer: KSerializer<T>,
    ): T {
        return when (response) {
            is JsonRpcSuccessResponse ->
                A2AJson.decodeFromJsonElement(serializer, SnakeCaseKeyNormalizer.normalize(response.result))

            is JsonRpcErrorResponse -> response.error.let {
                throw A2AException.create(it.message, it.code, toErrorDetails(it.data))
            }
        }
    }

    /**
     * Converts the JSON-RPC error `data` to [A2AException.details].
     *
     * Malformed `data` must not prevent the typed [A2AException] from being thrown, so decoding is lenient:
     * - an array is decoded entry by entry;
     * - a single object is treated as a one-element array;
     * - absent `data` or any other value yields no details;
     * - entries that are not objects with a string `@type` are dropped;
     * - [ErrorInfo] and [BadRequest] entries are decoded with snake_case keys accepted, and those that fail to decode
     *   are kept as [GenericErrorData] with the entry as received;
     * - entries of any other `@type` are kept as [GenericErrorData] with the entry as received, keys unchanged.
     *
     * @param data The `data` member of the JSON-RPC error object.
     */
    @OptIn(InternalA2AApi::class)
    protected open fun toErrorDetails(data: JsonElement): List<ErrorData> {
        val entries = when (data) {
            is JsonArray -> data
            is JsonObject -> listOf(data)
            else -> emptyList()
        }

        return entries.mapNotNull { entry ->
            val jsonObject = entry as? JsonObject ?: return@mapNotNull null
            val type = (jsonObject[ErrorData.TYPE_KEY] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
                ?: return@mapNotNull null

            // The keys of an unknown entry are the sender's data, so it is kept as received
            if (type !in KNOWN_ERROR_DATA_TYPES) return@mapNotNull GenericErrorData(raw = jsonObject, type = type)

            try {
                A2AJson.decodeFromJsonElement(ErrorData.serializer(), SnakeCaseKeyNormalizer.normalize(jsonObject))
            } catch (_: SerializationException) {
                GenericErrorData(raw = jsonObject, type = type)
            }
        }
    }

    /**
     * Sends a request with [toJsonRpcRequest], and converts the response with [toResponse].
     *
     * Failures are reported as [ClientTransport] requires.
     */
    protected suspend inline fun <reified TRequest : Request, reified TResponse> request(
        method: A2AMethod,
        request: TRequest,
        ctx: ClientCallContext
    ): TResponse = wrapClientFailures {
        val jsonrpcRequest = toJsonRpcRequest(request.withInterfaceTenant(), serializer<TRequest>(), method)
        val jsonrpcResponse = request(jsonrpcRequest, ctx.withInterfaceVersion())

        toResponse(jsonrpcResponse, serializer<TResponse>())
    }

    /**
     * Sends a streaming request with [toJsonRpcRequest], and converts each response with [toResponse].
     *
     * Failures are reported as [ClientTransport] requires; exceptions thrown by the collector are rethrown unchanged.
     */
    protected inline fun <reified TRequest : Request, reified TResponse> requestStreaming(
        method: A2AMethod,
        request: TRequest,
        ctx: ClientCallContext
    ): Flow<TResponse> {
        val jsonrpcResponse = wrapClientFailures {
            requestStreaming(
                toJsonRpcRequest(request.withInterfaceTenant(), serializer<TRequest>(), method),
                ctx.withInterfaceVersion()
            )
        }

        return jsonrpcResponse
            .map { toResponse(it, serializer<TResponse>()) }
            .catch { throw it.toClientFailure() }
    }

    /**
     * Returns this request with the [AgentInterface.tenant] set, unless the request has a non-blank tenant.
     */
    @PublishedApi
    @Suppress("UNCHECKED_CAST")
    internal fun <T : Request> T.withInterfaceTenant(): T {
        val tenant = agentInterface.tenant?.takeIf { it.isNotBlank() }

        if (tenant == null || !this.tenant.isNullOrBlank()) return this

        // Exhaustive: adding a request type fails the build here
        return when (this) {
            is SendMessageRequest -> copy(tenant = tenant)
            is GetTaskRequest -> copy(tenant = tenant)
            is ListTasksRequest -> copy(tenant = tenant)
            is CancelTaskRequest -> copy(tenant = tenant)
            is SubscribeToTaskRequest -> copy(tenant = tenant)
            is TaskPushNotificationConfig -> copy(tenant = tenant)
            is GetTaskPushNotificationConfigRequest -> copy(tenant = tenant)
            is ListTaskPushNotificationConfigsRequest -> copy(tenant = tenant)
            is DeleteTaskPushNotificationConfigRequest -> copy(tenant = tenant)
            is GetExtendedAgentCardRequest -> copy(tenant = tenant)
        } as T
    }

    /**
     * Returns this context with the [A2AHeaders.A2A_VERSION] header set to [AgentInterface.protocolVersion], unless
     * the context already has the header.
     */
    @PublishedApi
    internal fun ClientCallContext.withInterfaceVersion(): ClientCallContext {
        if (headers.keys.any { it.equals(A2AHeaders.A2A_VERSION, ignoreCase = true) }) return this

        return copy(headers = headers + (A2AHeaders.A2A_VERSION to listOf(agentInterface.protocolVersion)))
    }

    @PublishedApi
    internal inline fun <T> wrapClientFailures(block: () -> T): T =
        try {
            block()
        } catch (e: Exception) {
            throw e.toClientFailure()
        }

    /**
     * Wraps this failure in [A2AClientException], unless it already is one, an [A2AException], a
     * [CancellationException] or an [Error].
     */
    @PublishedApi
    internal fun Throwable.toClientFailure(): Throwable = when (this) {
        is A2AException, is A2AClientException, is CancellationException -> this
        is Exception -> A2AClientException(toString(), this)
        else -> this
    }

    override suspend fun getExtendedAgentCard(
        request: GetExtendedAgentCardRequest,
        ctx: ClientCallContext
    ): AgentCard = request(A2AMethod.GetExtendedAgentCard, request, ctx)

    override suspend fun sendMessage(
        request: SendMessageRequest,
        ctx: ClientCallContext
    ): ResponseEvent = request(A2AMethod.SendMessage, request, ctx)

    override fun sendMessageStreaming(
        request: SendMessageRequest,
        ctx: ClientCallContext
    ): Flow<Event> = requestStreaming(A2AMethod.SendMessageStreaming, request, ctx)

    override suspend fun getTask(
        request: GetTaskRequest,
        ctx: ClientCallContext
    ): Task = request(A2AMethod.GetTask, request, ctx)

    override suspend fun listTasks(
        request: ListTasksRequest,
        ctx: ClientCallContext
    ): ListTasksResponse = request(A2AMethod.ListTasks, request, ctx)

    override suspend fun cancelTask(
        request: CancelTaskRequest,
        ctx: ClientCallContext
    ): Task = request(A2AMethod.CancelTask, request, ctx)

    override fun subscribeToTask(
        request: SubscribeToTaskRequest,
        ctx: ClientCallContext
    ): Flow<Event> = requestStreaming(A2AMethod.SubscribeToTask, request, ctx)

    override suspend fun createTaskPushNotificationConfig(
        request: TaskPushNotificationConfig,
        ctx: ClientCallContext
    ): TaskPushNotificationConfig = request(A2AMethod.CreateTaskPushNotificationConfig, request, ctx)

    override suspend fun getTaskPushNotificationConfig(
        request: GetTaskPushNotificationConfigRequest,
        ctx: ClientCallContext
    ): TaskPushNotificationConfig = request(A2AMethod.GetTaskPushNotificationConfig, request, ctx)

    override suspend fun listTaskPushNotificationConfigs(
        request: ListTaskPushNotificationConfigsRequest,
        ctx: ClientCallContext
    ): ListTaskPushNotificationConfigsResponse = request(A2AMethod.ListTaskPushNotificationConfigs, request, ctx)

    override suspend fun deleteTaskPushNotificationConfig(
        request: DeleteTaskPushNotificationConfigRequest,
        ctx: ClientCallContext
    ) {
        request<DeleteTaskPushNotificationConfigRequest, Unit?>(A2AMethod.DeleteTaskPushNotificationConfig, request, ctx)
    }
}

/**
 * The `@type`s decoded into their [ErrorData] classes; entries of other types are kept as [GenericErrorData].
 */
private val KNOWN_ERROR_DATA_TYPES: Set<String> = setOf(ErrorInfo.TYPE, BadRequest.TYPE)
