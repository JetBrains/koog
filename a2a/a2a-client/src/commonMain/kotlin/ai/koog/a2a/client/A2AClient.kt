package ai.koog.a2a.client

import ai.koog.a2a.exceptions.A2AClientException
import ai.koog.a2a.exceptions.A2AException
import ai.koog.a2a.exceptions.A2APushNotificationNotSupportedException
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
import ai.koog.a2a.model.ResponseEvent
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.SubscribeToTaskRequest
import ai.koog.a2a.model.Task
import ai.koog.a2a.model.TaskPushNotificationConfig
import ai.koog.a2a.transport.ClientCallContext
import ai.koog.a2a.transport.ClientTransport
import kotlinx.coroutines.flow.Flow

/**
 * A2A client responsible for sending requests to an A2A server.
 *
 * The client is bound to one [card], and does not change after construction: the capability checks (streaming, push
 * notifications, extended agent card) read the [card].
 *
 * The [transport] owns the connection details (URL, tenant, protocol version), which come from the
 * [ai.koog.a2a.model.AgentInterface] it was built with. Pick it from [AgentCard.supportedInterfaces], which lists the
 * interfaces in the agent's order of preference.
 *
 * ### Extended agent card
 *
 * [getExtendedAgentCard] returns the extended card without replacing the [card]. To use the extended card for an
 * authenticated session, create a client with it and pick the interface from it again:
 * ```kotlin
 * val extended = client.getExtendedAgentCard(GetExtendedAgentCardRequest(), ctx)
 * val agentInterface = extended.supportedInterfaces.first {
 *     it.protocolBinding == TransportProtocol.JSONRPC && hasMajorVersion(it.protocolVersion, major = 1)
 * }
 * val sessionClient = A2AClient(extended, HttpJsonRpcClientTransport(agentInterface, sharedHttpClient))
 * ```
 * Sharing one [io.ktor.client.HttpClient] between the transports keeps per-session clients cheap.
 *
 * ### Errors
 *
 * Calls throw:
 * - [A2AException] for protocol errors, returned by the server or raised by the capability checks;
 * - [A2AClientException] for every other failure, as described in [ClientTransport].
 *
 * Cancellation is never wrapped.
 *
 * ### Extensions
 *
 * The [ai.koog.a2a.consts.A2AHeaders.A2A_EXTENSIONS] header is not managed by the client. To activate extensions for a
 * call, pass the header in [ClientCallContext.headers]; it is forwarded as is. To derive it for every call in one
 * place, override [prepareContext].
 *
 * ### Lifecycle
 *
 * The client takes ownership of [transport]: [close] closes it.
 *
 * @property card The [AgentCard] the client is bound to.
 * @param transport The transport used for sending requests.
 */
public open class A2AClient(
    public val card: AgentCard,
    private val transport: ClientTransport,
) : AutoCloseable {
    /**
     * Calls [GetExtendedAgentCard](https://a2a-protocol.org/v1.0.1/specification/#3111-get-extended-agent-card) and
     * returns the extended card. The [card] stays unchanged.
     *
     * The call is allowed only if the [card] declares the extended agent card capability. A client built from an
     * extended card, as described in the class description, may not declare it: to refresh the extended card, call
     * the client built from the public card.
     *
     * Credentials are passed per call in [ctx], so the result may differ between callers.
     *
     * @throws A2AUnsupportedOperationException If the [card] doesn't declare the extended agent card capability.
     * @throws A2AException If the server returned an error.
     */
    public open suspend fun getExtendedAgentCard(
        request: GetExtendedAgentCardRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): AgentCard {
        checkExtendedAgentCardSupported()

        return transport.getExtendedAgentCard(request, prepareContext(ctx))
    }

    /**
     * Calls [SendMessage](https://a2a-protocol.org/v1.0.1/specification/#311-send-message).
     *
     * @throws A2AException If the server returned an error.
     */
    public open suspend fun sendMessage(
        request: SendMessageRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): ResponseEvent {
        return transport.sendMessage(request, prepareContext(ctx))
    }

    /**
     * Calls [SendStreamingMessage](https://a2a-protocol.org/v1.0.1/specification/#312-send-streaming-message).
     *
     * The stream may end before the task reaches a terminal state, e.g. when the server's turn ends in an interrupted
     * state: follow it with [getTask] or [subscribeToTask] to learn the task's state.
     *
     * @throws A2AUnsupportedOperationException If the agent card doesn't declare the streaming capability.
     * @throws A2AException If the server returned an error.
     */
    public open fun sendMessageStreaming(
        request: SendMessageRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): Flow<Event> {
        checkStreamingSupported()

        return transport.sendMessageStreaming(request, prepareContext(ctx))
    }

    /**
     * Calls [GetTask](https://a2a-protocol.org/v1.0.1/specification/#313-get-task).
     *
     * @throws A2AException If the server returned an error.
     */
    public open suspend fun getTask(
        request: GetTaskRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): Task {
        return transport.getTask(request, prepareContext(ctx))
    }

    /**
     * Calls [ListTasks](https://a2a-protocol.org/v1.0.1/specification/#314-list-tasks).
     *
     * @throws A2AException If the server returned an error.
     */
    public open suspend fun listTasks(
        request: ListTasksRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): ListTasksResponse {
        return transport.listTasks(request, prepareContext(ctx))
    }

    /**
     * Calls [CancelTask](https://a2a-protocol.org/v1.0.1/specification/#315-cancel-task).
     *
     * @throws A2AException If the server returned an error.
     */
    public open suspend fun cancelTask(
        request: CancelTaskRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): Task {
        return transport.cancelTask(request, prepareContext(ctx))
    }

    /**
     * Calls [SubscribeToTask](https://a2a-protocol.org/v1.0.1/specification/#316-subscribe-to-task).
     *
     * @throws A2AUnsupportedOperationException If the agent card doesn't declare the streaming capability.
     * @throws A2AException If the server returned an error.
     */
    public open fun subscribeToTask(
        request: SubscribeToTaskRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): Flow<Event> {
        checkStreamingSupported()

        return transport.subscribeToTask(request, prepareContext(ctx))
    }

    /**
     * Calls [CreateTaskPushNotificationConfig](https://a2a-protocol.org/v1.0.1/specification/#317-create-push-notification-config).
     *
     * @throws A2APushNotificationNotSupportedException If the agent card doesn't declare the push notifications
     * capability.
     * @throws A2AException If the server returned an error.
     */
    public open suspend fun createTaskPushNotificationConfig(
        request: TaskPushNotificationConfig,
        ctx: ClientCallContext = ClientCallContext.Default
    ): TaskPushNotificationConfig {
        checkPushNotificationsSupported()

        return transport.createTaskPushNotificationConfig(request, prepareContext(ctx))
    }

    /**
     * Calls [GetTaskPushNotificationConfig](https://a2a-protocol.org/v1.0.1/specification/#318-get-push-notification-config).
     *
     * @throws A2APushNotificationNotSupportedException If the agent card doesn't declare the push notifications
     * capability.
     * @throws A2AException If the server returned an error.
     */
    public open suspend fun getTaskPushNotificationConfig(
        request: GetTaskPushNotificationConfigRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): TaskPushNotificationConfig {
        checkPushNotificationsSupported()

        return transport.getTaskPushNotificationConfig(request, prepareContext(ctx))
    }

    /**
     * Calls [ListTaskPushNotificationConfigs](https://a2a-protocol.org/v1.0.1/specification/#319-list-push-notification-configs).
     *
     * @throws A2APushNotificationNotSupportedException If the agent card doesn't declare the push notifications
     * capability.
     * @throws A2AException If the server returned an error.
     */
    public open suspend fun listTaskPushNotificationConfigs(
        request: ListTaskPushNotificationConfigsRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ): ListTaskPushNotificationConfigsResponse {
        checkPushNotificationsSupported()

        return transport.listTaskPushNotificationConfigs(request, prepareContext(ctx))
    }

    /**
     * Calls [DeleteTaskPushNotificationConfig](https://a2a-protocol.org/v1.0.1/specification/#3110-delete-push-notification-config).
     *
     * @throws A2APushNotificationNotSupportedException If the agent card doesn't declare the push notifications
     * capability.
     * @throws A2AException If the server returned an error.
     */
    public open suspend fun deleteTaskPushNotificationConfig(
        request: DeleteTaskPushNotificationConfigRequest,
        ctx: ClientCallContext = ClientCallContext.Default
    ) {
        checkPushNotificationsSupported()

        transport.deleteTaskPushNotificationConfig(request, prepareContext(ctx))
    }

    /**
     * Closes the [transport].
     */
    override fun close() {
        transport.close()
    }

    /**
     * Returns the context to send with a call. Every request method passes its `ctx` through here before calling the
     * [transport].
     *
     * A subclass overrides it to customize the context of every call in one place, for example to add an
     * authorization header or the [ai.koog.a2a.consts.A2AHeaders.A2A_EXTENSIONS] header derived from [ctx]'s
     * [ClientCallContext.state]:
     * ```kotlin
     * override fun prepareContext(ctx: ClientCallContext): ClientCallContext = ctx.copy(
     *     headers = ctx.headers + (A2AHeaders.A2A_EXTENSIONS to listOf("https://example.com/ext/v1"))
     * )
     * ```
     *
     * The default returns [ctx] as is. The transport adds the `A2A-Version` header and the tenant afterwards, so they
     * don't need to be set here.
     */
    protected open fun prepareContext(ctx: ClientCallContext): ClientCallContext = ctx

    /**
     * Checks that the [card] declares the extended agent card capability.
     *
     * @throws A2AUnsupportedOperationException If the [card] doesn't declare it.
     */
    protected fun checkExtendedAgentCardSupported() {
        if (card.capabilities.extendedAgentCard != true) {
            throw A2AUnsupportedOperationException(
                "Agent card reports that authenticated extended agent card is not supported."
            )
        }
    }

    /**
     * Checks that the [card] declares the streaming capability.
     *
     * @throws A2AUnsupportedOperationException If the [card] doesn't declare it.
     */
    protected fun checkStreamingSupported() {
        if (card.capabilities.streaming != true) {
            throw A2AUnsupportedOperationException("Agent card reports that streaming is not supported.")
        }
    }

    /**
     * Checks that the [card] declares the push notifications capability.
     *
     * @throws A2APushNotificationNotSupportedException If the [card] doesn't declare it.
     */
    protected fun checkPushNotificationsSupported() {
        if (card.capabilities.pushNotifications != true) {
            throw A2APushNotificationNotSupportedException("Agent card reports that push notifications are not supported.")
        }
    }
}
