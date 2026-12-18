package ai.koog.a2a.server.notifications

/**
 * How [ai.koog.a2a.server.A2AServer] queues push notifications for a webhook that falls behind.
 *
 * Every [ai.koog.a2a.model.TaskEvent] persisted to a task is pushed to every push notification config of the task,
 * including the status updates the server persists itself (e.g. when it marks a task failed or canceled).
 * [ai.koog.a2a.model.Message] replies, [ai.koog.a2a.model.Task] events ignored for an existing task, and user messages
 * the server adds to the task history are not pushed.
 *
 * Push notifications are sent in the background: the agent and the streams of a task never wait for webhooks. Every
 * push notification config has its own queue, so a slow webhook doesn't delay the other configs of its task, and
 * every config receives the events of its task in storage order. See [PushNotificationSender] for failures and
 * retries.
 *
 * The task's push notification configs are read when an event's turn in the queue comes, not when the event is
 * persisted:
 * - a config created during a turn may receive events persisted before it was created;
 * - a config deleted after the task's last event was persisted may still receive that event;
 * - once the dispatcher finds a config gone, it drops the events still pending for it.
 *
 * What happens when a webhook falls behind is up to the variant:
 * - [Unbounded] never drops an event, so memory grows with the backlog of a slow webhook;
 * - [Resync] bounds memory by replacing the backlog with the current task.
 */
public sealed interface PushDeliveryConfig {
    /**
     * Never drops an event: every event stays queued until its webhook has been called with it. A webhook slower than
     * the events of its task makes its queue, and the server's memory, grow until it catches up or the server is shut
     * down.
     */
    public data object Unbounded : PushDeliveryConfig

    /**
     * Bounds the queue of every config: when it already holds [capacity] events and another one arrives, the queued
     * events and the new one are dropped and replaced by the current [ai.koog.a2a.model.Task]. The task is read from
     * the task storage when the webhook's turn comes, and sent like any event; later events follow it.
     *
     * A receiver may thus miss intermediate events, but it gets the latest state of the task, the terminal one
     * included. Events sent after the task may repeat state it already holds, as the spec allows duplicates.
     *
     * The task is read as GetTask would read it for the publisher of the last dropped event, with its call context.
     * If the read fails or finds no task, nothing is sent in its place.
     *
     * @property capacity The number of events queued per config, at least 1.
     */
    public data class Resync(public val capacity: Int = 64) : PushDeliveryConfig {
        init {
            require(capacity >= 1) { "capacity must be positive, but was $capacity" }
        }
    }
}
