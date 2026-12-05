package ai.koog.a2a.client

import ai.koog.a2a.exceptions.A2AClientException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.ClientRequestException
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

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
}
