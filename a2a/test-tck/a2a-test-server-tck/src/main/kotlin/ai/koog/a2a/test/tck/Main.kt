package ai.koog.a2a.test.tck

import ai.koog.a2a.consts.A2APaths
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.AgentSkill
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.notifications.InMemoryPushNotificationConfigStorage
import ai.koog.a2a.server.notifications.SimplePushNotificationSender
import ai.koog.a2a.transport.jsonrpc.JsonRpcServerTransport
import ai.koog.a2a.transport.server.jsonrpc.http.a2aAgentCardRoute
import ai.koog.a2a.transport.server.jsonrpc.http.a2aJsonRpcTransportRoute
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE

private val logger = KotlinLogging.logger {}

private const val PORT = 9999

fun main() {
    logger.info { "Starting TCK A2A Agent on http://localhost:$PORT" }

    val agentCard = AgentCard(
        name = "TCK A2A Agent",
        description = "A2A agent for validating the Koog A2A SDK with the A2A Technology Compatibility Kit (TCK)",
        version = "1.0.0",
        supportedInterfaces = listOf(
            // The TCK client posts to the base URL with a trailing slash, so JSON-RPC is served at the root path.
            AgentInterface(
                url = "http://localhost:$PORT",
                protocolBinding = TransportProtocol.JSONRPC,
                protocolVersion = "1.0",
            )
        ),
        capabilities = AgentCapabilities(
            streaming = true,
            pushNotifications = true,
            extendedAgentCard = true,
        ),
        defaultInputModes = listOf("text"),
        defaultOutputModes = listOf("text"),
        skills = listOf(
            AgentSkill(
                id = "tck",
                name = "TCK Agent",
                description = "Behaves according to the message id prefix sent by the TCK",
                tags = listOf("tck"),
            )
        ),
    )

    /*
     * Spec 13.3 requires authentication for the extended card, but the TCK cannot send credentials (it treats
     * HTTP 401/403 as a skip), so this test server serves it openly.
     */
    val agentCardExtended = agentCard.copy(
        name = "TCK A2A Agent - Extended",
        description = "The extended agent card of the TCK A2A agent",
    )

    // The server answers the push RPCs with -32003 unless it has both a config storage and a sender.
    val pushSender = SimplePushNotificationSender()

    val a2aServer = A2AServer(
        agentExecutor = TckAgentExecutor(),
        agentCard = agentCard,
        agentCardExtended = agentCardExtended,
        pushConfigStorage = InMemoryPushNotificationConfigStorage(),
        pushSender = pushSender,
    )

    try {
        embeddedServer(Netty, port = PORT) {
            install(SSE)

            routing {
                a2aJsonRpcTransportRoute("/", JsonRpcServerTransport(a2aServer))
                a2aAgentCardRoute(A2APaths.AGENT_CARD_WELL_KNOWN_PATH, agentCard)
            }
        }.start(wait = true)
    } finally {
        pushSender.close()
    }
}
