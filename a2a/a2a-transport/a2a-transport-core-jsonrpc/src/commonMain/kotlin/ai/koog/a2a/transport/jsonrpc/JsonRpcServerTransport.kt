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
import ai.koog.a2a.exceptions.GenericErrorData
import ai.koog.a2a.model.Request
import ai.koog.a2a.serialization.A2AJson
import ai.koog.a2a.serialization.SnakeCaseKeyNormalizer
import ai.koog.a2a.transport.A2AMethod
import ai.koog.a2a.transport.RequestHandler
import ai.koog.a2a.transport.ServerCallContext
import ai.koog.a2a.transport.ServerTransport
import ai.koog.a2a.transport.jsonrpc.model.JSONRPC_VERSION
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcError
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcErrorResponse
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcRequest
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcResponse
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcSuccessResponse
import ai.koog.a2a.transport.jsonrpc.model.RequestId
import ai.koog.a2a.validation.requireSupportedVersion
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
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
 * [handleRequest] is the entry point for a raw request. Every well-formed request is checked against
 * [supportedVersions] before its method is resolved, so a request of an unsupported version, such as a 0.3 request with
 * a 0.3 method name and no `A2A-Version` header, is answered with Version Not Supported (-32009), see [checkVersion].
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
public open class JsonRpcServerTransport(
    override val requestHandler: RequestHandler,
    protected val supportedVersions: Set<String> = A2AVersions.SUPPORTED_VERSIONS,
) : ServerTransport {
    private companion object {
        private val logger = KotlinLogging.logger {}
    }

    /**
     * Handles a raw JSON-RPC request payload.
     *
     * ### Steps
     *
     * The request goes through these steps:
     * - the body is parsed as JSON and its `id` is read;
     * - the JSON-RPC envelope is validated;
     * - the requested protocol version is checked with [checkVersion];
     * - the A2A method is resolved;
     * - [ServerCallContext.tenant] is set from the request params;
     * - [customizeCallContext] is applied;
     * - the request is dispatched to [onRequest] for non-streaming methods, or to [onRequestStreaming] for streaming
     *   ones.
     *
     * The version is checked after the envelope and before the method. So a malformed request is answered with a parse
     * error or Invalid Request whatever its version, while an unsupported version is reported even if the method is
     * unknown to this server.
     *
     * ### Responding
     *
     * [handleRequest] calls [respond] or [respondStreaming] once per request, after every error of the request has been
     * turned into a JSON-RPC response. Exceptions thrown by [respond] and [respondStreaming] themselves, e.g. a failed
     * write to a disconnected client, are not handled: they propagate to the caller of [handleRequest], which owns the
     * wire and decides what to do, e.g. Ktor answers `500` if nothing was sent yet.
     *
     * @param requestRaw The raw request body.
     * @param ctx The server call context of this request.
     * @param respond Responds with a single non-streaming response. Also used for a streaming method that fails before
     * its first event, see [RequestHandler].
     * @param respondStreaming Responds with a streaming response. Collect the flow inside the lambda, or hand it to a
     * coroutine that collects it concurrently. This function returns only once the stream is consumed or its collection
     * is cancelled, so a flow collected only after it returns is never completed.
     * @param customizeCallContext Customizes [ctx] once its tenant is set. It runs after the version is checked and the
     * method is resolved, so it is not called for requests rejected by those checks. The returned context is passed to
     * the [requestHandler] as is; it is not version-checked again. It is meant to enrich the context, but it can reject
     * a request by throwing: an [A2AException] is answered with its code and details, any other exception as an
     * internal error, and the [requestHandler] is not called. Defaults to returning [ctx] unchanged.
     */
    public suspend fun handleRequest(
        requestRaw: String,
        ctx: ServerCallContext,
        respond: suspend (JsonRpcResponse) -> Unit,
        respondStreaming: suspend (Flow<JsonRpcResponse>) -> Unit,
        customizeCallContext: suspend (ServerCallContext) -> ServerCallContext = { it },
    ) {
        // First step - parse the JSON request
        val jsonRequest = try {
            parseJsonRequest(requestRaw)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            respond(toJsonRpcErrorResponse(e))
            return
        }

        // Second step - validate the JSON-RPC envelope
        val envelope = try {
            parseJsonRpcEnvelope(jsonRequest)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            respond(toJsonRpcErrorResponse(e, jsonRequest.requestId))
            return
        }

        /*
         * Third step - check the protocol version. It goes before the method is resolved: a request of an unsupported
         * version (e.g. a 0.3 `message/send` without the A2A-Version header) must get VersionNotSupported, not Method
         * not found. Streaming methods too get a plain response, as no stream is open.
         */
        try {
            checkVersion(ctx)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            respond(toJsonRpcErrorResponse(e, jsonRequest.requestId))
            return
        }

        // Fourth step - resolve the A2A method and read the params
        val jsonRpcRequest = try {
            parseJsonRpcRequest(envelope)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            respond(toJsonRpcErrorResponse(e, jsonRequest.requestId))
            return
        }

        /*
         * Fifth step - customize the context and call the handler. The response is computed inside the try and sent
         * outside it, so that a failure of respond or respondStreaming is not answered again.
         */
        val tenantCtx = ctx.copy(tenant = requestTenant(jsonRpcRequest.request) ?: ctx.tenant)

        if (jsonRpcRequest.a2aMethod.streaming) {
            val responses = try {
                onRequestStreaming(jsonRpcRequest.request, customizeCallContext(tenantCtx))
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                // An error before the first event, which respondStreamingOrError sends with respond
                flowOf(toJsonRpcErrorResponse(e, jsonRequest.requestId))
            }

            respondStreamingOrError(responses, jsonRequest.requestId, respond, respondStreaming)
        } else {
            val response = try {
                onRequest(jsonRpcRequest.request, customizeCallContext(tenantCtx))
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                toJsonRpcErrorResponse(e, jsonRequest.requestId)
            }

            respond(response)
        }
    }

    /**
     * Returns the `tenant` of the params of [request], or `null` if it is absent or not a string.
     */
    private fun requestTenant(request: JsonRpcRequest): String? =
        // Read before the params are decoded, so that customizeCallContext sees it; a malformed value fails on decoding.
        ((request.params as? JsonObject)?.get("tenant") as? JsonPrimitive)?.takeIf { it.isString }?.content

    /**
     * Checks that the protocol version requested by the client, [ServerCallContext.requestedVersion], is one of the
     * [supportedVersions].
     *
     * Called for every request with a valid JSON-RPC envelope, with the context passed to [handleRequest]: before
     * the method is resolved and the call context is customized.
     *
     * @throws A2AVersionNotSupportedException If the requested version is not supported.
     */
    protected open fun checkVersion(ctx: ServerCallContext) {
        requireSupportedVersion(ctx.requestedVersion, supportedVersions)
    }

    /**
     * Responds to a streaming request, following the streaming rules of [RequestHandler].
     *
     * Waits for the first event, so that an error raised before it is sent with [respond] and no stream is opened.
     */
    private suspend fun respondStreamingOrError(
        responses: Flow<JsonRpcResponse>,
        requestId: RequestId?,
        respond: suspend (JsonRpcResponse) -> Unit,
        respondStreaming: suspend (Flow<JsonRpcResponse>) -> Unit,
    ): Unit = coroutineScope {
        /*
         * An exception that failed the producer would cancel this scope before it could be answered, so the errors of
         * the stream become an error event here. onRequestStreaming already does this; this covers its overrides.
         */
        val events = responses
            .catch { e ->
                if (e !is Exception) throw e

                currentCoroutineContext().ensureActive()
                emit(toJsonRpcErrorResponse(e, requestId))
            }
            .buffer(Channel.RENDEZVOUS)
            .produceIn(this)

        // Fails only with an Error or a cancellation, which propagate
        val first = events.receiveCatching()
        first.exceptionOrNull()?.let { throw it }

        when (val firstResponse = first.getOrNull()) {
            is JsonRpcErrorResponse -> {
                events.cancel()
                respond(firstResponse)
            }

            null -> respondStreaming(emptyFlow())

            /*
             * The stream can still be collected after respondStreaming returns (e.g. by Ktor's test engine),
             * so the events channel is not cancelled here; emitAll cancels it if the collection stops early.
             * It is cancelled if respondStreaming fails, so that the producer does not keep this scope open.
             */
            else -> try {
                respondStreaming(
                    flow {
                        emit(firstResponse)
                        emitAll(events)
                    }
                )
            } catch (e: Throwable) {
                events.cancel()
                throw e
            }
        }
    }

    /**
     * Handles a non-streaming JSON-RPC request and returns the corresponding response.
     *
     * Exceptions are converted to a [JsonRpcErrorResponse] with [toJsonRpcErrorResponse].
     */
    @OptIn(InternalA2AApi::class)
    protected open suspend fun onRequest(
        request: JsonRpcRequest,
        ctx: ServerCallContext,
    ): JsonRpcResponse {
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
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            toJsonRpcErrorResponse(e, request.id)
        }
    }

    /**
     * Handles a streaming JSON-RPC request and returns the corresponding response stream.
     *
     * Exceptions are converted to a [JsonRpcErrorResponse] as in [onRequest]; the first one terminates the flow.
     */
    protected open fun onRequestStreaming(
        request: JsonRpcRequest,
        ctx: ServerCallContext,
    ): Flow<JsonRpcResponse> {
        return when (request.method) {
            A2AMethod.SendMessageStreaming.value ->
                onRequestStreaming(request, ctx, requestHandler::onSendMessageStreaming)

            A2AMethod.SubscribeToTask.value ->
                onRequestStreaming(request, ctx, requestHandler::onSubscribeToTask)

            else ->
                flow { throw A2AMethodNotFoundException("Streaming method not found: ${request.method}") }
        }
            .map { it as JsonRpcResponse }
            .catch { thr ->
                if (thr !is Exception) throw thr

                currentCoroutineContext().ensureActive()
                emit(toJsonRpcErrorResponse(thr, request.id))
            }
    }

    /**
     * Decodes the params of [request] and passes them to [action] with [ctx].
     */
    protected suspend inline fun <reified TRequest : Request, reified TResponse> onRequest(
        request: JsonRpcRequest,
        ctx: ServerCallContext,
        action: suspend (TRequest, ServerCallContext) -> TResponse,
    ): JsonRpcSuccessResponse {
        val deserializedRequest = toRequest(request, serializer<TRequest>())
        val response = action(deserializedRequest, ctx)

        return toJsonRpcSuccessResponse(response, serializer<TResponse>(), request.id)
    }

    /**
     * Decodes the params of [request] and passes them to [action] with [ctx].
     */
    protected inline fun <reified TRequest : Request, reified TResponse> onRequestStreaming(
        request: JsonRpcRequest,
        ctx: ServerCallContext,
        action: (TRequest, ServerCallContext) -> Flow<TResponse>,
    ): Flow<JsonRpcSuccessResponse> {
        val deserializedRequest = toRequest(request, serializer<TRequest>())
        val response = action(deserializedRequest, ctx)

        return response.map { toJsonRpcSuccessResponse(it, serializer<TResponse>(), request.id) }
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
    @OptIn(InternalA2AApi::class)
    protected open fun <T> toRequest(
        request: JsonRpcRequest,
        serializer: KSerializer<T>,
    ): T {
        val params = request.params.takeIf { it !is JsonNull } ?: JsonObject(emptyMap())

        return try {
            A2AJson.decodeFromJsonElement(serializer, SnakeCaseKeyNormalizer.normalize(params))
        } catch (e: SerializationException) {
            throw A2AInvalidParamsException("Cannot parse request params:\n${e.message}")
        }
    }

    /**
     * Converts a generic [response] to a [JsonRpcSuccessResponse].
     *
     * Override to customize the serialization of the response.
     *
     * @param response The response to convert.
     * @param serializer The serializer for [response].
     * @param requestId The ID of the request being answered.
     */
    protected open fun <T> toJsonRpcSuccessResponse(
        response: T,
        serializer: KSerializer<T>,
        requestId: RequestId,
    ): JsonRpcSuccessResponse {
        return JsonRpcSuccessResponse(
            id = requestId,
            result = A2AJson.encodeToJsonElement(serializer, response),
            jsonrpc = JSONRPC_VERSION,
        )
    }

    /**
     * Converts [e] to a [JsonRpcErrorResponse] as [ServerTransport] requires. An exception that is not an
     * [A2AException] is logged here, never sent.
     *
     * A [CancellationException] is converted like any other exception; the caller checks first that the current
     * coroutine is not cancelled, and lets its cancellation propagate.
     *
     * @param e The exception to convert.
     * @param requestId The ID of the request being answered, `null` if it is unknown.
     */
    protected open fun toJsonRpcErrorResponse(
        e: Exception,
        requestId: RequestId? = null
    ): JsonRpcErrorResponse {
        val a2aException: A2AException = when (e) {
            is A2AException -> e

            else -> {
                logger.warn(e) { "Non-A2A exception was detected when responding to request [requestId=$requestId]" }
                A2AInternalErrorException("Internal error")
            }
        }

        return JsonRpcErrorResponse(
            id = requestId,
            error = JsonRpcError(
                code = a2aException.errorCode,
                message = a2aException.message,
                data = A2AJson.encodeToJsonElement(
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
     * For A2A-specific errors, i.e. those with an [A2AException.reason], an [ErrorInfo] with that reason and the
     * [ErrorInfo.A2A_DOMAIN] domain comes first, followed by the other details,
     * [as per A2A spec](https://a2a-protocol.org/v1.0.1/specification/#95-error-handling). If the details already
     * contain such an entry, e.g. with metadata or received from another agent, the first one is moved to the front
     * instead of adding a new one. Other errors carry just the details.
     *
     * @param e The exception to build the error data for.
     */
    protected open fun toErrorData(e: A2AException): List<ErrorData> {
        val reason = e.reason ?: return e.details
        val index = e.details.indexOfFirst { it.isA2AErrorInfo(reason) }

        return if (index < 0) {
            listOf(ErrorInfo(reason = reason)) + e.details
        } else {
            listOf(e.details[index]) + e.details.filterIndexed { i, _ -> i != index }
        }
    }

    /**
     * Whether this entry is an [ErrorInfo] with [reason] and the [ErrorInfo.A2A_DOMAIN] domain.
     */
    private fun ErrorData.isA2AErrorInfo(reason: String): Boolean = when (this) {
        is ErrorInfo -> this.reason == reason && domain == ErrorInfo.A2A_DOMAIN

        // A received ErrorInfo that failed typed decoding, e.g. because its metadata has non-string values
        is GenericErrorData ->
            type == ErrorInfo.TYPE &&
                (raw["reason"] as? JsonPrimitive)?.content == reason &&
                (raw["domain"] as? JsonPrimitive)?.content == ErrorInfo.A2A_DOMAIN

        else -> false
    }

    /**
     * The result of the first parsing step: the JSON body and the request ID.
     *
     * @property body The request body.
     * @property requestId The request `id`, or `null` if the body has none.
     */
    protected class ParsedJsonRequest(
        public val body: JsonObject,
        public val requestId: RequestId?,
    )

    /**
     * The result of the second parsing step: the validated JSON-RPC envelope, with the method not yet resolved.
     *
     * @property id The request `id`.
     * @property method The `method` name.
     * @property params The `params`, or `null` if the request has none.
     * @property jsonrpc The `jsonrpc` version.
     */
    protected class ParsedJsonRpcEnvelope(
        public val id: RequestId,
        public val method: String,
        public val params: JsonElement?,
        public val jsonrpc: String,
    )

    /**
     * The result of the last parsing step: the JSON-RPC request and the A2A method.
     *
     * @property request The validated JSON-RPC request.
     * @property a2aMethod The A2A method that [JsonRpcRequest.method] names.
     */
    protected class ParsedJsonRpcRequest(
        public val request: JsonRpcRequest,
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
            A2AJson.decodeFromString<JsonElement>(raw)
        } catch (e: SerializationException) {
            throw A2AParseException("Cannot parse request body to JSON:\n${e.message}")
        }

        val jsonObject = when (jsonBody) {
            is JsonObject -> jsonBody
            is JsonArray -> throw A2AInvalidRequestException("Batch requests are not supported")
            else -> throw A2AInvalidRequestException("The request must be a JSON object")
        }

        // JSON-RPC 2.0: an error response carries the request id if it can be read, so parse it before anything else fails
        val id = jsonObject["id"]?.let {
            try {
                A2AJson.decodeFromJsonElement<RequestId>(it)
            } catch (e: SerializationException) {
                throw A2AInvalidRequestException("Cannot parse request id to JSON-RPC id:\n${e.message}")
            }
        }

        return ParsedJsonRequest(jsonObject, id)
    }

    /**
     * The second parsing step: validates the request envelope, without looking at the method name.
     *
     * The envelope is validated in this order: `jsonrpc`, `id`, `method`, `params`.
     *
     * @throws A2AInvalidRequestException If `jsonrpc` is not the string `2.0`, the `id` is missing, the `method` is not
     * a string, or the `params` are a scalar.
     */
    protected fun parseJsonRpcEnvelope(jsonRequest: ParsedJsonRequest): ParsedJsonRpcEnvelope {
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

        val params = body["params"]
        if (params != null && params !is JsonObject && params !is JsonArray && params !is JsonNull) {
            throw A2AInvalidRequestException("The request params must be a structured value")
        }

        return ParsedJsonRpcEnvelope(id, methodName, params, jsonrpc)
    }

    /**
     * The last parsing step: resolves the A2A method of [envelope] and reads the params.
     *
     * @throws A2AMethodNotFoundException If the method is unknown.
     * @throws A2AInvalidParamsException If the params are `null` or an array.
     */
    protected fun parseJsonRpcRequest(envelope: ParsedJsonRpcEnvelope): ParsedJsonRpcRequest {
        val a2aMethod = A2AMethod.entries.find { it.value == envelope.method }
            ?: throw A2AMethodNotFoundException("Method not found: ${envelope.method}")

        val params = when (val element = envelope.params) {
            null -> JsonNull

            is JsonObject -> element

            // JSON-RPC requires structured params; A2A uses named ones, so an array or null is invalid params
            else -> throw A2AInvalidParamsException("The request params must be a JSON object")
        }

        val jsonrpcBody = JsonRpcRequest(
            id = envelope.id,
            method = a2aMethod.value,
            params = params,
            jsonrpc = envelope.jsonrpc,
        )

        return ParsedJsonRpcRequest(jsonrpcBody, a2aMethod)
    }
}
