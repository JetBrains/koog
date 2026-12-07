package ai.koog.a2a.server.turn

import ai.koog.a2a.model.Task
import ai.koog.a2a.server.messages.ContextMessageStorage
import ai.koog.a2a.transport.ServerCallContext

/**
 * The context of a SendMessage or CancelTask request, passed to the [ai.koog.a2a.server.agent.AgentExecutor].
 *
 * @property callContext The context of the call.
 * @property params The parameters of the request. For SendMessage, the message carries the resolved [taskId] and
 * [contextId], even if the client left them out.
 * @property messageStorage The message storage of [contextId], making every call for [callContext].
 * @property contextId The context ID: the existing context of the request in [params], or a newly generated ID that
 * the agent must use if it replies.
 * @property taskId The task ID: the existing task of the request in [params], or a newly generated ID that the agent
 * must use if it creates a task.
 * @property task The task as stored when the request is handled, with all [Task.artifacts]; `null` unless the request
 * refers to an existing task. For SendMessage, it is the continued task, with the full [Task.history] as of the turn
 * start and without the request's user message (available in [params]): the server adds that to the history lazily,
 * when the agent sends its first status or artifact update. For CancelTask, it has no history.
 * @property referencedTasks For SendMessage, the tasks of the message's
 * [referenceTaskIds][ai.koog.a2a.model.Message.referenceTaskIds], if the server loads them (see
 * [ai.koog.a2a.server.A2AServer]'s `loadReferencedTasks`): read before the turn starts, in the order of the references,
 * without duplicates, with full history and artifacts. Tasks that don't exist or aren't visible to [callContext] are
 * left out. `null` if the tasks were not loaded, and always for CancelTask.
 */
public class RequestContext<T>(
    public val callContext: ServerCallContext,
    public val params: T,
    public val messageStorage: ContextMessageStorage,
    public val contextId: String,
    public val taskId: String,
    public val task: Task?,
    public val referencedTasks: List<Task>?,
)
