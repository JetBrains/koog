package ai.koog.a2a.client

import ai.koog.a2a.exceptions.A2APushNotificationNotSupportedException
import ai.koog.a2a.exceptions.A2AUnsupportedOperationException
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
import ai.koog.a2a.model.Request
import ai.koog.a2a.model.ResponseEvent
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.transport.ClientCallContext
import ai.koog.a2a.transport.ClientTransport
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class A2AClientTest {
    private val message = Message(messageId = "m-1", role = Role.ROLE_USER, parts = listOf(TextPart("hi")))
    private val task = Task(id = "task-1", status = TaskStatus(TaskState.TASK_STATE_WORKING))

    private fun card(
        interfaces: List<AgentInterface>,
        capabilities: AgentCapabilities = AgentCapabilities(
            streaming = true,
            pushNotifications = true,
            extendedAgentCard = true,
        ),
    ) = AgentCard(
        name = "Test Agent",
        description = "A test agent",
        supportedInterfaces = interfaces,
        version = "1.0.0",
        defaultInputModes = listOf("text/plain"),
        defaultOutputModes = listOf("text/plain"),
        skills = emptyList(),
        capabilities = capabilities,
    )

    private val jsonRpcInterface = AgentInterface(
        url = "https://example.com/a2a",
        protocolBinding = TransportProtocol.JSONRPC,
        protocolVersion = "1.0",
        tenant = "acme",
    )

    private fun client(card: AgentCard, transport: RecordingTransport = RecordingTransport()) =
        A2AClient(card, transport)

    @Test
    fun testRequestsAndContextAreSentToTheTransportUnchanged() = runTest {
        val transport = RecordingTransport()
        val client = client(card(listOf(jsonRpcInterface)), transport)
        val ctx = ClientCallContext(headers = mapOf("X-Custom" to listOf("v")))

        client.getTask(GetTaskRequest("task-1"), ctx)

        assertEquals(listOf<Request>(GetTaskRequest("task-1")), transport.requests)
        assertEquals(listOf(ctx), transport.contexts)
    }

    @Test
    fun testPrepareContextOverrideIsAppliedToUnaryAndStreamingCalls() = runTest {
        val transport = RecordingTransport()
        val client = object : A2AClient(card(listOf(jsonRpcInterface)), transport) {
            override fun prepareContext(ctx: ClientCallContext): ClientCallContext =
                ctx.copy(headers = ctx.headers + ("Authorization" to listOf("Bearer token")))
        }
        val ctx = ClientCallContext(headers = mapOf("X-Custom" to listOf("v")))
        val prepared = ClientCallContext(
            headers = mapOf("X-Custom" to listOf("v"), "Authorization" to listOf("Bearer token"))
        )

        client.getTask(GetTaskRequest("task-1"), ctx)
        client.sendMessageStreaming(SendMessageRequest(message), ctx).toList()

        assertEquals(listOf(prepared, prepared), transport.contexts)
    }

    @Test
    fun testGetExtendedAgentCardReturnsTheExtendedCardAndKeepsTheClientCard() = runTest {
        val publicCard = card(listOf(jsonRpcInterface))
        val extendedCard = card(listOf(jsonRpcInterface.copy(tenant = "extended")), AgentCapabilities(streaming = true))
        val transport = RecordingTransport(extendedCard = extendedCard)
        val client = client(publicCard, transport)

        assertEquals(extendedCard, client.getExtendedAgentCard(GetExtendedAgentCardRequest()))

        assertEquals(publicCard, client.card)
    }

    @Test
    fun testGetExtendedAgentCardKeepsWorkingWhenTheExtendedCardOmitsTheCapability() = runTest {
        val extendedCard = card(listOf(jsonRpcInterface), AgentCapabilities(streaming = true))
        val client = client(card(listOf(jsonRpcInterface)), RecordingTransport(extendedCard = extendedCard))

        assertEquals(extendedCard, client.getExtendedAgentCard(GetExtendedAgentCardRequest()))
        assertEquals(extendedCard, client.getExtendedAgentCard(GetExtendedAgentCardRequest()))
    }

    @Test
    fun testGetExtendedAgentCardFailsWhenTheCardDoesNotDeclareTheCapability() = runTest {
        val transport = RecordingTransport()
        val client = client(card(listOf(jsonRpcInterface), AgentCapabilities()), transport)

        assertFailsWith<A2AUnsupportedOperationException> { client.getExtendedAgentCard(GetExtendedAgentCardRequest()) }
        assertEquals(emptyList(), transport.requests)
    }

    @Test
    fun testCapabilityChecksReadTheClientCard() = runTest {
        val client = client(card(listOf(jsonRpcInterface), AgentCapabilities()))

        assertFailsWith<A2AUnsupportedOperationException> { client.sendMessageStreaming(SendMessageRequest(message)) }
        assertFailsWith<A2AUnsupportedOperationException> { client.subscribeToTask(SubscribeToTaskRequest("task-1")) }
        assertFailsWith<A2APushNotificationNotSupportedException> {
            client.getTaskPushNotificationConfig(GetTaskPushNotificationConfigRequest("task-1", "cfg-1"))
        }
    }

    private inner class RecordingTransport(
        private val extendedCard: AgentCard = card(emptyList()),
    ) : ClientTransport {
        val requests = mutableListOf<Request>()
        val contexts = mutableListOf<ClientCallContext>()

        override suspend fun getExtendedAgentCard(
            request: GetExtendedAgentCardRequest,
            ctx: ClientCallContext
        ): AgentCard {
            requests += request
            return extendedCard
        }

        override suspend fun sendMessage(request: SendMessageRequest, ctx: ClientCallContext): ResponseEvent {
            requests += request
            return task
        }

        override fun sendMessageStreaming(request: SendMessageRequest, ctx: ClientCallContext): Flow<Event> {
            requests += request
            contexts += ctx
            return emptyFlow()
        }

        override suspend fun getTask(request: GetTaskRequest, ctx: ClientCallContext): Task {
            requests += request
            contexts += ctx
            return task
        }

        override suspend fun listTasks(request: ListTasksRequest, ctx: ClientCallContext): ListTasksResponse {
            requests += request
            return ListTasksResponse(tasks = emptyList(), nextPageToken = "", pageSize = 0, totalSize = 0)
        }

        override suspend fun cancelTask(request: CancelTaskRequest, ctx: ClientCallContext): Task {
            requests += request
            return task
        }

        override fun subscribeToTask(request: SubscribeToTaskRequest, ctx: ClientCallContext): Flow<Event> {
            requests += request
            return emptyFlow()
        }

        override suspend fun createTaskPushNotificationConfig(
            request: TaskPushNotificationConfig,
            ctx: ClientCallContext
        ): TaskPushNotificationConfig {
            requests += request
            return request
        }

        override suspend fun getTaskPushNotificationConfig(
            request: GetTaskPushNotificationConfigRequest,
            ctx: ClientCallContext
        ): TaskPushNotificationConfig {
            requests += request
            return TaskPushNotificationConfig(url = "https://example.com/hook")
        }

        override suspend fun listTaskPushNotificationConfigs(
            request: ListTaskPushNotificationConfigsRequest,
            ctx: ClientCallContext
        ): ListTaskPushNotificationConfigsResponse {
            requests += request
            return ListTaskPushNotificationConfigsResponse()
        }

        override suspend fun deleteTaskPushNotificationConfig(
            request: DeleteTaskPushNotificationConfigRequest,
            ctx: ClientCallContext
        ) {
            requests += request
        }

        override fun close() {}
    }
}
