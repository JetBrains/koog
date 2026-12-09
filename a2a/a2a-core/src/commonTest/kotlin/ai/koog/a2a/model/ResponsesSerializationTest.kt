package ai.koog.a2a.model

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class ResponsesSerializationTest {
    private val json = Json {
        encodeDefaults = false
        ignoreUnknownKeys = true
    }

    @Test
    fun testEmptyListTaskPushNotificationConfigsResponseDecodes() {
        // ProtoJSON omits empty repeated fields, so an empty list arrives as `{}`.
        assertEquals(
            ListTaskPushNotificationConfigsResponse(),
            json.decodeFromString<ListTaskPushNotificationConfigsResponse>("{}")
        )
    }

    @Test
    fun testListTasksResponseWithOmittedFieldsDecodes() {
        // ProtoJSON omits fields that hold their default value, so an empty last page arrives as `{}`.
        assertEquals(
            ListTasksResponse(),
            json.decodeFromString<ListTasksResponse>("{}")
        )
        assertEquals(
            ListTasksResponse(pageSize = 50),
            json.decodeFromString<ListTasksResponse>("""{"pageSize": 50}""")
        )
    }

    @Test
    fun testListTasksResponseAlwaysEncodesEveryField() {
        assertEquals(
            """{"tasks":[],"nextPageToken":"","pageSize":0,"totalSize":0}""",
            json.encodeToString(ListTasksResponse())
        )
    }
}
