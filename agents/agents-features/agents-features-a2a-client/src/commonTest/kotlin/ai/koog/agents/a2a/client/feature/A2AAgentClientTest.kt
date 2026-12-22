package ai.koog.agents.a2a.client.feature

import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.CancelTaskRequest
import ai.koog.a2a.model.DeleteTaskPushNotificationConfigRequest
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.GetExtendedAgentCardRequest
import ai.koog.a2a.model.GetTaskPushNotificationConfigRequest
import ai.koog.a2a.model.GetTaskRequest
import ai.koog.a2a.model.ListTaskPushNotificationConfigsRequest
import ai.koog.a2a.model.ListTaskPushNotificationConfigsResponse
import ai.koog.a2a.model.ListTasksRequest
import ai.koog.a2a.model.ListTasksResponse
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.ResponseEvent
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.transport.ClientCallContext
import ai.koog.a2a.transport.ClientTransport
import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.context.AIAgentContext
import ai.koog.agents.core.agent.functionalStrategy
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

class A2AAgentClientTest {
    private val agentCard = AgentCard(
        name = "Weather agent",
        description = "Test agent",
        supportedInterfaces = listOf(
            AgentInterface(
                url = "http://localhost/",
                protocolBinding = TransportProtocol.JSONRPC,
                protocolVersion = "1.0",
            )
        ),
        version = "1.0.0",
        defaultInputModes = listOf("text"),
        defaultOutputModes = listOf("text"),
        skills = emptyList(),
        capabilities = AgentCapabilities(),
    )

    /**
     * Answers every SendMessage with the same agent message; the other operations are not expected.
     */
    private class ReplyingTransport(private val reply: String) : ClientTransport {
        val requests = mutableListOf<SendMessageRequest>()

        override suspend fun sendMessage(request: SendMessageRequest, ctx: ClientCallContext): ResponseEvent {
            requests += request
            return Message(messageId = "reply-1", role = Role.ROLE_AGENT, parts = listOf(TextPart(reply)))
        }

        override suspend fun getExtendedAgentCard(request: GetExtendedAgentCardRequest, ctx: ClientCallContext): AgentCard =
            unexpected()

        override fun sendMessageStreaming(request: SendMessageRequest, ctx: ClientCallContext): Flow<Event> =
            unexpected()

        override suspend fun getTask(request: GetTaskRequest, ctx: ClientCallContext): Task = unexpected()

        override suspend fun listTasks(request: ListTasksRequest, ctx: ClientCallContext): ListTasksResponse =
            unexpected()

        override suspend fun cancelTask(request: CancelTaskRequest, ctx: ClientCallContext): Task = unexpected()

        override fun subscribeToTask(request: SubscribeToTaskRequest, ctx: ClientCallContext): Flow<Event> =
            unexpected()

        override suspend fun createTaskPushNotificationConfig(
            request: TaskPushNotificationConfig,
            ctx: ClientCallContext
        ): TaskPushNotificationConfig = unexpected()

        override suspend fun getTaskPushNotificationConfig(
            request: GetTaskPushNotificationConfigRequest,
            ctx: ClientCallContext
        ): TaskPushNotificationConfig = unexpected()

        override suspend fun listTaskPushNotificationConfigs(
            request: ListTaskPushNotificationConfigsRequest,
            ctx: ClientCallContext
        ): ListTaskPushNotificationConfigsResponse = unexpected()

        override suspend fun deleteTaskPushNotificationConfig(
            request: DeleteTaskPushNotificationConfigRequest,
            ctx: ClientCallContext
        ): Unit = unexpected()

        override fun close() {}

        private fun unexpected(): Nothing = throw UnsupportedOperationException("Not expected to be called")
    }

    /**
     * Sends [question] to the agent registered as [agentId] and returns the text of its reply.
     */
    private suspend fun AIAgentContext.ask(agentId: String, question: String): String =
        withA2AAgentClient {
            val request = SendMessageRequest(
                message = Message(messageId = "question-1", role = Role.ROLE_USER, parts = listOf(TextPart(question)))
            )
            val reply = a2aClientOrThrow(agentId).sendMessage(request)
            assertIs<Message>(reply)
            reply.parts.filterIsInstance<TextPart>().joinToString("\n") { it.text }
        }

    private fun askAgent(agentId: String, clients: Map<String, A2AClient>): AIAgent<String, String> {
        val strategy = functionalStrategy<String, String>("ask-a2a-agent") { question -> ask(agentId, question) }

        return AIAgent(
            promptExecutor = getMockExecutor {},
            llmModel = LLModel(LLMProvider.OpenAI, "test-model"),
            strategy = strategy,
        ) {
            install(A2AAgentClient) {
                a2aClients = clients
            }
        }
    }

    @Test
    fun testNodeSendsMessageThroughRegisteredClient() = runTest {
        val transport = ReplyingTransport("Sunny")
        val agent = askAgent("weather", mapOf("weather" to A2AClient(agentCard, transport)))

        val answer = agent.run("What is the weather?")

        assertEquals("Sunny", answer)
        assertEquals(
            listOf(
                SendMessageRequest(
                    Message(messageId = "question-1", role = Role.ROLE_USER, parts = listOf(TextPart("What is the weather?")))
                )
            ),
            transport.requests,
        )
    }

    @Test
    fun testNodeFailsForUnregisteredAgentId() = runTest {
        val agent = askAgent("unknown", mapOf("weather" to A2AClient(agentCard, ReplyingTransport("Sunny"))))

        assertFailsWith<NoSuchElementException> {
            agent.run("What is the weather?")
        }
    }

    @Test
    fun testGraphStrategyNodeSendsMessageThroughRegisteredClient() = runTest {
        val transport = ReplyingTransport("Sunny")
        val graphStrategy = strategy<String, String>("ask-a2a-agent-graph") {
            val askWeatherAgent by node<String, String> { question -> ask("weather", question) }

            edge(nodeStart forwardTo askWeatherAgent)
            edge(askWeatherAgent forwardTo nodeFinish)
        }
        val agent = AIAgent(
            promptExecutor = getMockExecutor {},
            llmModel = LLModel(LLMProvider.OpenAI, "test-model"),
            strategy = graphStrategy,
        ) {
            install(A2AAgentClient) {
                a2aClients = mapOf("weather" to A2AClient(agentCard, transport))
            }
        }

        val answer = agent.run("What is the weather?")

        assertEquals("Sunny", answer)
        assertEquals(
            listOf(
                SendMessageRequest(
                    Message(messageId = "question-1", role = Role.ROLE_USER, parts = listOf(TextPart("What is the weather?")))
                )
            ),
            transport.requests,
        )
    }
}
