package ai.koog.a2a.server.agent

import ai.koog.a2a.exceptions.A2AContentTypeNotSupportedException
import ai.koog.a2a.exceptions.A2ATaskNotCancelableException
import ai.koog.a2a.exceptions.A2AUnsupportedOperationException
import ai.koog.a2a.model.CancelTaskRequest
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskEvent
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.TurnEventProcessor
import kotlinx.coroutines.Deferred

/**
 * The core logic of an agent: handles the requests of the server and publishes their events to a
 * [TurnEventProcessor].
 *
 * An executor can use [ai.koog.a2a.server.messages.MessageStorage] and
 * [ai.koog.a2a.server.messages.ContextMessageStorage] as a simple pre-made message-storage abstraction, binding it
 * itself.
 */
public interface AgentExecutor {
    /**
     * Executes the agent's logic for one SendMessage request: one turn.
     *
     * Reads what it needs from [context] and publishes [TaskEvent]s or a [Message] to [eventProcessor]. Returns once
     * the agent's work for this request is complete or it yields control, e.g. enters
     * [TaskState.TASK_STATE_INPUT_REQUIRED]. Returning is the only end-of-turn signal for non-terminal states, because
     * status update events have no `final` flag.
     *
     * ### Task state on return
     *
     * Before returning, send the status the task should be in: a terminal state, or an interrupted one
     * ([TaskState.TASK_STATE_INPUT_REQUIRED], [TaskState.TASK_STATE_AUTH_REQUIRED]), unless the agent deliberately
     * leaves the task running for later. A blocking SendMessage returns when the turn ends, even with the task in
     * [TaskState.TASK_STATE_SUBMITTED] or [TaskState.TASK_STATE_WORKING], which violates the A2A specification
     * (§3.2.2: a blocking request waits for a terminal or interrupted state).
     *
     * ### Follow-ups
     *
     * The next SendMessage (or SendStreamingMessage) for the task starts its turn only once this call has returned, so
     * the agent must not send one for its own task from here, e.g. through a client of this server: it would wait for
     * its own turn forever.
     *
     * ### Events
     *
     * - All events must have the context id [RequestContext.contextId], and task events the task id
     *   [RequestContext.taskId].
     * - Events are persisted when the send call returns, and are delivered to the requester of this turn as well as to
     *   every client subscribed to the task (SubscribeToTask).
     * - A [Task] event for an existing task is ignored (neither stored nor delivered): for a follow-up, send status and
     *   artifact updates only.
     *
     * ### History
     *
     * The server persists the user message (the message of [RequestContext.params]) into the task history itself,
     * deduplicated by message id, with the task's task id and context id:
     * - for a new task, it is added to the initial [Task] the agent sends;
     * - for a follow-up, it is added right before the first status or artifact update the agent sends in this turn:
     *   the previously current status message is moved into the history, followed by the user message, and
     *   [ai.koog.a2a.model.TaskStatus.message] is cleared. If the agent sends no such event, the user message is not
     *   persisted.
     *
     * [RequestContext.task] is the stored task as of the start of the turn, so it doesn't contain the user message yet.
     *
     * ### Failures
     *
     * The agent may throw if the input is invalid or it fails to execute the request:
     * - an [ai.koog.a2a.exceptions.A2AException] thrown before sending any event in this turn (events rejected as
     *   invalid and ignored [Task]s don't count) rejects the request with that error and leaves the task, if it exists,
     *   unchanged;
     * - any other exception, or any exception after the first event, fails the turn, unless the agent job was
     *   cancelled (e.g. by CancelTask): if the task exists and is not in a terminal state, the server marks it
     *   [TaskState.TASK_STATE_FAILED] and notifies all streams of the task. If the exception is the rejection of one
     *   of the agent's events, the requester gets an error instead of that update.
     *
     * ### Cancellation
     *
     * The agent is cancelled by CancelTask (see [cancel]) and by a server shutdown. A shutdown ends the turn without
     * waiting for the agent, so events sent while it is being cancelled (e.g. from a `finally` block) may be rejected
     * with [ai.koog.a2a.server.exceptions.TurnNotActiveException].
     *
     * ### Example
     *
     * ```kotlin
     * val userMessage = context.params.message
     *
     * // Process the message and create a task
     * // Send task creation event
     * eventProcessor.sendTaskEvent(
     *     Task(
     *         id = context.taskId,
     *         contextId = context.contextId,
     *         status = TaskStatus(
     *             state = TaskState.TASK_STATE_WORKING,
     *             timestamp = Clock.System.now()
     *         ),
     *         // Optional: the server adds the user message to the task history if it is not there already
     *         history = listOf(userMessage),
     *     )
     * )
     *
     * // Simulate some work
     * delay(1000)
     *
     * // Mark task as completed
     * eventProcessor.sendTaskEvent(
     *     TaskStatusUpdateEvent(
     *         taskId = context.taskId,
     *         contextId = context.contextId,
     *         status = TaskStatus(
     *             state = TaskState.TASK_STATE_COMPLETED,
     *             message = Message(
     *                 role = Role.ROLE_AGENT,
     *                 contextId = context.contextId,
     *                 taskId = context.taskId,
     *                 parts = listOf(
     *                     TextPart("Task completed successfully!")
     *                 )
     *             ),
     *             timestamp = Clock.System.now()
     *         ),
     *     )
     * )
     * ```
     *
     * @throws Exception If something goes wrong during execution. To reject invalid input, throw a specific A2A
     * exception before sending any event, e.g. [A2AContentTypeNotSupportedException] or
     * [A2AUnsupportedOperationException]; [ai.koog.a2a.exceptions] has all of them.
     */
    public suspend fun execute(context: RequestContext<SendMessageRequest>, eventProcessor: TurnEventProcessor)

    /**
     * Cancels the task [RequestContext.taskId] of [context] (CancelTask).
     *
     * Should stop the task, or throw an exception if the cancellation fails, is impossible, or isn't supported, e.g.
     * [A2ATaskNotCancelableException]. The default implementation throws [A2ATaskNotCancelableException].
     *
     * **IMPORTANT**: This should execute quickly as it runs synchronously with the request.
     *
     * ### Events
     *
     * Can publish [TaskEvent]s to [eventProcessor], which is bound to the task's event stream, so the events reach
     * every stream of the task:
     * - if a turn is running, it is the turn's processor, which stays open until this method returns, even after
     *   [agentJob] is cancelled;
     * - otherwise, it is a new one.
     *
     * ### Task state
     *
     * Should move the task to [TaskState.TASK_STATE_CANCELED]. If it returns normally while the task is not terminal,
     * the server cancels [agentJob] (if any) and sets [TaskState.TASK_STATE_CANCELED] itself. If the task ends up in
     * another terminal state, the requester gets [A2ATaskNotCancelableException].
     *
     * If it throws, the exception reaches the CancelTask caller; if it cancelled [agentJob] first, the server also marks
     * the task [TaskState.TASK_STATE_FAILED] (with a generic status message) unless it is terminal.
     *
     * ### Example
     *
     * ```kotlin
     * // Cancel agent execution job, if the agent is currently running, to terminate it.
     * agentJob?.cancelAndJoin()
     * // Send task cancellation event with custom message to event processor
     * eventProcessor.sendTaskEvent(
     *     TaskStatusUpdateEvent(
     *         taskId = context.taskId,
     *         contextId = context.contextId,
     *         status = TaskStatus(
     *             state = TaskState.TASK_STATE_CANCELED,
     *             message = Message(
     *                 role = Role.ROLE_AGENT,
     *                 taskId = context.taskId,
     *                 contextId = context.contextId,
     *                 parts = listOf(
     *                     TextPart("Task was canceled by the user")
     *                 )
     *             ),
     *             timestamp = Clock.System.now()
     *         ),
     *     )
     * )
     * ```
     *
     * @param agentJob The job running the agent's current turn, or `null` if no turn is running.
     * @throws Exception If something goes wrong during execution or the cancellation is impossible. Prefer specific A2A
     * exceptions, e.g. [A2ATaskNotCancelableException] or [A2AUnsupportedOperationException]; [ai.koog.a2a.exceptions]
     * has all of them.
     */
    public suspend fun cancel(
        context: RequestContext<CancelTaskRequest>,
        eventProcessor: TurnEventProcessor,
        agentJob: Deferred<Unit>?,
    ) {
        throw A2ATaskNotCancelableException("Cancellation is not supported")
    }
}
