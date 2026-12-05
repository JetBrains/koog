package ai.koog.a2a.exceptions

/**
 * Thrown by client transports and agent card resolvers for failures that are not A2A protocol errors, e.g., network
 * failures, timeouts, non-2xx HTTP responses without a protocol error body, or malformed responses.
 * The underlying failure is available as [cause].
 *
 * Protocol errors returned by the server are thrown as [A2AException] instead.
 *
 * @param message The detail message.
 * @param cause The underlying failure.
 */
public open class A2AClientException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
