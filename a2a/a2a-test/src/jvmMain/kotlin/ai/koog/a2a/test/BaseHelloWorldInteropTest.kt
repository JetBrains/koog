package ai.koog.a2a.test

import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.exceptions.A2ATaskNotFoundException
import ai.koog.a2a.model.AgentCard
import ai.koog.a2a.model.AuthenticationInfo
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
import ai.koog.a2a.model.SendMessageConfiguration
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatusUpdateEvent
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.model.TransportProtocol
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.inspectors.shouldForAll
import io.kotest.inspectors.shouldForAny
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlin.time.Duration
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Client <-> server interop scenarios against the "hello world" fixture agent.
 *
 * This is not a protocol conformance suite: server conformance is checked by the A2A TCK. Concrete test classes
 * provide [client] and [testTimeout] and run the same scenarios against different servers hosting the fixture agent.
 *
 * ### Fixture agent
 *
 * The scenarios depend on the agent replying to these user texts (case-insensitive, whole text):
 *
 * - `hello world`: a `Message` with the text `Hello World`.
 * - `do task`: a `Task` (`SUBMITTED`, the user message in the history), then a `WORKING` update with
 *   `Working on task`, then a `COMPLETED` update with `Task completed`.
 * - `do cancelable task`: a `Task` that stays non-terminal. Cancelling it gives `CANCELED` with `Task canceled`.
 * - `do long-running task`: a `Task`, then four `WORKING` updates with `Still working N` about 200 ms apart, then
 *   `COMPLETED` with `Task completed`.
 *
 * The agent is implemented twice, and the implementations must be kept in sync with each other and with the
 * assertions here:
 *
 * - Python: `test-python-a2a-server/src/agent_executor.py`, run by the client integration tests.
 * - Kotlin: `TestAgentExecutor` in the a2a-server jvmTest sources, run by the server integration tests.
 */
@OptIn(ExperimentalUuidApi::class)
@Suppress("FunctionName")
abstract class BaseHelloWorldInteropTest {
    protected abstract val testTimeout: Duration

    /**
     * The extended agent card the server under test is expected to return, compared without its
     * [AgentCard.supportedInterfaces].
     */
    protected abstract val expectedExtendedAgentCard: AgentCard

    /**
     * The A2A client to test against. Must be connected and ready to use.
     */
    protected abstract var client: A2AClient

    open fun `test get extended agent card`() = runTest(timeout = testTimeout) {
        val request = GetExtendedAgentCardRequest()

        val response = client.getExtendedAgentCard(request)

        // The interface URL is whatever the server advertises; only the binding and version are checked.
        response.copy(supportedInterfaces = emptyList()) shouldBe
            expectedExtendedAgentCard.copy(supportedInterfaces = emptyList())

        response.supportedInterfaces.shouldHaveSize(1).single() should {
            it.protocolBinding shouldBe TransportProtocol.JSONRPC
            it.protocolVersion shouldBe "1.0"
        }
    }

    open fun `test send message`() = runTest(timeout = testTimeout) {
        val request = SendMessageRequest(
            message = Message(
                messageId = Uuid.random().toString(),
                role = Role.ROLE_USER,
                parts = listOf(
                    TextPart("hello world"),
                ),
                contextId = "test-context"
            ),
        )

        val response = client.sendMessage(request)

        response.shouldBeInstanceOf<Message> {
            it.role shouldBe Role.ROLE_AGENT
            it.parts shouldBe listOf(TextPart("Hello World"))
            it.contextId shouldBe "test-context"
        }
    }

    open fun `test send message streaming`() = runTest(timeout = testTimeout) {
        val createTaskRequest = SendMessageRequest(
            message = Message(
                messageId = Uuid.random().toString(),
                role = Role.ROLE_USER,
                parts = listOf(
                    TextPart("do task"),
                ),
                contextId = "test-context"
            ),
        )

        val events: List<Event> = client
            .sendMessageStreaming(createTaskRequest)
            .toList()

        events shouldHaveSize 3

        events[0].shouldBeInstanceOf<Task> { task ->
            task.contextId shouldBe "test-context"
            task.status should {
                it.state shouldBe TaskState.TASK_STATE_SUBMITTED
            }

            task.history shouldNotBeNull {
                this shouldHaveSize 1

                this[0] should {
                    it.role shouldBe Role.ROLE_USER
                    it.parts shouldBe listOf(TextPart("do task"))
                }
            }
        }

        events[1].shouldBeInstanceOf<TaskStatusUpdateEvent> {
            it.contextId shouldBe "test-context"

            it.status should {
                it.state shouldBe TaskState.TASK_STATE_WORKING
                it.message shouldNotBeNull {
                    role shouldBe Role.ROLE_AGENT
                    parts shouldBe listOf(TextPart("Working on task"))
                }
            }
        }

        events[2].shouldBeInstanceOf<TaskStatusUpdateEvent> {
            it.contextId shouldBe "test-context"

            it.status should {
                it.state shouldBe TaskState.TASK_STATE_COMPLETED
                it.message shouldNotBeNull {
                    role shouldBe Role.ROLE_AGENT
                    parts shouldBe listOf(TextPart("Task completed"))
                }
            }
        }
    }

    open fun `test send message streaming applies history length`() = runTest(timeout = testTimeout) {
        val request = SendMessageRequest(
            message = Message(
                messageId = Uuid.random().toString(),
                role = Role.ROLE_USER,
                parts = listOf(
                    TextPart("do task"),
                ),
                contextId = "test-context"
            ),
            configuration = SendMessageConfiguration(historyLength = 0),
        )

        val events: List<Event> = client.sendMessageStreaming(request).toList()

        // The server MUST NOT return more messages than `historyLength`, the streamed Task included (spec 3.2.4).
        events.first().shouldBeInstanceOf<Task> {
            it.history.orEmpty().shouldBeEmpty()
        }
    }

    open fun `test get task`() = runTest(timeout = testTimeout) {
        val createTaskRequest = SendMessageRequest(
            message = Message(
                messageId = Uuid.random().toString(),
                role = Role.ROLE_USER,
                parts = listOf(
                    TextPart("do task"),
                ),
                contextId = "test-context"
            ),
        )

        // The server must not return more than `historyLength` messages (spec 3.2.4); fewer are allowed.
        val sentTask = client.sendMessage(
            createTaskRequest.copy(configuration = SendMessageConfiguration(historyLength = 1))
        ) as Task
        (sentTask.history?.size ?: 0) shouldBeLessThanOrEqual 1

        val taskId = sentTask.id

        val getTaskRequest = GetTaskRequest(
            id = taskId,
            historyLength = 1
        )

        val response = client.getTask(getTaskRequest)

        response should { task ->
            task.id shouldBe taskId
            task.contextId shouldBe "test-context"
            task.status should { status ->
                status.state shouldBe TaskState.TASK_STATE_COMPLETED
            }
            (task.history?.size ?: 0) shouldBeLessThanOrEqual 1
        }

        val noHistory = client.getTask(GetTaskRequest(id = taskId, historyLength = 0))
        noHistory.history.orEmpty().shouldBeEmpty()
    }

    open fun `test list tasks`() = runTest(timeout = testTimeout) {
        val createTaskRequest = SendMessageRequest(
            message = Message(
                messageId = Uuid.random().toString(),
                role = Role.ROLE_USER,
                parts = listOf(
                    TextPart("do task"),
                ),
                contextId = "test-context"
            ),
        )

        val taskId = (client.sendMessage(createTaskRequest) as Task).id

        val listTasksRequest = ListTasksRequest(
            contextId = "test-context"
        )

        val response = client.listTasks(listTasksRequest)

        response.tasks.shouldNotBeEmpty()

        response.tasks.shouldForAll {
            it.contextId shouldBe "test-context"
        }

        // The task created above should be present in the listing
        response.tasks.shouldForAny { it.id shouldBe taskId }
    }

    open fun `test cancel task`() = runTest(timeout = testTimeout) {
        val createTaskRequest = SendMessageRequest(
            message = Message(
                messageId = Uuid.random().toString(),
                role = Role.ROLE_USER,
                parts = listOf(
                    TextPart("do cancelable task"),
                ),
                contextId = "test-context"
            ),
        )

        val taskId = (client.sendMessage(createTaskRequest) as Task).id

        val cancelTaskRequest = CancelTaskRequest(
            id = taskId,
        )

        val response = client.cancelTask(cancelTaskRequest)

        response should {
            it.id shouldBe taskId
            it.contextId shouldBe "test-context"
            it.status should {
                it.state shouldBe TaskState.TASK_STATE_CANCELED
                it.message shouldNotBeNull {
                    role shouldBe Role.ROLE_AGENT
                    parts shouldBe listOf(TextPart("Task canceled"))
                }
            }
        }
    }

    open fun `test subscribe to task`() = runTest(timeout = testTimeout) {
        val createTaskRequest = SendMessageRequest(
            message = Message(
                messageId = Uuid.random().toString(),
                role = Role.ROLE_USER,
                parts = listOf(
                    TextPart("do long-running task"),
                ),
                contextId = "test-context"
            ),
            configuration = SendMessageConfiguration(
                returnImmediately = true,
            )
        )

        val taskId = (client.sendMessage(createTaskRequest) as Task).id

        val resubscribeTaskRequest = SubscribeToTaskRequest(
            id = taskId,
        )

        val events = client
            .subscribeToTask(resubscribeTaskRequest)
            .toList()
            .shouldNotBeEmpty()

        // SubscribeToTask must start with the current Task (spec 3.1.6).
        events.first().shouldBeInstanceOf<Task>()

        events.shouldForAll {
            it.taskId shouldBe taskId
            it.contextId shouldBe "test-context"
        }

        events
            .filterIsInstance<TaskStatusUpdateEvent>()
            .shouldNotBeEmpty()
            .shouldForAny {
                it.status should {
                    it.state shouldBe TaskState.TASK_STATE_WORKING
                    it.message shouldNotBeNull {
                        role shouldBe Role.ROLE_AGENT

                        parts.shouldForAll {
                            it.shouldBeInstanceOf<TextPart> {
                                it.text shouldStartWith "Still working"
                            }
                        }
                    }
                }
            }
    }

    open fun `test push notification configs`() = runTest(timeout = testTimeout) {
        val createTaskRequest = SendMessageRequest(
            message = Message(
                messageId = Uuid.random().toString(),
                role = Role.ROLE_USER,
                parts = listOf(
                    TextPart("do long-running task"),
                ),
                contextId = "test-context"
            ),
        )

        val taskId = (client.sendMessage(createTaskRequest) as Task).id

        val pushConfigId = "push-id"

        val pushConfig = TaskPushNotificationConfig(
            taskId = taskId,
            id = pushConfigId,
            url = "https://localhost:3000",
            token = "push-token",
            authentication = AuthenticationInfo(
                scheme = "bearer",
                credentials = "very-secret-credential"
            )
        )

        val setPushConfigResponse = client.createTaskPushNotificationConfig(pushConfig)
        setPushConfigResponse shouldBe pushConfig

        val getPushConfigRequest = GetTaskPushNotificationConfigRequest(
            taskId = taskId,
            id = pushConfigId,
        )

        val response = client.getTaskPushNotificationConfig(getPushConfigRequest)
        response shouldBe pushConfig

        val listPushConfigRequest = ListTaskPushNotificationConfigsRequest(
            taskId = taskId,
        )

        val listPushConfigResponse = client.listTaskPushNotificationConfigs(listPushConfigRequest)
        listPushConfigResponse.configs shouldBe listOf(pushConfig)

        val deletePushConfigRequest = DeleteTaskPushNotificationConfigRequest(
            taskId = taskId,
            id = pushConfigId,
        )

        client.deleteTaskPushNotificationConfig(deletePushConfigRequest)

        shouldThrowExactly<A2ATaskNotFoundException> {
            client.getTaskPushNotificationConfig(getPushConfigRequest)
        }
    }
}
