package ai.koog.a2a.client

import ai.koog.a2a.annotations.InternalA2AApi
import ai.koog.a2a.consts.A2APaths
import ai.koog.a2a.exceptions.A2AClientException
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.serialization.A2AJson
import ai.koog.a2a.serialization.SnakeCaseKeyNormalizer
import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.accept
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.job

/**
 * Fetches an [AgentCard], by a network request, a local lookup, or any other means.
 */
public interface AgentCardResolver {
    /**
     * Resolves and retrieves an [AgentCard].
     */
    public suspend fun resolve(): AgentCard
}

/**
 * An [AgentCardResolver] that always returns the provided [agentCard].
 */
public class ExplicitAgentCardResolver(public val agentCard: AgentCard) : AgentCardResolver {
    override suspend fun resolve(): AgentCard = agentCard
}

/**
 * An [AgentCardResolver] that fetches the [AgentCard] from the provided [baseUrl] at [path].
 *
 * [resolve] throws [A2AClientException] for any failure (network, non-2xx status, malformed card), with the original
 * failure as its cause. Cancellation is never wrapped.
 *
 * ### Client ownership
 *
 * - When [baseHttpClient] is `null`, the resolver creates its own [HttpClient] with the default engine and closes it,
 *   engine included, in [close].
 * - A supplied client stays owned by the caller: the resolver derives its own client from it with [HttpClient.config],
 *   and [close] releases only that derived client, never the supplied client or its engine.
 *
 * The base client's `ContentNegotiation` is not used to decode the card. The card is decoded with [A2AJson], and
 * snake_case field names are accepted. A card with the same field in both spellings is rejected.
 *
 * @property baseUrl The base URL of the agent, to which [path] is appended.
 * @property path The path of the agent card relative to [baseUrl]; the well-known path by default.
 * @param baseHttpClient The client to derive the resolver's client from, or `null` to create and own one.
 */
public class UrlAgentCardResolver(
    public val baseUrl: String,
    public val path: String = A2APaths.AGENT_CARD_WELL_KNOWN_PATH,
    baseHttpClient: HttpClient? = null,
) : AgentCardResolver, AutoCloseable {
    private val ownsHttpClient: Boolean = baseHttpClient == null

    internal val httpClient: HttpClient = run {
        val configure: HttpClientConfig<*>.() -> Unit = {
            defaultRequest {
                url(baseUrl)
            }

            expectSuccess = true
        }

        baseHttpClient?.config(configure) ?: HttpClient(configure)
    }

    @OptIn(InternalA2AApi::class)
    override suspend fun resolve(): AgentCard {
        try {
            val response = httpClient.get(path) {
                accept(ContentType.Application.Json)
            }

            // Decoded manually rather than via ContentNegotiation; see HttpJsonRpcClientTransport.request
            val card = SnakeCaseKeyNormalizer.normalize(A2AJson.parseToJsonElement(response.bodyAsText()))
            return A2AJson.decodeFromJsonElement(AgentCard.serializer(), card)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw A2AClientException(e.toString(), e)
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
