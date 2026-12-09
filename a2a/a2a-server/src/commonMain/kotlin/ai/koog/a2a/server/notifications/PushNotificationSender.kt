package ai.koog.a2a.server.notifications

import ai.koog.a2a.model.Event
import ai.koog.a2a.model.TaskPushNotificationConfig

/**
 * Sends push notifications to a single webhook.
 *
 * The server loads the push notification configs of a task and calls [send] once per config; implementations only
 * deliver the notification. See
 * [push notification delivery](https://a2a-protocol.org/v1.0.1/specification/#43-push-notification-delivery) in the
 * specification.
 */
public interface PushNotificationSender {
    /**
     * Sends a push notification with [event] to the webhook described by [config].
     *
     * The payload is the [event] wrapped as a `StreamResponse`, i.e. serialized as the events of the streaming
     * operations are (for example, `{"task": {...}}`).
     *
     * ### Failure and cancellation
     *
     * - Throw when the notification isn't delivered. The server logs the failure and doesn't retry: it moves on to the
     *   next event of [config]. To retry or record failures, wrap the sender in another [PushNotificationSender].
     * - Bound the time [send] takes: the later notifications of [config] wait for it, and so does a graceful shutdown.
     * - Let cancellation propagate: the server cancels a running [send] when it stops.
     *
     * @throws Exception If the notification isn't delivered.
     */
    public suspend fun send(config: TaskPushNotificationConfig, event: Event)
}
