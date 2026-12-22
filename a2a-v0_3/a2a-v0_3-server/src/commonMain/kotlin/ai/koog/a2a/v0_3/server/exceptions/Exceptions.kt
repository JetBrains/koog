package ai.koog.a2a.v0_3.server.exceptions

/**
 * Indicates an error with task-related operations.
 */
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public class TaskOperationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Indicates an error with message-related operations.
 */
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public class MessageOperationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Indicates a failure in sending an event because it was invalid.
 */
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public class InvalidEventException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Indicates errors occurring during push notification operations.
 */
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public class PushNotificationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Indicates a session is not in the active state.
 */
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public class SessionNotActiveException(message: String, cause: Throwable? = null) : Exception(message, cause)
