package ai.koog.a2a.transport.server.jsonrpc.http

import ai.koog.a2a.annotations.InternalA2AApi
import ai.koog.a2a.consts.A2APaths
import ai.koog.a2a.consts.A2AVersions
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.transport.RequestHandler
import ai.koog.a2a.transport.ServerCallContext
import ai.koog.a2a.transport.jsonrpc.JSONRPCServerTransport
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.engine.ApplicationEngine
import io.ktor.server.engine.ApplicationEngineFactory
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * Standalone Ktor server implementing the A2A JSON-RPC server transport, for serving a single agent or for quick
 * prototyping.
 *
 * To integrate one or more agents into an existing Ktor server, use [a2aJsonRpcTransportRoute] and
 * [a2aAgentCardRoute] instead.
 *
 * Example usage:
 * ```kotlin
 * val transport = HttpJSONRPCServerTransport(A2AServer(...))
 *
 * transport.start(Netty, 8080, "/my-agent", agentCard = AgentCard(...), agentCardPath = "/my-agent-card.json")
 * val port = transport.boundPort()
 * transport.stop()
 * ```
 *
 * @param requestHandler The handler of the requests received by the transport, usually an instance of
 * [ai.koog.a2a.server.A2AServer] or its custom implementation.
 * @param supportedVersions The A2A protocol versions accepted in the `A2A-Version` header, see
 * [JSONRPCServerTransport].
 */
@OptIn(InternalA2AApi::class)
public class HttpJSONRPCServerTransport(
    requestHandler: RequestHandler,
    supportedVersions: Set<String> = A2AVersions.SUPPORTED_VERSIONS,
) : JSONRPCServerTransport(requestHandler, supportedVersions) {

    /**
     * The running server instance, `null` while the server is not started.
     */
    private var server: EmbeddedServer<*, *>? = null
    private var serverMutex = Mutex()

    /**
     * Starts an embedded Ktor server with the given [engineFactory] that handles A2A JSON-RPC requests at [path], and
     * optionally serves the [agentCard].
     *
     * @param engineFactory The application engine factory.
     * @param port The port the server listens on; `0` picks a free port, which [boundPort] then returns (with
     * `wait = false`).
     * @param path The JSON-RPC endpoint path that handles incoming requests.
     * @param wait Whether to block until the server is stopped.
     * @param agentCard The [AgentCard] to serve at [agentCardPath], if any.
     * @param agentCardPath The path at which the [agentCard] is served.
     * @param agentCardCacheMaxAge The `Cache-Control` `max-age` of the served [agentCard]; `null` omits the header. See
     * [a2aAgentCardRoute].
     * @param agentCardLastModified The `Last-Modified` of the served [agentCard]; `null` omits the header. Defaults to
     * the time the server is started. See [a2aAgentCardRoute].
     * @param heartbeatPeriod The period of the opt-in SSE heartbeats that detect disconnected streaming clients and keep
     * idle streams alive; `null` sends none. See [a2aJsonRpcTransportRoute].
     * @param customizeCallContext Customizes the [ServerCallContext] of every request; by default the context built from
     * the request headers is used unchanged. See [a2aJsonRpcTransportRoute].
     * @throws IllegalStateException If the server is already running.
     */
    public suspend fun <TEngine : ApplicationEngine, TConfiguration : ApplicationEngine.Configuration> start(
        engineFactory: ApplicationEngineFactory<TEngine, TConfiguration>,
        port: Int,
        path: String,
        wait: Boolean = false,
        agentCard: AgentCard? = null,
        agentCardPath: String = A2APaths.AGENT_CARD_WELL_KNOWN_PATH,
        agentCardCacheMaxAge: Duration? = 1.hours,
        agentCardLastModified: Instant? = Clock.System.now(),
        heartbeatPeriod: Duration? = null,
        customizeCallContext: suspend ApplicationCall.(ServerCallContext) -> ServerCallContext = { it },
    ): Unit = serverMutex.withLock {
        check(server == null) { "Server is already configured and running. Stop it before starting a new one." }

        server = embeddedServer(engineFactory, port) {
            install(SSE)

            routing {
                install(CORS) {
                    anyHost()
                    allowNonSimpleContentTypes = true
                }

                a2aJsonRpcTransportRoute(path, this@HttpJSONRPCServerTransport, heartbeatPeriod, customizeCallContext)

                if (agentCard != null) {
                    a2aAgentCardRoute(agentCardPath, agentCard, agentCardCacheMaxAge, agentCardLastModified)
                }
            }
        }.startSuspend(wait = wait)
    }

    /**
     * Stops the server gracefully within the specified time limits.
     *
     * @param gracePeriodMillis The time in milliseconds to allow ongoing requests to finish before shutting down.
     * @param timeoutMillis The maximum time in milliseconds to wait for the server to stop.
     * @throws IllegalStateException If the server is not running.
     */
    public suspend fun stop(gracePeriodMillis: Long = 1000, timeoutMillis: Long = 2000): Unit = serverMutex.withLock {
        check(server != null) { "Server is not configured or running." }

        server?.stopSuspend(gracePeriodMillis, timeoutMillis)
        server = null
    }

    /**
     * Returns the port the running server is bound to; useful when it was started on port `0`.
     *
     * Call it after `start(..., wait = false)`: `start(..., wait = true)` blocks until the server stops.
     *
     * @throws IllegalStateException If the server is not running.
     */
    public suspend fun boundPort(): Int = serverMutex.withLock {
        checkNotNull(server) { "Server is not configured or running." }.engine.resolvedConnectors().first().port
    }
}
