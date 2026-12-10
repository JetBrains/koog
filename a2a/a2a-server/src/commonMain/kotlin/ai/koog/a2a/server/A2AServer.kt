package ai.koog.a2a.server

import ai.koog.a2a.consts.A2AHeaders
import ai.koog.a2a.exceptions.A2AExtendedAgentCardNotConfiguredException
import ai.koog.a2a.exceptions.A2AExtensionSupportRequiredException
import ai.koog.a2a.exceptions.A2AInternalErrorException
import ai.koog.a2a.exceptions.A2AInvalidAgentResponseException
import ai.koog.a2a.exceptions.A2AInvalidParamsException
import ai.koog.a2a.exceptions.A2APushNotificationNotSupportedException
import ai.koog.a2a.exceptions.A2ATaskNotCancelableException
import ai.koog.a2a.exceptions.A2ATaskNotFoundException
import ai.koog.a2a.exceptions.A2AUnsupportedOperationException
import ai.koog.a2a.model.AgentCard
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
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskEvent
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.model.TaskState
import ai.koog.a2a.model.TaskStatusUpdateEvent
import ai.koog.a2a.server.agent.AgentExecutor
import ai.koog.a2a.server.exceptions.InvalidEventException
import ai.koog.a2a.server.notifications.PushDeliveryConfig
import ai.koog.a2a.server.notifications.PushNotificationConfigStorage
import ai.koog.a2a.server.notifications.PushNotificationSender
import ai.koog.a2a.server.tasks.InMemoryTaskStorage
import ai.koog.a2a.server.tasks.STATUS_ONLY
import ai.koog.a2a.server.tasks.TaskStorage
import ai.koog.a2a.server.tasks.isTerminal
import ai.koog.a2a.server.turn.IdGenerator
import ai.koog.a2a.server.turn.LifecycleState
import ai.koog.a2a.server.turn.RequestContext
import ai.koog.a2a.server.turn.ServerShutdownException
import ai.koog.a2a.server.turn.Turn
import ai.koog.a2a.server.turn.TurnEventProcessor
import ai.koog.a2a.server.turn.TurnManager
import ai.koog.a2a.server.turn.TurnOutcome
import ai.koog.a2a.server.turn.UuidIdGenerator
import ai.koog.a2a.server.turn.genericFailureMessage
import ai.koog.a2a.transport.A2AMethod
import ai.koog.a2a.transport.RequestHandler
import ai.koog.a2a.transport.ServerCallContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformWhile
import kotlin.time.Duration

/**
 * Default implementation of A2A server responsible for handling requests from A2A clients according to the
 * [A2A protocol specification](https://a2a-protocol.org/v1.0.1/specification/).
 *
 * It implements all A2A protocol methods, including message sending, task management, and push notifications, but
 * **does not** provide any authorization, authentication, or custom validation logic. For production use, extend this
 * class and add your own security and business logic: checks common to all operations in [checkRequest], others in the
 * operations themselves.
 *
 * The server orchestrates the transport layer, the agent executor, and the storages:
 * - receives requests through the [RequestHandler] methods;
 * - delegates the agent logic to [AgentExecutor];
 * - delegates event processing and persisting to [TurnEventProcessor];
 * - runs the turns of each task one at a time and delivers their events to every stream of the task;
 * - sends push notifications using [PushNotificationSender].
 *
 * The server keeps no agent memory: [AgentExecutor]s can use [ai.koog.a2a.server.messages.MessageStorage] and
 * [ai.koog.a2a.server.messages.ContextMessageStorage] as a simple pre-made message-storage abstraction, bound by the
 * executor itself.
 *
 * ### Production usage with authorization
 *
 * Extend this class to add authorization and custom validation. Use [ServerCallContext.state] to pass user-defined
 * data through the request pipeline to the [AgentExecutor]:
 *
 * ```kotlin
 * // Define your user data and state keys
 * data class AuthenticatedUser(val id: String, val permissions: Set<String>)
 *
 * object AuthStateKeys {
 *     val USER = StateKey<AuthenticatedUser>("authenticated_user")
 * }
 *
 * // Extend A2AServer with authorization
 * class AuthorizedA2AServer(
 *     agentExecutor: AgentExecutor,
 *     agentCard: AgentCard,
 *     agentCardExtended: AgentCard? = null,
 *     taskStorage: TaskStorage = InMemoryTaskStorage(),
 *     private val authService: AuthService,  // Your auth service
 * ) : A2AServer(
 *     agentExecutor = agentExecutor,
 *     agentCard = agentCard,
 *     agentCardExtended = agentCardExtended,
 *     taskStorage = taskStorage,
 * ) {
 *     // Helper method for common auth pattern
 *     private suspend fun authenticateAndAuthorize(
 *         ctx: ServerCallContext,
 *         requiredPermission: String
 *     ): AuthenticatedUser {
 *         val token = ctx.headers["Authorization"]?.firstOrNull()
 *             ?: throw A2AInvalidParamsException("Missing authorization token")
 *
 *         val user = authService.authenticate(token)
 *             ?: throw A2AInvalidParamsException("Invalid token")
 *
 *         if (!user.permissions.contains(requiredPermission)) {
 *             throw A2AUnsupportedOperationException("Insufficient permissions")
 *         }
 *
 *         return user
 *     }
 *
 *     override suspend fun onSendMessage(
 *         request: SendMessageRequest,
 *         ctx: ServerCallContext
 *     ): ResponseEvent {
 *         val user = authenticateAndAuthorize(ctx, requiredPermission = "send_message")
 *
 *         // Pass user data to the agent executor via context state
 *         val enrichedCtx = ctx.copy(
 *             state = ctx.state + (AuthStateKeys.USER to user)
 *         )
 *
 *         // Delegate to parent implementation with enriched context
 *         return super.onSendMessage(request, enrichedCtx)
 *     }
 *
 *     override suspend fun onGetTask(
 *         request: GetTaskRequest,
 *         ctx: ServerCallContext
 *     ): Task {
 *         val user = authenticateAndAuthorize(ctx, requiredPermission = "read_task")
 *
 *         // Optionally validate task ownership, with the same caller-scoped read as GetTask
 *         val task = taskStorage.get(GetTaskRequest(id = request.id, historyLength = 0, tenant = ctx.tenant), ctx)
 *         if (task == null || !authService.canRead(user, task)) {
 *             // Reported as not found, so that the task's existence isn't revealed
 *             throw A2ATaskNotFoundException("Task '${request.id}' not found")
 *         }
 *
 *         val enrichedCtx = ctx.copy(
 *             state = ctx.state + (AuthStateKeys.USER to user)
 *         )
 *
 *         return super.onGetTask(request, enrichedCtx)
 *     }
 * }
 * ```
 *
 * Alternatively, scope the [TaskStorage] itself by the user in the context state: every storage call receives the
 * [ServerCallContext] of the call it is made for, see [TaskStorage].
 *
 * ### Accessing user data in AgentExecutor
 *
 * The authenticated user data passed through [ServerCallContext.state] can be accessed in your [AgentExecutor]:
 *
 * ```kotlin
 * class MyAgentExecutor : AgentExecutor {
 *     override suspend fun execute(
 *         context: RequestContext<SendMessageRequest>,
 *         eventProcessor: TurnEventProcessor
 *     ) {
 *         // Retrieve authenticated user from the context
 *         val user = context.callContext.getFromState(AuthStateKeys.USER)
 *
 *         // Use user information for personalized agent behavior
 *         eventProcessor.sendMessage(
 *             Message(
 *                 messageId = Uuid.random().toString(),
 *                 role = Role.ROLE_AGENT,
 *                 contextId = context.contextId,
 *                 parts = listOf(
 *                     TextPart("Hello ${user.id}, how can I help you today?")
 *                 )
 *             )
 *         )
 *     }
 *
 *     override suspend fun cancel(
 *         context: RequestContext<CancelTaskRequest>,
 *         eventProcessor: TurnEventProcessor,
 *         agentJob: Deferred<Unit>?,
 *     ) {
 *         agentJob?.cancelAndJoin()
 *         // Access user data for audit logging
 *         val user = context.callContext.getFromStateOrNull(AuthStateKeys.USER)
 *         log.info("Task ${context.taskId} canceled by user ${user?.id}")
 *     }
 * }
 * ```
 *
 * ### Complete server setup example
 *
 * Setting up and running an A2A server from scratch:
 *
 * ```kotlin
 * // 1. Create your agent executor with business logic
 * val agentExecutor = object : AgentExecutor {
 *     override suspend fun execute(
 *         context: RequestContext<SendMessageRequest>,
 *         eventProcessor: TurnEventProcessor
 *     ) {
 *         val userMessage = context.params.message
 *
 *         // Process the message and create a task
 *         // Send task creation event
 *         eventProcessor.sendTaskEvent(
 *             Task(
 *                 id = context.taskId,
 *                 contextId = context.contextId,
 *                 status = TaskStatus(
 *                     state = TaskState.TASK_STATE_WORKING,
 *                     timestamp = Clock.System.now()
 *                 ),
 *                 // Optional: the server adds the user message to the task history if it is not there already
 *                 history = listOf(userMessage),
 *             )
 *         )
 *
 *         // Simulate some work
 *         delay(1000)
 *
 *         // Mark task as completed
 *         eventProcessor.sendTaskEvent(
 *             TaskStatusUpdateEvent(
 *                 taskId = context.taskId,
 *                 contextId = context.contextId,
 *                 status = TaskStatus(
 *                     state = TaskState.TASK_STATE_COMPLETED,
 *                     message = Message(
 *                         messageId = Uuid.random().toString(),
 *                         role = Role.ROLE_AGENT,
 *                         contextId = context.contextId,
 *                         taskId = context.taskId,
 *                         parts = listOf(
 *                             TextPart("Task completed successfully!")
 *                         )
 *                     ),
 *                     timestamp = Clock.System.now()
 *                 ),
 *             )
 *         )
 *     }
 * }
 *
 * // 2. Define your agent card describing capabilities
 * val agentCard = AgentCard(...)
 *
 * // 3. Create the A2AServer instance (or your extended version)
 * val a2aServer = A2AServer(...)
 *
 * // 4. Create HTTP JSON-RPC transport
 * val transport = HttpJSONRPCServerTransport(
 *     requestHandler = a2aServer
 * )
 *
 * // 5. Start the server
 * transport.start(
 *     engineFactory = Netty,
 *     port = 8080,
 *     path = "/a2a",
 *     wait = true,
 *     agentCard = agentCard,
 *     agentCardPath = A2APaths.AGENT_CARD_WELL_KNOWN_PATH
 * )
 * ```
 *
 * ### Integration with existing Ktor application
 *
 * In an existing Ktor application, mount the A2A server as a route:
 *
 * ```kotlin
 * val agentCard = AgentCard(...)
 * val a2aServer = A2AServer(...)
 * val transport = HttpJSONRPCServerTransport(a2aServer)
 *
 * embeddedServer(Netty, port = 8080) {
 *     install(SSE)  // Required for streaming support
 *
 *     // To serve AgentCard instance
 *     install(ContentNegotiation) {
 *        json(Json)
 *     }
 *
 *     routing {
 *         // Your existing routes...
 *
 *         // Mount A2A JSON-RPC server transport
 *         a2aJsonRpcTransportRoute("/a2a", transport)
 *
 *         // Serve agent card
 *         get("/a2a/agent-card.json") {
 *             call.respond(agentCard)
 *         }
 *     }
 * }.start(wait = true)
 * ```
 *
 * @param agentExecutor The executor containing the core agent logic.
 * @param agentCard The agent card describing this agent's capabilities and metadata.
 * @param agentCardExtended The extended agent card for authenticated requests, if any.
 * @param taskStorage The storage for tasks.
 * @param pushConfigStorage The storage for push notification configurations. Push notifications are enabled only if
 * both it and [pushSender] are set, and are used only when the [agentCard] declares
 * [pushNotifications][ai.koog.a2a.model.AgentCapabilities.pushNotifications].
 * @param pushSender The push notification sender, see [pushConfigStorage].
 * @param pushDelivery How push notifications are queued for webhooks that fall behind. Defaults to
 * [PushDeliveryConfig.Resync]: up to 64 queued events per push notification config, then the queue is replaced by the
 * current task.
 * @param idGenerator The generator of the IDs of new tasks, contexts, push notification configs, and messages created
 * by the server, e.g. the status message of a failed task.
 * @param coroutineScope The scope of all turns, agent jobs, event processing, etc. They run under a child supervisor
 * job of it, so it needn't be a supervisor: a failing agent doesn't cancel it. [shutdown] and [cancel] cancel only
 * that child, not the scope. Cancelling the scope from outside stops them all and shuts the server down as [cancel]
 * does.
 * @param streamDelivery How task events are delivered to SubscribeToTask and SendStreamingMessage streams whose readers
 * fall behind. Defaults to [StreamDeliveryConfig.Evict]: up to 64 queued events per stream, then a stream still full
 * after 30 seconds is ended with an error. A blocking SendMessage always waits for its in-process collector instead.
 * @param loadReferencedTasks Whether SendMessage reads the tasks of the message's
 * [referenceTaskIds][Message.referenceTaskIds] for the agent, see [RequestContext.referencedTasks]. Each is read like
 * GetTask, with the caller's context and its tenant, before the turn starts; tasks that are not found (or not visible
 * to the caller) are left out without an error.
 */
public open class A2AServer(
    protected val agentExecutor: AgentExecutor,
    protected val agentCard: AgentCard,
    protected val agentCardExtended: AgentCard? = null,
    protected val taskStorage: TaskStorage = InMemoryTaskStorage(),
    protected val pushConfigStorage: PushNotificationConfigStorage? = null,
    protected val pushSender: PushNotificationSender? = null,
    protected val pushDelivery: PushDeliveryConfig = PushDeliveryConfig.Resync(),
    protected val idGenerator: IdGenerator = UuidIdGenerator,
    protected val coroutineScope: CoroutineScope = CoroutineScope(SupervisorJob()),
    protected val streamDelivery: StreamDeliveryConfig = StreamDeliveryConfig.Evict(),
    protected val loadReferencedTasks: Boolean = false,
) : RequestHandler {
    private companion object {
        private const val MIN_LIST_TASKS_PAGE_SIZE = 1
        private const val MAX_LIST_TASKS_PAGE_SIZE = 100

        /**
         * Non-terminal states in which the task waits for the client, ending a blocking SendMessage.
         */
        private val INTERRUPTED_STATES = setOf(TaskState.TASK_STATE_INPUT_REQUIRED, TaskState.TASK_STATE_AUTH_REQUIRED)

        /**
         * The operations rejected while the server is shutting down: those that start turns or subscriptions.
         */
        private val REJECTED_WHILE_DRAINING =
            setOf(A2AMethod.SendMessage, A2AMethod.SendMessageStreaming, A2AMethod.SubscribeToTask)
    }

    /**
     * The server's turn layer.
     */
    internal val turnManager: TurnManager = TurnManager(
        coroutineScope = coroutineScope,
        taskStorage = taskStorage,
        pushConfigStorage = pushConfigStorage.takeIf { agentCard.capabilities.pushNotifications == true },
        pushSender = pushSender.takeIf { agentCard.capabilities.pushNotifications == true },
        pushDelivery = pushDelivery,
        idGenerator = idGenerator,
        failureMessage = { taskId, contextId, error -> failureMessage(taskId, contextId, error) },
        streamDelivery = streamDelivery,
    )

    /**
     * Returns [agentCardExtended].
     *
     * Unlike the other operations, by default it doesn't require the extensions the [agentCard] declares as required,
     * see [checkRequest]: the client may need the extended card to learn which extensions to request.
     *
     * @throws A2AUnsupportedOperationException If the [agentCard] doesn't declare
     * [extendedAgentCard][ai.koog.a2a.model.AgentCapabilities.extendedAgentCard].
     * @throws A2AExtendedAgentCardNotConfiguredException If it is declared but [agentCardExtended] is `null`.
     */
    override suspend fun onGetExtendedAgentCard(
        request: GetExtendedAgentCardRequest,
        ctx: ServerCallContext
    ): AgentCard {
        checkLifecycle(A2AMethod.GetExtendedAgentCard)
        checkRequest(A2AMethod.GetExtendedAgentCard, ctx)

        if (agentCard.capabilities.extendedAgentCard != true) {
            throw A2AUnsupportedOperationException("Extended agent card is not supported")
        }

        // No authorization in the default implementation: return the card if configured.
        return agentCardExtended
            ?: throw A2AExtendedAgentCardNotConfiguredException("Extended agent card is supported but not configured on the server")
    }

    /**
     * Validates [request], starts its turn, and streams the turn's events, for both SendMessage operations. Each
     * collection sends the message again.
     *
     * @param includeTaskSnapshot For a message to an existing task: whether to emit the task as stored right before the
     * turn's first event ahead of it, so the stream begins with the task.
     * @param viewDelivery [StreamDeliveryConfig.Suspend] for the in-process collector of [onSendMessage], which must
     * not be evicted.
     */
    private fun onSendMessageCommon(
        request: SendMessageRequest,
        ctx: ServerCallContext,
        includeTaskSnapshot: Boolean = false,
        viewDelivery: StreamDeliveryConfig = streamDelivery,
    ): Flow<Event> = flow {
        val message = request.message

        if (message.parts.isEmpty()) {
            throw A2AInvalidParamsException("Empty message parts are not supported")
        }

        validateHistoryLength(request.configuration?.historyLength)

        val taskId = message.taskId ?: idGenerator.generateTaskId(message)
        val inlinePushConfig = resolveInlinePushConfig(request, taskId, ctx)
        // Read before the turn waits for its slot, so they hold up no other turn.
        val referencedTasks = if (loadReferencedTasks) readReferencedTasks(request, ctx) else null

        /*
         * Waits for the previous turn of the task, then validates the continued task, saves the inline config,
         * registers the event view, and starts the agent, so no event is missed. The agent gets the continued task as
         * read then.
         */
        val turn = turnManager.startTurn(request, ctx, taskId, inlinePushConfig, viewDelivery) { turnRequest, task, eventProcessor ->
            val requestContext = RequestContext(
                callContext = ctx,
                params = turnRequest,
                contextId = eventProcessor.contextId,
                taskId = eventProcessor.taskId,
                task = task,
                referencedTasks = referencedTasks,
            )
            agentExecutor.execute(requestContext, eventProcessor)
        }

        // The view must not outlive this flow: an uncollected view holds up every delivery to the task.
        try {
            failOnShutdown(taskId) { emitTurnEvents(turn, includeTaskSnapshot, isNewTask = message.taskId == null) }
        } finally {
            turn.cancelEvents()
        }
    }

    /**
     * Runs [block], which collects a turn view or a subscription of task [taskId], and replaces the
     * [ServerShutdownException] it fails with on shutdown by the shutdown error.
     *
     * A collector that was cancelled itself (e.g. the client went away) stays cancelled.
     */
    private suspend inline fun failOnShutdown(taskId: String, block: () -> Unit) {
        try {
            block()
        } catch (e: ServerShutdownException) {
            currentCoroutineContext().ensureActive()
            throw e.toA2AException(taskId)
        }
    }

    /**
     * Emits the events of [turn] for [onSendMessageCommon] until the agent's [Message] or a terminal state. If neither
     * arrives, responds by the turn's outcome.
     */
    private suspend fun FlowCollector<Event>.emitTurnEvents(turn: Turn, includeTaskSnapshot: Boolean, isNewTask: Boolean) {
        val snapshot = if (includeTaskSnapshot) turn.taskSnapshot else null
        var isFirstEvent = true
        var isResponseComplete = false

        emitAll(
            turn.events.transformWhile { event ->
                if (isFirstEvent) {
                    isFirstEvent = false

                    if (snapshot != null) {
                        emit(snapshot)
                    }
                }

                emit(event)

                isResponseComplete = event is Message || event.isTerminal()
                !isResponseComplete
            }
        )

        if (isResponseComplete) return

        // The turn has ended (or the task became terminal without the update reaching this view): respond by its outcome.
        when (val outcome = turn.outcome.await()) {
            is TurnOutcome.Failed -> throw outcome.cause

            is TurnOutcome.RequestError -> throw outcome.cause

            is TurnOutcome.Rejected -> throw when (outcome.cause) {
                is InvalidEventException -> A2AInvalidAgentResponseException("Agent sent an invalid event: ${outcome.cause.message}")
                else -> A2AInvalidAgentResponseException("Agent sent an event that was rejected by the server")
            }

            is TurnOutcome.Completed -> if (isFirstEvent) {
                when {
                    // The agent sent an invalid event, ignored the failure, and produced nothing else.
                    outcome.rejection != null -> throw A2AInvalidAgentResponseException("Agent sent an invalid event")

                    // Neither a Message nor a Task: there is nothing to respond with.
                    isNewTask -> throw A2AInvalidAgentResponseException("Agent ended the turn without sending any event")

                    snapshot != null -> emit(snapshot)
                }
            }
        }
    }

    /**
     * Resolves and validates the inline push notification config of [request] for [taskId], see [onSendMessage].
     * [TurnManager.startTurn] saves it once the turn starts.
     *
     * @return The config to save, or `null` if there is none.
     * @throws A2APushNotificationNotSupportedException If there is an inline config and push notifications are not
     * supported, see [storageIfPushNotificationSupported].
     */
    private suspend fun resolveInlinePushConfig(
        request: SendMessageRequest,
        taskId: String,
        ctx: ServerCallContext,
    ): TaskPushNotificationConfig? {
        val inline = request.configuration?.taskPushNotificationConfig ?: return null

        storageIfPushNotificationSupported()

        checkPushUrl(inline)

        val id = inline.id?.takeIf { it.isNotBlank() } ?: taskId
        val config = inline.copy(taskId = taskId, id = id, tenant = ctx.tenant)

        validatePushNotificationConfig(config, ctx)

        return config
    }

    /**
     * Reads the tasks of the message's [referenceTaskIds][Message.referenceTaskIds] for the agent: in the order of the
     * references, without duplicates and without the tasks that are not visible to the caller.
     */
    private suspend fun readReferencedTasks(request: SendMessageRequest, ctx: ServerCallContext): List<Task> =
        request.message.referenceTaskIds.orEmpty().distinct().mapNotNull { id ->
            taskStorage.get(GetTaskRequest(id = id, tenant = ctx.tenant), ctx)
        }

    /**
     * Handles SendMessage: starts a turn of the agent (one [AgentExecutor.execute] call) and responds by its events.
     *
     * ### Response
     *
     * - If the agent replies with a [Message], returns it, whatever
     *   [returnImmediately][ai.koog.a2a.model.SendMessageConfiguration.returnImmediately] is.
     * - If `returnImmediately` is `true`, returns after the first task event of the turn.
     * - Otherwise (blocking, the default), returns at the first [Task] or [TaskStatusUpdateEvent] whose state is
     *   terminal or interrupted ([TaskState.TASK_STATE_INPUT_REQUIRED], [TaskState.TASK_STATE_AUTH_REQUIRED]), or when
     *   the turn ends, whichever comes first. If the server is shut down before, fails with
     *   [A2AInternalErrorException] "Server is shut down".
     *
     * A task result is read from [taskStorage] at that point like GetTask (with [ctx] and its tenant), with the history
     * limited to [historyLength][ai.koog.a2a.model.SendMessageConfiguration.historyLength] and all artifacts.
     *
     * The agent keeps running in [coroutineScope] after the response is returned.
     *
     * ### Turn
     *
     * The turn starts once the previous turn of the same task has ended. That wait has no time limit, also with
     * `returnImmediately`. The task the message continues ([Message.taskId]) is validated then, the rest of the request
     * before waiting.
     *
     * The turn's context id is the continued task's, else [Message.contextId], else a generated one. For a continued
     * task, the agent can only send task events, see [TurnEventProcessor]. Every storage call of the turn is made with
     * [ctx].
     *
     * ### Inline push notification config
     *
     * The inline [taskPushNotificationConfig][ai.koog.a2a.model.SendMessageConfiguration.taskPushNotificationConfig]
     * is rejected, before the turn starts, unless the [agentCard] declares
     * [pushNotifications][ai.koog.a2a.model.AgentCapabilities.pushNotifications] and [pushConfigStorage] and
     * [pushSender] are set, like the push notification config operations. Otherwise:
     * - its `url` must not be blank;
     * - it is checked with [validatePushNotificationConfig], before the continued task is;
     * - it is saved for the turn's task, with the caller's tenant, before the agent starts. Without an id, the task id
     *   is used, so re-sending the same config replaces it.
     *
     * It isn't saved if the turn doesn't start, and it is deleted if the turn creates no task.
     *
     * ### Agent failure
     *
     * The agent's failure is reported when the turn ends:
     * - an [ai.koog.a2a.exceptions.A2AException] thrown before its first event is rethrown and leaves the task
     *   unchanged;
     * - any other one is rethrown if the task doesn't exist, and otherwise marks the task failed (see
     *   [failureMessage]), which ends the turn's events like any terminal state.
     *
     * @throws A2AInvalidParamsException If the message has no parts, `historyLength` is negative, [Message.contextId]
     * differs from the continued task's, or the inline push notification config's `url` is blank.
     * @throws A2APushNotificationNotSupportedException If the request has an inline push notification config, but the
     * [agentCard] doesn't declare [pushNotifications][ai.koog.a2a.model.AgentCapabilities.pushNotifications], or
     * [pushConfigStorage] or [pushSender] is `null`.
     * @throws A2ATaskNotFoundException If [Message.taskId] is set but the task isn't visible to the caller.
     * @throws A2AUnsupportedOperationException If the continued task is in a terminal state.
     * @throws A2AInvalidAgentResponseException If the agent sent an event rejected as invalid (for an existing task,
     * instead of the failed update), or the turn of a new task ended without any event.
     */
    override suspend fun onSendMessage(
        request: SendMessageRequest,
        ctx: ServerCallContext
    ): ResponseEvent {
        checkLifecycle(A2AMethod.SendMessage)
        checkRequest(A2AMethod.SendMessage, ctx)

        val messageConfiguration = request.configuration
        val returnImmediately = messageConfiguration?.returnImmediately == true
        var lastTaskEvent: TaskEvent? = null

        // Reusing streaming logic here, stopping at the event the response is based on.
        val events = onSendMessageCommon(request, ctx, viewDelivery = StreamDeliveryConfig.Suspend())
        val responseEvent = events.firstOrNull { event ->
            when (event) {
                is Message -> true

                is TaskEvent -> {
                    lastTaskEvent = event
                    returnImmediately || event.isTerminal() || event.isInterrupted()
                }
            }
        }

        if (responseEvent is Message) {
            return responseEvent
        }

        // A task event to respond with, or the turn has ended: respond with the task as stored.
        val taskId = checkNotNull(lastTaskEvent?.taskId ?: request.message.taskId) {
            "Unreachable: a turn of a new task ended without any event, which onSendMessageCommon reports as an error"
        }

        // Read for the caller, like GetTask.
        val lookup = GetTaskRequest(id = taskId, historyLength = messageConfiguration?.historyLength, tenant = ctx.tenant)

        return taskStorage.get(lookup, ctx)
            ?: throw A2ATaskNotFoundException("Task '$taskId' not found after the agent execution")
    }

    /**
     * Handles SendStreamingMessage: validates the request and runs the turn as [onSendMessage] does, streaming its
     * events.
     *
     * ### Events
     *
     * A stream of a task begins with the [Task]: for a message to an existing task, the task as stored before the
     * turn's first event is emitted first, with the history limited to
     * [historyLength][ai.koog.a2a.model.SendMessageConfiguration.historyLength].
     *
     * The stream ends at the first of:
     * - the agent's [Message];
     * - a terminal task state;
     * - the end of the turn (e.g. at an interrupted state).
     *
     * ### Errors
     *
     * - Errors of the request are thrown before the first event.
     * - If the server is shut down before the stream ends, its last event is the error [A2AInternalErrorException]
     *   "Server is shut down".
     * - If the client falls behind and the stream is evicted (see [streamDelivery]), its last event is an
     *   [A2AInternalErrorException] too, while the turn goes on.
     *
     * @throws A2AUnsupportedOperationException If streaming is not supported, before the first event.
     * @throws A2APushNotificationNotSupportedException If the request has an inline push notification config that is
     * not supported, see [onSendMessage], before the first event.
     */
    override fun onSendMessageStreaming(
        request: SendMessageRequest,
        ctx: ServerCallContext
    ): Flow<Event> = flow {
        checkLifecycle(A2AMethod.SendMessageStreaming)
        checkRequest(A2AMethod.SendMessageStreaming, ctx)
        checkStreamingSupport()
        emitAll(onSendMessageCommon(request, ctx, includeTaskSnapshot = true))
    }

    private fun Event.isInterrupted(): Boolean = when (this) {
        is Task -> status.state in INTERRUPTED_STATES
        is TaskStatusUpdateEvent -> status.state in INTERRUPTED_STATES
        else -> false
    }

    override suspend fun onGetTask(
        request: GetTaskRequest,
        ctx: ServerCallContext
    ): Task {
        checkLifecycle(A2AMethod.GetTask)
        checkRequest(A2AMethod.GetTask, ctx)
        validateHistoryLength(request.historyLength)

        return taskStorage.get(request, ctx)
            ?: throw A2ATaskNotFoundException("Task '${request.id}' not found")
    }

    override suspend fun onListTasks(
        request: ListTasksRequest,
        ctx: ServerCallContext
    ): ListTasksResponse {
        checkLifecycle(A2AMethod.ListTasks)
        checkRequest(A2AMethod.ListTasks, ctx)

        request.pageSize?.let { pageSize ->
            if (pageSize !in MIN_LIST_TASKS_PAGE_SIZE..MAX_LIST_TASKS_PAGE_SIZE) {
                throw A2AInvalidParamsException(
                    "pageSize must be between $MIN_LIST_TASKS_PAGE_SIZE and $MAX_LIST_TASKS_PAGE_SIZE, but was $pageSize"
                )
            }
        }
        validateHistoryLength(request.historyLength)

        return taskStorage.list(request, ctx)
    }

    private fun validateHistoryLength(historyLength: Int?) {
        if (historyLength != null && historyLength < 0) {
            throw A2AInvalidParamsException("historyLength must be non-negative, but was $historyLength")
        }
    }

    /**
     * Cancels a task (CancelTask).
     *
     * ### Cancellation
     *
     * - Throws [A2ATaskNotFoundException] if the task doesn't exist (or isn't visible to the caller, see
     *   [TaskStorage.get]), and [A2ATaskNotCancelableException] if it is in a terminal state already.
     * - Otherwise calls [AgentExecutor.cancel] with a processor bound to the task's event stream:
     *   - the running turn's processor if a turn is running: the turn can't end until the cancellation is done, so its
     *     requester and all subscribers receive the cancellation events;
     *   - a standalone one for a task without a running turn, e.g. one waiting for input.
     * - If the task is still not in a terminal state after [AgentExecutor.cancel] returns, the server cancels the
     *   running agent job (if any) and forces the state [TaskState.TASK_STATE_CANCELED] with a status update event
     *   (with no status message). It is pushed (if push notifications are configured) and delivered to every stream
     *   of the task, closing them. It doesn't add the user message of a cancelled follow-up turn to the history.
     *
     * ### Storage
     *
     * The task is read and the forced cancellation persisted with [ctx]; events the executor sends through a running
     * turn's processor are persisted with that turn's context.
     *
     * The task is returned as stored (with artifacts, without history). [CancelTaskRequest] has no history limit.
     *
     * @throws A2ATaskNotCancelableException If the task is terminal, or ends up in a terminal state other than
     * [TaskState.TASK_STATE_CANCELED] (set by the executor, or by the running agent racing the cancellation).
     */
    override suspend fun onCancelTask(
        request: CancelTaskRequest,
        ctx: ServerCallContext
    ): Task {
        checkLifecycle(A2AMethod.CancelTask)
        checkRequest(A2AMethod.CancelTask, ctx)

        // The owner-scoped lookup: a task that is not visible to the caller is reported as not found.
        val lookup = GetTaskRequest(id = request.id, historyLength = 0, tenant = ctx.tenant)

        return turnManager.cancelTask(lookup, ctx) { task, eventProcessor, agentJob ->
            val requestContext = RequestContext(
                callContext = ctx,
                params = request,
                contextId = eventProcessor.contextId,
                taskId = eventProcessor.taskId,
                task = task,
                referencedTasks = null,
            )
            agentExecutor.cancel(requestContext, eventProcessor, agentJob)
        }
    }

    /**
     * Streams the task snapshot followed by its live events until the task reaches a terminal state (SubscribeToTask).
     *
     * Works whether or not a turn of the task is running, e.g. for a task waiting for input.
     *
     * ### Errors
     *
     * - Errors of the request are thrown before the first event: [A2AUnsupportedOperationException] if streaming is not
     *   supported or the task is in a terminal state, [A2ATaskNotFoundException] if the task doesn't exist.
     * - If the server is shut down before the task is terminal (see [shutdown]), the stream's last event is the error
     *   [A2AInternalErrorException] "Server is shut down"; during a graceful shutdown the stream stays open until then.
     * - If the client falls behind and the stream is evicted (see [streamDelivery]), its last event is an
     *   [A2AInternalErrorException] too.
     */
    override fun onSubscribeToTask(
        request: SubscribeToTaskRequest,
        ctx: ServerCallContext
    ): Flow<Event> = flow {
        checkLifecycle(A2AMethod.SubscribeToTask)
        checkRequest(A2AMethod.SubscribeToTask, ctx)
        checkStreamingSupport()

        failOnShutdown(request.id) { emitAll(turnManager.subscribe(request, ctx)) }
    }

    /**
     * Saves a push notification config for an existing task (CreateTaskPushNotificationConfig).
     *
     * Without an id, the id is generated with [IdGenerator.generatePushNotificationConfigId]. Its `tenant` is set to
     * the caller's ([ServerCallContext.tenant]). The config's `url` must not be blank, and the config is checked with
     * [validatePushNotificationConfig] before it is saved.
     *
     * @throws A2APushNotificationNotSupportedException If the [agentCard] doesn't declare
     * [pushNotifications][ai.koog.a2a.model.AgentCapabilities.pushNotifications], or [pushConfigStorage] or
     * [pushSender] is `null`.
     * @throws A2AInvalidParamsException If the task id is missing or the url is blank.
     * @throws A2ATaskNotFoundException If the task doesn't exist or isn't visible to the caller.
     */
    override suspend fun onCreateTaskPushNotificationConfig(
        request: TaskPushNotificationConfig,
        ctx: ServerCallContext
    ): TaskPushNotificationConfig {
        checkLifecycle(A2AMethod.CreateTaskPushNotificationConfig)
        checkRequest(A2AMethod.CreateTaskPushNotificationConfig, ctx)

        val pushStorage = storageIfPushNotificationSupported()
        val taskId = request.taskId?.takeIf { it.isNotBlank() }
            ?: throw A2AInvalidParamsException("Task id is required to create a push notification config")
        checkPushUrl(request)

        checkTaskExists(taskId, ctx)

        val id = request.id?.takeIf { it.isNotBlank() } ?: idGenerator.generatePushNotificationConfigId(request)
        val config = request.copy(id = id, tenant = ctx.tenant)

        validatePushNotificationConfig(config, ctx)

        return pushStorage.save(config, ctx)
    }

    override suspend fun onGetTaskPushNotificationConfig(
        request: GetTaskPushNotificationConfigRequest,
        ctx: ServerCallContext
    ): TaskPushNotificationConfig {
        checkLifecycle(A2AMethod.GetTaskPushNotificationConfig)
        checkRequest(A2AMethod.GetTaskPushNotificationConfig, ctx)

        val pushStorage = storageIfPushNotificationSupported()
        checkTaskExists(request.taskId, ctx)

        return pushStorage.get(request, ctx)
            ?: throw A2ATaskNotFoundException(
                "Push notification config '${request.id}' not found for task '${request.taskId}'"
            )
    }

    override suspend fun onListTaskPushNotificationConfigs(
        request: ListTaskPushNotificationConfigsRequest,
        ctx: ServerCallContext
    ): ListTaskPushNotificationConfigsResponse {
        checkLifecycle(A2AMethod.ListTaskPushNotificationConfigs)
        checkRequest(A2AMethod.ListTaskPushNotificationConfigs, ctx)

        val pushStorage = storageIfPushNotificationSupported()
        checkTaskExists(request.taskId, ctx)

        return pushStorage.list(request, ctx)
    }

    override suspend fun onDeleteTaskPushNotificationConfig(
        request: DeleteTaskPushNotificationConfigRequest,
        ctx: ServerCallContext
    ) {
        checkLifecycle(A2AMethod.DeleteTaskPushNotificationConfig)
        checkRequest(A2AMethod.DeleteTaskPushNotificationConfig, ctx)

        val pushStorage = storageIfPushNotificationSupported()
        checkTaskExists(request.taskId, ctx)

        pushStorage.delete(request, ctx)
    }

    /**
     * Builds the status message of a task the server marks as
     * [TASK_STATE_FAILED][ai.koog.a2a.model.TaskState.TASK_STATE_FAILED] because its turn failed: the agent threw, or
     * one of its events was rejected as invalid.
     *
     * By default, returns a generic agent message, "Task failed due to an internal error", with an id from
     * [IdGenerator.generateMessageId]. Override to customize it, e.g. to map known exceptions to user-facing text;
     * clients see the message, so don't put exception details in it unless they are meant for them.
     *
     * ### When it is called
     *
     * Not called when the agent returned or its job was cancelled (e.g. by CancelTask), or for an
     * [ai.koog.a2a.exceptions.A2AException] thrown before the turn published any event, which leaves the task
     * unchanged.
     *
     * Called after the agent's job has completed and before the turn ends, holding no lock, so it may suspend (e.g.
     * for I/O). Keep it short: until it returns, the turn hasn't ended, so the task's queued follow-ups and anyone
     * waiting for the turn wait too.
     *
     * It is cancellable, e.g. by [cancel]. A CancelTask may run meanwhile, and the message is unused if the task is
     * then terminal or doesn't exist.
     *
     * ### Result
     *
     * The server sets the returned message's task id, context id, and role to the task's and
     * [ROLE_AGENT][ai.koog.a2a.model.Role.ROLE_AGENT], keeping its message id, parts, and metadata. If this throws (the
     * error is logged) or is cancelled, the default message is used.
     *
     * @param error The exception the agent's job failed with.
     */
    protected open suspend fun failureMessage(taskId: String, contextId: String, error: Throwable): Message =
        idGenerator.genericFailureMessage(taskId, contextId)

    /**
     * Checks a push notification config before it is saved, both from CreateTaskPushNotificationConfig and inline in
     * SendMessage. [config] has its task id and id set. Does nothing by default.
     *
     * An inline config is checked before the continued task is, so this may be called for a SendMessage that then
     * fails (e.g. the task is unknown, terminal, or in another context); the config isn't saved then.
     *
     * Override to reject configs, e.g. webhook URLs outside an allow-list to prevent SSRF.
     *
     * @throws A2AInvalidParamsException Thrown, or another A2A exception, to reject the config; the request then fails.
     */
    protected open suspend fun validatePushNotificationConfig(
        config: TaskPushNotificationConfig,
        ctx: ServerCallContext,
    ) {
        // No validation by default.
    }

    /**
     * Rejects a config with a blank `url`, which the protocol requires.
     */
    private fun checkPushUrl(config: TaskPushNotificationConfig) {
        if (config.url.isBlank()) {
            throw A2AInvalidParamsException("Push notification config url is required")
        }
    }

    /**
     * Checks that the task is visible to the caller, with the owner-scoped bookkeeping read.
     */
    private suspend fun checkTaskExists(taskId: String, ctx: ServerCallContext) {
        taskStorage.get(taskId, STATUS_ONLY, ctx) ?: throw A2ATaskNotFoundException("Task '$taskId' not found")
    }

    /**
     * Rejects every operation once the server is shut down, and those starting turns or subscriptions while it is
     * shutting down, see [shutdown].
     */
    private fun checkLifecycle(method: A2AMethod) {
        when (val state = turnManager.lifecycleState) {
            LifecycleState.RUNNING -> Unit
            LifecycleState.DRAINING -> if (method in REJECTED_WHILE_DRAINING) state.checkAccepting()
            LifecycleState.SHUT_DOWN -> state.checkAccepting()
        }
    }

    /**
     * Checks a request before the operation [method] handles it, after the server's shutdown check and before any
     * validation.
     *
     * By default, requires every extension the [agentCard] declares as required to be in
     * [ServerCallContext.requestedExtensions], except for [A2AMethod.GetExtendedAgentCard].
     *
     * Override to add checks, e.g. authorization. Call `super` to keep the extension check.
     *
     * @throws A2AExtensionSupportRequiredException If some required extensions were not requested.
     */
    protected open suspend fun checkRequest(method: A2AMethod, ctx: ServerCallContext) {
        if (method == A2AMethod.GetExtendedAgentCard) return

        val missing = agentCard.capabilities.extensions.orEmpty()
            .filter { it.required == true }
            .mapNotNull { it.uri }
            .filter { it !in ctx.requestedExtensions }

        if (missing.isNotEmpty()) {
            throw A2AExtensionSupportRequiredException(
                "Required extensions were not requested in ${A2AHeaders.A2A_EXTENSIONS}: ${missing.joinToString(", ")}"
            )
        }
    }

    /**
     * Throws [A2AUnsupportedOperationException] unless the [agentCard] declares streaming.
     */
    private fun checkStreamingSupport() {
        if (agentCard.capabilities.streaming != true) {
            throw A2AUnsupportedOperationException("Streaming is not supported by the server")
        }
    }

    /**
     * Returns [pushConfigStorage] if the [agentCard] declares push notifications and both it and [pushSender] are set
     * (without a sender, saved configs would never be notified), else throws [A2APushNotificationNotSupportedException].
     */
    private fun storageIfPushNotificationSupported(): PushNotificationConfigStorage {
        if (agentCard.capabilities.pushNotifications != true) {
            throw A2APushNotificationNotSupportedException("Push notifications are not supported by the server")
        }

        if (pushConfigStorage == null || pushSender == null) {
            throw A2APushNotificationNotSupportedException("Push notifications are supported, but not configured on the server")
        }

        return pushConfigStorage
    }

    /**
     * Shuts the server down gracefully, waiting at most [gracePeriod] for the work in flight.
     *
     * ### Steps
     *
     * 1. From now on, SendMessage, SendStreamingMessage, and SubscribeToTask fail with [A2AInternalErrorException]
     *    "Server is shutting down", including a message that waits for the running turn of its task; the other
     *    operations are accepted.
     * 2. Waits until every running turn ([AgentExecutor.execute] call) has ended, its requester getting its response as
     *    usual, then until every pending push notification has been sent. Open SubscribeToTask streams stay open and
     *    receive the events meanwhile; they aren't waited for.
     * 3. Then, or once [gracePeriod] has passed, whichever comes first, shuts down as [cancel] does: the turns still
     *    running are cut, the remaining push notifications are dropped, and the open streams end. If everything has
     *    finished in time, the open streams first deliver the events queued for them (see [streamDelivery]); at the
     *    deadline, as with [cancel], those are dropped.
     *
     * An agent that ignores cancellation may keep running after that; what the shutdown itself may still wait for is
     * described in [cancel].
     *
     * ### Concurrent calls and cancellation
     *
     * Returns once the server is shut down. Idempotent: concurrent and repeated calls wait for the same shutdown, and
     * the earliest deadline wins, so a call with a shorter [gracePeriod] shuts down sooner, while a longer one never
     * delays it.
     *
     * [cancel] (or cancelling [coroutineScope]) shuts down at once, and the waiting calls return. If the calling
     * coroutine is cancelled while waiting, the server shuts down at once, as by [cancel], before the
     * [CancellationException] is rethrown.
     *
     * ### Overriding
     *
     * An override must always call `super.shutdown`: only it shuts the turns down and stops the server from accepting
     * requests. Without it, the running agents and open streams are left alone and requests are still accepted.
     *
     * @param gracePeriod How long to wait for the running turns and push notifications. [Duration.ZERO], the default,
     * or a negative one shuts down at once, as [cancel] does.
     */
    public open suspend fun shutdown(gracePeriod: Duration = Duration.ZERO) {
        turnManager.shutdownGracefully(gracePeriod)
    }

    /**
     * Shuts the server down immediately, without waiting, i.e. [shutdown] without a grace period.
     *
     * ### Effects
     *
     * - Every later request fails with [A2AInternalErrorException] "Server is shut down".
     * - Every open stream (SendStreamingMessage, SubscribeToTask) that hasn't delivered a terminal state of its task
     *   yet ends with that error as its last event, and every waiting blocking SendMessage fails with it.
     * - The running agents are cancelled and their tasks keep their last persisted state.
     * - Pending push notifications are dropped.
     *
     * Cancels only the server's own jobs, not [coroutineScope]. Idempotent; a waiting [shutdown] returns.
     *
     * ### What may still run
     *
     * The streams are ended before the agents are cancelled, so a stalled client can't delay the shutdown. What the
     * server's jobs may still wait for is non-cancellable storage I/O and a running CancelTask: its
     * [AgentExecutor.cancel], and its wait for the cancelled agent to stop.
     *
     * ### Overriding
     *
     * An override must always call `super.cancel`: only it shuts the turns down and stops the server from accepting
     * requests. Without it, the running agents and open streams are left alone and requests are still accepted.
     *
     * @param cause The cause of the cancellation of the server's jobs.
     */
    public open fun cancel(cause: CancellationException? = null) {
        turnManager.shutdown(cause)
    }
}
