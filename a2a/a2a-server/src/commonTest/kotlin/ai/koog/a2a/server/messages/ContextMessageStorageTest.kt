package ai.koog.a2a.server.messages

import ai.koog.a2a.model.Message
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.server.OwnerScopedMessageStorage
import ai.koog.a2a.server.ownerContext
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ContextMessageStorageTest {
    private fun message(id: String, contextId: String) = Message(
        messageId = id,
        role = Role.ROLE_USER,
        parts = listOf(TextPart(id)),
        contextId = contextId,
    )

    @Test
    fun testForwardsCallContextToStorage() = runTest {
        val storage = OwnerScopedMessageStorage()
        val alice = ContextMessageStorage("context-1", ownerContext("alice"), storage)
        val bob = ContextMessageStorage("context-1", ownerContext("bob"), storage)

        alice.save(message("a-1", "context-1"))
        bob.save(message("b-1", "context-1"))
        alice.save(message("a-2", "context-1"))

        // Same context id: each owner sees only the messages saved for their own call context.
        assertEquals(listOf(message("a-1", "context-1"), message("a-2", "context-1")), alice.getAll())
        assertEquals(listOf(message("b-1", "context-1")), bob.getAll())

        alice.deleteAll()
        assertEquals(emptyList(), alice.getAll())
        assertEquals(listOf(message("b-1", "context-1")), bob.getAll())

        alice.replaceAll(listOf(message("a-3", "context-1")))
        assertEquals(listOf(message("a-3", "context-1")), alice.getAll())
        assertEquals(listOf(message("b-1", "context-1")), bob.getAll())
    }

    @Test
    fun testRejectsMessagesOfOtherContext() = runTest {
        val storage = ContextMessageStorage("context-1", ownerContext("alice"), InMemoryMessageStorage())

        assertFailsWith<IllegalArgumentException> { storage.save(message("m-1", "context-2")) }
        assertFailsWith<IllegalArgumentException> { storage.replaceAll(listOf(message("m-1", "context-2"))) }
        assertEquals(emptyList(), storage.getAll())
    }
}
