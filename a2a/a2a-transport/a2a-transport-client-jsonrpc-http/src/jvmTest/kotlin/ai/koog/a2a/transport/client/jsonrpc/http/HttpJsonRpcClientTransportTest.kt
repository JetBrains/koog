package ai.koog.a2a.transport.client.jsonrpc.http

import ai.koog.a2a.consts.A2AHeaders
import ai.koog.a2a.exceptions.A2AClientException
import ai.koog.a2a.exceptions.A2AErrorCodes
import ai.koog.a2a.exceptions.A2AErrorReasons
import ai.koog.a2a.exceptions.A2ATaskNotFoundException
import ai.koog.a2a.exceptions.A2AUnsupportedOperationException
import ai.koog.a2a.exceptions.ErrorData
import ai.koog.a2a.exceptions.ErrorInfo
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.GetTaskRequest
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.serialization.A2AJson
import ai.koog.a2a.transport.A2AMethod
import ai.koog.a2a.transport.ClientTransport
import ai.koog.a2a.transport.jsonrpc.model.JSONRPC_VERSION
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcError
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcErrorResponse
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcRequest
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcSuccessResponse
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.apache5.Apache5
import io.ktor.client.engine.apache5.Apache5EngineConfig
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.cio.CIOEngineConfig
import io.ktor.client.engine.java.Java
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.engine.okhttp.OkHttpConfig
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.plugins.sse.SSEClientException
import io.ktor.http.ContentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCall
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.response.respondTextWriter
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import io.ktor.server.cio.CIO as ServerCIO

/**
 * Runs every test against a real server with the client [engine].
 */
@OptIn(ExperimentalUuidApi::class)
abstract class HttpJsonRpcClientTransportTest(private val engine: HttpClientEngineFactory<*>) {

    private val json = A2AJson

    /**
     * Skips the test on the Java engine, which does not abort the JDK exchange when the client cancels.
     * Remove the call once Ktor is bumped to a version containing [fixedIn] for [issue].
     */
    private fun skipOnJavaEngine(issue: String, fixedIn: String) =
        assumeFalse(engine === Java, "Ktor Java engine: $issue, re-enable after bumping Ktor to >= $fixedIn")

    /**
     * Runs [block] with a transport connected to a JSON-RPC server at `/a2a` on a real CIO server, see [withServer].
     * The transport's base client uses [engine] and is configured with [configureClient].
     */
    private suspend fun withTransport(
        handler: suspend ApplicationCall.(JsonRpcRequest) -> Unit,
        configureClient: HttpClientConfig<*>.() -> Unit = {},
        agentInterface: (url: String) -> AgentInterface = { jsonRpcInterface(it) },
        block: suspend (HttpJsonRpcClientTransport) -> Unit,
    ) {
        withServer(handler) { url ->
            HttpClient(engine, configureClient).use { client ->
                HttpJsonRpcClientTransport(agentInterface(url), client).use { block(it) }
            }
        }
    }

    protected fun jsonRpcInterface(url: String, tenant: String? = null, protocolVersion: String = "1.0") =
        AgentInterface(url, TransportProtocol.JSONRPC, protocolVersion, tenant)

    /**
     * Runs [block] against a JSON-RPC server at `/a2a` on a real CIO server, passing the endpoint URL.
     */
    protected suspend fun withServer(
        handler: suspend ApplicationCall.(JsonRpcRequest) -> Unit,
        block: suspend (url: String) -> Unit,
    ) {
        val server = embeddedServer(ServerCIO, host = "127.0.0.1", port = 0) {
            routing {
                post("/a2a") {
                    assertEquals(ContentType.Application.Json, call.request.contentType().withoutParameters())
                    call.handler(json.decodeFromString<JsonRpcRequest>(call.receiveText()))
                }
            }
        }.startSuspend()

        try {
            val port = server.engine.resolvedConnectors().first().port
            withContext(Dispatchers.Default) {
                block("http://127.0.0.1:$port/a2a")
            }
        } finally {
            server.stopSuspend(gracePeriodMillis = 100, timeoutMillis = 1000)
        }
    }

    private suspend fun ApplicationCall.respondJsonRpcSuccess(
        request: JsonRpcRequest,
        result: JsonElement,
    ) {
        respondText(
            json.encodeToString(JsonRpcSuccessResponse(id = request.id, result = result, jsonrpc = JSONRPC_VERSION)),
            ContentType.Application.Json,
        )
    }

    private suspend fun ApplicationCall.respondJsonRpcError(
        request: JsonRpcRequest,
        code: Int,
        message: String,
        details: List<ErrorData>,
    ) {
        val response = JsonRpcErrorResponse(
            id = request.id,
            error = JsonRpcError(code = code, message = message, data = json.encodeToJsonElement(details)),
            jsonrpc = JSONRPC_VERSION,
        )

        respondText(json.encodeToString(response), ContentType.Application.Json)
    }

    private fun successEventData(request: JsonRpcRequest, event: Event): String =
        json.encodeToString(
            JsonRpcSuccessResponse(id = request.id, result = json.encodeToJsonElement<Event>(event), jsonrpc = JSONRPC_VERSION)
        )

    private suspend inline fun <reified TRequest, reified TResponse> testAPIMethod(
        method: A2AMethod,
        request: TRequest,
        expectedResponse: TResponse,
        noinline invoke: suspend ClientTransport.(TRequest) -> TResponse,
    ) {
        var receivedRequest: JsonRpcRequest? = null

        withTransport({ jsonRpcRequest ->
            receivedRequest = jsonRpcRequest
            respondJsonRpcSuccess(jsonRpcRequest, json.encodeToJsonElement<TResponse>(expectedResponse))
        }) { transport ->
            val actualResponse = transport.invoke(request)

            assertEquals(method.value, receivedRequest?.method)
            assertEquals(request, json.decodeFromJsonElement<TRequest>(receivedRequest!!.params))
            assertEquals(expectedResponse, actualResponse)
        }
    }

    private suspend inline fun <reified TRequest> testAPIMethodStreaming(
        method: A2AMethod,
        request: TRequest,
        expectedEvents: List<Event>,
        noinline invoke: ClientTransport.(TRequest) -> Flow<Event>,
    ) {
        var receivedRequest: JsonRpcRequest? = null

        withTransport({ jsonRpcRequest ->
            receivedRequest = jsonRpcRequest

            respondTextWriter(ContentType.Text.EventStream) {
                expectedEvents.forEach { event ->
                    val response = JsonRpcSuccessResponse(
                        id = jsonRpcRequest.id,
                        result = json.encodeToJsonElement<Event>(event),
                        jsonrpc = JSONRPC_VERSION,
                    )

                    write("data: ${json.encodeToString(response)}\n\n")
                    flush()
                }
            }
        }) { transport ->
            val actualEvents = transport.invoke(request).toList()

            assertEquals(method.value, receivedRequest?.method)
            assertEquals(request, json.decodeFromJsonElement<TRequest>(receivedRequest!!.params))
            assertEquals(expectedEvents, actualEvents)
        }
    }

    @Test
    fun testUnaryRequestEndToEnd() = runTest {
        testAPIMethod(
            method = A2AMethod.GetTask,
            request = GetTaskRequest(id = "task-123", historyLength = 10),
            expectedResponse = Task(
                id = "task-123",
                contextId = "context-456",
                status = TaskStatus(
                    state = TaskState.TASK_STATE_WORKING,
                    message = Message(
                        messageId = "status-message",
                        role = Role.ROLE_AGENT,
                        parts = listOf(TextPart("Working on your request..."))
                    )
                ),
            ),
            invoke = { getTask(it) }
        )
    }

    @Test
    fun testStreamingRequestEndToEnd() = runTest {
        val request = SendMessageRequest(
            message = Message(
                messageId = "msg-1",
                role = Role.ROLE_USER,
                parts = listOf(TextPart("Hello, agent!")),
                taskId = "task-123"
            )
        )

        val expectedEvents = listOf<Event>(
            Message(
                messageId = "msg-stream-1",
                role = Role.ROLE_AGENT,
                parts = listOf(TextPart("Streaming response part 1")),
                taskId = "task-123"
            ),
            Message(
                messageId = "msg-stream-2",
                role = Role.ROLE_AGENT,
                parts = listOf(TextPart("Streaming response part 2")),
                taskId = "task-123"
            )
        )

        testAPIMethodStreaming(
            method = A2AMethod.SendMessageStreaming,
            request = request,
            expectedEvents = expectedEvents,
            invoke = { sendMessageStreaming(it) }
        )
    }

    @Test
    fun testSubscribeToTerminalTaskPlainJsonError() = runTest {
        val expectedDetails = listOf<ErrorData>(
            ErrorInfo(reason = A2AErrorReasons.UNSUPPORTED_OPERATION)
        )

        withTransport({ jsonRpcRequest ->
            assertEquals(A2AMethod.SubscribeToTask.value, jsonRpcRequest.method)
            respondJsonRpcError(jsonRpcRequest, A2AErrorCodes.UNSUPPORTED_OPERATION, "Task is terminal", expectedDetails)
        }) { transport ->
            val e = assertFailsWith<A2AUnsupportedOperationException> {
                transport.subscribeToTask(SubscribeToTaskRequest(id = "task-123")).toList()
            }

            assertEquals("Task is terminal", e.message)
            assertEquals(expectedDetails, e.details)
        }
    }

    @Test
    fun testStreamingNonJsonNonSseResponseFails() = runTest {
        withTransport({
            respondText("Not an event stream", ContentType.Text.Plain)
        }) { transport ->
            val e = assertFailsWith<A2AClientException> {
                transport.subscribeToTask(SubscribeToTaskRequest(id = "task-123")).toList()
            }

            assertIs<SSEClientException>(e.cause)
        }
    }

    private class CollectorStop : RuntimeException("Stopped by the collector")

    private val streamedMessage = Message(
        messageId = "msg-stream-1",
        role = Role.ROLE_AGENT,
        parts = listOf(TextPart("Still working...")),
        taskId = "task-123"
    )

    protected val task: Task = Task(
        id = "task-123",
        contextId = "context-456",
        status = TaskStatus(state = TaskState.TASK_STATE_WORKING),
    )

    /**
     * Streams [streamedMessage] until the client disconnects, then completes [streamEnded].
     */
    private suspend fun ApplicationCall.respondEndlessStream(request: JsonRpcRequest, streamEnded: CompletableDeferred<Unit>) {
        respondTextWriter(ContentType.Text.EventStream) {
            try {
                while (true) {
                    write("data: ${successEventData(request, streamedMessage)}\n\n")
                    flush()
                    delay(10.milliseconds)
                }
            } finally {
                streamEnded.complete(Unit)
            }
        }
    }

    private suspend fun awaitStreamsEnded(deferreds: List<CompletableDeferred<Unit>>) {
        withContext(Dispatchers.Default) {
            withTimeout(5.seconds) {
                deferreds.forEach { it.await() }
            }
        }
    }

    @Test
    fun testStreamingCollectorExceptionPropagatesUnchanged() = runTest {
        skipOnJavaEngine("KTOR-9102", "3.4.0")

        val streamEnded = CompletableDeferred<Unit>()

        withTransport({ jsonRpcRequest -> respondEndlessStream(jsonRpcRequest, streamEnded) }) { transport ->
            val thrown = CollectorStop()
            val e = assertFailsWith<CollectorStop> {
                transport.subscribeToTask(SubscribeToTaskRequest(id = "task-123")).collect { throw thrown }
            }

            assertSame(thrown, e)
            awaitStreamsEnded(listOf(streamEnded))
        }
    }

    @Test
    fun testStreamingErrorEventThrowsA2AException() = runTest {
        val expectedDetails = listOf<ErrorData>(ErrorInfo(reason = A2AErrorReasons.TASK_NOT_FOUND))

        withTransport({ jsonRpcRequest ->
            val error = JsonRpcErrorResponse(
                id = jsonRpcRequest.id,
                error = JsonRpcError(
                    code = A2AErrorCodes.TASK_NOT_FOUND,
                    message = "Task not found",
                    data = json.encodeToJsonElement(expectedDetails),
                ),
                jsonrpc = JSONRPC_VERSION,
            )

            respondTextWriter(ContentType.Text.EventStream) {
                write("data: ${successEventData(jsonRpcRequest, streamedMessage)}\n\n")
                write("data: ${json.encodeToString(error)}\n\n")
                flush()
            }
        }) { transport ->
            val received = mutableListOf<Event>()
            val e = assertFailsWith<A2ATaskNotFoundException> {
                transport.subscribeToTask(SubscribeToTaskRequest(id = "task-123")).collect { received += it }
            }

            assertEquals(listOf<Event>(streamedMessage), received)
            assertEquals("Task not found", e.message)
            assertEquals(expectedDetails, e.details)
        }
    }

    @Test
    fun testStreamingEventsWithoutDataAreIgnored() = runTest {
        withTransport({ jsonRpcRequest ->
            respondTextWriter(ContentType.Text.EventStream) {
                write("event: no-data\n\n")
                write("id: 1\n\n")
                write("data:\n\n")
                write("data: ${successEventData(jsonRpcRequest, streamedMessage)}\n\n")
                flush()
            }
        }) { transport ->
            assertEquals(
                listOf<Event>(streamedMessage),
                transport.subscribeToTask(SubscribeToTaskRequest(id = "task-123")).toList()
            )
        }
    }

    @Test
    fun testBaseClientPluginsDoNotChangeProtocolBehavior() = runTest {
        var streamingRequests = 0

        val handler: suspend ApplicationCall.(JsonRpcRequest) -> Unit = { request ->
            if (request.method == A2AMethod.GetTask.value) {
                // A2AJson ignores unknown keys, a default `json()` converter would fail on it
                val response = json.parseToJsonElement(
                    json.encodeToString(
                        JsonRpcSuccessResponse(id = request.id, result = json.encodeToJsonElement(task), jsonrpc = JSONRPC_VERSION)
                    )
                ).jsonObject
                respondText(
                    JsonObject(response + ("unknownKey" to JsonPrimitive(1))).toString(),
                    ContentType.Application.Json,
                )
            } else {
                streamingRequests++
                respondTextWriter(ContentType.Text.EventStream) {
                    write(": heartbeat\n\n")
                    write("retry: 10\n\n")
                    write("data: ${successEventData(request, streamedMessage)}\n\n")
                    flush()
                }
            }
        }

        withTransport(handler, configureClient = {
            install(SSE) {
                maxReconnectionAttempts = 2
                reconnectionTime = 10.milliseconds
                showCommentEvents()
                showRetryEvents()
            }
            install(ContentNegotiation) {
                json()
            }
        }) { transport ->
            assertEquals(task, transport.getTask(GetTaskRequest(id = "task-123")))
            assertEquals(
                listOf<Event>(streamedMessage),
                transport.subscribeToTask(SubscribeToTaskRequest(id = "task-123")).toList()
            )
            assertEquals(1, streamingRequests)
        }
    }

    private val idleGap = 1500.milliseconds

    private val engineIdleTimeout = 300.milliseconds

    private val laterMessage = streamedMessage.copy(messageId = "msg-stream-2", parts = listOf(TextPart("Done.")))

    /**
     * Simulates the engine's default idle timeout (10 s on OkHttp and Apache5), shortened to [engineIdleTimeout].
     * CIO and Java have no such default.
     */
    private fun HttpClientConfig<*>.shortenEngineIdleTimeout() {
        engine {
            when (this) {
                is OkHttpConfig -> config { readTimeout(engineIdleTimeout.inWholeMilliseconds, TimeUnit.MILLISECONDS) }
                is Apache5EngineConfig -> socketTimeout = engineIdleTimeout.inWholeMilliseconds.toInt()
            }
        }
    }

    /**
     * Sends [streamedMessage] and then [laterMessage], staying silent for [idleGap], which is longer than
     * [engineIdleTimeout], before the second event and, if [silentBeforeFirstEvent], before the first one too.
     */
    private fun idleStream(silentBeforeFirstEvent: Boolean): suspend ApplicationCall.(JsonRpcRequest) -> Unit = { request ->
        respondTextWriter(ContentType.Text.EventStream) {
            if (silentBeforeFirstEvent) {
                delay(idleGap)
            }
            write("data: ${successEventData(request, streamedMessage)}\n\n")
            flush()
            delay(idleGap)
            write("data: ${successEventData(request, laterMessage)}\n\n")
            flush()
        }
    }

    @Test
    fun testStreamingSurvivesIdleGapsWithInfiniteSocketTimeout() = runTest {
        withTransport(idleStream(silentBeforeFirstEvent = true), configureClient = {
            shortenEngineIdleTimeout()
            install(HttpTimeout) {
                socketTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                // Shorter than the idle gap: Ktor applies it to unary calls only, never to SSE requests
                requestTimeoutMillis = engineIdleTimeout.inWholeMilliseconds
            }
        }) { transport ->
            assertEquals(
                listOf<Event>(streamedMessage, laterMessage),
                transport.subscribeToTask(SubscribeToTaskRequest(id = "task-123")).toList()
            )
        }
    }

    @Test
    fun testStreamingFailsOnEngineIdleTimeoutWithoutHttpTimeout() = runTest {
        assumeTrue(
            engine === OkHttp || engine === Apache5,
            "Only OkHttp and Apache5 have a short default idle timeout to simulate",
        )

        val stream = idleStream(silentBeforeFirstEvent = false)
        val handler: suspend ApplicationCall.(JsonRpcRequest) -> Unit = { request ->
            if (request.method == A2AMethod.GetTask.value) {
                respondJsonRpcSuccess(request, json.encodeToJsonElement(task))
            } else {
                stream(request)
            }
        }

        withTransport(handler, configureClient = { shortenEngineIdleTimeout() }) { transport ->
            /*
             * Warm up the connection, class loading and the server first: under concurrent test startup, a request
             * can take longer than the shortened idle timeout, which fails the stream before its first event.
             * The cold warm-up call may time out itself, so retry it until one succeeds.
             */
            var warmedUp = false
            repeat(5) {
                warmedUp = warmedUp || runCatching { transport.getTask(GetTaskRequest(id = "task-123")) }.isSuccess
            }
            assertTrue(warmedUp)

            val received = mutableListOf<Event>()
            val failure = runCatching {
                transport.subscribeToTask(SubscribeToTaskRequest(id = "task-123")).collect { received += it }
            }.exceptionOrNull()

            // OkHttp may also end the cut-off stream like a normal end of stream
            if (failure != null) {
                assertIs<A2AClientException>(failure)
                assertIs<SocketTimeoutException>(failure.cause)
            }
            assertEquals(listOf<Event>(streamedMessage), received)
        }
    }

    @Test
    fun testStreamingFirstAndTakeCloseTheConnection() = runTest {
        skipOnJavaEngine("KTOR-9102", "3.4.0")

        val streamsEnded = List(2) { CompletableDeferred<Unit>() }
        var call = 0

        withTransport({ jsonRpcRequest -> respondEndlessStream(jsonRpcRequest, streamsEnded[call++]) }) { transport ->
            assertEquals(streamedMessage, transport.subscribeToTask(SubscribeToTaskRequest(id = "task-123")).first())
            assertEquals(
                listOf<Event>(streamedMessage),
                transport.subscribeToTask(SubscribeToTaskRequest(id = "task-123")).take(1).toList()
            )
            awaitStreamsEnded(streamsEnded)
        }
    }

    @Test
    fun testCancelBeforeFirstEventReleasesServerCall() = runTest {
        skipOnJavaEngine("KTOR-9970", "3.6.1")

        val requestReceived = CompletableDeferred<Unit>()
        val firstEventReleased = CompletableDeferred<Unit>()
        val streamEnded = CompletableDeferred<Unit>()

        // Like the Koog server, sends the response headers only together with the first event
        val handler: suspend ApplicationCall.(JsonRpcRequest) -> Unit = { request ->
            try {
                requestReceived.complete(Unit)
                firstEventReleased.await()
                respondEndlessStream(request, streamEnded)
            } finally {
                // An engine that aborts the connection may get the call cancelled before the first event
                streamEnded.complete(Unit)
            }
        }

        withTransport(handler) { transport ->
            val collector = launch { transport.subscribeToTask(SubscribeToTaskRequest(id = "task-123")).collect() }
            withTimeout(5.seconds) { requestReceived.await() }

            collector.cancelAndJoin()
            firstEventReleased.complete(Unit)

            awaitStreamsEnded(listOf(streamEnded))
        }
    }

    protected val respondTask: suspend ApplicationCall.(JsonRpcRequest) -> Unit = { request ->
        respondJsonRpcSuccess(request, json.encodeToJsonElement(task))
    }

    @OptIn(InternalAPI::class)
    private class CloseTrackingEngine(private val delegate: HttpClientEngine) : HttpClientEngine by delegate {
        var closed = false

        override fun close() {
            closed = true
            delegate.close()
        }
    }

    @Test
    fun testTenantAndVersionHeaderComeFromTheInterface() = runTest {
        var tenant: String? = null
        var version: String? = null

        withTransport(
            handler = { rpc ->
                tenant = (rpc.params.jsonObject["tenant"] as? JsonPrimitive)?.content
                version = request.headers[A2AHeaders.A2A_VERSION]
                respondJsonRpcSuccess(rpc, json.encodeToJsonElement(task))
            },
            agentInterface = { jsonRpcInterface(it, tenant = "acme", protocolVersion = "1.0.1") },
        ) { transport ->
            assertEquals(task, transport.getTask(GetTaskRequest(id = "task-123")))

            assertEquals("acme", tenant)
            assertEquals("1.0.1", version)
        }
    }

    @Test
    fun testTransportRequiresJsonRpcInterfaceWithVersion1() {
        val url = "http://127.0.0.1/a2a"

        assertFailsWith<IllegalArgumentException> {
            HttpJsonRpcClientTransport(AgentInterface(url, TransportProtocol.HTTP_JSON, "1.0"))
        }
        assertFailsWith<IllegalArgumentException> {
            HttpJsonRpcClientTransport(jsonRpcInterface(url, protocolVersion = "0.3"))
        }
    }

    @Test
    fun testBorrowedHttpClientAndItsEngineStayOpen() = runTest {
        withServer(respondTask) { url ->
            val trackingEngine = CloseTrackingEngine(engine.create())
            // Created through a factory, so the base client owns its engine
            val baseHttpClient = HttpClient(
                object : HttpClientEngineFactory<HttpClientEngineConfig> {
                    override fun create(block: HttpClientEngineConfig.() -> Unit): HttpClientEngine = trackingEngine
                }
            )

            val transport = HttpJsonRpcClientTransport(jsonRpcInterface(url), baseHttpClient)
            assertEquals(task, transport.getTask(GetTaskRequest(id = "task-123")))
            transport.close()

            assertFalse(trackingEngine.closed)
            HttpJsonRpcClientTransport(jsonRpcInterface(url), baseHttpClient).use {
                assertEquals(task, it.getTask(GetTaskRequest(id = "task-123")))
            }

            // The engine finishes once its owner closes it, so the transports left nothing running on it
            baseHttpClient.close()
            assertTrue(trackingEngine.closed)
            withTimeout(5.seconds) { trackingEngine.coroutineContext.job.join() }
        }
    }
}

class CIOHttpJsonRpcClientTransportTest : HttpJsonRpcClientTransportTest(CIO) {
    /**
     * The transport's own client uses the default engine, the first one on the classpath, so this runs once.
     */
    @Test
    fun testOwnedHttpClientIsClosedWithItsEngine() = runTest {
        withServer(respondTask) { url ->
            val transport = HttpJsonRpcClientTransport(jsonRpcInterface(url))
            assertIs<CIOEngineConfig>(transport.httpClient.engine.config)
            assertEquals(task, transport.getTask(GetTaskRequest(id = "task-123")))

            transport.close()

            withTimeout(5.seconds) { transport.httpClient.engine.coroutineContext.job.join() }
        }
    }
}

class OkHttpHttpJsonRpcClientTransportTest : HttpJsonRpcClientTransportTest(OkHttp)

class Apache5HttpJsonRpcClientTransportTest : HttpJsonRpcClientTransportTest(Apache5)

class JavaHttpJsonRpcClientTransportTest : HttpJsonRpcClientTransportTest(Java)
