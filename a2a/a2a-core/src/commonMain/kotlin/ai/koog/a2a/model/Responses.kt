package ai.koog.a2a.model

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.Serializable

/**
 * Base interface for response objects for A2A methods.
 */
public sealed interface Response

/**
 * Result object for `ListTasks` method.
 *
 * A ProtoJSON encoder omits fields that hold their default value, so any of the properties may be missing on the wire
 * and decodes to its default. All of them are always emitted.
 *
 * @property tasks Array of tasks matching the specified criteria, sorted by status timestamp in descending order (most
 * recently updated first).
 * @property nextPageToken A token to retrieve the next page of results, or empty if there are no more results in the
 * list.
 * @property pageSize The page size used for this response.
 * @property totalSize Total number of tasks available (before pagination).
 */
@Serializable
public data class ListTasksResponse(
    @EncodeDefault
    public val tasks: List<Task> = emptyList(),
    @EncodeDefault
    public val nextPageToken: String = "",
    @EncodeDefault
    public val pageSize: Int = 0,
    @EncodeDefault
    public val totalSize: Int = 0,
) : Response

/**
 * Result object for `ListTaskPushNotificationConfigs` method.
 *
 * @property configs The list of push notification configurations.
 * @property nextPageToken A token to retrieve the next page of results, or empty if there are no more results in the list.
 */
@Serializable
public data class ListTaskPushNotificationConfigsResponse(
    public val configs: List<TaskPushNotificationConfig> = emptyList(),
    public val nextPageToken: String = "",
) : Response
