package ai.koog.a2a.transport.jsonrpc

import ai.koog.a2a.annotations.InternalA2AApi
import ai.koog.a2a.consts.A2AVersions
import ai.koog.a2a.exceptions.A2AException
import ai.koog.a2a.exceptions.A2AInternalErrorException
import ai.koog.a2a.exceptions.A2AInvalidParamsException
import ai.koog.a2a.exceptions.A2AInvalidRequestException
import ai.koog.a2a.exceptions.A2AMethodNotFoundException
import ai.koog.a2a.exceptions.A2AParseException
import ai.koog.a2a.exceptions.A2AVersionNotSupportedException
import ai.koog.a2a.exceptions.ErrorData
import ai.koog.a2a.exceptions.ErrorInfo
import ai.koog.a2a.model.Request
import ai.koog.a2a.transport.A2AMethod
import ai.koog.a2a.transport.RequestHandler
import ai.koog.a2a.transport.ServerCallContext
import ai.koog.a2a.transport.ServerTransport
import ai.koog.a2a.transport.jsonrpc.model.JSONRPCError
import ai.koog.a2a.transport.jsonrpc.model.JSONRPCErrorResponse
import ai.koog.a2a.transport.jsonrpc.model.JSONRPCRequest
import ai.koog.a2a.transport.jsonrpc.model.JSONRPCResponse
import ai.koog.a2a.transport.jsonrpc.model.JSONRPCSuccessResponse
import ai.koog.a2a.transport.jsonrpc.model.JSONRPC_VERSION
import ai.koog.a2a.transport.jsonrpc.model.RequestId
import ai.koog.a2a.transport.jsonrpc.serialization.JSONRPCJson
import ai.koog.a2a.transport.jsonrpc.serialization.SnakeCaseKeyNormalizer
import ai.koog.a2a.validation.requireSupportedVersion
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.produceIn
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.serializer

/**
 * Base [ServerTransport] for JSON-RPC: parses raw JSON-RPC requests, dispatches them to the [requestHandler], and
 * reports errors as the A2A specification requires.
 *
 * [handleRequest] is the entry point for a raw request. Every request is checked against [supportedVersions] before
 * it is dispatched, see [checkVersion].
 *
 * ### Request envelope
 *
 * A request must be a JSON object with `"jsonrpc": "2.0"`, a string `method`, and a string or integer `id`. A body
 * that is not valid JSON is answered with a parse error (-32700); any other malformed envelope is answered with
 * Invalid Request (-32600).
 *
 * Notifications (requests without an `id`) and requests with `"id": null` are rejected with Invalid Request, although
 * JSON-RPC 2.0 allows them, because every A2A method returns a result. Batches are not supported.
 *
 * @param supportedVersions The A2A protocol versions accepted in the `A2A-Version` header, compared by `Major.Minor`.
 * A missing or empty header is treated as version `0.3`, so it is rejected unless `0.3` is added here, which does not
 * make the SDK understand the 0.3 protocol.
 */
public open class JSONRPCServerTransport(
    override val requestHandler: RequestHandler,
    protected val supportedVersions: Set<String> = A2AVersions.SUPPORTED_VERSIONS,
) : ServerTransport {
    private companion object {
        private val logger = KotlinLogging.logger {}
    }

    /**
     * Handles a raw JSON-RPC request payload.
     *
     * The request goes through these steps:
     * - the JSON is parsed and the A2A method is resolved;
     * - [ServerCallContext.tenant] is set from the `tenant` string of the request params; without one, the tenant of
     *   [ctx] is kept;
     * - [customizeCallContext] is applied;
     * - the requested protocol version is checked with [checkVersion];
     * - the request is dispatched to [onRequest] for non-streaming methods, or to [onRequestStreaming] for streaming
     *   ones.
     *
     * @param requestRaw The raw request body.
     * @param ctx The server call context of this request.
     * @param respond Responds with a single non-streaming response. Also used for a streaming method that fails before
     * its first event.
     * @param respondStreaming Responds with a streaming response. The flow must be collected, either within the lambda
     * or after it returns: this function returns only once the stream is consumed or its collection is cancelled.
     * @param customizeCallContext Customizes [ctx] once the request is parsed and its tenant is set, before the
     * version is checked. The returned context, tenant included, is passed to the [requestHandler] as is. Not called
     * if the request cannot be parsed. An exception thrown here is answered like an error raised by the
     * [requestHandler]: an [A2AException] keeps its error code, any other exception becomes an internal error, and
     * the response carries the request id. Defaults to returning [ctx] unchanged.
     */
    public suspend fun handleRequest(
        requestRaw: String,
        ctx: ServerCallContext,
        respond: suspend (JSONRPCResponse) -> Unit,
        respondStreaming: suspend (Flow<JSONRPCResponse>) -> Unit,
        customizeCallContext: suspend (ServerCallContext) -> ServerCallContext = { it },
    ) {
        // First step - parse the JSON request
        val jsonRequest = try {
            parseJsonRequest(requestRaw)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            respond(toJSONRPCErrorResponse(e))
            return
        }

        // Second step - parse the JSON-RPC request from JSON
        val jsonRpcRequest = try {
            parseJSONRPCRequest(jsonRequest)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            respond(toJSONRPCErrorResponse(e, jsonRequest.requestId))
            return
        }

        try {
            val callCtx = customizeCallContext(ctx.copy(tenant = requestTenant(jsonRpcRequest.request) ?: ctx.tenant))

            // Applies to all methods; for streaming ones the error is still a plain response, as no stream is open yet
            checkVersion(callCtx)

            if (jsonRpcRequest.a2aMethod.streaming) {
                respondStreamingOrError(onRequestStreaming(jsonRpcRequest.request, callCtx), respond, respondStreaming)
            } else {
                respond(onRequest(jsonRpcRequest.request, callCtx))
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            respond(toJSONRPCErrorResponse(e, jsonRequest.requestId))
        }
    }

    /**
     * Returns the `tenant` of the params of [request], or `null` if it is absent or not a string.
     */
    private fun requestTenant(request: JSONRPCRequest): String? =
        // Read before the params are decoded, so that customizeCallContext sees it; a malformed value fails on decoding.
        ((request.params as? JsonObject)?.get("tenant") as? JsonPrimitive)?.takeIf { it.isString }?.content

    /**
     * Checks that the protocol version requested by the client, [ServerCallContext.requestedVersion], is one of the
     * [supportedVersions]. Called for every request after its method is resolved.
     *
     * @throws A2AVersionNotSupportedException If the requested version is not supported.
     */
    protected open fun checkVersion(ctx: ServerCallContext) {
        requireSupportedVersion(ctx.requestedVersion, supportedVersions)
    }

    /**
     * Responds to a streaming request.
     *
     * An error raised before the first stream event is sent with [respond] as a plain JSON-RPC response, so no stream is
     * opened for it. Errors raised after the first event are sent as the last stream event.
     */
    private suspend fun respondStreamingOrError(
        responses: Flow<JSONRPCResponse>,
        respond: suspend (JSONRPCResponse) -> Unit,
        respondStreaming: suspend (Flow<JSONRPCResponse>) -> Unit,
    ): Unit = coroutineScope {
        val events = responses.buffer(Channel.RENDEZVOUS).produceIn(this)

        try {
            val first = events.receiveCatching()
            first.exceptionOrNull()?.let { throw it }

            when (val firstResponse = first.getOrNull()) {
                is JSONRPCErrorResponse -> respond(firstResponse)

                null -> respondStreaming(emptyFlow())

                /*
                 * The stream can still be collected after respondStreaming returns (e.g. by Ktor's test engine),
                 * so the events channel is not cancelled here; emitAll cancels it if the collection stops early.
                 */
                else -> respondStreaming(
                    flow {
                        emit(firstResponse)
                        emitAll(events)
                    }
                )
            }
        } catch (e: Throwable) {
            events.cancel()
            throw e
        }
    }

    /**
     * Handles a non-streaming JSON-RPC request and returns the corresponding response.
     *
     * Exceptions are converted to a [JSONRPCErrorResponse]; all non-[A2AException]s become [A2AInternalErrorException].
     */
    @OptIn(InternalA2AApi::class)
    protected open suspend fun onRequest(
        request: JSONRPCRequest,
        ctx: ServerCallContext,
    ): JSONRPCResponse {
        return try {
            when (request.method) {
                A2AMethod.GetExtendedAgentCard.value ->
                    onRequest(request, ctx, requestHandler::onGetExtendedAgentCard)

                A2AMethod.SendMessage.value ->
                    onRequest(request, ctx, requestHandler::onSendMessage)

                A2AMethod.GetTask.value ->
                    onRequest(request, ctx, requestHandler::onGetTask)

                A2AMethod.ListTasks.value ->
                    onRequest(request, ctx, requestHandler::onListTasks)

                A2AMethod.CancelTask.value ->
                    onRequest(request, ctx, requestHandler::onCancelTask)

                A2AMethod.CreateTaskPushNotificationConfig.value ->
                    onRequest(request, ctx, requestHandler::onCreateTaskPushNotificationConfig)

                A2AMethod.GetTaskPushNotificationConfig.value ->
                    onRequest(request, ctx, requestHandler::onGetTaskPushNotificationConfig)

                A2AMethod.ListTaskPushNotificationConfigs.value ->
                    onRequest(request, ctx, requestHandler::onListTaskPushNotificationConfigs)

                A2AMethod.DeleteTaskPushNotificationConfig.value ->
                    onRequest(request, ctx, requestHandler::onDeleteTaskPushNotificationConfig)

                else ->
                    throw A2AMethodNotFoundException("Non-streaming method not found: ${request.method}")
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            toJSONRPCErrorResponse(e, request.id)
        }
    }

    /**
     * Handles a streaming JSON-RPC request and returns the corresponding response stream.
     *
     * The first exception is converted to a [JSONRPCErrorResponse], as in [onRequest], and terminates the flow.
     */
    protected open fun onRequestStreaming(
        request: JSONRPCRequest,
        ctx: ServerCallContext,
    ): Flow<JSONRPCResponse> {
        return when (request.method) {
            A2AMethod.SendMessageStreaming.value ->
                onRequestStreaming(request, ctx, requestHandler::onSendMessageStreaming)

            A2AMethod.SubscribeToTask.value ->
                onRequestStreaming(request, ctx, requestHandler::onSubscribeToTask)

            else ->
                flow { throw A2AMethodNotFoundException("Streaming method not found: ${request.method}") }
        }
            .map { it as JSONRPCResponse }
            .catch { thr ->
                when (thr) {
                    is CancellationException -> throw thr
                    is Exception -> emit(toJSONRPCErrorResponse(thr, request.id))
                    else -> throw thr
                }
            }
    }

    /**
     * Decodes the params of [request] and passes them to [action] with [ctx].
     */
    protected suspend inline fun <reified TRequest : Request, reified TResponse> onRequest(
        request: JSONRPCRequest,
        ctx: ServerCallContext,
        action: suspend (TRequest, ServerCallContext) -> TResponse,
    ): JSONRPCSuccessResponse {
        val deserializedRequest = toRequest(request, serializer<TRequest>())
        val response = action(deserializedRequest, ctx)

        return toJSONRPCSuccessResponse(response, serializer<TResponse>(), request.id)
    }

    /**
     * Decodes the params of [request] and passes them to [action] with [ctx].
     */
    protected inline fun <reified TRequest : Request, reified TResponse> onRequestStreaming(
        request: JSONRPCRequest,
        ctx: ServerCallContext,
        action: (TRequest, ServerCallContext) -> Flow<TResponse>,
    ): Flow<JSONRPCSuccessResponse> {
        val deserializedRequest = toRequest(request, serializer<TRequest>())
        val response = action(deserializedRequest, ctx)

        return response.map { toJSONRPCSuccessResponse(it, serializer<TResponse>(), request.id) }
    }

    /**
     * Converts the params of [request] to the request type [T].
     *
     * Missing params are treated as an empty object, so requests without required fields (e.g.
     * [ai.koog.a2a.model.GetExtendedAgentCardRequest]) can omit them. snake_case keys are accepted as well.
     *
     * @param request The request to convert.
     * @param serializer The serializer for the request params.
     * @throws A2AInvalidParamsException If the params cannot be parsed to [T].
     */
    protected open fun <T> toRequest(
        request: JSONRPCRequest,
        serializer: KSerializer<T>,
    ): T {
        val params = request.params.takeIf { it !is JsonNull } ?: JsonObject(emptyMap())

        return try {
            JSONRPCJson.decodeFromJsonElement(serializer, SnakeCaseKeyNormalizer.normalize(params))
        } catch (e: SerializationException) {
            throw A2AInvalidParamsException("Cannot parse request params:\n${e.message}")
        }
    }

    /**
     * Converts a generic [response] to a [JSONRPCSuccessResponse].
     *
     * Override to customize the serialization of the response.
     *
     * @param response The response to convert.
     * @param serializer The serializer for [response].
     * @param requestId The ID of the request being answered.
     */
    protected open fun <T> toJSONRPCSuccessResponse(
        response: T,
        serializer: KSerializer<T>,
        requestId: RequestId,
    ): JSONRPCSuccessResponse {
        return JSONRPCSuccessResponse(
            id = requestId,
            result = JSONRPCJson.encodeToJsonElement(serializer, response),
            jsonrpc = JSONRPC_VERSION,
        )
    }

    /**
     * Converts [e] to a [JSONRPCErrorResponse], mapping all non-[A2AException]s to [A2AInternalErrorException].
     *
     * An [A2AException] keeps its own message. For any other exception the client gets only the fixed message
     * `Internal error`; the exception itself is logged, never sent.
     *
     * @param e The exception to convert.
     * @param requestId The ID of the request being answered, `null` if it is unknown.
     * @throws CancellationException If [e] is one.
     */
    protected open fun toJSONRPCErrorResponse(
        e: Exception,
        requestId: RequestId? = null
    ): JSONRPCErrorResponse {
        val a2aException: A2AException = when (e) {
            is A2AException -> e

            is CancellationException -> throw e

            else -> {
                logger.warn(e) { "Non-A2A exception was detected when responding to request [requestId=$requestId]" }
                A2AInternalErrorException("Internal error")
            }
        }

        return JSONRPCErrorResponse(
            id = requestId,
            error = JSONRPCError(
                code = a2aException.errorCode,
                message = a2aException.message,
                data = JSONRPCJson.encodeToJsonElement(
                    ListSerializer(ErrorData.serializer()),
                    toErrorData(a2aException)
                )
            ),
            jsonrpc = JSONRPC_VERSION,
        )
    }

    /**
     * Builds the `data` array entries of the error response from [A2AException.details].
     *
     * For A2A-specific errors, i.e. those with an [A2AException.reason], a leading [ErrorInfo] with that reason and
     * the `a2a-protocol.org` domain is added, unless the details already contain an [ErrorInfo],
     * [as per A2A spec](https://a2a-protocol.org/v1.0.1/specification/#95-error-handling).
     *
     * @param e The exception to build the error data for.
     */
    protected open fun toErrorData(e: A2AException): List<ErrorData> {
        val reason = e.reason

        return if (reason != null && e.details.none { it is ErrorInfo }) {
            listOf(ErrorInfo(reason = reason)) + e.details
        } else {
            e.details
        }
    }

    /**
     * The result of the first parsing step: the JSON body and the request ID.
     */
    protected class ParsedJsonRequest(
        public val body: JsonObject,
        public val requestId: RequestId?,
    )

    /**
     * The result of the second parsing step: the JSON-RPC request and the A2A method.
     */
    protected class ParsedJSONRPCRequest(
        public val request: JSONRPCRequest,
        public val a2aMethod: A2AMethod,
    )

    /**
     * The first parsing step: parses the JSON body and the request ID.
     *
     * @throws A2AParseException If the body is not valid JSON.
     * @throws A2AInvalidRequestException If the body is not a JSON object (a batch is reported as unsupported), or the
     * `id` is not a string or an integer, `null` included.
     */
    protected fun parseJsonRequest(raw: String): ParsedJsonRequest {
        val jsonBody: JsonElement = try {
            JSONRPCJson.decodeFromString<JsonElement>(raw)
        } catch (e: SerializationException) {
            throw A2AParseException("Cannot parse request body to JSON:\n${e.message}")
        }

        val jsonObject = when (jsonBody) {
            is JsonObject -> jsonBody
            is JsonArray -> throw A2AInvalidRequestException("Batch requests are not supported")
            else -> throw A2AInvalidRequestException("The request must be a JSON object")
        }

        // According to A2A TCK, need to parse id early to reply with provided id in error messages
        val id = jsonObject["id"]?.let {
            try {
                JSONRPCJson.decodeFromJsonElement<RequestId>(it)
            } catch (e: SerializationException) {
                throw A2AInvalidRequestException("Cannot parse request id to JSON-RPC id:\n${e.message}")
            }
        }

        return ParsedJsonRequest(jsonObject, id)
    }

    /**
     * The second parsing step: validates the request envelope, then resolves the A2A method and reads the params.
     *
     * The envelope is validated in this order: `jsonrpc`, `id`, `method`. A malformed envelope is reported before the
     * method is looked up.
     *
     * @throws A2AInvalidRequestException If `jsonrpc` is not the string `2.0`, the `id` is missing, the `method` is not
     * a string, or the `params` are a scalar.
     * @throws A2AMethodNotFoundException If the method is unknown.
     * @throws A2AInvalidParamsException If the params are `null` or an array, or an object with an empty parameter name.
     */
    protected fun parseJSONRPCRequest(jsonRequest: ParsedJsonRequest): ParsedJSONRPCRequest {
        val body = jsonRequest.body

        val jsonrpc = (body["jsonrpc"] as? JsonPrimitive)
            ?.takeIf { it.isString && it.content == JSONRPC_VERSION }
            ?.content
            ?: throw A2AInvalidRequestException("Unsupported JSON-RPC version")

        val id = jsonRequest.requestId ?: throw A2AInvalidRequestException("No id parameter")

        val methodName = (body["method"] as? JsonPrimitive)
            ?.takeIf { it.isString }
            ?.content
            ?: throw A2AInvalidRequestException("The method must be a string")

        val a2aMethod = A2AMethod.entries.find { it.value == methodName }
            ?: throw A2AMethodNotFoundException("Method not found: $methodName")

        val params = when (val element = body["params"]) {
            null -> JsonNull

            is JsonObject -> element.also {
                // According to A2A TCK, empty parameter names are not allowed
                if (it.keys.any { name -> name.isEmpty() }) {
                    throw A2AInvalidParamsException("Empty parameter names are not allowed")
                }
            }

            // JSON-RPC requires structured params; A2A uses named ones, so an array or null is invalid params
            is JsonArray, is JsonNull -> throw A2AInvalidParamsException("The request params must be a JSON object")

            else -> throw A2AInvalidRequestException("The request params must be a structured value")
        }

        val jsonrpcBody = JSONRPCRequest(
            id = id,
            method = a2aMethod.value,
            params = params,
            jsonrpc = jsonrpc,
        )

        return ParsedJSONRPCRequest(jsonrpcBody, a2aMethod)
    }
}
