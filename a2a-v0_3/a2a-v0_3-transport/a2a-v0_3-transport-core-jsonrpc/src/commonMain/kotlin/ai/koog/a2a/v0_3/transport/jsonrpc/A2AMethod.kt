package ai.koog.a2a.v0_3.transport.jsonrpc

/**
 * A2A JSON-RPC methods.
 */
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public enum class A2AMethod(
    public val value: String,
    public val streaming: Boolean = false
) {
    GetAuthenticatedExtendedAgentCard("agent/getAuthenticatedExtendedCard"),
    SendMessage("message/send"),
    SendMessageStreaming("message/stream", streaming = true),
    GetTask("tasks/get"),
    CancelTask("tasks/cancel"),
    ResubscribeTask("tasks/resubscribe", streaming = true),
    SetTaskPushNotificationConfig("tasks/pushNotificationConfig/set"),
    GetTaskPushNotificationConfig("tasks/pushNotificationConfig/get"),
    ListTaskPushNotificationConfig("tasks/pushNotificationConfig/list"),
    DeleteTaskPushNotificationConfig("tasks/pushNotificationConfig/delete"),
}
