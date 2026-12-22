package ai.koog.a2a.annotations

/**
 * Marks an API that is public but internal to the A2A modules.
 *
 * It is not intended for external use and may change or be removed without notice.
 */
@RequiresOptIn("This API is internal in a2a and should not be used. It could be removed or changed without notice.")
public annotation class InternalA2AApi
