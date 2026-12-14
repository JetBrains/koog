package ai.koog.a2a.server.jsonrpc

import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.client.UrlAgentCardResolver
import ai.koog.a2a.consts.A2APaths
import ai.koog.a2a.consts.A2AVersions
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.AgentSkill
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.TestAgentExecutor
import ai.koog.a2a.server.notifications.InMemoryPushNotificationConfigStorage
import ai.koog.a2a.server.notifications.PushNotificationSender
import ai.koog.a2a.test.BaseA2AProtocolTest
import ai.koog.a2a.transport.client.jsonrpc.http.HttpJsonRpcClientTransport
import ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport
import ai.koog.a2a.transport.server.jsonrpc.http.a2aAgentCardRoute
import ai.koog.a2a.transport.server.jsonrpc.http.a2aJsonRpcTransportRoute
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logging
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import kotlinx.coroutines.runBlocking

abstract class BaseA2AServerJsonRpcTest : BaseA2AProtocolTest() {
    protected var testPort: Int = 0
    protected val testPath = "/a2a"
    protected lateinit var serverUrl: String

    protected lateinit var ktorServer: EmbeddedServer<*, *>
    protected lateinit var clientTransport: HttpJsonRpcClientTransport
    protected lateinit var httpClient: HttpClient

    override lateinit var client: A2AClient

    open fun setup() {
        val agentCard = createAgentCard()
        val agentCardExtended = createExtendedAgentCard()

        val testAgentExecutor = TestAgentExecutor()

        val a2aServer = A2AServer(
            agentExecutor = testAgentExecutor,
            agentCard = agentCard,
            agentCardExtended = agentCardExtended,
            pushConfigStorage = InMemoryPushNotificationConfigStorage(),
            // Push configs are only stored in these tests, never delivered.
            pushSender = object : PushNotificationSender {
                override suspend fun send(config: TaskPushNotificationConfig, event: Event) = Unit
            },
        )

        ktorServer = embeddedServer(Netty, port = 0) {
            install(SSE)

            routing {
                a2aJsonRpcTransportRoute(testPath, JsonRpcServerTransport(a2aServer))
                a2aAgentCardRoute(A2APaths.AGENT_CARD_WELL_KNOWN_PATH, agentCard)
            }
        }.start(wait = false)

        testPort = runBlocking { ktorServer.engine.resolvedConnectors().first().port }
        serverUrl = "http://localhost:$testPort$testPath"

        httpClient = HttpClient(CIO) {
            install(Logging) {
                level = LogLevel.ALL
            }

            install(HttpTimeout) {
                requestTimeoutMillis = testTimeout.inWholeMilliseconds
            }
        }

        clientTransport = HttpJsonRpcClientTransport(
            AgentInterface(serverUrl, TransportProtocol.JSONRPC, A2AVersions.VERSION_1_0),
            httpClient
        )

        val resolvedAgentCard = runBlocking {
            UrlAgentCardResolver(
                baseUrl = serverUrl,
                path = A2APaths.AGENT_CARD_WELL_KNOWN_PATH,
                baseHttpClient = httpClient,
            ).use { it.resolve() }
        }

        client = A2AClient(
            card = resolvedAgentCard,
            transport = clientTransport,
        )
    }

    open fun tearDown() {
        clientTransport.close()
        httpClient.close()
        ktorServer.stop(gracePeriodMillis = 1000, timeoutMillis = 2000)
    }

    private fun createAgentCard(): AgentCard = AgentCard(
        name = "Hello World Agent",
        description = "Just a hello world agent",
        supportedInterfaces = listOf(
            AgentInterface(
                url = "http://localhost:9999/",
                protocolBinding = TransportProtocol.JSONRPC,
                protocolVersion = "1.0",
            )
        ),
        version = "1.0.0",
        capabilities = AgentCapabilities(
            streaming = true,
            pushNotifications = true,
            extendedAgentCard = true,
        ),
        defaultInputModes = listOf("text"),
        defaultOutputModes = listOf("text"),
        skills = listOf(
            AgentSkill(
                id = "hello_world",
                name = "Returns hello world",
                description = "just returns hello world",
                tags = listOf("hello world"),
                examples = listOf("hi", "hello world"),
            )
        ),
    )

    private fun createExtendedAgentCard(): AgentCard = createAgentCard().let { card ->
        card.copy(
            name = "Hello World Agent - Extended Edition",
            description = "The full-featured hello world agent for authenticated users.",
            version = "1.0.1",
            skills = card.skills + AgentSkill(
                id = "super_hello_world",
                name = "Returns a SUPER Hello World",
                description = "A more enthusiastic greeting, only for authenticated users.",
                tags = listOf("hello world", "super", "extended"),
                examples = listOf("super hi", "give me a super hello"),
            ),
        )
    }
}
