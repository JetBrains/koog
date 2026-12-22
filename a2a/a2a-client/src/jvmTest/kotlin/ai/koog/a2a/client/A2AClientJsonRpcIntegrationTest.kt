package ai.koog.a2a.client

import ai.koog.a2a.consts.A2AVersions
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.AgentSkill
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.test.BaseHelloWorldInteropTest
import ai.koog.a2a.transport.client.jsonrpc.http.HttpJsonRpcClientTransport
import ai.koog.test.utils.DockerAvailableCondition
import io.ktor.client.HttpClient
import io.ktor.client.plugins.logging.LogLevel
import io.ktor.client.plugins.logging.Logging
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Runs the hello-world interop scenarios from `BaseHelloWorldInteropTest` with the A2A client against the Python test
 * server over JSON-RPC on HTTP.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(DockerAvailableCondition::class)
@Execution(ExecutionMode.SAME_THREAD, reason = "Working with the same instance of test server.")
class A2AClientJsonRpcIntegrationTest : BaseHelloWorldInteropTest() {
    val testA2AServer = TestA2AServerContainer

    override val testTimeout = 10.seconds

    // Mirrors the extended card in `test-python-a2a-server/src/main.py`.
    override val expectedExtendedAgentCard = AgentCard(
        name = "Hello World Agent - Extended Edition",
        description = "The full-featured hello world agent for authenticated users.",
        supportedInterfaces = listOf(
            AgentInterface(
                url = "http://localhost:9999/",
                protocolBinding = TransportProtocol.JSONRPC,
                protocolVersion = A2AVersions.VERSION_1_0,
            )
        ),
        version = "1.0.1",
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
            ),
            AgentSkill(
                id = "super_hello_world",
                name = "Returns a SUPER Hello World",
                description = "A more enthusiastic greeting, only for authenticated users.",
                tags = listOf("hello world", "super", "extended"),
                examples = listOf("super hi", "give me a super hello"),
            ),
        ),
    )

    private val httpClient = HttpClient {
        install(Logging) {
            level = LogLevel.BODY
        }
    }

    @Suppress("HttpUrlsUsage")
    private val agentUrl by lazy { "http://${testA2AServer.host}:${testA2AServer.port}" }

    private lateinit var transport: HttpJsonRpcClientTransport

    override lateinit var client: A2AClient

    @BeforeAll
    fun setUp() = runBlocking {
        transport = HttpJsonRpcClientTransport(
            agentInterface = AgentInterface(agentUrl, TransportProtocol.JSONRPC, A2AVersions.VERSION_1_0),
            baseHttpClient = httpClient
        )

        val card = UrlAgentCardResolver(
            baseUrl = agentUrl,
            baseHttpClient = httpClient,
        ).use { it.resolve() }

        client = A2AClient(
            transport = transport,
            card = card,
        )
    }

    @AfterAll
    fun tearDown() {
        client.close()
        httpClient.close()
        testA2AServer.shutdown()
    }

    @Test
    override fun `test get extended agent card`() =
        super.`test get extended agent card`()

    @Test
    override fun `test send message`() =
        super.`test send message`()

    @Test
    override fun `test send message streaming`() =
        super.`test send message streaming`()

    @Test
    override fun `test send message streaming applies history length`() =
        super.`test send message streaming applies history length`()

    @Test
    override fun `test get task`() =
        super.`test get task`()

    @Test
    override fun `test list tasks`() =
        super.`test list tasks`()

    @Test
    override fun `test cancel task`() =
        super.`test cancel task`()

    @Test
    override fun `test subscribe to task`() =
        super.`test subscribe to task`()

    @Test
    override fun `test push notification configs`() =
        super.`test push notification configs`()
}
