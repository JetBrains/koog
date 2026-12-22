package ai.koog.a2a.server.jsonrpc

import ai.koog.a2a.exceptions.A2AInvalidAgentResponseException
import ai.koog.a2a.exceptions.A2AUnsupportedOperationException
import ai.koog.a2a.model.CancelTaskRequest
import ai.koog.a2a.model.GetTaskRequest
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.SendMessageConfiguration
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatusUpdateEvent
import ai.koog.a2a.model.TextPart
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.inspectors.shouldForAll
import io.kotest.inspectors.shouldForAtLeastOne
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode
import kotlin.test.Test
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Checks the protocol behaviour of an [A2AServer] through the A2A client over JSON-RPC on HTTP.
 *
 * - The inherited tests are the hello-world interop scenarios from `BaseHelloWorldInteropTest` (a2a-test), which
 * `A2AClientJsonRpcIntegrationTest` also runs against the Python SDK server.
 * - The other tests cover Koog-only server behaviour observed through the client.
 *
 * One server is shared by the whole class. Wire-level details belong in [A2AServerJsonRpcWireTest].
 */
@OptIn(ExperimentalUuidApi::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
class A2AServerJsonRpcIntegrationTest : BaseA2AServerJsonRpcTest() {
    override val testTimeout = 10.seconds

    private fun userRequest(
        text: String,
        taskId: String? = null,
        contextId: String? = null,
        returnImmediately: Boolean? = null,
    ) = SendMessageRequest(
        message = Message(
            messageId = Uuid.random().toString(),
            role = Role.ROLE_USER,
            parts = listOf(TextPart(text)),
            taskId = taskId,
            contextId = contextId,
        ),
        configuration = returnImmediately?.let { SendMessageConfiguration(returnImmediately = it) },
    )

    @BeforeAll
    override fun setup() {
        super.setup()
    }

    @AfterAll
    override fun tearDown() {
        super.tearDown()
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

    /**
     * Events the agent emits in `cancel` reach the subscribers of the message stream and of SubscribeToTask.
     *
     * Not part of the interop scenarios: the Python A2A SDK server doesn't send those events to subscribers.
     */
    @Test
    fun `test cancel task cancellation events received`() = runTest(timeout = testTimeout) {
        // Need real time for this test
        withContext(Dispatchers.Default) {
            val createTaskRequest = userRequest("do long-running task", contextId = "test-context", returnImmediately = true)

            val taskId = (client.sendMessage(createTaskRequest) as Task).id

            joinAll(
                launch {
                    val subscribeToTaskRequest = SubscribeToTaskRequest(
                        id = taskId,
                    )

                    val events = client
                        .subscribeToTask(subscribeToTaskRequest)
                        .toList()

                    // The first event is the snapshot of the task
                    events.first().shouldBeInstanceOf<Task> {
                        it.id shouldBe taskId
                        it.contextId shouldBe "test-context"
                    }

                    // Then updates of the same task and context
                    events.drop(1).shouldForAll {
                        it.shouldBeInstanceOf<TaskStatusUpdateEvent> {
                            it.taskId shouldBe taskId
                            it.contextId shouldBe "test-context"
                        }
                    }

                    // Has events from `execute` - task is working
                    events.shouldForAtLeastOne {
                        it.shouldBeInstanceOf<TaskStatusUpdateEvent> {
                            it.status.state shouldBe TaskState.TASK_STATE_WORKING
                            it.status.message shouldNotBeNull {
                                role shouldBe Role.ROLE_AGENT

                                parts.shouldForAll {
                                    it.shouldBeInstanceOf<TextPart> {
                                        it.text shouldStartWith "Still working"
                                    }
                                }
                            }
                        }
                    }

                    // Has events from `cancel` - task is canceled
                    events.shouldForAtLeastOne {
                        it.shouldBeInstanceOf<TaskStatusUpdateEvent> {
                            it.status.state shouldBe TaskState.TASK_STATE_CANCELED
                            it.status.message shouldNotBeNull {
                                role shouldBe Role.ROLE_AGENT
                                parts shouldBe listOf(TextPart("Task canceled"))
                            }
                        }
                    }
                },
                launch {
                    // Let the task run for a while
                    delay(400)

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
            )
        }
    }

    /**
     * Follow-up messages to a running task wait until the running turn ends. Here that turn completes the task, so
     * the follow-up is rejected: a terminal task can't accept messages.
     */
    @Test
    fun `test task send follow-up message to running task`() = runTest(timeout = testTimeout) {
        // Create a long-running task and return without waiting
        val initialRequest = userRequest("do long-running task", contextId = "test-context", returnImmediately = true)
        val initialResponse = client.sendMessage(initialRequest)

        val taskId = initialResponse.shouldBeInstanceOf<Task>().id

        // Immediately send a follow-up message to the same task: it waits for the running turn, which completes the task
        val followupRequest = userRequest("do long-running task", taskId, "test-context", returnImmediately = false)

        shouldThrow<A2AUnsupportedOperationException> {
            client.sendMessage(followupRequest)
        }

        client.getTask(GetTaskRequest(id = taskId)).status.state shouldBe TaskState.TASK_STATE_COMPLETED
    }

    /**
     * A follow-up message to a task waiting for input continues the task in the task's context. The stream of the
     * follow-up begins with the task, then carries the agent's updates.
     */
    @Test
    fun `test task send follow-up message to input-required task`() = runTest(timeout = testTimeout) {
        val initialRequest = userRequest("do input-required task", contextId = "test-context")

        // Blocking: returns once the task waits for input
        val task = client.sendMessage(initialRequest).shouldBeInstanceOf<Task> {
            it.contextId shouldBe "test-context"
            it.status.state shouldBe TaskState.TASK_STATE_INPUT_REQUIRED
            // The server stores the user message with the ids of the task.
            it.history shouldBe listOf(initialRequest.message.copy(taskId = it.id))
        }

        // The follow-up only references the task; its context is inferred
        val followupRequest = userRequest("provide input", taskId = task.id)

        val events = client.sendMessageStreaming(followupRequest).toList()

        events shouldHaveSize 2

        /*
         * The agents of these tests don't persist user messages: the server does, on the agent's first event, moving
         * the agent's prompt in between, and sets the ids of the task on the stored user message.
         */
        val expectedHistory = listOf(
            initialRequest.message.copy(taskId = task.id),
            task.status.message!!,
            followupRequest.message.copy(contextId = "test-context"),
        )

        events[0].shouldBeInstanceOf<Task> {
            it.id shouldBe task.id
            it.contextId shouldBe "test-context"
            it.status.state shouldBe TaskState.TASK_STATE_INPUT_REQUIRED
            // The snapshot is taken before the follow-up message is persisted.
            it.status.message shouldBe task.status.message
            it.history shouldBe listOf(initialRequest.message.copy(taskId = task.id))
        }

        events[1].shouldBeInstanceOf<TaskStatusUpdateEvent> {
            it.taskId shouldBe task.id
            it.contextId shouldBe "test-context"
            it.status should {
                it.state shouldBe TaskState.TASK_STATE_COMPLETED
                it.message shouldNotBeNull {
                    role shouldBe Role.ROLE_AGENT
                    parts shouldBe listOf(TextPart("Input received"))
                }
            }
        }

        client.getTask(GetTaskRequest(id = task.id)).history shouldBe expectedHistory
    }

    @Test
    fun `test invalid agent event is reported as invalid agent response`() = runTest(timeout = testTimeout) {
        val request = userRequest("do invalid task")

        shouldThrow<A2AInvalidAgentResponseException> { client.sendMessage(request) }
        shouldThrow<A2AInvalidAgentResponseException> { client.sendMessageStreaming(request).toList() }
    }
}
