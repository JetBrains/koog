package ai.koog.a2a.transport.client.jsonrpc.http

import ai.koog.a2a.transport.ClientCallContext
import ai.koog.a2a.transport.jsonrpc.JSONRPCClientTransport
import ai.koog.a2a.transport.jsonrpc.model.JSONRPCRequest
import ai.koog.a2a.transport.jsonrpc.model.JSONRPCResponse
import ai.koog.a2a.transport.jsonrpc.serialization.JSONRPCJson
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.SSEClientException
import io.ktor.client.plugins.sse.sseSession
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.accept
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.content.TextContent
import io.ktor.http.contentType
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.job
import kotlinx.serialization.SerializationException
import org.jetbrains.annotations.VisibleForTesting

/**
 * Implementation of a JSON-RPC client transport using HTTP as the underlying communication protocol.
 *
 * Unary methods are sent as a plain HTTP POST; streaming methods read the response as Server-Sent Events (SSE). A
 * plain JSON response to a streaming request (an error returned before the stream starts) is decoded as well.
 *
 * Client ownership: when [baseHttpClient] is `null`, the transport creates its own [HttpClient] with the default
 * engine (on the JVM, a Ktor client engine must be on the classpath) and closes it, engine included, in [close]. A
 * supplied client stays owned by the caller: the transport derives its own client from it with [HttpClient.config], and
 * [close] releases only that derived client, never the supplied client or its engine.
 *
 * The derived client keeps the plugins of [baseHttpClient] (engine, proxy, authentication, default request, logging,
 * timeouts, etc.) except for these protocol-dependent settings:
 * - SSE reconnection is disabled, and SSE comment and retry events are never surfaced;
 * - non-2xx responses always fail (`expectSuccess`);
 * - the base client's `ContentNegotiation` is not used: requests and responses are (de)serialized with
 *   [JSONRPCJson].
 *
 * Note that `HttpRequestRetry` installed on [baseHttpClient] also applies, so it may resend the non-idempotent
 * `SendMessage` request.
 *
 * A stream cut off by the network may complete like a normal end of stream, as Ktor treats a closed connection as
 * the end of the event stream. Streams may also legitimately end while the task is still working, so callers that
 * depend on the outcome should check the last received task state.
 *
 * With the Ktor Java engine before 3.6.1, a cancelled stream may keep its connection open until the server ends it
 * (Ktor issues KTOR-9102, KTOR-9970).
 *
 * @param url The URL of the JSON-RPC server endpoint.
 * @param baseHttpClient The client to derive the transport's client from, or `null` to create and own one.
 */
public open class HttpJSONRPCClientTransport(
    url: String,
    baseHttpClient: HttpClient? = null,
) : JSONRPCClientTransport() {
    private val ownsHttpClient: Boolean = baseHttpClient == null

    @VisibleForTesting
    internal val httpClient: HttpClient = run {
        val configure: HttpClientConfig<*>.() -> Unit = {
            defaultRequest {
                url(url)
            }

            // Runs after the base client's SSE configuration
            install(SSE) {
                maxReconnectionAttempts = 0
            }

            expectSuccess = true
        }

        baseHttpClient?.config(configure) ?: HttpClient(configure)
    }

    /*
     * Requests and responses are (de)serialized manually with JSONRPCJson (TextContent body, bodyAsText() decode)
     * instead of Ktor ContentNegotiation. The client may be derived from a caller-supplied baseHttpClient that already
     * has its own ContentNegotiation; Ktor cannot remove or override an installed plugin and matches registrations
     * first-wins, so the caller's JSON config could silently win over JSONRPCJson.
     */
    override suspend fun request(
        request: JSONRPCRequest,
        ctx: ClientCallContext
    ): JSONRPCResponse {
        val response = httpClient.post {
            setUpJSONRPCRequest(request, ctx)
            accept(ContentType.Application.Json)
        }

        return JSONRPCJson.decodeFromString<JSONRPCResponse>(response.bodyAsText())
    }

    override fun requestStreaming(
        request: JSONRPCRequest,
        ctx: ClientCallContext
    ): Flow<JSONRPCResponse> = flow {
        /*
         * sseSession runs the call on the client's scope, so cancelling this flow alone would not abort the call
         * while it waits for the response headers. The call's jobs are children of the request's execution context.
         */
        var requestJob: Job? = null

        try {
            val session = try {
                httpClient.sseSession(showCommentEvents = false, showRetryEvents = false) {
                    requestJob = executionContext
                    method = HttpMethod.Post
                    setUpJSONRPCRequest(request, ctx)
                }
            } catch (e: SSEClientException) {
                // Errors raised before the stream starts are sent as a plain JSON-RPC response instead of an SSE stream
                val errorResponse = e.toJSONRPCResponse() ?: throw e
                emit(errorResponse)
                return@flow
            }

            // Collected outside Ktor's `sse {}` block, which would wrap every downstream exception in SSEClientException
            try {
                session.incoming.collect { event ->
                    // Events without data are not dispatched, as in the SSE processing model
                    val data = event.data?.takeIf { it.isNotEmpty() } ?: return@collect
                    emit(JSONRPCJson.decodeFromString<JSONRPCResponse>(data))
                }
            } finally {
                session.cancel()
            }
        } finally {
            requestJob?.cancel()
        }
    }

    private fun HttpRequestBuilder.setUpJSONRPCRequest(request: JSONRPCRequest, ctx: ClientCallContext) {
        headers {
            ctx.headers.forEach { (key, values) ->
                appendAll(key, values)
            }
        }

        setBody(TextContent(JSONRPCJson.encodeToString(request), ContentType.Application.Json))
    }

    /**
     * Decodes the [JSONRPCResponse] from the response attached to this exception if it is an `application/json`
     * response, e.g., a JSON-RPC error returned before the SSE stream has started. Returns `null` otherwise.
     */
    private suspend fun SSEClientException.toJSONRPCResponse(): JSONRPCResponse? {
        val response = response ?: return null

        if (response.contentType()?.match(ContentType.Application.Json) != true) {
            return null
        }

        return try {
            JSONRPCJson.decodeFromString<JSONRPCResponse>(response.bodyAsText())
        } catch (e: SerializationException) {
            addSuppressed(e)
            null
        }
    }

    override fun close() {
        if (ownsHttpClient) {
            httpClient.close()
        } else {
            // HttpClient.close() would also close the base client's engine when the base client owns it
            (httpClient.coroutineContext.job as CompletableJob).complete()
        }
    }
}
