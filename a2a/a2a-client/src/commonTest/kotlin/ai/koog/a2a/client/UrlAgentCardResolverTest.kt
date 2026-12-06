package ai.koog.a2a.client

import ai.koog.a2a.exceptions.A2AClientException
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.TransportProtocol
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.HttpClientEngineConfig
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.ClientRequestException
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.InternalAPI
import kotlinx.coroutines.job
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class UrlAgentCardResolverTest {
    @Test
    fun testNonSuccessStatusIsWrapped() = runTest {
        val httpClient = HttpClient(MockEngine { respondError(HttpStatusCode.NotFound) })
        val resolver = UrlAgentCardResolver(baseUrl = "http://agent.example.com", baseHttpClient = httpClient)

        val e = assertFailsWith<A2AClientException> { resolver.resolve() }

        val cause = assertIs<ClientRequestException>(e.cause)
        assertEquals(HttpStatusCode.NotFound, cause.response.status)
    }

    @Test
    fun testNetworkFailureIsWrapped() = runTest {
        val httpClient = HttpClient(MockEngine { throw IllegalStateException("Connection refused") })
        val resolver = UrlAgentCardResolver(baseUrl = "http://agent.example.com", baseHttpClient = httpClient)

        val e = assertFailsWith<A2AClientException> { resolver.resolve() }

        val cause = assertIs<IllegalStateException>(e.cause)
        assertEquals("Connection refused", cause.message)
    }

    @OptIn(InternalAPI::class)
    private class CloseTrackingEngine(private val delegate: HttpClientEngine) : HttpClientEngine by delegate {
        var closed = false

        override fun close() {
            closed = true
            delegate.close()
        }
    }

    private val card = AgentCard(
        name = "Test Agent",
        description = "A test agent",
        supportedInterfaces = listOf(
            AgentInterface(
                url = "http://agent.example.com/a2a",
                protocolBinding = TransportProtocol.JSONRPC,
                protocolVersion = "1.0",
            )
        ),
        version = "1.0.0",
        defaultInputModes = listOf("text/plain"),
        defaultOutputModes = listOf("text/plain"),
        skills = emptyList(),
        capabilities = AgentCapabilities(),
    )

    @Test
    fun testBorrowedHttpClientAndItsEngineStayOpen() = runTest {
        val cardWithUnknownKey = JsonObject(Json.encodeToJsonElement(card).jsonObject + ("unknownKey" to JsonPrimitive(1)))
        val engine = CloseTrackingEngine(
            MockEngine {
                respond(
                    cardWithUnknownKey.toString(),
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        )
        // Created through a factory, so the base client owns its engine
        val baseHttpClient = HttpClient(
            object : HttpClientEngineFactory<HttpClientEngineConfig> {
                override fun create(block: HttpClientEngineConfig.() -> Unit): HttpClientEngine = engine
            }
        ) {
            // A default `json()` converter would fail on the unknown key
            install(ContentNegotiation) {
                json()
            }
        }

        val resolver = UrlAgentCardResolver(baseUrl = "http://agent.example.com", baseHttpClient = baseHttpClient)
        assertEquals(card, resolver.resolve())
        resolver.close()

        assertFalse(engine.closed)
        UrlAgentCardResolver(baseUrl = "http://agent.example.com", baseHttpClient = baseHttpClient).use {
            assertEquals(card, it.resolve())
        }

        // The engine finishes once its owner closes it, so the resolvers left nothing running on it
        baseHttpClient.close()
        assertTrue(engine.closed)
        engine.coroutineContext.job.join()
    }
}
