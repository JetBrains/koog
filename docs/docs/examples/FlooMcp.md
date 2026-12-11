# Deploy and run apps with Floo MCP and Koog

In this tutorial, you'll connect a Koog agent to Floo's remote Model Context Protocol (MCP) server and let it build and run a production web app. Floo is a platform for building and running production web apps with your agent: hosting, Postgres, auth, scheduled jobs and storage, managed through MCP. Its MCP server exposes 40 tools, so a Koog agent can create an app, deploy it, and manage it in production without leaving the agent loop.

Unlike the Playwright and Google Maps examples, there is no local MCP server to start: Floo is a hosted remote server, so Koog connects to it directly over Streamable HTTP using `McpToolRegistryProvider.streamableHttp`.

## Prerequisites

- An OpenAI API key exported as an environment variable: `OPENAI_API_KEY`
- A Floo API key exported as an environment variable: `FLOO_KEY`
- Kotlin development environment with Koog dependencies

You can set them in your shell like this (macOS/Linux example):

```bash
export OPENAI_API_KEY=<your_openai_api_key>
export FLOO_KEY=<your_floo_api_key>
```

**Tip**: Floo also supports OAuth for its MCP server. This example uses the API key as a Bearer token, which is the simplest option for a script or notebook. See the [Floo MCP guide](https://getfloo.com/docs/guides/mcp) for both options.

## 1) Set up your API credentials

We read both API keys from environment variables to keep secrets secure and out of your code.

```kotlin
// Get API keys from environment variables
val openAIApiKey = System.getenv("OPENAI_API_KEY")
    ?: error("OPENAI_API_KEY environment variable is not set")
val flooKey = System.getenv("FLOO_KEY")
    ?: error("FLOO_KEY environment variable is not set")
```

## 2) Connect from Koog and create the agent

`McpToolRegistryProvider.streamableHttp` takes a server `url` and an optional Ktor `HttpClient`. The Streamable HTTP transport relies on the Ktor `SSE` plugin, and a caller-provided client is also where the `Authorization` header goes: install `SSE`, and add the Floo key as a Bearer token with `defaultRequest`. Because you provide the client, you are responsible for closing it when you are done.

We build a Koog `AIAgent` with an OpenAI executor and point its tool registry at the Floo MCP server. Then we print the discovered tools and ask the agent to create and deploy a small app.

```kotlin
import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.mcp.McpToolRegistryProvider
import ai.koog.prompt.executor.clients.openai.OpenAIModels
import ai.koog.prompt.executor.llms.all.simpleOpenAIExecutor
import io.ktor.client.HttpClient
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.header
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    // HttpClient for the MCP connection: SSE is required by the
    // Streamable HTTP transport, and defaultRequest sends the Floo key
    // as a Bearer token on every request to the server.
    val httpClient = HttpClient {
        install(SSE)
        defaultRequest {
            header("Authorization", "Bearer $flooKey")
        }
    }

    try {
        println("Connecting to Floo MCP server...")

        // Create a tool registry with tools from the remote Floo MCP server
        val toolRegistry = McpToolRegistryProvider.streamableHttp {
            url = "https://api.getfloo.com/mcp"
            this.httpClient = httpClient
            name = "floo-client"
            version = "1.0.0"
        }

        // Print available tools (optional - for debugging)
        println("Available tools from Floo MCP server:")
        toolRegistry.tools.forEach { tool ->
            println("- ${tool.name}")
        }

        // Create the agent with MCP tools
        val agent = AIAgent(
            executor = simpleOpenAIExecutor(openAIApiKey),
            systemPrompt = "You are a helpful assistant with access to Floo tools. You can create, deploy, and manage production web apps on Floo, including hosting, Postgres, auth, scheduled jobs, and storage. Use the Floo tools to complete the task.",
            llmModel = OpenAIModels.Chat.GPT4o,
            temperature = 0.7,
            toolRegistry = toolRegistry,
            maxIterations = 100
        )

        val result = agent.run("Create a small hello-world web app on Floo, deploy it, and tell me its URL")

        println("\nAgent response:")
        println(result)
    } catch (e: Exception) {
        println("Error: ${e.message}")
        e.printStackTrace()
    } finally {
        // The caller owns a custom HttpClient passed to streamableHttp, so close it here
        httpClient.close()
    }
}
```

## Troubleshooting

- If the agent can't connect, check that `FLOO_KEY` is set and valid, and that you can reach `https://api.getfloo.com/mcp`.
- If you get authentication errors from Floo, double-check the `FLOO_KEY` environment variable. Floo also supports OAuth; see the [Floo MCP guide](https://getfloo.com/docs/guides/mcp).
- If you get authentication errors from OpenAI, double-check the `OPENAI_API_KEY` environment variable.
- If the tool registry is empty, re-run the connection step and print the discovered tools before creating the agent.

## Next steps

- Ask the agent to do more with the deployed app, such as adding a Postgres table, a scheduled job, or file storage. Floo exposes all of these through the same MCP server.
- Swap the LLM model, or combine the Floo tool registry with tools from another MCP server, such as Playwright for checking the deployed app in a browser.
- Integrate this flow into your app instead of running it as a standalone example.
