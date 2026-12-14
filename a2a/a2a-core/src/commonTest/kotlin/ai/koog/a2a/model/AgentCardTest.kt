package ai.koog.a2a.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class AgentCardTest {
    private val v03JsonRpc = AgentInterface("https://example.com/v03", TransportProtocol.JSONRPC, "0.3")
    private val v1Grpc = AgentInterface("https://example.com/grpc", TransportProtocol.GRPC, "1.0")
    private val v1JsonRpc = AgentInterface("https://example.com/rpc", TransportProtocol.JSONRPC, "1.0", tenant = "t1")
    private val v1PatchJsonRpc = AgentInterface("https://example.com/rpc2", TransportProtocol.JSONRPC, "1.0.1")
    private val v2JsonRpc = AgentInterface("https://example.com/v2", TransportProtocol.JSONRPC, "2.0")

    private fun card(vararg interfaces: AgentInterface) = AgentCard(
        name = "Test Agent",
        description = "A test agent",
        supportedInterfaces = interfaces.toList(),
        version = "1.0.0",
        defaultInputModes = listOf("text/plain"),
        defaultOutputModes = listOf("text/plain"),
        skills = emptyList(),
        capabilities = AgentCapabilities(),
    )

    @Test
    fun testSelectInterfacePicksTheFirstJsonRpcEntryWithMajorVersion1() {
        val card = card(v03JsonRpc, v1Grpc, v2JsonRpc, v1JsonRpc, v1PatchJsonRpc)

        assertEquals(v1JsonRpc, card.selectInterface())
    }

    @Test
    fun testSelectInterfaceAcceptsAnyVersion1Release() {
        assertEquals(v1PatchJsonRpc, card(v03JsonRpc, v1PatchJsonRpc).selectInterface())
    }

    @Test
    fun testSelectInterfaceUsesTheRequestedBindings() {
        val card = card(v03JsonRpc, v1JsonRpc, v1Grpc)

        assertEquals(v1Grpc, card.selectInterface(listOf(TransportProtocol.GRPC)))
        assertEquals(v1JsonRpc, card.selectInterface(listOf(TransportProtocol.GRPC, TransportProtocol.JSONRPC)))
    }

    @Test
    fun testSelectInterfaceReturnsNullWhenNothingMatches() {
        assertNull(card(v03JsonRpc, v1Grpc, v2JsonRpc).selectInterface())
        assertNull(card().selectInterface())
    }
}
