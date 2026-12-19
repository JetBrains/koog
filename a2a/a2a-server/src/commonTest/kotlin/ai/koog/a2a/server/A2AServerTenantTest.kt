package ai.koog.a2a.server

import ai.koog.a2a.model.AgentCapabilities
import ai.koog.a2a.model.DeleteTaskPushNotificationConfigRequest
import ai.koog.a2a.model.GetTaskPushNotificationConfigRequest
import ai.koog.a2a.model.GetTaskRequest
import ai.koog.a2a.model.ListTaskPushNotificationConfigsRequest
import ai.koog.a2a.model.ListTaskPushNotificationConfigsResponse
import ai.koog.a2a.model.ListTasksRequest
import ai.koog.a2a.model.ListTasksResponse
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatus
import ai.koog.a2a.server.notifications.GatedPushNotificationSender
import ai.koog.a2a.server.notifications.InMemoryPushNotificationConfigStorage
import ai.koog.a2a.server.notifications.PushNotificationConfigStorage
import ai.koog.a2a.server.tasks.InMemoryTaskStorage
import ai.koog.a2a.server.tasks.TaskStorage
import ai.koog.a2a.transport.ServerCallContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The tenant the server passes to the storages on the read paths: the one of the call context, whatever the request
 * carries.
 */
class A2AServerTenantTest {
    private val ctx = ServerCallContext(tenant = "context-tenant")

    private val config = TaskPushNotificationConfig(url = "https://example.com/webhook", taskId = TASK_ID, id = "config-1")

    /**
     * Records the requests of the read methods.
     */
    private class RecordingTaskStorage(private val delegate: TaskStorage) : TaskStorage by delegate {
        val getRequests = mutableListOf<GetTaskRequest>()
        val listRequests = mutableListOf<ListTasksRequest>()

        override suspend fun get(request: GetTaskRequest, callContext: ServerCallContext): Task? {
            getRequests += request
            return delegate.get(request, callContext)
        }

        override suspend fun list(request: ListTasksRequest, callContext: ServerCallContext): ListTasksResponse {
            listRequests += request
            return delegate.list(request, callContext)
        }
    }

    /**
     * Records the requests of the read and delete methods.
     */
    private class RecordingPushStorage(
        private val delegate: PushNotificationConfigStorage
    ) : PushNotificationConfigStorage by delegate {
        val getRequests = mutableListOf<GetTaskPushNotificationConfigRequest>()
        val listRequests = mutableListOf<ListTaskPushNotificationConfigsRequest>()
        val deleteRequests = mutableListOf<DeleteTaskPushNotificationConfigRequest>()

        override suspend fun get(
            request: GetTaskPushNotificationConfigRequest,
            callContext: ServerCallContext
        ): TaskPushNotificationConfig? {
            getRequests += request
            return delegate.get(request, callContext)
        }

        override suspend fun list(
            request: ListTaskPushNotificationConfigsRequest,
            callContext: ServerCallContext
        ): ListTaskPushNotificationConfigsResponse {
            listRequests += request
            return delegate.list(request, callContext)
        }

        override suspend fun delete(request: DeleteTaskPushNotificationConfigRequest, callContext: ServerCallContext) {
            deleteRequests += request
            delegate.delete(request, callContext)
        }
    }

    private val taskStorage = RecordingTaskStorage(InMemoryTaskStorage())
    private val pushStorage = RecordingPushStorage(InMemoryPushNotificationConfigStorage())

    private fun createServer() = A2AServer(
        agentExecutor = UnusedAgentExecutor,
        agentCard = testAgentCard(AgentCapabilities(pushNotifications = true)),
        taskStorage = taskStorage,
        pushConfigStorage = pushStorage,
        pushSender = GatedPushNotificationSender(),
    )

    private suspend fun storeTaskAndConfig() {
        taskStorage.update(
            Task(id = TASK_ID, contextId = CONTEXT_ID, status = TaskStatus(state = TaskState.TASK_STATE_COMPLETED)),
            ctx,
        )
        pushStorage.save(config, ctx)
    }

    @Test
    fun testGetAndListTasksPassContextTenantToStorage() = runTest(timeout = TEST_TIMEOUT) {
        storeTaskAndConfig()
        val server = createServer()

        server.onGetTask(GetTaskRequest(id = TASK_ID, tenant = "request-tenant"), ctx)
        server.onListTasks(ListTasksRequest(tenant = "request-tenant"), ctx)

        assertEquals(listOf(GetTaskRequest(id = TASK_ID, tenant = "context-tenant")), taskStorage.getRequests)
        assertEquals(listOf(ListTasksRequest(tenant = "context-tenant")), taskStorage.listRequests)
    }

    @Test
    fun testPushConfigReadsAndDeletePassContextTenantToStorage() = runTest(timeout = TEST_TIMEOUT) {
        storeTaskAndConfig()
        val server = createServer()

        server.onGetTaskPushNotificationConfig(
            GetTaskPushNotificationConfigRequest(taskId = TASK_ID, id = "config-1", tenant = "request-tenant"),
            ctx,
        )
        server.onListTaskPushNotificationConfigs(
            ListTaskPushNotificationConfigsRequest(taskId = TASK_ID, tenant = "request-tenant"),
            ctx,
        )
        server.onDeleteTaskPushNotificationConfig(
            DeleteTaskPushNotificationConfigRequest(taskId = TASK_ID, id = "config-1", tenant = "request-tenant"),
            ctx,
        )

        assertEquals(
            listOf(GetTaskPushNotificationConfigRequest(taskId = TASK_ID, id = "config-1", tenant = "context-tenant")),
            pushStorage.getRequests,
        )
        assertEquals(
            listOf(ListTaskPushNotificationConfigsRequest(taskId = TASK_ID, tenant = "context-tenant")),
            pushStorage.listRequests,
        )
        assertEquals(
            listOf(DeleteTaskPushNotificationConfigRequest(taskId = TASK_ID, id = "config-1", tenant = "context-tenant")),
            pushStorage.deleteRequests,
        )
    }
}
