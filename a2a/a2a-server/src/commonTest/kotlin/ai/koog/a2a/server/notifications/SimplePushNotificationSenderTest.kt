package ai.koog.a2a.server.notifications

import ai.koog.a2a.consts.A2AHeaders
import ai.koog.a2a.model.AuthenticationInfo
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.model.TaskStatusUpdateEvent
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.HttpRedirect
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.RedirectResponseException
import io.ktor.client.plugins.ServerResponseException
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.get
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SimplePushNotificationSenderTest {
    private val task = Task(
        id = "task-1",
        contextId = "context-1",
        status = TaskStatus(state = TaskState.TASK_STATE_COMPLETED),
    )
    private val config = TaskPushNotificationConfig(
        url = "https://example.com/webhook",
        taskId = "task-1",
        id = "config-1",
    )

    private class Recorder {
        val requests = mutableListOf<HttpRequestData>()
        val bodies = mutableListOf<String>()
    }

    private fun senderWith(
        recorder: Recorder,
        status: HttpStatusCode = HttpStatusCode.OK,
        timeout: Duration = 15.seconds,
    ) = SimplePushNotificationSender(
        baseHttpClient = HttpClient(
            MockEngine { request ->
                recorder.requests += request
                recorder.bodies += (request.body as TextContent).text
                respond("", status)
            }
        ),
        timeout = timeout,
    )

    @Test
    fun testPayloadIsStreamResponseJson() = runTest {
        val recorder = Recorder()

        senderWith(recorder).send(config, task)

        val request = recorder.requests.single()
        assertEquals(HttpMethod.Post, request.method)
        assertEquals("https://example.com/webhook", request.url.toString())
        assertEquals(ContentType.Application.Json, request.body.contentType?.withoutParameters())
        assertEquals(
            Json.parseToJsonElement(
                """{"task": {"id": "task-1", "contextId": "context-1", "status": {"state": "TASK_STATE_COMPLETED"}}}"""
            ),
            Json.parseToJsonElement(recorder.bodies.single())
        )
    }

    @Test
    fun testStatusUpdateEventPayloadIsWrappedAsStatusUpdate() = runTest {
        val recorder = Recorder()
        val event = TaskStatusUpdateEvent(
            taskId = "task-1",
            contextId = "context-1",
            status = TaskStatus(state = TaskState.TASK_STATE_WORKING),
        )

        senderWith(recorder).send(config, event)

        assertEquals(
            Json.parseToJsonElement(
                """{"statusUpdate": {"taskId": "task-1", "contextId": "context-1", "status": {"state": "TASK_STATE_WORKING"}}}"""
            ),
            Json.parseToJsonElement(recorder.bodies.single())
        )
    }

    @Test
    fun testAuthorizationAndNotificationTokenHeaders() = runTest {
        val recorder = Recorder()
        val withAuthAndToken = config.copy(
            authentication = AuthenticationInfo(scheme = "Bearer", credentials = "secret"),
            token = "push-token",
        )
        val withoutCredentials = config.copy(authentication = AuthenticationInfo(scheme = "Bearer"))

        senderWith(recorder).send(withAuthAndToken, task)
        senderWith(recorder).send(withoutCredentials, task)

        val (withHeaders, withoutHeaders) = recorder.requests.map {
            it.headers[HttpHeaders.Authorization] to it.headers[A2AHeaders.X_A2A_NOTIFICATION_TOKEN]
        }
        assertEquals("Bearer secret" to "push-token", withHeaders)
        assertEquals(null to null, withoutHeaders)
    }

    @Test
    fun testEmptyCredentialsAndTokenSendNoHeaders() = runTest {
        val recorder = Recorder()
        val empty = config.copy(
            authentication = AuthenticationInfo(scheme = "Bearer", credentials = ""),
            token = "",
        )

        senderWith(recorder).send(empty, task)

        val request = recorder.requests.single()
        assertEquals(null to null, request.headers[HttpHeaders.Authorization] to request.headers[A2AHeaders.X_A2A_NOTIFICATION_TOKEN])
    }

    @Test
    fun testNonSuccessStatusThrowsServerResponseException() = runTest {
        val sender = senderWith(Recorder(), status = HttpStatusCode.InternalServerError)

        val e = assertFailsWith<ServerResponseException> { sender.send(config, task) }

        assertEquals(HttpStatusCode.InternalServerError, e.response.status)
    }

    @Test
    fun testSlowWebhookThrowsHttpRequestTimeoutException() = runTest {
        val neverCompletes = CompletableDeferred<Unit>()
        val sender = SimplePushNotificationSender(
            baseHttpClient = HttpClient(
                MockEngine {
                    neverCompletes.await()
                    respondError(HttpStatusCode.OK)
                }
            ),
            timeout = 50.milliseconds,
        )

        // The request timeout of the Ktor client runs in real time.
        withContext(Dispatchers.Default) {
            withTimeout(5.seconds) {
                assertFailsWith<HttpRequestTimeoutException> { sender.send(config, task) }
            }
        }
    }

    /**
     * A client whose webhook URL redirects with a 307 to another URL.
     */
    private fun redirectingClient(recorder: Recorder, configure: HttpClientConfig<*>.() -> Unit = {}) = HttpClient(
        MockEngine { request ->
            recorder.requests += request
            if (request.url.toString() == config.url) {
                val location = headersOf(HttpHeaders.Location, "https://example.org/other")
                respond("", HttpStatusCode.TemporaryRedirect, location)
            } else {
                respond("", HttpStatusCode.OK)
            }
        },
        configure,
    )

    @Test
    fun testRedirectIsNotFollowed() = runTest {
        val recorder = Recorder()
        val sender = SimplePushNotificationSender(redirectingClient(recorder))

        val e = assertFailsWith<RedirectResponseException> { sender.send(config, task) }

        assertEquals(HttpStatusCode.TemporaryRedirect, e.response.status)
        assertEquals(listOf(config.url), recorder.requests.map { it.url.toString() })
    }

    @Test
    fun testRedirectIsNotFollowedWhenSuppliedClientFollowsPostRedirects() = runTest {
        val recorder = Recorder()
        val baseHttpClient = redirectingClient(recorder) {
            install(HttpRedirect) { checkHttpMethod = false }
        }
        val sender = SimplePushNotificationSender(baseHttpClient)

        val e = assertFailsWith<RedirectResponseException> { sender.send(config, task) }

        assertEquals(HttpStatusCode.TemporaryRedirect, e.response.status)
        assertEquals(listOf(config.url), recorder.requests.map { it.url.toString() })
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
    fun testSuppliedHttpClientAndItsEngineStayOpenAfterClose() = runTest {
        val recorder = Recorder()
        val trackingEngine = CloseTrackingEngine(
            MockEngine { request ->
                recorder.requests += request
                respond("", HttpStatusCode.OK)
            }
        )
        // Created through a factory, so the base client owns its engine
        val baseHttpClient = HttpClient(
            object : HttpClientEngineFactory<HttpClientEngineConfig> {
                override fun create(block: HttpClientEngineConfig.() -> Unit): HttpClientEngine = trackingEngine
            }
        )

        val sender = SimplePushNotificationSender(baseHttpClient)
        sender.send(config, task)
        sender.close()

        assertFalse(trackingEngine.closed)
        assertEquals(HttpStatusCode.OK, baseHttpClient.get("https://example.com/other").status)
        assertEquals(
            listOf("https://example.com/webhook", "https://example.com/other"),
            recorder.requests.map { it.url.toString() }
        )
    }
}
