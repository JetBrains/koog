package ai.koog.agents.a2a.server.feature

import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.server.A2AServer
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.agentMessage
import ai.koog.a2a.server.turn.sendTask
import ai.koog.a2a.transport.ServerCallContext
import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.context.AIAgentFunctionalContext
import ai.koog.agents.core.agent.functionalStrategy
import ai.koog.agents.core.dsl.builder.node
import ai.koog.agents.core.dsl.builder.strategy
import ai.koog.agents.testing.tools.getMockExecutor
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class A2AAgentServerTest {
    private val agentCard = AgentCard(
        name = "Test agent",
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

    private val request = SendMessageRequest(
        Message(messageId = "user-1", role = Role.ROLE_USER, parts = listOf(TextPart("Hello")))
    )

    /**
     * Runs a Koog agent with the [A2AAgentServer] feature installed for each turn, and the agent runs [body].
     */
    private class KoogAgentExecutor(
        private val body: suspend AIAgentFunctionalContext.() -> String,
    ) : AgentExecutor {
        override suspend fun execute(context: RequestContext<SendMessageRequest>, eventProcessor: TurnEventProcessor) {
            val agent = AIAgent(
                promptExecutor = getMockExecutor {},
                llmModel = LLModel(LLMProvider.OpenAI, "test-model"),
                strategy = functionalStrategy<String, String>("a2a-server-test") { body() },
            ) {
                install(A2AAgentServer) {
                    this.context = context
                    this.eventProcessor = eventProcessor
                }
            }
            agent.run("Hello")
        }
    }

    @Test
    fun testNodeReadsRequestContextOfTheTurn() = runTest {
        var contextInAgent: RequestContext<SendMessageRequest>? = null
        var contextInExecutor: RequestContext<SendMessageRequest>? = null
        val executor = object : AgentExecutor {
            private val delegate = KoogAgentExecutor {
                contextInAgent = withA2AAgentServer { context }
                withA2AAgentServer { eventProcessor.sendTask(TaskState.TASK_STATE_COMPLETED) }
                ""
            }

            override suspend fun execute(
                context: RequestContext<SendMessageRequest>,
                eventProcessor: TurnEventProcessor
            ) {
                contextInExecutor = context
                delegate.execute(context, eventProcessor)
            }
        }
        val server = A2AServer(executor, agentCard, coroutineScope = backgroundScope)

        server.onSendMessage(request, ServerCallContext())

        assertSame(contextInExecutor, contextInAgent)
        assertEquals(request.message.parts, contextInAgent?.params?.message?.parts)
    }

    @Test
    fun testNodeSendsEventsThroughEventProcessorOfTheTurn() = runTest {
        val executor = KoogAgentExecutor {
            withA2AAgentServer {
                eventProcessor.sendTask(
                    TaskState.TASK_STATE_COMPLETED,
                    eventProcessor.agentMessage(listOf(TextPart("Hi there"))),
                )
            }
            ""
        }
        val server = A2AServer(executor, agentCard, coroutineScope = backgroundScope)

        val response = server.onSendMessage(request, ServerCallContext())

        assertIs<Task>(response)
        assertEquals(TaskState.TASK_STATE_COMPLETED, response.status.state)
        assertEquals(listOf(TextPart("Hi there")), response.status.message?.parts)
    }

    @Test
    fun testGraphStrategyNodeSendsEventsThroughEventProcessorOfTheTurn() = runTest {
        val graphStrategy = strategy<String, String>("a2a-server-graph-test") {
            val completeTask by node<String, String> { answer ->
                withA2AAgentServer {
                    eventProcessor.sendTask(
                        TaskState.TASK_STATE_COMPLETED,
                        eventProcessor.agentMessage(listOf(TextPart(answer))),
                    )
                }
                answer
            }

            edge(nodeStart forwardTo completeTask)
            edge(completeTask forwardTo nodeFinish)
        }
        val executor = object : AgentExecutor {
            override suspend fun execute(
                context: RequestContext<SendMessageRequest>,
                eventProcessor: TurnEventProcessor
            ) {
                val agent = AIAgent(
                    promptExecutor = getMockExecutor {},
                    llmModel = LLModel(LLMProvider.OpenAI, "test-model"),
                    strategy = graphStrategy,
                ) {
                    install(A2AAgentServer) {
                        this.context = context
                        this.eventProcessor = eventProcessor
                    }
                }
                agent.run("Hi there")
            }
        }
        val server = A2AServer(executor, agentCard, coroutineScope = backgroundScope)

        val response = server.onSendMessage(request, ServerCallContext())

        assertIs<Task>(response)
        assertEquals(TaskState.TASK_STATE_COMPLETED, response.status.state)
        assertEquals(listOf(TextPart("Hi there")), response.status.message?.parts)
    }
}
