@file:OptIn(ExperimentalUuidApi::class)

package ai.koog.agents.example.a2a.simplejoke

import ai.koog.a2a.client.A2AClient
import ai.koog.a2a.client.UrlAgentCardResolver
import ai.koog.a2a.model.Message
import ai.koog.a2a.model.SendMessageRequest
import ai.koog.a2a.model.Role
import ai.koog.a2a.model.TextPart
import ai.koog.a2a.model.TransportProtocol
import ai.koog.a2a.transport.client.jsonrpc.http.HttpJsonRpcClientTransport
import ai.koog.a2a.validation.hasMajorVersion
import ai.koog.agents.a2a.core.toKoogMessage
import ai.koog.prompt.message.MessagePart
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private const val BRIGHT_CYAN = "\u001B[1;36m"
private const val YELLOW = "\u001B[33m"
private const val BRIGHT_MAGENTA = "\u001B[1;35m"
private const val RED = "\u001B[31m"
private const val RESET = "\u001B[0m"

@OptIn(ExperimentalUuidApi::class)
suspend fun main() {
    println()
    println("${YELLOW}Starting Joke Generator A2A Client$RESET\n")

    // Fetch the agent card
    val agentCard = UrlAgentCardResolver(
        baseUrl = "http://localhost:9998",
        path = JOKE_GENERATOR_AGENT_CARD_PATH
    ).use { it.resolve() }

    // Pick the first JSON-RPC interface with protocol version 1.x: the card may also list other versions
    val agentInterface = agentCard.supportedInterfaces.first {
        it.protocolBinding == TransportProtocol.JSONRPC && hasMajorVersion(it.protocolVersion, major = 1)
    }

    // Set up the HTTP JSON-RPC transport for the selected interface
    val transport = HttpJsonRpcClientTransport(agentInterface)

    // Create the A2A client
    val client = A2AClient(card = agentCard, transport = transport)

    println("${YELLOW}Connected to agent:$RESET\n${agentCard.name} (${agentCard.description})\n")

    // Read context ID
    println("${BRIGHT_CYAN}Context ID (which chat to start/continue):$RESET")
    val contextId = readln()
    println()

    // Start chat loop
    while (true) {
        println("${BRIGHT_CYAN}Request (/q to quit):$RESET")
        val request = readln()
        println()

        if (request == "/q") {
            break
        }

        val message = Message(
            messageId = Uuid.random().toString(),
            role = Role.ROLE_USER,
            parts = listOf(TextPart(request)),
            contextId = contextId
        )

        val response = client.sendMessage(SendMessageRequest(message = message))

        val reply = (response as Message).toKoogMessage().parts
            .filterIsInstance<MessagePart.Text>()
            .joinToString("\n") { it.text }
        println("${BRIGHT_MAGENTA}Agent response:${RESET}\n$reply\n")
    }

    println("${RED}Conversation complete!$RESET")

    // Clean up: the client owns the transport and closes it
    client.close()
}
