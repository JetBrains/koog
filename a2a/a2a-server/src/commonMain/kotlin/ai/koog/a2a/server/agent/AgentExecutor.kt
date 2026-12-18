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
import ai.koog.a2a.server.turn.agentMessage
import ai.koog.a2a.server.turn.sendArtifact
import ai.koog.a2a.server.turn.sendStatusUpdate
import ai.koog.a2a.server.turn.sendTask
import kotlinx.coroutines.Deferred

/**
 * The core logic of an agent: handles the requests of the server and publishes their events to a
 * [TurnEventProcessor].
 *
 * Build and send events with the helpers of [TurnEventProcessor]: [sendTask], [sendStatusUpdate], [sendArtifact], and
 * [agentMessage].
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
     * The next SendMessage (or SendStreamingMessage) for the task waits for this call to return, see
     * [ai.koog.a2a.server.A2AServer.onSendMessage]. The agent must not send one for its own task from here, e.g.
     * through a client of this server: it would wait for its own turn forever.
     *
     * ### Events
     *
     * [eventProcessor] validates the events, see the rules in [TurnEventProcessor]. Events are persisted when the send
     * call returns, and are delivered to the requester of this turn as well as to every client subscribed to the task
     * (SubscribeToTask).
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
     * - an [ai.koog.a2a.exceptions.A2AException] thrown before any event of this turn counted as published rejects the
     *   request with that error and leaves the task, if it exists, unchanged;
     * - any other exception, or an [ai.koog.a2a.exceptions.A2AException] after the first published event, fails the
     *   turn, unless the agent job was cancelled (e.g. by CancelTask): if the task exists and is not in a terminal
     *   state, the server marks it [TaskState.TASK_STATE_FAILED] and notifies all streams of the task. If the
     *   exception is the rejection of one of the agent's events, the requester gets an error instead of that update.
     *
     * An event counts as published once it has reached the storage:
     * - It counts if it was stored, or if storing it failed, whether the storage rejected it
     *   ([ai.koog.a2a.server.exceptions.TaskOperationException]) or failed otherwise, since the write may have been
     *   applied, or if the task was already terminal.
     * - It doesn't count if the processor rejected it before storing
     *   ([ai.koog.a2a.server.exceptions.InvalidEventException], or a send to a closed processor) or ignored it (a [Task]
     *   for an existing task).
     *
     * ### Cancellation
     *
     * The agent is cancelled by CancelTask (see [cancel]) and by a server shutdown, see
     * [ai.koog.a2a.server.A2AServer.shutdown]. A shutdown ends the turn without waiting for the agent, so events sent
     * while it is being cancelled (e.g. from a `finally` block) may be rejected with
     * [ai.koog.a2a.server.exceptions.TurnNotActiveException].
     *
     * ### Example
     *
     * ```kotlin
     * // Create the task; the server adds the user message to its history
     * eventProcessor.sendTask(TaskState.TASK_STATE_WORKING)
     *
     * // Simulate some work
     * delay(1000)
     *
     * // Mark the task as completed
     * eventProcessor.sendStatusUpdate(
     *     TaskState.TASK_STATE_COMPLETED,
     *     eventProcessor.agentMessage(listOf(TextPart("Task completed successfully!"))),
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
     *   [agentJob] is cancelled, so the turn can't end before the cancellation is done;
     * - otherwise, it is a new one.
     *
     * Events sent through a closed processor (e.g. one kept from an earlier call) are rejected, and the server still
     * cancels the task.
     *
     * ### Task state
     *
     * Should move the task to [TaskState.TASK_STATE_CANCELED]. If it returns normally while the task is not terminal,
     * the server forces [TaskState.TASK_STATE_CANCELED], see [ai.koog.a2a.server.A2AServer.onCancelTask].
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
