package ai.koog.a2a.transport.jsonrpc

import ai.koog.a2a.consts.A2AHeaders
import ai.koog.a2a.exceptions.A2AClientException
import ai.koog.a2a.exceptions.A2AErrorCodes
import ai.koog.a2a.exceptions.A2AException
import ai.koog.a2a.exceptions.A2AInvalidParamsException
import ai.koog.a2a.exceptions.A2AMethodNotFoundException
import ai.koog.a2a.exceptions.A2APermissionDeniedException
import ai.koog.a2a.exceptions.A2ATaskNotFoundException
import ai.koog.a2a.exceptions.A2AUnauthenticatedException
import ai.koog.a2a.exceptions.BadRequest
import ai.koog.a2a.exceptions.ErrorInfo
import ai.koog.a2a.exceptions.GenericErrorData
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AgentInterface
import ai.koog.a2a.model.AgentSkill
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
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.serialization.A2AJson
import ai.koog.a2a.transport.A2AMethod
import ai.koog.a2a.transport.ClientCallContext
import ai.koog.a2a.transport.ClientTransport
import ai.koog.a2a.transport.jsonrpc.model.JSONRPC_VERSION
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcError
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcErrorResponse
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcRequest
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcResponse
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcSuccessResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

class JsonRpcClientTransportTest {
    private companion object {
        val defaultInterface = AgentInterface(
            url = "https://example.com/a2a",
            protocolBinding = TransportProtocol.JSONRPC,
            protocolVersion = "1.0",
        )
    }

    /**
     * Records the last [JsonRpcRequest] and its [ClientCallContext], and answers it with a success response carrying
     * [result] (one response per entry of [streamResults] for streaming requests).
     */
    private class TestJsonRpcClientTransport(
        private val result: JsonElement? = null,
        private val streamResults: List<JsonElement> = emptyList(),
        agentInterface: AgentInterface = defaultInterface,
    ) : JsonRpcClientTransport(agentInterface) {
        var received: JsonRpcRequest? = null
        var receivedCtx: ClientCallContext? = null

        private fun success(request: JsonRpcRequest, result: JsonElement?) =
            JsonRpcSuccessResponse(id = request.id, result = checkNotNull(result), jsonrpc = JSONRPC_VERSION)

        override suspend fun request(request: JsonRpcRequest, ctx: ClientCallContext): JsonRpcResponse {
            received = request
            receivedCtx = ctx
            return success(request, result)
        }

        override fun requestStreaming(request: JsonRpcRequest, ctx: ClientCallContext): Flow<JsonRpcResponse> {
            received = request
            receivedCtx = ctx
            return streamResults.map { success(request, it) }.asFlow()
        }

        override fun close() = Unit

        fun decodeResponse(responseJson: String): Task =
            toResponse(A2AJson.decodeFromString<JsonRpcResponse>(responseJson), Task.serializer())
    }

    private val transport = TestJsonRpcClientTransport()

    private inline fun <reified T : A2AException> assertA2AError(responseJson: String): T =
        assertFailsWith<T> { transport.decodeResponse(responseJson) }

    @Test
    fun testErrorWithoutData() {
        //language=JSON
        val responseJson = """
            {"jsonrpc": "2.0", "id": "1", "error": {"code": -32601, "message": "Method not found"}}
        """.trimIndent()

        val exception = assertA2AError<A2AMethodNotFoundException>(responseJson)

        assertEquals("Method not found", exception.message)
        assertEquals(emptyList(), exception.details)
    }

    @Test
    fun testErrorWithStringData() {
        //language=JSON
        val responseJson = """
            {"jsonrpc": "2.0", "id": "1", "error": {"code": -32602, "message": "Invalid params", "data": "Field required"}}
        """.trimIndent()

        val exception = assertA2AError<A2AInvalidParamsException>(responseJson)

        assertEquals("Invalid params", exception.message)
        assertEquals(emptyList(), exception.details)
    }

    @Test
    fun testAuthErrorCodesRestoreTypedExceptions() {
        fun authError(code: Int, message: String, reason: String) = """
            {
              "jsonrpc": "2.0",
              "id": "1",
              "error": {
                "code": $code,
                "message": "$message",
                "data": [{"@type": "type.googleapis.com/google.rpc.ErrorInfo", "reason": "$reason", "domain": "a2a-protocol.org"}]
              }
            }
        """.trimIndent()

        val unauthenticated = assertA2AError<A2AUnauthenticatedException>(
            authError(-31401, "Authentication required", "UNAUTHENTICATED")
        )
        val permissionDenied = assertA2AError<A2APermissionDeniedException>(
            authError(-31403, "Permission denied", "PERMISSION_DENIED")
        )

        assertEquals("Authentication required", unauthenticated.message)
        assertEquals(listOf(ErrorInfo(reason = "UNAUTHENTICATED")), unauthenticated.details)
        assertEquals("Permission denied", permissionDenied.message)
        assertEquals(listOf(ErrorInfo(reason = "PERMISSION_DENIED")), permissionDenied.details)
    }

    @Test
    fun testErrorWithSingleObjectData() {
        //language=JSON
        val responseJson = """
            {
              "jsonrpc": "2.0",
              "id": "1",
              "error": {
                "code": -32001,
                "message": "Task not found",
                "data": {
                  "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                  "reason": "TASK_NOT_FOUND",
                  "domain": "a2a-protocol.org"
                }
              }
            }
        """.trimIndent()

        val exception = assertA2AError<A2ATaskNotFoundException>(responseJson)

        assertEquals(listOf(ErrorInfo(reason = "TASK_NOT_FOUND")), exception.details)
    }

    @Test
    fun testErrorWithArrayDataSkipsInvalidEntries() {
        //language=JSON
        val responseJson = """
            {
              "jsonrpc": "2.0",
              "id": "1",
              "error": {
                "code": -32001,
                "message": "Task not found",
                "data": [
                  {
                    "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                    "reason": "TASK_NOT_FOUND",
                    "domain": "a2a-protocol.org",
                    "metadata": {"taskId": "task-1"}
                  },
                  "not an object",
                  {"reason": "NO_TYPE"},
                  {"@type": 42},
                  {"@type": "type.example.com/Custom", "value": 1}
                ]
              }
            }
        """.trimIndent()

        val exception = assertA2AError<A2ATaskNotFoundException>(responseJson)

        val expectedDetails = listOf(
            ErrorInfo(reason = "TASK_NOT_FOUND", metadata = mapOf("taskId" to "task-1")),
            GenericErrorData(
                raw = A2AJson.parseToJsonElement("""{"@type": "type.example.com/Custom", "value": 1}""").jsonObject,
                type = "type.example.com/Custom",
            ),
        )
        assertEquals(expectedDetails, exception.details)
    }

    @Test
    fun testErrorWithUndecodableKnownTypeKeepsRawEntry() {
        //language=JSON
        val responseJson = """
            {
              "jsonrpc": "2.0",
              "id": "1",
              "error": {
                "code": -32001,
                "message": "Task not found",
                "data": [
                  {
                    "@type": "type.googleapis.com/google.rpc.ErrorInfo",
                    "reason": "TASK_NOT_FOUND",
                    "domain": "a2a-protocol.org",
                    "metadata": {"attempt": 1}
                  }
                ]
              }
            }
        """.trimIndent()

        val exception = assertA2AError<A2ATaskNotFoundException>(responseJson)

        val rawEntry = A2AJson.parseToJsonElement(responseJson)
            .jsonObject.getValue("error")
            .jsonObject.getValue("data")
            .jsonArray.single() as JsonObject
        assertEquals(listOf(GenericErrorData(raw = rawEntry, type = ErrorInfo.TYPE)), exception.details)
    }

    @Test
    fun testSnakeCaseErrorDataIsDecoded() {
        //language=JSON
        val responseJson = """
            {
              "jsonrpc": "2.0",
              "id": "1",
              "error": {
                "code": -32602,
                "message": "Invalid params",
                "data": [
                  {
                    "@type": "type.googleapis.com/google.rpc.BadRequest",
                    "field_violations": [{"field": "message", "description": "Required", "reason": "MISSING"}]
                  }
                ]
              }
            }
        """.trimIndent()

        val exception = assertA2AError<A2AInvalidParamsException>(responseJson)

        val expectedDetails = listOf(
            BadRequest(listOf(BadRequest.FieldViolation(field = "message", description = "Required", reason = "MISSING")))
        )
        assertEquals(expectedDetails, exception.details)
    }

    @Test
    fun testUnknownErrorDataKeepsKeysAsReceived() {
        //language=JSON
        val responseJson = """
            {
              "jsonrpc": "2.0",
              "id": "1",
              "error": {
                "code": -32001,
                "message": "Task not found",
                "data": [
                  {
                    "@type": "type.example.com/Custom",
                    "user_id": "user-1",
                    "nested_value": {"retry_after": 5}
                  }
                ]
              }
            }
        """.trimIndent()

        val exception = assertA2AError<A2ATaskNotFoundException>(responseJson)

        val rawEntry = A2AJson.parseToJsonElement(responseJson)
            .jsonObject.getValue("error")
            .jsonObject.getValue("data")
            .jsonArray.single() as JsonObject
        assertEquals(listOf(GenericErrorData(raw = rawEntry, type = "type.example.com/Custom")), exception.details)
    }

    @Test
    fun testSnakeCaseResultIsDecoded() {
        //language=JSON
        val responseJson = """
            {
              "jsonrpc": "2.0",
              "id": "1",
              "result": {
                "id": "task-1",
                "context_id": "ctx-1",
                "status": {"state": "TASK_STATE_COMPLETED"}
              }
            }
        """.trimIndent()

        val expected = Task(
            id = "task-1",
            contextId = "ctx-1",
            status = TaskStatus(state = TaskState.TASK_STATE_COMPLETED),
        )
        assertEquals(expected, transport.decodeResponse(responseJson))
    }

    /**
     * Answers requests with [response] and streaming requests with [stream].
     */
    private class LambdaJsonRpcClientTransport(
        private val response: suspend (JsonRpcRequest) -> JsonRpcResponse,
        private val stream: (JsonRpcRequest) -> Flow<JsonRpcResponse> = { emptyFlow() },
    ) : JsonRpcClientTransport(defaultInterface) {
        override suspend fun request(request: JsonRpcRequest, ctx: ClientCallContext): JsonRpcResponse = response(request)

        override fun requestStreaming(request: JsonRpcRequest, ctx: ClientCallContext): Flow<JsonRpcResponse> = stream(request)

        override fun close() = Unit
    }

    private val streamedTask = Task(id = "task-1", contextId = "ctx-1", status = TaskStatus(state = TaskState.TASK_STATE_WORKING))

    @Test
    fun testTransportFailuresAreWrapped() = runTest {
        val failure = IllegalStateException("Connection lost")
        val transport = LambdaJsonRpcClientTransport(
            response = { throw failure },
            stream = { request ->
                flow {
                    emit(JsonRpcSuccessResponse(id = request.id, result = json.encodeToJsonElement<Event>(streamedTask), jsonrpc = JSONRPC_VERSION))
                    throw failure
                }
            },
        )

        val unary = assertFailsWith<A2AClientException> { transport.getTask(GetTaskRequest(id = "task-1")) }
        assertSame(failure, unary.cause)

        val received = mutableListOf<Event>()
        val streaming = assertFailsWith<A2AClientException> {
            transport.subscribeToTask(SubscribeToTaskRequest(id = "task-1")).collect { received += it }
        }
        assertSame(failure, streaming.cause)
        assertEquals(listOf<Event>(streamedTask), received)
    }

    @Test
    fun testUndecodableResultIsWrapped() = runTest {
        val transport = TestJsonRpcClientTransport(result = JsonPrimitive("not a task"))

        val e = assertFailsWith<A2AClientException> { transport.getTask(GetTaskRequest(id = "task-1")) }
        assertIs<SerializationException>(e.cause)
    }

    @Test
    fun testProtocolErrorsAndCancellationAreNotWrapped() = runTest {
        val errorTransport = LambdaJsonRpcClientTransport(
            response = { request ->
                JsonRpcErrorResponse(
                    id = request.id,
                    error = JsonRpcError(code = A2AErrorCodes.TASK_NOT_FOUND, message = "Task not found"),
                    jsonrpc = JSONRPC_VERSION,
                )
            }
        )
        assertFailsWith<A2ATaskNotFoundException> { errorTransport.getTask(GetTaskRequest(id = "task-1")) }

        val cancellation = CancellationException("Cancelled")
        val cancelledTransport = LambdaJsonRpcClientTransport(
            response = { throw cancellation },
            stream = { flow { throw cancellation } },
        )
        assertSame(cancellation, assertFailsWith<CancellationException> { cancelledTransport.getTask(GetTaskRequest(id = "task-1")) })
        assertSame(
            cancellation,
            assertFailsWith<CancellationException> { cancelledTransport.subscribeToTask(SubscribeToTaskRequest(id = "task-1")).toList() }
        )
    }

    private fun transportFor(agentInterface: AgentInterface) = TestJsonRpcClientTransport(
        result = A2AJson.encodeToJsonElement(Task(id = "task-1", status = TaskStatus(TaskState.TASK_STATE_WORKING))),
        agentInterface = agentInterface,
    )

    private fun TestJsonRpcClientTransport.receivedTenant(): String? =
        received!!.params.jsonObject["tenant"]?.let { (it as JsonPrimitive).content }

    @Test
    fun testTenantOfTheInterfaceFillsRequestsWithoutTenant() = runTest {
        val transport = transportFor(defaultInterface.copy(tenant = "acme"))

        transport.getTask(GetTaskRequest(id = "task-1"))
        assertEquals("acme", transport.receivedTenant())

        transport.getTask(GetTaskRequest(id = "task-1", tenant = ""))
        assertEquals("acme", transport.receivedTenant())

        transport.getTask(GetTaskRequest(id = "task-1", tenant = "  "))
        assertEquals("acme", transport.receivedTenant())
    }

    @Test
    fun testTenantOfTheInterfaceFillsEveryRequestType() = runTest {
        val message = Message(messageId = "m-1", role = Role.ROLE_USER, parts = listOf(TextPart("hi")))
        val pushConfig = TaskPushNotificationConfig(url = "https://example.com/hook", taskId = "task-1")
        val received = mutableListOf<JsonElement>()
        val transport = object : JsonRpcClientTransport(defaultInterface.copy(tenant = "acme")) {
            override suspend fun request(request: JsonRpcRequest, ctx: ClientCallContext): JsonRpcResponse {
                received += request.params
                return JsonRpcErrorResponse(
                    id = request.id,
                    error = JsonRpcError(code = A2AErrorCodes.INTERNAL_ERROR, message = "stop"),
                    jsonrpc = JSONRPC_VERSION,
                )
            }

            override fun requestStreaming(request: JsonRpcRequest, ctx: ClientCallContext): Flow<JsonRpcResponse> {
                received += request.params
                return emptyFlow()
            }

            override fun close() = Unit
        }

        suspend fun ignoringErrors(block: suspend () -> Unit) {
            try {
                block()
            } catch (_: A2AException) {
            }
        }
        ignoringErrors { transport.sendMessage(SendMessageRequest(message)) }
        ignoringErrors { transport.getTask(GetTaskRequest("task-1")) }
        ignoringErrors { transport.listTasks(ListTasksRequest()) }
        ignoringErrors { transport.cancelTask(CancelTaskRequest("task-1")) }
        transport.subscribeToTask(SubscribeToTaskRequest("task-1")).toList()
        ignoringErrors { transport.createTaskPushNotificationConfig(pushConfig) }
        ignoringErrors { transport.getTaskPushNotificationConfig(GetTaskPushNotificationConfigRequest("task-1", "cfg-1")) }
        ignoringErrors { transport.listTaskPushNotificationConfigs(ListTaskPushNotificationConfigsRequest("task-1")) }
        ignoringErrors {
            transport.deleteTaskPushNotificationConfig(DeleteTaskPushNotificationConfigRequest("task-1", "cfg-1"))
        }
        ignoringErrors { transport.getExtendedAgentCard(GetExtendedAgentCardRequest()) }

        // One entry per request type, in the order of the calls above
        assertEquals(List(10) { "acme" }, received.map { (it.jsonObject["tenant"] as JsonPrimitive).content })
    }

    @Test
    fun testExplicitRequestTenantWinsOverTheInterface() = runTest {
        val transport = transportFor(defaultInterface.copy(tenant = "acme"))

        transport.getTask(GetTaskRequest(id = "task-1", tenant = "other"))

        assertEquals("other", transport.receivedTenant())
    }

    @Test
    fun testBlankOrMissingInterfaceTenantLeavesRequestsAsTheyAre() = runTest {
        listOf(null, "", " ").forEach { interfaceTenant ->
            val transport = transportFor(defaultInterface.copy(tenant = interfaceTenant))

            transport.getTask(GetTaskRequest(id = "task-1"))
            assertNull(transport.receivedTenant(), "interface tenant '$interfaceTenant'")

            transport.getTask(GetTaskRequest(id = "task-1", tenant = "other"))
            assertEquals("other", transport.receivedTenant(), "interface tenant '$interfaceTenant'")
        }
    }

    @Test
    fun testTenantIsFilledForStreamingRequests() = runTest {
        val transport = TestJsonRpcClientTransport(agentInterface = defaultInterface.copy(tenant = "acme"))

        transport.subscribeToTask(SubscribeToTaskRequest("task-1")).toList()

        assertEquals("acme", transport.receivedTenant())
    }

    @Test
    fun testVersionHeaderComesFromTheInterface() = runTest {
        val transport = transportFor(defaultInterface.copy(protocolVersion = "1.0.1"))

        transport.getTask(GetTaskRequest(id = "task-1"), ClientCallContext(headers = mapOf("X-Custom" to listOf("v"))))

        assertEquals(
            mapOf("X-Custom" to listOf("v"), A2AHeaders.A2A_VERSION to listOf("1.0.1")),
            transport.receivedCtx?.headers
        )
    }

    @Test
    fun testVersionHeaderIsAddedForStreamingRequests() = runTest {
        val transport = TestJsonRpcClientTransport()

        transport.subscribeToTask(SubscribeToTaskRequest("task-1")).toList()

        assertEquals(mapOf(A2AHeaders.A2A_VERSION to listOf("1.0")), transport.receivedCtx?.headers)
    }

    @Test
    fun testVersionHeaderOfTheCallerIsKeptCaseInsensitively() = runTest {
        val transport = transportFor(defaultInterface)
        val ownVersion = mapOf("a2a-version" to listOf("1.0.7"))

        transport.getTask(GetTaskRequest(id = "task-1"), ClientCallContext(headers = ownVersion))

        assertEquals(ownVersion, transport.receivedCtx?.headers)
    }

    @Test
    fun testTransportRequiresJsonRpcInterfaceWithVersion1() {
        val grpc = assertFailsWith<IllegalArgumentException> {
            TestJsonRpcClientTransport(agentInterface = defaultInterface.copy(protocolBinding = TransportProtocol.GRPC))
        }
        assertEquals("A JSON-RPC transport requires a JSONRPC interface, but got 'GRPC': https://example.com/a2a", grpc.message)

        listOf("0.3", "2.0", "").forEach { version ->
            val e = assertFailsWith<IllegalArgumentException>(version) {
                TestJsonRpcClientTransport(agentInterface = defaultInterface.copy(protocolVersion = version))
            }
            assertEquals(
                "A JSON-RPC transport requires an interface with protocol version 1.x, " +
                    "but got '$version': https://example.com/a2a",
                e.message
            )
        }

        TestJsonRpcClientTransport(agentInterface = defaultInterface.copy(protocolVersion = "1.0.3"))
    }

    private val json = A2AJson

    private fun messageResponse(id: String, text: String) = Message(
        messageId = id,
        role = Role.ROLE_AGENT,
        parts = listOf(TextPart(text)),
        taskId = "task-123"
    )

    private inline fun <reified TRequest, reified TResponse> testAPIMethod(
        method: A2AMethod,
        request: TRequest,
        expectedResponse: TResponse,
        noinline invoke: suspend ClientTransport.(TRequest) -> TResponse,
    ) = runTest {
        val transport = TestJsonRpcClientTransport(result = json.encodeToJsonElement<TResponse>(expectedResponse))

        val actualResponse = transport.invoke(request)

        assertEquals(method.value, transport.received?.method)
        assertEquals(request, json.decodeFromJsonElement<TRequest>(transport.received!!.params))
        assertEquals(expectedResponse, actualResponse)
    }

    private inline fun <reified TRequest> testAPIMethodStreaming(
        method: A2AMethod,
        request: TRequest,
        expectedEvents: List<Event>,
        noinline invoke: ClientTransport.(TRequest) -> Flow<Event>,
    ) = runTest {
        val transport = TestJsonRpcClientTransport(
            streamResults = expectedEvents.map { json.encodeToJsonElement<Event>(it) }
        )

        val actualEvents = transport.invoke(request).toList()

        assertEquals(method.value, transport.received?.method)
        assertEquals(request, json.decodeFromJsonElement<TRequest>(transport.received!!.params))
        assertEquals(expectedEvents, actualEvents)
    }

    @Test
    fun testGetExtendedAgentCard() = testAPIMethod(
        method = A2AMethod.GetExtendedAgentCard,
        request = GetExtendedAgentCardRequest(),
        expectedResponse = AgentCard(
            name = "Test Agent",
            description = "A test agent",
            supportedInterfaces = listOf(
                AgentInterface(
                    url = "https://api.example.com/a2a",
                    protocolBinding = TransportProtocol.JSONRPC,
                    protocolVersion = "1.0",
                )
            ),
            version = "1.0.0",
            capabilities = AgentCapabilities(),
            defaultInputModes = listOf("text/plain"),
            defaultOutputModes = listOf("text/plain"),
            skills = listOf(
                AgentSkill(
                    id = "test-skill",
                    name = "Test Skill",
                    description = "A test skill",
                    tags = listOf("test")
                )
            )
        ),
        invoke = { getExtendedAgentCard(it) }
    )

    private val sendMessageRequest = SendMessageRequest(
        message = Message(
            messageId = "msg-1",
            role = Role.ROLE_USER,
            parts = listOf(TextPart("Hello, agent!")),
            taskId = "task-123"
        )
    )

    @Test
    fun testSendMessage() = testAPIMethod<SendMessageRequest, ResponseEvent>(
        method = A2AMethod.SendMessage,
        request = sendMessageRequest,
        expectedResponse = messageResponse("msg-456", "Hello, user! How can I help you?"),
        invoke = { sendMessage(it) }
    )

    @Test
    fun testSendMessageStreaming() = testAPIMethodStreaming(
        method = A2AMethod.SendMessageStreaming,
        request = sendMessageRequest,
        expectedEvents = listOf(
            messageResponse("msg-stream-1", "Streaming response part 1"),
            messageResponse("msg-stream-2", "Streaming response part 2"),
        ),
        invoke = { sendMessageStreaming(it) }
    )

    @Test
    fun testGetTask() = testAPIMethod(
        method = A2AMethod.GetTask,
        request = GetTaskRequest(id = "task-123", historyLength = 10),
        expectedResponse = Task(
            id = "task-123",
            contextId = "context-456",
            status = TaskStatus(
                state = TaskState.TASK_STATE_WORKING,
                message = Message(
                    messageId = "status-message",
                    role = Role.ROLE_AGENT,
                    parts = listOf(TextPart("Working on your request..."))
                )
            ),
            history = listOf(
                Message(
                    messageId = "history-message",
                    role = Role.ROLE_USER,
                    parts = listOf(TextPart("Hello, agent!")),
                    taskId = "task-123"
                )
            )
        ),
        invoke = { getTask(it) }
    )

    @Test
    fun testListTasks() = testAPIMethod(
        method = A2AMethod.ListTasks,
        request = ListTasksRequest(
            contextId = "context-456",
            status = TaskState.TASK_STATE_WORKING,
            pageSize = 10,
        ),
        expectedResponse = ListTasksResponse(
            tasks = listOf(
                Task(
                    id = "task-123",
                    contextId = "context-456",
                    status = TaskStatus(state = TaskState.TASK_STATE_WORKING)
                ),
                Task(
                    id = "task-789",
                    contextId = "context-456",
                    status = TaskStatus(state = TaskState.TASK_STATE_WORKING)
                )
            ),
            nextPageToken = "next-page-token",
            pageSize = 10,
            totalSize = 2,
        ),
        invoke = { listTasks(it) }
    )

    @Test
    fun testCancelTask() = testAPIMethod(
        method = A2AMethod.CancelTask,
        request = CancelTaskRequest(id = "task-123"),
        expectedResponse = Task(
            id = "task-123",
            contextId = "context-456",
            status = TaskStatus(state = TaskState.TASK_STATE_CANCELED)
        ),
        invoke = { cancelTask(it) }
    )

    @Test
    fun testSubscribeToTask() = testAPIMethodStreaming(
        method = A2AMethod.SubscribeToTask,
        request = SubscribeToTaskRequest(id = "task-123"),
        expectedEvents = listOf(
            Task(
                id = "task-123",
                contextId = "context-456",
                status = TaskStatus(state = TaskState.TASK_STATE_WORKING)
            ),
            messageResponse("msg-stream-1", "Still working..."),
        ),
        invoke = { subscribeToTask(it) }
    )

    private val pushNotificationConfig = TaskPushNotificationConfig(
        taskId = "task-123",
        id = "notification-config-1",
        url = "https://webhook.example.com/notifications",
        token = "webhook-token-123"
    )

    @Test
    fun testCreateTaskPushNotificationConfig() = testAPIMethod(
        method = A2AMethod.CreateTaskPushNotificationConfig,
        request = pushNotificationConfig,
        expectedResponse = pushNotificationConfig,
        invoke = { createTaskPushNotificationConfig(it) }
    )

    @Test
    fun testGetTaskPushNotificationConfig() = testAPIMethod(
        method = A2AMethod.GetTaskPushNotificationConfig,
        request = GetTaskPushNotificationConfigRequest(taskId = "task-123", id = "notification-config-1"),
        expectedResponse = pushNotificationConfig,
        invoke = { getTaskPushNotificationConfig(it) }
    )

    @Test
    fun testListTaskPushNotificationConfigs() = testAPIMethod(
        method = A2AMethod.ListTaskPushNotificationConfigs,
        request = ListTaskPushNotificationConfigsRequest(taskId = "task-123"),
        expectedResponse = ListTaskPushNotificationConfigsResponse(
            configs = listOf(
                pushNotificationConfig,
                TaskPushNotificationConfig(
                    taskId = "task-123",
                    id = "notification-config-2",
                    url = "https://webhook2.example.com/notifications",
                    token = "webhook-token-456"
                )
            ),
            nextPageToken = "",
        ),
        invoke = { listTaskPushNotificationConfigs(it) }
    )

    @Test
    fun testDeleteTaskPushNotificationConfig() = testAPIMethod(
        method = A2AMethod.DeleteTaskPushNotificationConfig,
        request = DeleteTaskPushNotificationConfigRequest(taskId = "task-123", id = "notification-config-1"),
        expectedResponse = Unit,
        invoke = { deleteTaskPushNotificationConfig(it) }
    )
}
