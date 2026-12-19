package ai.koog.a2a.server

import ai.koog.a2a.exceptions.A2AErrorCodes
import ai.koog.a2a.exceptions.A2APermissionDeniedException
import ai.koog.a2a.exceptions.A2AUnauthenticatedException
import ai.koog.a2a.transport.A2AMethod
import ai.koog.a2a.transport.ServerCallContext
import ai.koog.a2a.transport.StateKey
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class A2AServerAuthorizationTest {
    private data class User(val permissions: Set<String>)

    private val userKey = StateKey<User>("user")

    /**
     * The server of the `A2AServer` KDoc authorization example.
     */
    private val server = object : A2AServer(agentExecutor = UnusedAgentExecutor, agentCard = testAgentCard()) {
        override suspend fun checkRequest(method: A2AMethod, ctx: ServerCallContext) {
            super.checkRequest(method, ctx)

            val user = ctx.getFromStateOrNull(userKey)
                ?: throw A2AUnauthenticatedException("Authentication required")
            if (method.value !in user.permissions) {
                throw A2APermissionDeniedException("Insufficient permissions for ${method.value}")
            }
        }
    }

    @Test
    fun testMissingUserIsRejectedAsUnauthenticatedOnEveryOperation() = runTest {
        operations(server).forEach { (method, operation) ->
            val e = assertFailsWith<A2AUnauthenticatedException>(method.value) { operation(ServerCallContext()) }

            assertEquals(A2AErrorCodes.UNAUTHENTICATED, e.errorCode, method.value)
            assertEquals("Authentication required", e.message, method.value)
        }
    }

    @Test
    fun testUserWithoutMethodPermissionIsRejectedAsPermissionDenied() = runTest {
        val ctx = ServerCallContext(state = mapOf(userKey to User(permissions = setOf(A2AMethod.ListTasks.value))))

        val e = assertFailsWith<A2APermissionDeniedException> {
            operations(server).getValue(A2AMethod.SendMessage)(ctx)
        }

        assertEquals(A2AErrorCodes.PERMISSION_DENIED, e.errorCode)
        assertEquals("Insufficient permissions for ${A2AMethod.SendMessage.value}", e.message)
    }

    @Test
    fun testUserWithMethodPermissionIsAllowed() = runTest {
        val ctx = ServerCallContext(state = mapOf(userKey to User(permissions = setOf(A2AMethod.ListTasks.value))))

        operations(server).getValue(A2AMethod.ListTasks)(ctx)
    }
}
