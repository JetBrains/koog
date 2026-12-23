package ai.koog.a2a.transport.jsonrpc

import ai.koog.a2a.consts.A2AHeaders
import ai.koog.a2a.exceptions.A2AErrorCodes
import ai.koog.a2a.exceptions.A2AErrorReasons
import ai.koog.a2a.exceptions.A2AException
import ai.koog.a2a.exceptions.A2AInternalErrorException
import ai.koog.a2a.exceptions.A2APermissionDeniedException
import ai.koog.a2a.exceptions.A2ATaskNotFoundException
import ai.koog.a2a.exceptions.A2AUnauthenticatedException
import ai.koog.a2a.exceptions.A2AUnsupportedOperationException
import ai.koog.a2a.exceptions.ErrorData
import ai.koog.a2a.exceptions.ErrorInfo
import ai.koog.a2a.exceptions.GenericErrorData
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.CancelTaskRequest
import ai.koog.a2a.model.DeleteTaskPushNotificationConfigRequest
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.GetExtendedAgentCardRequest
import ai.koog.a2a.model.GetTaskPushNotificationConfigRequest
import ai.koog.a2a.model.GetTaskRequest
import ai.koog.a2a.model.ListTaskPushNotificationConfigsRequest
import ai.koog.a2a.model.ListTasksRequest
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.serialization.A2AJson
import ai.koog.a2a.transport.A2AMethod
import ai.koog.a2a.transport.RequestHandler
import ai.koog.a2a.transport.ServerCallContext
import ai.koog.a2a.transport.StateKey
import ai.koog.a2a.transport.jsonrpc.model.JSONRPC_VERSION
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcError
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcErrorResponse
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcRequest
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcResponse
import ai.koog.a2a.transport.jsonrpc.model.JsonRpcSuccessResponse
import ai.koog.a2a.transport.jsonrpc.model.RequestId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class JsonRpcServerTransportTest {
    private val json = A2AJson

    private val requestId = RequestId.StringId("test-1")

    private val v1Ctx = ServerCallContext(mapOf(A2AHeaders.A2A_VERSION to listOf("1.0")))

    private val getTaskParams = json.encodeToJsonElement(GetTaskRequest(id = "task-1"))
    private val subscribeParams = json.encodeToJsonElement(SubscribeToTaskRequest(id = "task-1"))

    /**
     * What the transport passed to `respond` and, if the response was streamed, the collected stream.
     */
    private class Outcome(val responses: List<JsonRpcResponse>, val streamed: List<JsonRpcResponse>?)

    private fun rawRequest(method: String, params: JsonElement = JsonNull, id: RequestId = requestId): String =
        json.encodeToString(JsonRpcRequest(id = id, method = method, params = params, jsonrpc = JSONRPC_VERSION))

    private suspend fun JsonRpcServerTransport.handle(
        requestRaw: String,
        ctx: ServerCallContext = v1Ctx,
        customizeCallContext: suspend (ServerCallContext) -> ServerCallContext = { it },
    ): Outcome {
        val responses = mutableListOf<JsonRpcResponse>()
        var streamed: List<JsonRpcResponse>? = null

        handleRequest(
            requestRaw = requestRaw,
            ctx = ctx,
            respond = { responses += it },
            respondStreaming = { streamed = it.toList() },
            customizeCallContext = customizeCallContext,
        )

        return Outcome(responses, streamed)
    }

    private suspend fun handle(
        method: A2AMethod,
        params: JsonElement = JsonNull,
        ctx: ServerCallContext = v1Ctx,
        handler: RequestHandler = MockRequestHandler,
        customizeCallContext: suspend (ServerCallContext) -> ServerCallContext = { it },
    ): Outcome {
        val transport = JsonRpcServerTransport(handler)
        return transport.handle(rawRequest(method.value, params), ctx, customizeCallContext)
    }

    private fun Outcome.singleError(): JsonRpcErrorResponse {
        assertNull(streamed)
        return assertIs<JsonRpcErrorResponse>(responses.single())
    }

    private fun Outcome.singleTask(): Task {
        assertNull(streamed)
        val response = assertIs<JsonRpcSuccessResponse>(responses.single())
        return json.decodeFromJsonElement<Task>(response.result)
    }

    private fun errorResponse(
        id: RequestId?,
        code: Int,
        message: String,
        reason: String,
    ) = JsonRpcErrorResponse(
        id = id,
        error = JsonRpcError(
            code = code,
            message = message,
            data = json.encodeToJsonElement<List<ErrorData>>(listOf(ErrorInfo(reason = reason))),
        ),
        jsonrpc = JSONRPC_VERSION,
    )

    private fun versionNotSupportedError(requested: String, supported: String = "1.0") = errorResponse(
        id = requestId,
        code = A2AErrorCodes.VERSION_NOT_SUPPORTED,
        message = "A2A version '$requested' is not supported; supported: $supported",
        reason = A2AErrorReasons.VERSION_NOT_SUPPORTED,
    )

    private fun handlerRecording(onCall: (ServerCallContext) -> Unit) = object : RequestHandler by MockRequestHandler {
        override suspend fun onGetTask(request: GetTaskRequest, ctx: ServerCallContext): Task {
            onCall(ctx)
            return MockRequestHandler.taskGet
        }
    }

    private suspend inline fun <reified TRequest, reified TResponse> testServerMethod(
        method: A2AMethod,
        id: String,
        request: TRequest,
        expectedResponse: TResponse,
    ) {
        val requestId = RequestId.StringId(id)
        val outcome = JsonRpcServerTransport(MockRequestHandler)
            .handle(rawRequest(method.value, json.encodeToJsonElement(request), requestId))

        assertNull(outcome.streamed)

        val response = assertIs<JsonRpcSuccessResponse>(outcome.responses.single())
        assertEquals(requestId, response.id)
        assertEquals(expectedResponse, json.decodeFromJsonElement<TResponse>(response.result))
    }

    private suspend inline fun <reified TRequest, reified TResponse> testServerMethodStreaming(
        method: A2AMethod,
        id: String,
        request: TRequest,
        expectedResponses: List<TResponse>,
    ) {
        val requestId = RequestId.StringId(id)
        val outcome = JsonRpcServerTransport(MockRequestHandler)
            .handle(rawRequest(method.value, json.encodeToJsonElement(request), requestId))

        assertEquals(emptyList(), outcome.responses)

        val streamed = assertNotNull(outcome.streamed).map { assertIs<JsonRpcSuccessResponse>(it) }
        assertEquals(List(expectedResponses.size) { requestId }, streamed.map { it.id })
        assertEquals(expectedResponses, streamed.map { json.decodeFromJsonElement<TResponse>(it.result) })
    }

    @Test
    fun testGetExtendedAgentCard() = runTest {
        testServerMethod(
            method = A2AMethod.GetExtendedAgentCard,
            id = "test-1",
            request = GetExtendedAgentCardRequest(),
            expectedResponse = MockRequestHandler.agentCard,
        )
    }

    @Test
    fun testSendMessage() = runTest {
        val request = SendMessageRequest(
            message = Message(
                messageId = "msg-1",
                role = Role.ROLE_USER,
                parts = listOf(TextPart("Hello, agent!")),
                taskId = "task-1"
            )
        )

        testServerMethod(
            method = A2AMethod.SendMessage,
            id = "test-2",
            request = request,
            expectedResponse = MockRequestHandler.responseEvent,
        )
    }

    @Test
    fun testSendMessageStreaming() = runTest {
        val request = SendMessageRequest(
            message = Message(
                messageId = "msg-1",
                role = Role.ROLE_USER,
                parts = listOf(TextPart("Hello, agent!")),
                taskId = "task-1"
            )
        )

        testServerMethodStreaming(
            method = A2AMethod.SendMessageStreaming,
            id = "test-2",
            request = request,
            expectedResponses = MockRequestHandler.updateEvents,
        )
    }

    @Test
    fun testGetTask() = runTest {
        testServerMethod(
            method = A2AMethod.GetTask,
            id = "test-3",
            request = GetTaskRequest(id = "task-1"),
            expectedResponse = MockRequestHandler.taskGet,
        )
    }

    @Test
    fun testListTasks() = runTest {
        testServerMethod(
            method = A2AMethod.ListTasks,
            id = "test-list-tasks",
            request = ListTasksRequest(contextId = "test-context-1", status = TaskState.TASK_STATE_WORKING),
            expectedResponse = MockRequestHandler.listTasksResponse,
        )
    }

    @Test
    fun testCancelTask() = runTest {
        testServerMethod(
            method = A2AMethod.CancelTask,
            id = "test-4",
            request = CancelTaskRequest(id = "task-1"),
            expectedResponse = MockRequestHandler.taskCancel,
        )
    }

    @Test
    fun testSubscribeToTask() = runTest {
        testServerMethodStreaming(
            method = A2AMethod.SubscribeToTask,
            id = "test-7",
            request = SubscribeToTaskRequest(id = "task-1"),
            expectedResponses = MockRequestHandler.updateEvents,
        )
    }

    @Test
    fun testCreateTaskPushNotificationConfig() = runTest {
        val config = TaskPushNotificationConfig(
            taskId = "task-123",
            id = "notification-config-1",
            url = "https://webhook.example.com/notifications",
            token = "webhook-token-123"
        )

        testServerMethod(
            method = A2AMethod.CreateTaskPushNotificationConfig,
            id = "test-5",
            request = config,
            expectedResponse = config,
        )
    }

    @Test
    fun testGetTaskPushNotificationConfig() = runTest {
        testServerMethod(
            method = A2AMethod.GetTaskPushNotificationConfig,
            id = "test-6",
            request = GetTaskPushNotificationConfigRequest(taskId = "task-1", id = "notification-config-1"),
            expectedResponse = MockRequestHandler.taskPushNotificationConfig,
        )
    }

    @Test
    fun testListTaskPushNotificationConfigs() = runTest {
        testServerMethod(
            method = A2AMethod.ListTaskPushNotificationConfigs,
            id = "test-7",
            request = ListTaskPushNotificationConfigsRequest(taskId = "task-1"),
            expectedResponse = MockRequestHandler.listConfigsResponse,
        )
    }

    @Test
    fun testDeleteTaskPushNotificationConfig() = runTest {
        testServerMethod<DeleteTaskPushNotificationConfigRequest, Unit>(
            method = A2AMethod.DeleteTaskPushNotificationConfig,
            id = "test-8",
            request = DeleteTaskPushNotificationConfigRequest(taskId = "task-1", id = "notification-config-1"),
            expectedResponse = Unit,
        )
    }

    @Test
    fun testMethodNotFound() = runTest {
        val outcome = JsonRpcServerTransport(MockRequestHandler).handle(rawRequest("unknown.method"))

        val error = outcome.singleError()
        assertEquals(requestId, error.id)
        assertEquals(A2AErrorCodes.METHOD_NOT_FOUND, error.error.code)
    }

    @Test
    fun testInvalidJsonRequest() = runTest {
        val outcome = JsonRpcServerTransport(MockRequestHandler).handle("invalid json")

        val error = outcome.singleError()
        // JSON-RPC 2.0 requires an explicit null id when the request id cannot be determined
        assertEquals(JsonNull, json.encodeToJsonElement(error).jsonObject["id"])
        assertNull(error.id)
        assertEquals(A2AErrorCodes.PARSE_ERROR, error.error.code)
    }

    /**
     * An error response that carries no `ErrorInfo`, as for a malformed request or an unknown method.
     */
    private fun plainError(id: RequestId?, code: Int, message: String) = JsonRpcErrorResponse(
        id = id,
        error = JsonRpcError(
            code = code,
            message = message,
            data = json.encodeToJsonElement<List<ErrorData>>(emptyList()),
        ),
        jsonrpc = JSONRPC_VERSION,
    )

    private suspend fun assertErrorResponse(requestRaw: String, expected: JsonRpcErrorResponse) {
        val outcome = JsonRpcServerTransport(MockRequestHandler).handle(requestRaw)

        assertEquals(expected, outcome.singleError(), "Request: $requestRaw")
    }

    private val getTask = A2AMethod.GetTask.value

    @Test
    fun testNonObjectBodyIsInvalidRequest() = runTest {
        val notAnObject = "The request must be a JSON object"

        mapOf(
            """5""" to notAnObject,
            """"x"""" to notAnObject,
            """true""" to notAnObject,
            """null""" to notAnObject,
            """[]""" to "Batch requests are not supported",
            //language=JSON
            """[{"jsonrpc":"2.0","id":"1","method":"$getTask"}]""" to "Batch requests are not supported",
        ).forEach { (body, message) ->
            assertErrorResponse(body, plainError(null, A2AErrorCodes.INVALID_REQUEST, message))
        }
    }

    @Test
    fun testNullIdIsInvalidRequest() = runTest {
        assertErrorResponse(
            //language=JSON
            """{"jsonrpc":"2.0","id":null,"method":"$getTask"}""",
            plainError(
                null,
                A2AErrorCodes.INVALID_REQUEST,
                "Cannot parse request id to JSON-RPC id:\nInvalid RequestId type",
            ),
        )
    }

    @Test
    fun testMissingIdIsInvalidRequestEvenForUnknownMethod() = runTest {
        listOf(getTask, "unknown.method").forEach { method ->
            assertErrorResponse(
                //language=JSON
                """{"jsonrpc":"2.0","method":"$method"}""",
                plainError(null, A2AErrorCodes.INVALID_REQUEST, "No id parameter"),
            )
        }
    }

    @Test
    fun testInvalidJsonrpcVersionIsInvalidRequestEvenForUnknownMethod() = runTest {
        listOf(
            """"jsonrpc":2.0,""",
            """"jsonrpc":{},""",
            """"jsonrpc":[],""",
            """"jsonrpc":null,""",
            """"jsonrpc":"1.0",""",
            "",
        ).forEach { version ->
            listOf(getTask, "unknown.method").forEach { method ->
                assertErrorResponse(
                    //language=JSON
                    """{$version"id":"test-1","method":"$method"}""",
                    plainError(requestId, A2AErrorCodes.INVALID_REQUEST, "Unsupported JSON-RPC version"),
                )
            }
        }
    }

    @Test
    fun testNonStringMethodIsInvalidRequest() = runTest {
        listOf("5", "null", "true", "{}", "[]").forEach { method ->
            assertErrorResponse(
                //language=JSON
                """{"jsonrpc":"2.0","id":"test-1","method":$method}""",
                plainError(requestId, A2AErrorCodes.INVALID_REQUEST, "The method must be a string"),
            )
        }

        assertErrorResponse(
            //language=JSON
            """{"jsonrpc":"2.0","id":"test-1"}""",
            plainError(requestId, A2AErrorCodes.INVALID_REQUEST, "The method must be a string"),
        )
    }

    @Test
    fun testScalarParamsAreInvalidRequest() = runTest {
        listOf(""""x"""", "5", "true").forEach { params ->
            assertErrorResponse(
                //language=JSON
                """{"jsonrpc":"2.0","id":"test-1","method":"$getTask","params":$params}""",
                plainError(requestId, A2AErrorCodes.INVALID_REQUEST, "The request params must be a structured value"),
            )
        }
    }

    @Test
    fun testArrayAndNullParamsAreInvalidParams() = runTest {
        listOf("[]", """["task-1"]""", "null").forEach { params ->
            assertErrorResponse(
                //language=JSON
                """{"jsonrpc":"2.0","id":"test-1","method":"$getTask","params":$params}""",
                plainError(requestId, A2AErrorCodes.INVALID_PARAMS, "The request params must be a JSON object"),
            )
        }
    }

    @Test
    fun testRequestWithoutParams() = runTest {
        val outcome = JsonRpcServerTransport(MockRequestHandler).handle(
            //language=JSON
            """{"jsonrpc":"2.0","id":"test-no-params","method":"${A2AMethod.GetExtendedAgentCard.value}"}"""
        )

        val response = assertIs<JsonRpcSuccessResponse>(outcome.responses.single())
        assertEquals(RequestId.StringId("test-no-params"), response.id)
        assertEquals(MockRequestHandler.agentCard, json.decodeFromJsonElement<AgentCard>(response.result))
    }

    @Test
    fun testA2AErrorIncludesErrorInfo() = runTest {
        val handler = object : RequestHandler by MockRequestHandler {
            override suspend fun onGetTask(request: GetTaskRequest, ctx: ServerCallContext): Task =
                throw A2ATaskNotFoundException("Task not found: ${request.id}")
        }

        val outcome = handle(A2AMethod.GetTask, getTaskParams, handler = handler)

        assertEquals(
            errorResponse(requestId, A2AErrorCodes.TASK_NOT_FOUND, "Task not found: task-1", A2AErrorReasons.TASK_NOT_FOUND),
            outcome.singleError()
        )
    }

    @Test
    fun testAuthErrorsAreSentWithCodeMessageAndReason() = runTest {
        listOf(
            A2AUnauthenticatedException("Authentication required") to
                errorResponse(
                    requestId,
                    -31401,
                    "Authentication required",
                    A2AErrorReasons.UNAUTHENTICATED
                ),
            A2APermissionDeniedException("Insufficient permissions for GetTask") to
                errorResponse(
                    requestId,
                    -31403,
                    "Insufficient permissions for GetTask",
                    A2AErrorReasons.PERMISSION_DENIED
                ),
        ).forEach { (thrown, expected) ->
            val handler = object : RequestHandler by MockRequestHandler {
                override suspend fun onGetTask(request: GetTaskRequest, ctx: ServerCallContext): Task = throw thrown
            }

            val outcome = handle(A2AMethod.GetTask, getTaskParams, handler = handler)

            assertEquals(expected, outcome.singleError(), thrown::class.simpleName)
        }
    }

    @Test
    fun testAuthErrorFromCallContextCustomizerIsSentAsA2AError() = runTest {
        val outcome = handle(
            A2AMethod.GetTask,
            getTaskParams,
            customizeCallContext = { throw A2AUnauthenticatedException("Missing credentials") },
        )

        assertEquals(
            errorResponse(requestId, -31401, "Missing credentials", A2AErrorReasons.UNAUTHENTICATED),
            outcome.singleError()
        )
    }

    @Test
    fun testA2AErrorKeepsA2AErrorInfoFirstAndAllDetails() = runTest {
        val userInfo = ErrorInfo(reason = "QUOTA_EXCEEDED", domain = "example.com", metadata = mapOf("limit" to "5"))
        val handler = object : RequestHandler by MockRequestHandler {
            override suspend fun onGetTask(request: GetTaskRequest, ctx: ServerCallContext): Task =
                throw A2ATaskNotFoundException("Task not found: ${request.id}", details = listOf(userInfo))
        }

        val outcome = handle(A2AMethod.GetTask, getTaskParams, handler = handler)

        assertEquals(
            JsonRpcErrorResponse(
                id = requestId,
                error = JsonRpcError(
                    code = A2AErrorCodes.TASK_NOT_FOUND,
                    message = "Task not found: task-1",
                    data = json.encodeToJsonElement<List<ErrorData>>(
                        listOf(ErrorInfo(reason = A2AErrorReasons.TASK_NOT_FOUND), userInfo)
                    ),
                ),
                jsonrpc = JSONRPC_VERSION,
            ),
            outcome.singleError()
        )
    }

    /**
     * Answers GetTask by throwing [exception], and returns the `data` of the error response.
     */
    private suspend fun errorDataOf(exception: Exception): JsonElement {
        val handler = object : RequestHandler by MockRequestHandler {
            override suspend fun onGetTask(request: GetTaskRequest, ctx: ServerCallContext): Task = throw exception
        }

        return handle(A2AMethod.GetTask, getTaskParams, handler = handler).singleError().error.data
    }

    @Test
    fun testA2AErrorInfoInDetailsIsMovedFirstNotDuplicated() = runTest {
        val otherDomainInfo = ErrorInfo(reason = A2AErrorReasons.TASK_NOT_FOUND, domain = "example.com")
        val a2aInfo = ErrorInfo(reason = A2AErrorReasons.TASK_NOT_FOUND, metadata = mapOf("taskId" to "task-1"))

        val data = errorDataOf(A2ATaskNotFoundException("Task not found", details = listOf(otherDomainInfo, a2aInfo)))

        assertEquals(json.encodeToJsonElement<List<ErrorData>>(listOf(a2aInfo, otherDomainInfo)), data)
    }

    @Test
    fun testRethrownReceivedA2AErrorKeepsSingleA2AErrorInfo() = runTest {
        // The details of an exception that a client received, with the A2A ErrorInfo that the other server put first
        val details = listOf(
            ErrorInfo(reason = A2AErrorReasons.TASK_NOT_FOUND),
            ErrorInfo(reason = "QUOTA_EXCEEDED", domain = "example.com"),
        )

        val data = errorDataOf(A2AException.create("Task not found", A2AErrorCodes.TASK_NOT_FOUND, details))

        assertEquals(json.encodeToJsonElement<List<ErrorData>>(details), data)
    }

    @Test
    fun testRethrownReceivedUndecodableA2AErrorInfoIsNotDuplicated() = runTest {
        // An A2A ErrorInfo whose metadata has a non-string value, which a client keeps as GenericErrorData
        val receivedInfo = GenericErrorData(
            raw = buildJsonObject {
                put(ErrorData.TYPE_KEY, ErrorInfo.TYPE)
                put("reason", A2AErrorReasons.TASK_NOT_FOUND)
                put("domain", ErrorInfo.A2A_DOMAIN)
                putJsonObject("metadata") { put("attempt", 1) }
            },
            type = ErrorInfo.TYPE,
        )

        val data = errorDataOf(
            A2AException.create("Task not found", A2AErrorCodes.TASK_NOT_FOUND, listOf(receivedInfo))
        )

        assertEquals(JsonArray(listOf(receivedInfo.raw)), data)
    }

    @Test
    fun testNonA2AExceptionMessageIsNotSentToClient() = runTest {
        val handler = object : RequestHandler by MockRequestHandler {
            override suspend fun onGetTask(request: GetTaskRequest, ctx: ServerCallContext): Task =
                throw IllegalStateException("connect to db failed")
        }

        val outcome = handle(A2AMethod.GetTask, getTaskParams, handler = handler)

        assertEquals(
            plainError(requestId, A2AErrorCodes.INTERNAL_ERROR, "Internal error"),
            outcome.singleError()
        )
    }

    @Test
    fun testStreamingErrorBeforeFirstEventIsPlainResponse() = runTest {
        val handler = object : RequestHandler by MockRequestHandler {
            override fun onSubscribeToTask(request: SubscribeToTaskRequest, ctx: ServerCallContext): Flow<Event> =
                flow { throw A2AUnsupportedOperationException("Task is in a terminal state: ${request.id}") }
        }

        val outcome = handle(A2AMethod.SubscribeToTask, subscribeParams, handler = handler)

        assertEquals(
            errorResponse(
                requestId,
                A2AErrorCodes.UNSUPPORTED_OPERATION,
                "Task is in a terminal state: task-1",
                A2AErrorReasons.UNSUPPORTED_OPERATION
            ),
            outcome.singleError()
        )
    }

    @Test
    fun testStreamingErrorAfterFirstEventIsStreamEvent() = runTest {
        val handler = object : RequestHandler by MockRequestHandler {
            override fun onSubscribeToTask(request: SubscribeToTaskRequest, ctx: ServerCallContext): Flow<Event> =
                flow {
                    emit(MockRequestHandler.taskGet)
                    throw A2AInternalErrorException("Agent failed")
                }
        }

        val outcome = handle(A2AMethod.SubscribeToTask, subscribeParams, handler = handler)

        assertEquals(emptyList(), outcome.responses)

        val (first, second) = assertNotNull(outcome.streamed).also { assertEquals(2, it.size) }

        assertEquals(
            MockRequestHandler.taskGet,
            json.decodeFromJsonElement<Event>(assertIs<JsonRpcSuccessResponse>(first).result)
        )
        assertEquals(A2AErrorCodes.INTERNAL_ERROR, assertIs<JsonRpcErrorResponse>(second).error.code)
    }

    @Test
    fun testCancellationExceptionWhileCallerIsActiveIsInternalError() = runTest {
        val handler = object : RequestHandler by MockRequestHandler {
            override suspend fun onGetTask(request: GetTaskRequest, ctx: ServerCallContext): Task =
                withTimeout(1.milliseconds) { awaitCancellation() }
        }

        val outcome = handle(A2AMethod.GetTask, getTaskParams, handler = handler)

        assertEquals(plainError(requestId, A2AErrorCodes.INTERNAL_ERROR, "Internal error"), outcome.singleError())
    }

    @Test
    fun testCancellationExceptionInCallContextCustomizerWhileCallerIsActiveIsInternalError() = runTest {
        val outcome = handle(
            A2AMethod.GetTask,
            getTaskParams,
            customizeCallContext = { withTimeout(1.milliseconds) { awaitCancellation() } },
        )

        assertEquals(plainError(requestId, A2AErrorCodes.INTERNAL_ERROR, "Internal error"), outcome.singleError())
    }

    @Test
    fun testStreamingCancellationExceptionBeforeFirstEventWhileCallerIsActiveIsPlainResponse() = runTest {
        val handler = object : RequestHandler by MockRequestHandler {
            override fun onSubscribeToTask(request: SubscribeToTaskRequest, ctx: ServerCallContext): Flow<Event> =
                flow { withTimeout(1.milliseconds) { awaitCancellation() } }
        }

        val outcome = handle(A2AMethod.SubscribeToTask, subscribeParams, handler = handler)

        assertEquals(plainError(requestId, A2AErrorCodes.INTERNAL_ERROR, "Internal error"), outcome.singleError())
    }

    @Test
    fun testStreamingCancellationExceptionAfterFirstEventWhileCallerIsActiveIsLastStreamEvent() = runTest {
        val handler = object : RequestHandler by MockRequestHandler {
            override fun onSubscribeToTask(request: SubscribeToTaskRequest, ctx: ServerCallContext): Flow<Event> =
                flow {
                    emit(MockRequestHandler.taskGet)
                    withTimeout(1.milliseconds) { awaitCancellation() }
                }
        }

        val outcome = handle(A2AMethod.SubscribeToTask, subscribeParams, handler = handler)

        assertEquals(emptyList(), outcome.responses)
        assertEquals(
            listOf(
                JsonRpcSuccessResponse(
                    id = requestId,
                    result = json.encodeToJsonElement<Event>(MockRequestHandler.taskGet),
                    jsonrpc = JSONRPC_VERSION,
                ),
                plainError(requestId, A2AErrorCodes.INTERNAL_ERROR, "Internal error"),
            ),
            outcome.streamed
        )
    }

    @Test
    fun testCallerCancellationPropagatesWithoutResponse() = runTest {
        val handlerStarted = CompletableDeferred<Unit>()
        val handler = object : RequestHandler by MockRequestHandler {
            override suspend fun onGetTask(request: GetTaskRequest, ctx: ServerCallContext): Task {
                handlerStarted.complete(Unit)
                awaitCancellation()
            }
        }
        val responses = mutableListOf<JsonRpcResponse>()

        val call = launch {
            JsonRpcServerTransport(handler).handleRequest(
                requestRaw = rawRequest(A2AMethod.GetTask.value, getTaskParams),
                ctx = v1Ctx,
                respond = { responses += it },
                respondStreaming = { error("Unexpected stream") },
            )
        }
        handlerStarted.await()
        call.cancelAndJoin()

        assertTrue(call.isCancelled)
        assertEquals(emptyList(), responses)
    }

    @Test
    fun testCallerCancellationEndsStreamWithoutErrorEvent() = runTest {
        val handler = object : RequestHandler by MockRequestHandler {
            override fun onSubscribeToTask(request: SubscribeToTaskRequest, ctx: ServerCallContext): Flow<Event> =
                flow {
                    emit(MockRequestHandler.taskGet)
                    awaitCancellation()
                }
        }
        val responses = mutableListOf<JsonRpcResponse>()
        val streamed = mutableListOf<JsonRpcResponse>()
        val firstEventStreamed = CompletableDeferred<Unit>()

        val call = launch {
            JsonRpcServerTransport(handler).handleRequest(
                requestRaw = rawRequest(A2AMethod.SubscribeToTask.value, subscribeParams),
                ctx = v1Ctx,
                respond = { responses += it },
                respondStreaming = { stream ->
                    stream.collect {
                        streamed += it
                        firstEventStreamed.complete(Unit)
                    }
                },
            )
        }
        firstEventStreamed.await()
        call.cancelAndJoin()

        assertTrue(call.isCancelled)
        assertEquals(emptyList(), responses)
        assertEquals(
            listOf<JsonRpcResponse>(
                JsonRpcSuccessResponse(
                    id = requestId,
                    result = json.encodeToJsonElement<Event>(MockRequestHandler.taskGet),
                    jsonrpc = JSONRPC_VERSION,
                ),
            ),
            streamed
        )
    }

    @Test
    fun testFailingRespondIsCalledOnceAndPropagates() = runTest {
        val failingHandler = object : RequestHandler by MockRequestHandler {
            override suspend fun onGetTask(request: GetTaskRequest, ctx: ServerCallContext): Task =
                throw A2ATaskNotFoundException("Task not found: ${request.id}")
        }

        // A successful response and an error response of the handler
        listOf(MockRequestHandler, failingHandler).forEach { handler ->
            val failure = IllegalStateException("Write failed")
            var respondCalls = 0

            val thrown = assertFailsWith<IllegalStateException> {
                JsonRpcServerTransport(handler).handleRequest(
                    requestRaw = rawRequest(A2AMethod.GetTask.value, getTaskParams),
                    ctx = v1Ctx,
                    respond = {
                        respondCalls++
                        throw failure
                    },
                    respondStreaming = { error("Unexpected stream") },
                )
            }

            assertSame(failure, thrown)
            assertEquals(1, respondCalls)
        }
    }

    @Test
    fun testFailingRespondStreamingIsCalledOnceAndPropagates() = runTest {
        val failure = IllegalStateException("Write failed")
        var respondStreamingCalls = 0

        val thrown = assertFailsWith<IllegalStateException> {
            JsonRpcServerTransport(MockRequestHandler).handleRequest(
                requestRaw = rawRequest(A2AMethod.SubscribeToTask.value, subscribeParams),
                ctx = v1Ctx,
                respond = { error("Unexpected single response: $it") },
                respondStreaming = {
                    respondStreamingCalls++
                    throw failure
                },
            )
        }

        // Not the same instance: coroutines' stack trace recovery may copy an exception that leaves coroutineScope
        assertEquals(failure.message, thrown.message)
        assertEquals(1, respondStreamingCalls)
    }

    @Test
    fun testStreamingOverrideErrorBeforeFirstEventIsSentWithRespond() = runTest {
        val transport = object : JsonRpcServerTransport(MockRequestHandler) {
            override fun onRequestStreaming(request: JsonRpcRequest, ctx: ServerCallContext): Flow<JsonRpcResponse> =
                flow { throw A2ATaskNotFoundException("Task not found: task-1") }
        }

        val outcome = transport.handle(rawRequest(A2AMethod.SubscribeToTask.value, subscribeParams))

        assertEquals(
            errorResponse(
                requestId,
                A2AErrorCodes.TASK_NOT_FOUND,
                "Task not found: task-1",
                A2AErrorReasons.TASK_NOT_FOUND
            ),
            outcome.singleError()
        )
    }

    @Test
    fun testStreamingOverrideErrorAfterFirstEventIsLastStreamEvent() = runTest {
        val firstEvent = JsonRpcSuccessResponse(
            id = requestId,
            result = json.encodeToJsonElement<Event>(MockRequestHandler.taskGet),
            jsonrpc = JSONRPC_VERSION,
        )
        val transport = object : JsonRpcServerTransport(MockRequestHandler) {
            override fun onRequestStreaming(request: JsonRpcRequest, ctx: ServerCallContext): Flow<JsonRpcResponse> =
                flow {
                    emit(firstEvent)
                    throw A2AInternalErrorException("Agent failed")
                }
        }

        val outcome = transport.handle(rawRequest(A2AMethod.SubscribeToTask.value, subscribeParams))

        assertEquals(emptyList(), outcome.responses)
        assertEquals(
            listOf(
                firstEvent,
                plainError(requestId, A2AErrorCodes.INTERNAL_ERROR, "Agent failed"),
            ),
            outcome.streamed
        )
    }

    @Test
    fun testMissingOrEmptyVersionHeaderIsVersionNotSupported() = runTest {
        listOf(ServerCallContext(), ServerCallContext(mapOf(A2AHeaders.A2A_VERSION to listOf("")))).forEach { ctx ->
            val outcome = handle(A2AMethod.GetTask, getTaskParams, ctx = ctx)

            assertEquals(versionNotSupportedError("0.3"), outcome.singleError())
        }
    }

    @Test
    fun testVersionErrorOnStreamingMethodsIsPlainResponse() = runTest {
        listOf(
            A2AMethod.SendMessageStreaming to json.encodeToJsonElement(
                SendMessageRequest(Message(messageId = "m", role = Role.ROLE_USER, parts = listOf(TextPart("hi"))))
            ),
            A2AMethod.SubscribeToTask to subscribeParams,
        ).forEach { (method, params) ->
            val outcome = handle(method, params, ctx = ServerCallContext())

            assertEquals(versionNotSupportedError("0.3"), outcome.singleError(), method.value)
        }
    }

    @Test
    fun testVersionIsCheckedForEveryMethod() = runTest {
        A2AMethod.entries.forEach { method ->
            val outcome = handle(method, ctx = ServerCallContext(mapOf(A2AHeaders.A2A_VERSION to listOf("0.3"))))

            assertEquals(A2AErrorCodes.VERSION_NOT_SUPPORTED, outcome.singleError().error.code, method.value)
        }
    }

    @Test
    fun testRequestWithZeroDotThreeMethodNameAndNoVersionIsVersionNotSupported() = runTest {
        val transport = JsonRpcServerTransport(MockRequestHandler)

        listOf("message/send", "message/stream", "tasks/get", "tasks/resubscribe").forEach { method ->
            val outcome = transport.handle(rawRequest(method, getTaskParams), ServerCallContext())

            assertEquals(versionNotSupportedError("0.3"), outcome.singleError(), method)
        }
    }

    @Test
    fun testUnknownMethodWithUnsupportedVersionIsVersionNotSupported() = runTest {
        val outcome = JsonRpcServerTransport(MockRequestHandler).handle(
            rawRequest("unknown.method"),
            ServerCallContext(mapOf(A2AHeaders.A2A_VERSION to listOf("2.0"))),
        )

        assertEquals(versionNotSupportedError("2.0"), outcome.singleError())
    }

    @Test
    fun testUnknownMethodWithSupportedVersionIsMethodNotFound() = runTest {
        val outcome = JsonRpcServerTransport(MockRequestHandler).handle(rawRequest("message/send", getTaskParams))

        assertEquals(
            plainError(requestId, A2AErrorCodes.METHOD_NOT_FOUND, "Method not found: message/send"),
            outcome.singleError(),
        )
    }

    @Test
    fun testEnvelopeErrorsWinOverVersionError() = runTest {
        val transport = JsonRpcServerTransport(MockRequestHandler)

        mapOf(
            //language=JSON
            """{"jsonrpc":"1.0","id":"test-1","method":"$getTask"}""" to
                plainError(requestId, A2AErrorCodes.INVALID_REQUEST, "Unsupported JSON-RPC version"),
            //language=JSON
            """{"jsonrpc":"2.0","method":"$getTask"}""" to
                plainError(null, A2AErrorCodes.INVALID_REQUEST, "No id parameter"),
            //language=JSON
            """{"jsonrpc":"2.0","id":"test-1","method":5}""" to
                plainError(requestId, A2AErrorCodes.INVALID_REQUEST, "The method must be a string"),
            //language=JSON
            """{"jsonrpc":"2.0","id":"test-1","method":"message/send","params":"x"}""" to
                plainError(requestId, A2AErrorCodes.INVALID_REQUEST, "The request params must be a structured value"),
        ).forEach { (body, expected) ->
            assertEquals(expected, transport.handle(body, ServerCallContext()).singleError(), body)
        }
    }

    @Test
    fun testVersionErrorWinsOverInvalidParamsOfUnknownMethod() = runTest {
        val outcome = JsonRpcServerTransport(MockRequestHandler).handle(
            //language=JSON
            """{"jsonrpc":"2.0","id":"test-1","method":"message/send","params":[]}""",
            ServerCallContext(),
        )

        assertEquals(versionNotSupportedError("0.3"), outcome.singleError())
    }

    @Test
    fun testUnparsableBodyIsReportedBeforeVersionCheck() = runTest {
        val transport = JsonRpcServerTransport(MockRequestHandler)

        assertEquals(
            A2AErrorCodes.PARSE_ERROR,
            transport.handle("invalid json", ServerCallContext()).singleError().error.code
        )
        assertEquals(
            plainError(null, A2AErrorCodes.INVALID_REQUEST, "Batch requests are not supported"),
            transport.handle("[]", ServerCallContext()).singleError(),
        )
        assertEquals(
            plainError(
                null,
                A2AErrorCodes.INVALID_REQUEST,
                "Cannot parse request id to JSON-RPC id:\nInvalid RequestId type",
            ),
            transport.handle(
                //language=JSON
                """{"jsonrpc":"2.0","id":null,"method":"message/send"}""",
                ServerCallContext(),
            ).singleError(),
        )
    }

    @Test
    fun testUnsupportedVersionIsRejected() = runTest {
        listOf("0.3", "2.0", "99.0", "1.1").forEach { version ->
            val outcome = handle(
                A2AMethod.GetTask,
                getTaskParams,
                ctx = ServerCallContext(mapOf(A2AHeaders.A2A_VERSION to listOf(version)))
            )

            assertEquals(versionNotSupportedError(version), outcome.singleError(), version)
        }
    }

    @Test
    fun testPatchVersionIsIgnored() = runTest {
        val outcome = handle(
            A2AMethod.GetTask,
            getTaskParams,
            ctx = ServerCallContext(mapOf(A2AHeaders.A2A_VERSION to listOf("1.0.5")))
        )

        assertEquals(MockRequestHandler.taskGet, outcome.singleTask())
    }

    @Test
    fun testCustomSupportedVersions() = runTest {
        val transport = JsonRpcServerTransport(MockRequestHandler, supportedVersions = setOf("1.1", "0.3"))
        suspend fun get(ctx: ServerCallContext) =
            transport.handle(rawRequest(A2AMethod.GetTask.value, getTaskParams), ctx)

        // Missing header stands for 0.3, which is supported here
        assertEquals(MockRequestHandler.taskGet, get(ServerCallContext()).singleTask())
        assertEquals(
            MockRequestHandler.taskGet,
            get(ServerCallContext(mapOf(A2AHeaders.A2A_VERSION to listOf("1.1.2")))).singleTask()
        )

        // 1.0 is not in the custom set
        assertEquals(
            versionNotSupportedError("1.0", supported = "1.1, 0.3"),
            get(v1Ctx).singleError()
        )
    }

    @Test
    fun testUnsupportedVersionDoesNotReachRequestHandler() = runTest {
        var called = false

        handle(
            A2AMethod.GetTask,
            getTaskParams,
            ctx = ServerCallContext(mapOf(A2AHeaders.A2A_VERSION to listOf("0.3"))),
            handler = handlerRecording { called = true },
        )

        assertEquals(false, called)
    }

    @Test
    fun testCallContextReachesRequestHandlerUnchangedByDefault() = runTest {
        var seen: ServerCallContext? = null
        val ctx = ServerCallContext(
            headers = mapOf(A2AHeaders.A2A_VERSION to listOf("1.0.2"), A2AHeaders.A2A_EXTENSIONS to listOf("urn:a")),
        )

        handle(A2AMethod.GetTask, getTaskParams, ctx = ctx, handler = handlerRecording { seen = it })

        assertEquals(ctx, seen)
    }

    @Test
    fun testCallContextTenantIsSetFromTheRequestOfEveryMethod() = runTest {
        val tenants = mutableMapOf<A2AMethod, String?>()
        fun ServerCallContext.seenBy(method: A2AMethod) = also { tenants[method] = tenant }

        val handler = object : RequestHandler by MockRequestHandler {
            override suspend fun onGetExtendedAgentCard(request: GetExtendedAgentCardRequest, ctx: ServerCallContext) =
                MockRequestHandler.onGetExtendedAgentCard(request, ctx.seenBy(A2AMethod.GetExtendedAgentCard))

            override suspend fun onSendMessage(request: SendMessageRequest, ctx: ServerCallContext) =
                MockRequestHandler.onSendMessage(request, ctx.seenBy(A2AMethod.SendMessage))

            override fun onSendMessageStreaming(request: SendMessageRequest, ctx: ServerCallContext) =
                MockRequestHandler.onSendMessageStreaming(request, ctx.seenBy(A2AMethod.SendMessageStreaming))

            override suspend fun onGetTask(request: GetTaskRequest, ctx: ServerCallContext) =
                MockRequestHandler.onGetTask(request, ctx.seenBy(A2AMethod.GetTask))

            override suspend fun onListTasks(request: ListTasksRequest, ctx: ServerCallContext) =
                MockRequestHandler.onListTasks(request, ctx.seenBy(A2AMethod.ListTasks))

            override suspend fun onCancelTask(request: CancelTaskRequest, ctx: ServerCallContext) =
                MockRequestHandler.onCancelTask(request, ctx.seenBy(A2AMethod.CancelTask))

            override fun onSubscribeToTask(request: SubscribeToTaskRequest, ctx: ServerCallContext) =
                MockRequestHandler.onSubscribeToTask(request, ctx.seenBy(A2AMethod.SubscribeToTask))

            override suspend fun onCreateTaskPushNotificationConfig(
                request: TaskPushNotificationConfig,
                ctx: ServerCallContext,
            ) = MockRequestHandler.onCreateTaskPushNotificationConfig(
                request,
                ctx.seenBy(A2AMethod.CreateTaskPushNotificationConfig),
            )

            override suspend fun onGetTaskPushNotificationConfig(
                request: GetTaskPushNotificationConfigRequest,
                ctx: ServerCallContext,
            ) = MockRequestHandler.onGetTaskPushNotificationConfig(
                request,
                ctx.seenBy(A2AMethod.GetTaskPushNotificationConfig),
            )

            override suspend fun onListTaskPushNotificationConfigs(
                request: ListTaskPushNotificationConfigsRequest,
                ctx: ServerCallContext,
            ) = MockRequestHandler.onListTaskPushNotificationConfigs(
                request,
                ctx.seenBy(A2AMethod.ListTaskPushNotificationConfigs),
            )

            override suspend fun onDeleteTaskPushNotificationConfig(
                request: DeleteTaskPushNotificationConfigRequest,
                ctx: ServerCallContext,
            ) = MockRequestHandler.onDeleteTaskPushNotificationConfig(
                request,
                ctx.seenBy(A2AMethod.DeleteTaskPushNotificationConfig),
            )
        }
        val message = Message(messageId = "msg-1", role = Role.ROLE_USER, parts = listOf(TextPart("Hi")))
        val requests = mapOf(
            A2AMethod.GetExtendedAgentCard to json.encodeToJsonElement(GetExtendedAgentCardRequest(tenant = "t")),
            A2AMethod.SendMessage to json.encodeToJsonElement(SendMessageRequest(message = message, tenant = "t")),
            A2AMethod.SendMessageStreaming to
                json.encodeToJsonElement(SendMessageRequest(message = message, tenant = "t")),
            A2AMethod.GetTask to json.encodeToJsonElement(GetTaskRequest(id = "task-1", tenant = "t")),
            A2AMethod.ListTasks to json.encodeToJsonElement(ListTasksRequest(tenant = "t")),
            A2AMethod.CancelTask to json.encodeToJsonElement(CancelTaskRequest(id = "task-1", tenant = "t")),
            A2AMethod.SubscribeToTask to json.encodeToJsonElement(SubscribeToTaskRequest(id = "task-1", tenant = "t")),
            A2AMethod.CreateTaskPushNotificationConfig to json.encodeToJsonElement(
                TaskPushNotificationConfig(url = "https://example.com", taskId = "task-1", tenant = "t")
            ),
            A2AMethod.GetTaskPushNotificationConfig to json.encodeToJsonElement(
                GetTaskPushNotificationConfigRequest(taskId = "task-1", id = "config-1", tenant = "t")
            ),
            A2AMethod.ListTaskPushNotificationConfigs to json.encodeToJsonElement(
                ListTaskPushNotificationConfigsRequest(taskId = "task-1", tenant = "t")
            ),
            A2AMethod.DeleteTaskPushNotificationConfig to json.encodeToJsonElement(
                DeleteTaskPushNotificationConfigRequest(taskId = "task-1", id = "config-1", tenant = "t")
            ),
        )

        requests.forEach { (method, params) -> handle(method, params, handler = handler) }

        assertEquals(A2AMethod.entries.associateWith<A2AMethod, String?> { "t" }, tenants)
    }

    private val userKey = StateKey<String>("user")

    @Test
    fun testCustomizedCallContextReachesRequestHandler() = runTest {
        var seen: ServerCallContext? = null
        var customizerInput: ServerCallContext? = null

        val outcome = handle(
            A2AMethod.GetTask,
            getTaskParams,
            handler = handlerRecording { seen = it },
            customizeCallContext = { ctx ->
                customizerInput = ctx
                ctx.copy(state = ctx.state + (userKey to "alice"))
            },
        )

        assertEquals(MockRequestHandler.taskGet, outcome.singleTask())
        assertEquals(v1Ctx, customizerInput)
        assertEquals(mapOf<StateKey<*>, Any>(userKey to "alice"), seen?.state)
        assertEquals("1.0", seen?.requestedVersion)
    }

    @Test
    fun testCustomizerSeesRequestTenantAndMayReplaceIt() = runTest {
        var customizerTenant: String? = null
        var seen: ServerCallContext? = null

        handle(
            A2AMethod.GetTask,
            json.encodeToJsonElement(GetTaskRequest(id = "task-1", tenant = "t")),
            handler = handlerRecording { seen = it },
            customizeCallContext = { ctx ->
                customizerTenant = ctx.tenant
                ctx.copy(tenant = "custom")
            },
        )

        assertEquals("t", customizerTenant)
        assertEquals("custom", seen?.tenant)
    }

    @Test
    fun testRequestWithoutTenantKeepsCallContextTenant() = runTest {
        var seen: ServerCallContext? = null

        handle(A2AMethod.GetTask, getTaskParams, ctx = v1Ctx.copy(tenant = "t"), handler = handlerRecording { seen = it })

        assertEquals("t", seen?.tenant)
    }

    @Test
    fun testUnsupportedVersionIsRejectedBeforeCallContextCustomizer() = runTest {
        var customizerCalled = false

        // The customized context is not version-checked: only the context of the transport is
        val outcome = handle(
            A2AMethod.GetTask,
            getTaskParams,
            ctx = ServerCallContext(),
            customizeCallContext = { ctx ->
                customizerCalled = true
                ctx.copy(headers = mapOf(A2AHeaders.A2A_VERSION to listOf("1.0")))
            },
        )

        assertEquals(versionNotSupportedError("0.3"), outcome.singleError())
        assertEquals(false, customizerCalled)
    }

    @Test
    fun testA2AExceptionInCallContextCustomizerIsJsonRpcError() = runTest {
        listOf(
            A2AMethod.GetTask to getTaskParams,
            A2AMethod.SubscribeToTask to subscribeParams,
        ).forEach { (method, params) ->
            var handlerCalled = false
            val handler = object : RequestHandler by handlerRecording({ handlerCalled = true }) {
                override fun onSubscribeToTask(request: SubscribeToTaskRequest, ctx: ServerCallContext): Flow<Event> {
                    handlerCalled = true
                    return MockRequestHandler.updateEvents.asFlow()
                }
            }

            val outcome = handle(
                method,
                params,
                handler = handler,
                customizeCallContext = { throw A2AUnsupportedOperationException("Tenant is not allowed") },
            )

            assertEquals(
                errorResponse(
                    requestId,
                    A2AErrorCodes.UNSUPPORTED_OPERATION,
                    "Tenant is not allowed",
                    A2AErrorReasons.UNSUPPORTED_OPERATION
                ),
                outcome.singleError(),
                method.value
            )
            assertEquals(false, handlerCalled, method.value)
        }
    }

    @Test
    fun testNonA2AExceptionInCallContextCustomizerIsInternalError() = runTest {
        val outcome = handle(
            A2AMethod.GetTask,
            getTaskParams,
            customizeCallContext = { error("Principal lookup failed") },
        )

        val error = outcome.singleError()
        assertEquals(requestId, error.id)
        assertEquals(A2AErrorCodes.INTERNAL_ERROR, error.error.code)
    }

    @Test
    fun testCallContextCustomizerIsNotCalledForUnparsableRequest() = runTest {
        var customizerCalled = false

        val outcome = JsonRpcServerTransport(MockRequestHandler).handle("invalid json") { ctx ->
            customizerCalled = true
            ctx
        }

        assertEquals(A2AErrorCodes.PARSE_ERROR, outcome.singleError().error.code)
        assertEquals(false, customizerCalled)
    }

    @Test
    fun testSnakeCaseParamsAreHonored() = runTest {
        var seen: GetTaskRequest? = null
        val handler = object : RequestHandler by MockRequestHandler {
            override suspend fun onGetTask(request: GetTaskRequest, ctx: ServerCallContext): Task {
                seen = request
                return MockRequestHandler.taskGet
            }
        }

        //language=JSON
        val params = json.parseToJsonElement("""{"id": "task-1", "history_length": 2}""")
        val outcome = handle(A2AMethod.GetTask, params, handler = handler)

        assertEquals(MockRequestHandler.taskGet, outcome.singleTask())
        assertEquals(GetTaskRequest(id = "task-1", historyLength = 2), seen)
    }

    @Test
    fun testParamSentInTwoSpellingsIsInvalidParams() = runTest {
        //language=JSON
        val params = json.parseToJsonElement("""{"id": "task-1", "historyLength": 1, "history_length": 2}""")
        val outcome = handle(A2AMethod.GetTask, params)

        assertEquals(A2AErrorCodes.INVALID_PARAMS, outcome.singleError().error.code)
    }
}
