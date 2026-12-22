package ai.koog.a2a.v0_3.model

import kotlinx.serialization.Serializable

/**
 * Base interface for events.
 */
@Serializable(with = EventSerializer::class)
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public sealed interface Event {
    /**
     * The type used as discriminator.
     */
    public val kind: String
}

/**
 * Base interface for communication events, such as messages or tasks.
 */
@Serializable(with = CommunicationEventSerializer::class)
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public sealed interface CommunicationEvent : Event

/**
 * Base interface for task events.
 */
@Serializable(with = TaskEventSerializer::class)
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public sealed interface TaskEvent : Event {
    /**
     * The ID of the task associated with this event.
     */
    public val taskId: String

    /**
     * The ID of the context associated with this event.
     */
    public val contextId: String
}
