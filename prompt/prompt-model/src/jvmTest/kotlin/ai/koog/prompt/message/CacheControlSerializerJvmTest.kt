package ai.koog.prompt.message

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class CacheControlSerializerJvmTest {

    @Serializable
    private sealed interface JvmSampleCacheControl : CacheControl {
        @Serializable
        data object Default : JvmSampleCacheControl
    }

    @Serializable
    private sealed interface RepeatedDecodeCacheControl : CacheControl {
        @Serializable
        data object Default : RepeatedDecodeCacheControl
    }

    @Test
    fun testJvmResolvesCacheControlFromItsSerialName() {
        val serialName = JvmSampleCacheControl.Default.serializer().descriptor.serialName
        val serializer = loadCacheControlSerializer(serialName)

        assertNotNull(serializer, "JVM should resolve a @Serializable CacheControl from its serial name")
        val decoded = Json.decodeFromJsonElement(serializer, JsonObject(emptyMap()))
        assertEquals(JvmSampleCacheControl.Default, decoded)
    }

    @Test
    fun testRepeatedDecodeLooksUpClassOnce() {
        val serialName = RepeatedDecodeCacheControl.Default.serializer().descriptor.serialName
        val encoded = buildJsonObject {
            put("type", serialName)
            put("value", buildJsonObject {})
        }
        var lookups = 0
        val previous = cacheControlClassLookupObserver
        cacheControlClassLookupObserver = { name ->
            if (name == serialName) lookups++
        }
        try {
            val first = Json.decodeFromJsonElement(CacheControlSerializer, encoded)
            val second = Json.decodeFromJsonElement(CacheControlSerializer, encoded)
            assertEquals(RepeatedDecodeCacheControl.Default, first)
            assertEquals(first, second)
            assertEquals(1, lookups)
        } finally {
            cacheControlClassLookupObserver = previous
        }
    }

    @Test
    fun testNonCacheControlNameIsRejectedWithoutStaticInit() {
        notACacheControlInitialized = false
        val loaded = loadCacheControlSerializer(NotACacheControlHolder.NotACacheControl::class.qualifiedName!!)

        assertNull(loaded)
        assertFalse(notACacheControlInitialized)
    }
}

private var notACacheControlInitialized: Boolean = false

private class NotACacheControlHolder {
    class NotACacheControl {
        companion object {
            init {
                notACacheControlInitialized = true
            }
        }
    }
}
