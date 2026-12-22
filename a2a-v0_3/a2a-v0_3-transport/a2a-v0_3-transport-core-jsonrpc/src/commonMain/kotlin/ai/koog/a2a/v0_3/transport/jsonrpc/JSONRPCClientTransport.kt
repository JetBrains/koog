package ai.koog.a2a.v0_3.transport.jsonrpc

import ai.koog.a2a.v0_3.exceptions.A2AException
import ai.koog.a2a.v0_3.exceptions.createA2AException
import ai.koog.a2a.v0_3.model.AgentCard
import ai.koog.a2a.v0_3.model.CommunicationEvent
import ai.koog.a2a.v0_3.model.Event
import ai.koog.a2a.v0_3.model.MessageSendParams
import ai.koog.a2a.v0_3.model.Task
import ai.koog.a2a.v0_3.model.TaskIdParams
import ai.koog.a2a.v0_3.model.TaskPushNotificationConfig
import ai.koog.a2a.v0_3.model.TaskPushNotificationConfigParams
import ai.koog.a2a.v0_3.model.TaskQueryParams
import ai.koog.a2a.v0_3.transport.ClientCallContext
import ai.koog.a2a.v0_3.transport.ClientTransport
import ai.koog.a2a.v0_3.transport.Request
import ai.koog.a2a.v0_3.transport.RequestId
import ai.koog.a2a.v0_3.transport.Response
import ai.koog.a2a.v0_3.transport.jsonrpc.model.JSONRPCError
import ai.koog.a2a.v0_3.transport.jsonrpc.model.JSONRPCErrorResponse
import ai.koog.a2a.v0_3.transport.jsonrpc.model.JSONRPCJson
import ai.koog.a2a.v0_3.transport.jsonrpc.model.JSONRPCRequest
import ai.koog.a2a.v0_3.transport.jsonrpc.model.JSONRPCResponse
import ai.koog.a2a.v0_3.transport.jsonrpc.model.JSONRPCSuccessResponse
import ai.koog.a2a.v0_3.transport.jsonrpc.model.JSONRPC_VERSION
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

/**
 * Abstract transport implementation for JSON-RPC-based client communication.
 * Handles sending JSON-RPC requests, processing responses, and mapping them to expected types.
 */
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public abstract class JSONRPCClientTransport : ClientTransport {
    /**
     * Sends a JSON-RPC request and returns the corresponding response.
     */
    protected abstract suspend fun request(
        request: JSONRPCRequest,
        ctx: ClientCallContext,
    ): JSONRPCResponse

    /**
     * Sends a JSON-RPC request and returns the corresponding response stream.
     */
    protected abstract fun requestStreaming(
        request: JSONRPCRequest,
        ctx: ClientCallContext,
    ): Flow<JSONRPCResponse>

    /**
     * Convert generic [Request] to [JSONRPCRequest].
     */
    protected inline fun <reified T> Request<T>.toJSONRPCRequest(method: A2AMethod): JSONRPCRequest {
        return JSONRPCRequest(
            id = id,
            method = method.value,
            params = JSONRPCJson.encodeToJsonElement<T>(data),
            jsonrpc = JSONRPC_VERSION,
        )
    }

    /**
     * Convert [JSONRPCResponse] to generic [Response].
     *
     * @throws A2AException if server returned an error.
     */
    protected inline fun <reified T> JSONRPCResponse.toResponse(): Response<T> {
        return when (this) {
            is JSONRPCSuccessResponse -> Response(
                id = id,
                data = JSONRPCJson.decodeFromJsonElement(result),
            )

            is JSONRPCErrorResponse -> {
                throw error.toA2AException(id)
            }
        }
    }

    protected fun JSONRPCError.toA2AException(id: RequestId?): A2AException {
        return createA2AException(message, code, id)
    }

    /**
     * Generic request processing.
     */
    protected suspend inline fun <reified TRequest, reified TResponse> request(
        method: A2AMethod,
        request: Request<TRequest>,
        ctx: ClientCallContext
    ): Response<TResponse> {
        val jsonrpcRequest = request.toJSONRPCRequest(method)
        val jsonrpcResponse = request(jsonrpcRequest, ctx)

        return jsonrpcResponse.toResponse<TResponse>()
    }

    /**
     * Generic streaming request processing.
     */
    protected inline fun <reified TRequest, reified TResponse> requestStreaming(
        method: A2AMethod,
        request: Request<TRequest>,
        ctx: ClientCallContext
    ): Flow<Response<TResponse>> {
        val jsonrpcRequest = request.toJSONRPCRequest(method)
        val jsonrpcResponse = requestStreaming(jsonrpcRequest, ctx)

        return jsonrpcResponse
            .map { it.toResponse<TResponse>() }
            .onCompletion { thr ->
                // Do not let wrap A2A exceptions, propagate them directly
                if (thr?.cause is A2AException) {
                    throw thr.cause!!
                }
            }
    }

    override suspend fun getAuthenticatedExtendedAgentCard(
        request: Request<Nothing?>,
        ctx: ClientCallContext
    ): Response<AgentCard> =
        request(A2AMethod.GetAuthenticatedExtendedAgentCard, request, ctx)

    override suspend fun sendMessage(
        request: Request<MessageSendParams>,
        ctx: ClientCallContext
    ): Response<CommunicationEvent> =
        request(A2AMethod.SendMessage, request, ctx)

    override fun sendMessageStreaming(
        request: Request<MessageSendParams>,
        ctx: ClientCallContext
    ): Flow<Response<Event>> =
        requestStreaming(A2AMethod.SendMessageStreaming, request, ctx)

    override suspend fun getTask(
        request: Request<TaskQueryParams>,
        ctx: ClientCallContext
    ): Response<Task> =
        request(A2AMethod.GetTask, request, ctx)

    override suspend fun cancelTask(
        request: Request<TaskIdParams>,
        ctx: ClientCallContext
    ): Response<Task> =
        request(A2AMethod.CancelTask, request, ctx)

    override fun resubscribeTask(
        request: Request<TaskIdParams>,
        ctx: ClientCallContext
    ): Flow<Response<Event>> =
        requestStreaming(A2AMethod.ResubscribeTask, request, ctx)

    override suspend fun setTaskPushNotificationConfig(
        request: Request<TaskPushNotificationConfig>,
        ctx: ClientCallContext
    ): Response<TaskPushNotificationConfig> =
        request(A2AMethod.SetTaskPushNotificationConfig, request, ctx)

    override suspend fun getTaskPushNotificationConfig(
        request: Request<TaskPushNotificationConfigParams>,
        ctx: ClientCallContext
    ): Response<TaskPushNotificationConfig> =
        request(A2AMethod.GetTaskPushNotificationConfig, request, ctx)

    override suspend fun listTaskPushNotificationConfig(
        request: Request<TaskIdParams>,
        ctx: ClientCallContext
    ): Response<List<TaskPushNotificationConfig>> =
        request(A2AMethod.ListTaskPushNotificationConfig, request, ctx)

    override suspend fun deleteTaskPushNotificationConfig(
        request: Request<TaskPushNotificationConfigParams>,
        ctx: ClientCallContext
    ): Response<Nothing?> =
        request(A2AMethod.DeleteTaskPushNotificationConfig, request, ctx)
}
