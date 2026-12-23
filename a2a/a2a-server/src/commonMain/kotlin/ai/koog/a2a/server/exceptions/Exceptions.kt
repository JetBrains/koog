package ai.koog.a2a.server.exceptions

/**
 * Indicates an error with task-related operations.
 */
public class TaskOperationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Indicates an error with message-related operations.
 */
public class MessageOperationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Indicates that an event sent through a [ai.koog.a2a.server.turn.TurnEventProcessor] was rejected as invalid.
 */
public class InvalidEventException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Indicates an error with push notification operations.
 */
public class PushNotificationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Indicates that an event was sent through a closed [ai.koog.a2a.server.turn.TurnEventProcessor].
 */
public class TurnNotActiveException(message: String, cause: Throwable? = null) : Exception(message, cause)
