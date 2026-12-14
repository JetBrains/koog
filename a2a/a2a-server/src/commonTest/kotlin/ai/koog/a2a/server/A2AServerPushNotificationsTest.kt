package ai.koog.a2a.server

import ai.koog.a2a.exceptions.A2AInternalErrorException
import ai.koog.a2a.exceptions.A2AInvalidAgentResponseException
import ai.koog.a2a.exceptions.A2AInvalidParamsException
import ai.koog.a2a.exceptions.A2APushNotificationNotSupportedException
import ai.koog.a2a.exceptions.A2ATaskNotFoundException
import ai.koog.a2a.exceptions.A2AUnsupportedOperationException
import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.DeleteTaskPushNotificationConfigRequest
import ai.koog.a2a.model.Event
import ai.koog.a2a.model.GetTaskPushNotificationConfigRequest
import ai.koog.a2a.model.ListTaskPushNotificationConfigsRequest
import ai.koog.a2a.model.ListTaskPushNotificationConfigsResponse
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.SendMessageConfiguration
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.model.TaskStatusUpdateEvent
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.notifications.GatedPushNotificationSender
import ai.koog.a2a.server.notifications.InMemoryPushNotificationConfigStorage
import ai.koog.a2a.server.notifications.PushNotificationConfigStorage
import ai.koog.a2a.server.notifications.pushConfig
import ai.koog.a2a.server.notifications.pushes
import ai.koog.a2a.server.tasks.InMemoryTaskStorage
import ai.koog.a2a.server.tasks.TaskStorage
import ai.koog.a2a.server.turn.IdGenerator
import ai.koog.a2a.server.turn.UuidIdGenerator
import ai.koog.a2a.transport.ServerCallContext
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The id of the task created by a turn of the agent, see [NewTaskIdGenerator].
 */
private const val NEW_TASK_ID = "task-2"

private object NewTaskIdGenerator : IdGenerator {
    override suspend fun generateContextId(message: Message): String = CONTEXT_ID
    override suspend fun generateTaskId(message: Message): String = NEW_TASK_ID
    override suspend fun generatePushNotificationConfigId(config: TaskPushNotificationConfig): String =
        error("Not expected")
    override suspend fun generateMessageId(taskId: String, contextId: String): String =
        UuidIdGenerator.generateMessageId(taskId, contextId)
}

class A2AServerPushNotificationsTest {
    private lateinit var taskStorage: InMemoryTaskStorage
    private lateinit var pushStorage: InMemoryPushNotificationConfigStorage
    private lateinit var pushSender: GatedPushNotificationSender
    private lateinit var server: A2AServer

    private val completedTask = Task(
        id = "task-1",
        contextId = "context-1",
        status = TaskStatus(state = TaskState.TASK_STATE_COMPLETED),
    )
    private val config = TaskPushNotificationConfig(
        url = "https://example.com/webhook",
        taskId = "task-1",
        id = "config-1",
        token = "token",
    )

    private fun createServer(
        pushNotifications: Boolean = true,
        pushConfigStorage: InMemoryPushNotificationConfigStorage? = pushStorage,
        sender: GatedPushNotificationSender? = pushSender,
        idGenerator: IdGenerator = UuidIdGenerator,
        storage: TaskStorage = taskStorage,
    ) = A2AServer(
        agentExecutor = UnusedAgentExecutor,
        agentCard = testAgentCard(AgentCapabilities(pushNotifications = pushNotifications)),
        taskStorage = storage,
        pushConfigStorage = pushConfigStorage,
        pushSender = sender,
        idGenerator = idGenerator,
    )

    @BeforeTest
    fun setUp() = runTest {
        taskStorage = InMemoryTaskStorage()
        pushStorage = InMemoryPushNotificationConfigStorage()
        pushSender = GatedPushNotificationSender()
        configsAtAgentStart.clear()
        validated.clear()
        taskStorage.update(completedTask, ctx)
        server = createServer()
    }

    @Test
    fun testCreateSetsCallerTenant() = runTest {
        val created = server.onCreateTaskPushNotificationConfig(config.copy(tenant = "wire-tenant"), ctx.copy(tenant = "tenant-1"))

        assertEquals(config.copy(tenant = "tenant-1"), created)
        assertEquals(listOf(created), pushStorage.getAll("task-1"))
    }

    @Test
    fun testCreateKeepsClientProvidedIdAndConfigIsRetrievable() = runTest {
        // The task of the fixture is already completed, which doesn't matter.
        assertEquals(config, server.onCreateTaskPushNotificationConfig(config, ctx))

        assertEquals(
            config,
            server.onGetTaskPushNotificationConfig(GetTaskPushNotificationConfigRequest("task-1", "config-1"), ctx)
        )
        assertEquals(listOf(config), pushStorage.getAll("task-1"))
    }

    @Test
    fun testCreateWithoutIdAssignsDifferentIdsAndConfigsAreRetrievable() = runTest {
        val first = server.onCreateTaskPushNotificationConfig(config.copy(id = null), ctx)
        val second = server.onCreateTaskPushNotificationConfig(config.copy(id = " "), ctx)

        val firstId = assertNotNull(first.id)
        val secondId = assertNotNull(second.id)
        assertTrue(firstId.isNotBlank() && secondId.isNotBlank())
        assertNotEquals(firstId, secondId)
        assertEquals(config.copy(id = firstId), first)
        assertEquals(config.copy(id = secondId), second)
        assertEquals(
            first,
            server.onGetTaskPushNotificationConfig(GetTaskPushNotificationConfigRequest("task-1", firstId), ctx)
        )
        assertEquals(
            ListTaskPushNotificationConfigsResponse(configs = listOf(first, second)),
            server.onListTaskPushNotificationConfigs(ListTaskPushNotificationConfigsRequest("task-1"), ctx)
        )
    }

    @Test
    fun testCreateWithoutIdUsesIdGenerator() = runTest {
        val generator = object : IdGenerator {
            override suspend fun generateContextId(message: Message): String = error("Not expected")
            override suspend fun generateTaskId(message: Message): String = error("Not expected")
            override suspend fun generatePushNotificationConfigId(config: TaskPushNotificationConfig): String =
                "generated-${config.taskId}"
            override suspend fun generateMessageId(taskId: String, contextId: String): String = error("Not expected")
        }
        val customServer = createServer(idGenerator = generator)

        val created = customServer.onCreateTaskPushNotificationConfig(config.copy(id = null), ctx)

        assertEquals(config.copy(id = "generated-task-1"), created)
    }

    @Test
    fun testCreateWithoutTaskIdFailsWithInvalidParams() = runTest {
        assertFailsWith<A2AInvalidParamsException> {
            server.onCreateTaskPushNotificationConfig(config.copy(taskId = null), ctx)
        }
    }

    @Test
    fun testCreateForUnknownTaskFailsWithTaskNotFound() = runTest {
        assertFailsWith<A2ATaskNotFoundException> {
            server.onCreateTaskPushNotificationConfig(config.copy(taskId = "unknown"), ctx)
        }
        assertEquals(emptyList(), pushStorage.getAll("unknown"))
    }

    @Test
    fun testGetListDeleteForUnknownTaskFailWithTaskNotFound() = runTest {
        assertFailsWith<A2ATaskNotFoundException> {
            server.onGetTaskPushNotificationConfig(GetTaskPushNotificationConfigRequest("unknown", "config-1"), ctx)
        }
        assertFailsWith<A2ATaskNotFoundException> {
            server.onListTaskPushNotificationConfigs(ListTaskPushNotificationConfigsRequest("unknown"), ctx)
        }
        assertFailsWith<A2ATaskNotFoundException> {
            server.onDeleteTaskPushNotificationConfig(
                DeleteTaskPushNotificationConfigRequest("unknown", "config-1"),
                ctx
            )
        }
    }

    @Test
    fun testOperationsForTaskInvisibleToCallerFailWithTaskNotFound() = runTest {
        val owner = ownerContext("alice")
        val otherCaller = ownerContext("bob")
        val ownerScopedStorage = OwnerScopedTaskStorage().apply { update(completedTask, owner) }
        val server = createServer(storage = ownerScopedStorage)
        server.onCreateTaskPushNotificationConfig(config, owner)

        assertFailsWith<A2ATaskNotFoundException> {
            server.onCreateTaskPushNotificationConfig(config.copy(id = "config-2"), otherCaller)
        }
        assertFailsWith<A2ATaskNotFoundException> {
            server.onGetTaskPushNotificationConfig(GetTaskPushNotificationConfigRequest("task-1", "config-1"), otherCaller)
        }
        assertFailsWith<A2ATaskNotFoundException> {
            server.onListTaskPushNotificationConfigs(ListTaskPushNotificationConfigsRequest("task-1"), otherCaller)
        }
        assertFailsWith<A2ATaskNotFoundException> {
            server.onDeleteTaskPushNotificationConfig(
                DeleteTaskPushNotificationConfigRequest("task-1", "config-1"),
                otherCaller
            )
        }

        // Nothing was created or deleted, and the owner still sees the config.
        assertEquals(listOf(config), pushStorage.getAll("task-1"))
        assertEquals(
            config,
            server.onGetTaskPushNotificationConfig(GetTaskPushNotificationConfigRequest("task-1", "config-1"), owner)
        )
    }

    @Test
    fun testListReturnsConfigsOfTask() = runTest {
        server.onCreateTaskPushNotificationConfig(config, ctx)

        assertEquals(
            ListTaskPushNotificationConfigsResponse(configs = listOf(config)),
            server.onListTaskPushNotificationConfigs(ListTaskPushNotificationConfigsRequest("task-1"), ctx)
        )
    }

    @Test
    fun testDeleteTwiceSucceeds() = runTest {
        server.onCreateTaskPushNotificationConfig(config, ctx)
        val request = DeleteTaskPushNotificationConfigRequest("task-1", "config-1")

        server.onDeleteTaskPushNotificationConfig(request, ctx)
        server.onDeleteTaskPushNotificationConfig(request, ctx)

        // Deleted and never created configs are the same: not found.
        listOf("config-1", "missing").forEach { id ->
            assertFailsWith<A2ATaskNotFoundException>(id) {
                server.onGetTaskPushNotificationConfig(GetTaskPushNotificationConfigRequest("task-1", id), ctx)
            }
        }
    }

    @Test
    fun testOperationsFailWhenPushNotificationsAreNotSupported() = runTest {
        val unsupported = createServer(pushNotifications = false)
        val noStorage = createServer(pushConfigStorage = null)
        val noSender = createServer(sender = null)
        pushStorage.save(config, ctx)

        listOf(unsupported, noStorage, noSender).forEach { s ->
            assertFailsWith<A2APushNotificationNotSupportedException> {
                s.onCreateTaskPushNotificationConfig(config.copy(id = "config-2"), ctx)
            }
            assertFailsWith<A2APushNotificationNotSupportedException> {
                s.onGetTaskPushNotificationConfig(GetTaskPushNotificationConfigRequest("task-1", "config-1"), ctx)
            }
            assertFailsWith<A2APushNotificationNotSupportedException> {
                s.onListTaskPushNotificationConfigs(ListTaskPushNotificationConfigsRequest("task-1"), ctx)
            }
            assertFailsWith<A2APushNotificationNotSupportedException> {
                s.onDeleteTaskPushNotificationConfig(DeleteTaskPushNotificationConfigRequest("task-1", "config-1"), ctx)
            }
        }
        assertEquals(listOf(config), pushStorage.getAll("task-1"))
    }

    // Inline push notification config of SendMessage

    /**
     * The push configs of the turn's task when the agent started, per turn.
     */
    private val configsAtAgentStart = mutableListOf<List<TaskPushNotificationConfig>>()

    /**
     * The configs passed to [A2AServer.validatePushNotificationConfig].
     */
    private val validated = mutableListOf<TaskPushNotificationConfig>()

    private lateinit var executor: ScriptedAgentExecutor

    private val webhook = TaskPushNotificationConfig(url = "https://example.com/inline", token = "inline-token")

    private fun sendRequest(
        text: String,
        taskId: String? = null,
        pushConfig: TaskPushNotificationConfig? = null,
        tenant: String? = null,
    ) = request(text, taskId).copy(
        configuration = pushConfig?.let { SendMessageConfiguration(taskPushNotificationConfig = it) },
        tenant = tenant,
    )

    private val submittedTask = task(TaskState.TASK_STATE_SUBMITTED, "ask", taskId = NEW_TASK_ID)

    private val crashedTask = task(TaskState.TASK_STATE_SUBMITTED, "crashAfterTask", taskId = NEW_TASK_ID)

    private fun inputRequired(text: String) = statusUpdate(TaskState.TASK_STATE_INPUT_REQUIRED, text, taskId = NEW_TASK_ID)

    /**
     * The task stored after the "ask" turn.
     */
    private val inputRequiredTask = submittedTask.copy(status = inputRequired("ask").status)

    private val working = statusUpdate(TaskState.TASK_STATE_WORKING, taskId = NEW_TASK_ID)

    private val completed = statusUpdate(TaskState.TASK_STATE_COMPLETED, taskId = NEW_TASK_ID)

    private val scripts = mapOf(
        // Creates the task and leaves it waiting for input.
        "ask" to AgentScript { _, processor ->
            processor.sendTaskEvent(submittedTask)
            processor.sendTaskEvent(inputRequired("ask"))
        },
        // A follow-up that asks for input again.
        "again" to AgentScript { _, processor ->
            processor.sendTaskEvent(inputRequired("again"))
        },
        // A Message instead of a task; rejected in a follow-up.
        "reply" to AgentScript { _, processor ->
            processor.sendMessage(agentMessage("reply", taskId = null))
        },
        // A follow-up that sends a Task for the existing task, which is ignored, then reports progress.
        "ignoredTask" to AgentScript { _, processor ->
            processor.sendTaskEvent(task(TaskState.TASK_STATE_WORKING, taskId = NEW_TASK_ID))
            processor.sendTaskEvent(working)
        },
        // A follow-up that works and completes the task.
        "complete" to AgentScript { _, processor ->
            processor.sendTaskEvent(working)
            processor.sendTaskEvent(completed)
        },
        "crash" to AgentScript { _, _ ->
            error("Agent failed")
        },
        // Creates the task, then fails.
        "crashAfterTask" to AgentScript { _, processor ->
            processor.sendTaskEvent(crashedTask)
            error("Agent failed")
        },
    ).mapValues { (_, script) ->
        AgentScript { context, processor ->
            configsAtAgentStart += pushStorage.getAll(context.taskId)
            script.run(context, processor)
        }
    }

    private fun TestScope.createTurnServer(
        pushNotifications: Boolean = true,
        pushConfigStorage: PushNotificationConfigStorage? = pushStorage,
        sender: GatedPushNotificationSender? = pushSender,
        rejectConfigs: Boolean = false,
        onValidate: suspend A2AServer.() -> Unit = {},
    ): A2AServer {
        executor = ScriptedAgentExecutor(scripts)

        return object : A2AServer(
            agentExecutor = executor,
            agentCard = testAgentCard(AgentCapabilities(streaming = true, pushNotifications = pushNotifications)),
            taskStorage = taskStorage,
            pushConfigStorage = pushConfigStorage,
            pushSender = sender,
            idGenerator = NewTaskIdGenerator,
            coroutineScope = backgroundScope,
        ) {
            override suspend fun validatePushNotificationConfig(
                config: TaskPushNotificationConfig,
                ctx: ServerCallContext,
            ) {
                validated += config
                onValidate()
                if (rejectConfigs) {
                    throw A2AInvalidParamsException("Webhook URL is not allowed")
                }
            }
        }
    }

    @Test
    fun testInlineConfigWithoutIdIsSavedWithTaskIdBeforeAgentStartsAndFirstTaskIsPushed() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer()

        val response = server.onSendMessage(sendRequest("ask", pushConfig = webhook), ctx)
        runCurrent()

        val stored = webhook.copy(taskId = NEW_TASK_ID, id = NEW_TASK_ID)
        assertEquals(inputRequiredTask, response)
        assertEquals(listOf(stored), validated)
        assertEquals(listOf(listOf(stored)), configsAtAgentStart)
        assertEquals(listOf(stored), pushStorage.getAll(NEW_TASK_ID))
        assertEquals(pushes(NEW_TASK_ID, listOf(submittedTask, inputRequired("ask"))), pushSender.sent)
    }

    @Test
    fun testInlineConfigKeepsClientIdAndGetsTaskIdAndCallerTenant() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer()
        val inline = webhook.copy(id = "client-config", taskId = "other-task", tenant = "other-tenant")

        server.onSendMessage(sendRequest("ask", pushConfig = inline, tenant = "wire-tenant"), ctx.copy(tenant = "tenant-1"))
        runCurrent()

        assertEquals(
            listOf(inline.copy(taskId = NEW_TASK_ID, tenant = "tenant-1")),
            pushStorage.getAll(NEW_TASK_ID)
        )
        assertEquals(emptyList(), pushStorage.getAll("other-task"))
        assertEquals(pushes("client-config", listOf(submittedTask, inputRequired("ask"))), pushSender.sent)
    }

    @Test
    fun testResentInlineConfigWithoutIdOnFollowUpReplacesConfigBeforeAgentStarts() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer()
        val resent = webhook.copy(token = "new-token")

        server.onSendMessage(sendRequest("ask", pushConfig = webhook), ctx)
        server.onSendMessage(sendRequest("again", taskId = NEW_TASK_ID, pushConfig = resent), ctx)
        runCurrent()

        val stored = webhook.copy(taskId = NEW_TASK_ID, id = NEW_TASK_ID)
        val replaced = resent.copy(taskId = NEW_TASK_ID, id = NEW_TASK_ID)
        assertEquals(listOf(listOf(stored), listOf(replaced)), configsAtAgentStart)
        assertEquals(listOf(replaced), pushStorage.getAll(NEW_TASK_ID))
        assertEquals(
            pushes(NEW_TASK_ID, listOf(submittedTask, inputRequired("ask"), inputRequired("again"))),
            pushSender.sent
        )
    }

    @Test
    fun testFollowUpInlineConfigWithNewIdIsSavedForExistingTask() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer()
        server.onSendMessage(sendRequest("ask"), ctx)
        val inline = webhook.copy(id = "follow-up-config")

        server.onSendMessage(sendRequest("again", taskId = NEW_TASK_ID, pushConfig = inline), ctx)
        runCurrent()

        val stored = inline.copy(taskId = NEW_TASK_ID)
        assertEquals(listOf(emptyList(), listOf(stored)), configsAtAgentStart)
        assertEquals(listOf(stored), pushStorage.getAll(NEW_TASK_ID))
        assertEquals(pushes("follow-up-config", listOf(inputRequired("again"))), pushSender.sent)
    }

    @Test
    fun testInlineConfigFailsWhenPushNotificationsAreNotSupported() = runTest(timeout = TEST_TIMEOUT) {
        val servers = listOf(
            createTurnServer(pushNotifications = false),
            createTurnServer(pushConfigStorage = null),
            createTurnServer(sender = null),
        )

        servers.forEach { server ->
            assertFailsWith<A2APushNotificationNotSupportedException> {
                server.onSendMessage(sendRequest("ask", pushConfig = webhook), ctx)
            }
            assertFailsWith<A2APushNotificationNotSupportedException> {
                server.onSendMessageStreaming(sendRequest("ask", pushConfig = webhook), ctx).toList()
            }
        }
        runCurrent()

        assertEquals(emptyList(), validated)
        assertEquals(emptyList(), pushStorage.getAll(NEW_TASK_ID))
        assertEquals(emptyList(), executor.executed)
        assertEquals(null, taskStorage.read(NEW_TASK_ID))
    }

    @Test
    fun testConfigInStorageIsNotSentWhenPushNotificationsAreNotDeclared() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer(pushNotifications = false)
        pushStorage.save(webhook.copy(taskId = NEW_TASK_ID, id = "stored"), ctx)

        assertEquals(inputRequiredTask, server.onSendMessage(sendRequest("ask"), ctx))
        runCurrent()

        assertEquals(emptyList(), pushSender.started)
    }

    @Test
    fun testInlineConfigIsDeletedWhenAgentRepliesWithMessage() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer()

        val response = server.onSendMessage(sendRequest("reply", pushConfig = webhook), ctx)
        runCurrent()

        assertEquals(agentMessage("reply", taskId = null), response)
        assertEquals(listOf(listOf(webhook.copy(taskId = NEW_TASK_ID, id = NEW_TASK_ID))), configsAtAgentStart)
        assertEquals(emptyList(), pushStorage.getAll(NEW_TASK_ID))
        assertEquals(emptyList(), pushSender.started)
    }

    @Test
    fun testIgnoredTaskOfExistingTaskIsNotPushed() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer()
        server.onSendMessage(sendRequest("ask", pushConfig = webhook), ctx)
        runCurrent()

        server.onSendMessage(sendRequest("ignoredTask", taskId = NEW_TASK_ID), ctx)
        runCurrent()

        // Neither the ignored Task nor the user message added to the history is pushed.
        assertEquals(
            pushes(NEW_TASK_ID, listOf(submittedTask, inputRequired("ask"), working)),
            pushSender.sent,
        )
    }

    @Test
    fun testBlockedPushSenderDoesNotBlockAgentStreamsOrTurnEnd() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer()
        server.onSendMessage(sendRequest("ask", pushConfig = webhook), ctx)
        runCurrent()
        pushSender.block(NEW_TASK_ID)
        val received = mutableListOf<Event>()
        val subscriber = launch {
            server.onSubscribeToTask(SubscribeToTaskRequest(NEW_TASK_ID), ctx).collect { received += it }
        }
        runCurrent()

        val response = withTimeout(5.seconds) {
            server.onSendMessage(sendRequest("complete", taskId = NEW_TASK_ID), ctx).also { subscriber.join() }
        }
        runCurrent()

        assertEquals(TaskState.TASK_STATE_COMPLETED, assertIs<Task>(response).status.state)
        assertEquals(listOf<Event>(inputRequiredTask, working, completed), received)
        // The first push of the follow-up is stuck in the sender, and the next waits for it.
        assertEquals(pushes(NEW_TASK_ID, listOf(submittedTask, inputRequired("ask"), working)), pushSender.started)

        pushSender.unblock(NEW_TASK_ID)
        runCurrent()

        assertEquals(
            pushes(NEW_TASK_ID, listOf(submittedTask, inputRequired("ask"), working, completed)),
            pushSender.sent,
        )
    }

    @Test
    fun testInlineConfigIsDeletedWhenAgentFailsBeforeCreatingTask() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer()

        assertFailsWith<IllegalStateException> {
            server.onSendMessage(sendRequest("crash", pushConfig = webhook), ctx)
        }
        runCurrent()

        assertEquals(listOf(listOf(webhook.copy(taskId = NEW_TASK_ID, id = NEW_TASK_ID))), configsAtAgentStart)
        assertEquals(emptyList(), pushStorage.getAll(NEW_TASK_ID))
    }

    @Test
    fun testFailedTurnPushesFailedTaskToRegisteredConfig() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer()

        val response = server.onSendMessage(sendRequest("crashAfterTask", pushConfig = webhook), ctx)
        runCurrent()

        val stored = assertNotNull(taskStorage.read(NEW_TASK_ID))
        // The failure message is generic and has a generated id, so it is taken from the stored status.
        val failedStatus = TaskStatus(
            state = TaskState.TASK_STATE_FAILED,
            message = Message(
                messageId = assertNotNull(stored.status.message).messageId,
                role = Role.ROLE_AGENT,
                parts = listOf(TextPart("Task failed due to an internal error")),
                contextId = CONTEXT_ID,
                taskId = NEW_TASK_ID,
            ),
            timestamp = assertNotNull(stored.status.timestamp),
        )
        val failed = TaskStatusUpdateEvent(taskId = NEW_TASK_ID, contextId = CONTEXT_ID, status = failedStatus)
        assertEquals(failedStatus, stored.status)
        assertEquals(stored, response)
        assertEquals(pushes(NEW_TASK_ID, listOf(crashedTask, failed)), pushSender.sent)
    }

    @Test
    fun testInlineConfigIsNotSavedWhenMessageValidationFails() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer()

        assertFailsWith<A2ATaskNotFoundException> {
            server.onSendMessage(sendRequest("again", taskId = "unknown", pushConfig = webhook), ctx)
        }
        assertFailsWith<A2AUnsupportedOperationException> {
            server.onSendMessage(sendRequest("again", taskId = completedTask.id, pushConfig = webhook), ctx)
        }

        assertEquals(emptyList(), pushStorage.getAll("unknown"))
        assertEquals(emptyList(), pushStorage.getAll(completedTask.id))
        // The config is validated before the turn waits for its task; the task is checked when the turn starts.
        assertEquals(
            listOf(webhook.copy(taskId = "unknown", id = "unknown"), webhook.copy(taskId = completedTask.id, id = completedTask.id)),
            validated
        )
        assertEquals(emptyList(), executor.executed)
    }

    @Test
    fun testFollowUpMessageReplyDoesNotDeletePushConfigs() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer()
        server.onSendMessage(sendRequest("ask", pushConfig = webhook), ctx)
        val inline = webhook.copy(id = "follow-up-config")

        // A Message for an existing task is rejected; the task exists, so its configs stay.
        assertFailsWith<A2AInvalidAgentResponseException> {
            server.onSendMessage(sendRequest("reply", taskId = NEW_TASK_ID, pushConfig = inline), ctx)
        }
        runCurrent()

        assertEquals(
            listOf(webhook.copy(taskId = NEW_TASK_ID, id = NEW_TASK_ID), inline.copy(taskId = NEW_TASK_ID)),
            pushStorage.getAll(NEW_TASK_ID)
        )
    }

    /**
     * Stores the task as canceled while a follow-up's inline config is validated, as a concurrent CancelTask would, so
     * the follow-up's turn is rejected.
     */
    private val cancelTask: suspend A2AServer.() -> Unit = {
        taskStorage.update(statusUpdate(TaskState.TASK_STATE_CANCELED, text = null, taskId = NEW_TASK_ID), ctx)
    }

    @Test
    fun testFollowUpInlineConfigIsNotSavedWhenConcurrentCancelRejectsTurn() = runTest(timeout = TEST_TIMEOUT) {
        val recording = RecordingPushConfigStorage(pushStorage)
        var cancels = false
        val server = createTurnServer(pushConfigStorage = recording, onValidate = { if (cancels) cancelTask() })
        server.onSendMessage(sendRequest("ask", pushConfig = webhook), ctx)
        runCurrent()
        cancels = true
        recording.calls.clear()

        // Neither a replacement of the existing config nor a new one is saved.
        for (inline in listOf(webhook.copy(token = "new-token"), webhook.copy(id = "new"))) {
            taskStorage.update(inputRequiredTask, ctx)

            assertFailsWith<A2AUnsupportedOperationException> {
                server.onSendMessage(sendRequest("again", taskId = NEW_TASK_ID, pushConfig = inline), ctx)
            }
        }
        runCurrent()

        assertEquals(TaskState.TASK_STATE_CANCELED, assertNotNull(taskStorage.read(NEW_TASK_ID)).status.state)
        assertEquals(emptyList(), recording.calls)
        assertEquals(listOf(webhook.copy(taskId = NEW_TASK_ID, id = NEW_TASK_ID)), pushStorage.getAll(NEW_TASK_ID))
        assertEquals(1, executor.executed.size)
    }

    @Test
    fun testConfigCreatedConcurrentlyWithRejectedFollowUpWithSameIdIsKept() = runTest(timeout = TEST_TIMEOUT) {
        var cancels = false
        val created = pushConfig(NEW_TASK_ID, id = "shared")
        val server = createTurnServer(
            onValidate = {
                if (cancels) {
                    cancels = false
                    onCreateTaskPushNotificationConfig(created, ctx)
                    cancelTask()
                }
            }
        )
        server.onSendMessage(sendRequest("ask"), ctx)
        cancels = true

        assertFailsWith<A2AUnsupportedOperationException> {
            server.onSendMessage(sendRequest("again", taskId = NEW_TASK_ID, pushConfig = webhook.copy(id = "shared")), ctx)
        }
        runCurrent()

        assertEquals(listOf(created), pushStorage.getAll(NEW_TASK_ID))
    }

    @Test
    fun testInlineConfigIsNotSavedWhenServerIsCancelledBeforeTurnStarts() = runTest(timeout = TEST_TIMEOUT) {
        val recording = RecordingPushConfigStorage(pushStorage)
        val server = createTurnServer(pushConfigStorage = recording, onValidate = { this.cancel() })

        val e = assertFailsWith<A2AInternalErrorException> {
            server.onSendMessage(sendRequest("ask", pushConfig = webhook), ctx)
        }
        runCurrent()

        assertEquals("Server is shut down", e.message)
        assertEquals(emptyList(), recording.calls)
        assertEquals(emptyList(), executor.executed)
    }

    @Test
    fun testInlineConfigIsDeletedWhenServerIsCancelledWhileTurnStarts() = runTest(timeout = TEST_TIMEOUT) {
        lateinit var server: A2AServer
        // The turn has passed the shutdown check: it starts, but its agent never runs.
        val recording = RecordingPushConfigStorage(pushStorage, onSave = { server.cancel() })
        server = createTurnServer(pushConfigStorage = recording)

        val e = assertFailsWith<A2AInternalErrorException> {
            server.onSendMessage(sendRequest("ask", pushConfig = webhook), ctx)
        }
        runCurrent()

        assertEquals("Server is shut down", e.message)
        assertEquals(listOf("save $NEW_TASK_ID/$NEW_TASK_ID", "deleteAll $NEW_TASK_ID"), recording.calls)
        assertEquals(emptyList(), pushStorage.getAll(NEW_TASK_ID))
        assertEquals(emptyList(), executor.executed)
    }

    @Test
    fun testRejectedInlineConfigFailsSendMessageWithoutStartingAgent() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer(rejectConfigs = true)

        assertFailsWith<A2AInvalidParamsException> {
            server.onSendMessage(sendRequest("ask", pushConfig = webhook), ctx)
        }
        runCurrent()

        assertEquals(listOf(webhook.copy(taskId = NEW_TASK_ID, id = NEW_TASK_ID)), validated)
        assertEquals(emptyList(), pushStorage.getAll(NEW_TASK_ID))
        assertEquals(emptyList(), executor.executed)
        assertEquals(null, taskStorage.read(NEW_TASK_ID))
    }

    @Test
    fun testInlineConfigWithBlankUrlFailsSendMessageWithoutStartingAgent() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer()

        assertFailsWith<A2AInvalidParamsException> {
            server.onSendMessage(sendRequest("ask", pushConfig = webhook.copy(url = " ")), ctx)
        }
        runCurrent()

        assertEquals(emptyList(), validated)
        assertEquals(emptyList(), pushStorage.getAll(NEW_TASK_ID))
        assertEquals(emptyList(), executor.executed)
        assertEquals(null, taskStorage.read(NEW_TASK_ID))
    }

    @Test
    fun testCreateWithBlankUrlFailsWithInvalidParams() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer()

        assertFailsWith<A2AInvalidParamsException> {
            server.onCreateTaskPushNotificationConfig(config.copy(url = ""), ctx)
        }

        assertEquals(emptyList(), validated)
        assertEquals(emptyList(), pushStorage.getAll("task-1"))
    }

    @Test
    fun testRejectedConfigFailsCreate() = runTest(timeout = TEST_TIMEOUT) {
        val server = createTurnServer(rejectConfigs = true)

        assertFailsWith<A2AInvalidParamsException> {
            server.onCreateTaskPushNotificationConfig(config, ctx)
        }

        assertEquals(listOf(config), validated)
        assertEquals(emptyList(), pushStorage.getAll("task-1"))
    }
}

/**
 * Records the calls to [save], [delete], [getAll] and [deleteAll] of [delegate], in call order.
 */
private class RecordingPushConfigStorage(
    private val delegate: PushNotificationConfigStorage,
    private val onSave: () -> Unit = {},
) : PushNotificationConfigStorage by delegate {
    val calls = mutableListOf<String>()

    override suspend fun save(
        config: TaskPushNotificationConfig,
        callContext: ServerCallContext,
    ): TaskPushNotificationConfig {
        calls += "save ${config.taskId}/${config.id}"
        return delegate.save(config, callContext).also { onSave() }
    }

    override suspend fun delete(request: DeleteTaskPushNotificationConfigRequest, callContext: ServerCallContext) {
        calls += "delete ${request.taskId}/${request.id}"
        delegate.delete(request, callContext)
    }

    override suspend fun getAll(taskId: String): List<TaskPushNotificationConfig> {
        calls += "getAll $taskId"
        return delegate.getAll(taskId)
    }

    override suspend fun deleteAll(taskId: String, callContext: ServerCallContext) {
        calls += "deleteAll $taskId"
        delegate.deleteAll(taskId, callContext)
    }
}
