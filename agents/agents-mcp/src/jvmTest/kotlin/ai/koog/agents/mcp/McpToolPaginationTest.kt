package ai.koog.agents.mcp

import ai.koog.agents.mcp.metadata.McpServerInfo
import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.InitializeResult
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.LATEST_PROTOCOL_VERSION
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

class McpToolPaginationTest {
    /**
     * In-process server that answers tools/list one page at a time; the cursor is the index of the next tool.
     */
    private class PagedToolsTransport(private val tools: List<Tool>, private val pageSize: Int) : Transport {
        private var messageHandler: (suspend (JSONRPCMessage) -> Unit)? = null

        override suspend fun start() = Unit

        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
            if (message !is JSONRPCRequest) return

            val result = when (message.method) {
                "initialize" -> InitializeResult(
                    protocolVersion = LATEST_PROTOCOL_VERSION,
                    capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false)),
                    serverInfo = Implementation("paged-server", "0.1.0"),
                )

                "tools/list" -> {
                    val cursor = (message.params as? JsonObject)?.get("cursor")?.jsonPrimitive?.content
                    val from = cursor?.toInt() ?: 0
                    val to = minOf(from + pageSize, tools.size)
                    ListToolsResult(
                        tools = tools.subList(from, to),
                        nextCursor = if (to < tools.size) to.toString() else null,
                    )
                }

                else -> error("Unexpected method ${message.method}")
            }
            messageHandler?.invoke(JSONRPCResponse(message.id, result))
        }

        override suspend fun close() = Unit

        override fun onClose(block: () -> Unit) = Unit

        override fun onError(block: (Throwable) -> Unit) = Unit

        override fun onMessage(block: suspend (JSONRPCMessage) -> Unit) {
            messageHandler = block
        }
    }

    @Test
    fun `test McpToolRegistry lists tools from every page of tools list`() = runTest(timeout = 30.seconds) {
        // 7 tools served 3 per page: the first page alone would expose only 3 of them
        val tools = (0 until 7).map { Tool(name = "tool_$it", inputSchema = ToolSchema()) }

        val toolRegistry = McpToolRegistryProvider.fromTransport(
            transport = PagedToolsTransport(tools, pageSize = 3),
            serverInfo = McpServerInfo(),
        )

        assertEquals(tools.map { it.name }, toolRegistry.tools.map { it.name })
    }
}
