rootProject.name = "koog"

pluginManagement {
    includeBuild("convention-plugin-ai")
    repositories {
        maven("https://artifacts-caching-proxy.aws.intellij.net/plugins.gradle.org/m2")
        maven("https://cache-redirector.jetbrains.com/plugins.gradle.org/m2")
        maven("https://cache-redirector.jetbrains.com/maven-central")
        maven(url = "https://packages.jetbrains.team/maven/p/jcs/maven")
        google()
        // gradlePluginPortal()
    }
}

include(":agents:agents-core")
include(":agents:agents-ext")

include(":agents:agents-features:agents-features-acp")
include(":agents:agents-features:agents-features-event-handler")
include(":agents:agents-features:agents-features-longterm-memory")
include(":agents:agents-features:agents-features-longterm-memory-aws")
include(":agents:agents-features:agents-features-memory")
include(":agents:agents-features:agents-features-opentelemetry")
include(":agents:agents-features:agents-features-sql")
include(":agents:agents-features:agents-features-chat-memory-sql")
include(":agents:agents-features:agents-features-chat-history-jdbc")
include(":agents:agents-features:agents-features-chat-history-aws")
include(":agents:agents-features:agents-features-persistence-jdbc")
include(":agents:agents-features:agents-features-trace")
include(":agents:agents-features:agents-features-tokenizer")
include(":agents:agents-features:agents-features-snapshot")
include(":agents:agents-features:agents-features-workspace")
include(":agents:agents-features:agents-features-a2a-core")
include(":agents:agents-features:agents-features-a2a-server")
include(":agents:agents-features:agents-features-a2a-client")

include(":agents:agents-mcp")
include(":agents:agents-mcp-metadata")
include(":agents:agents-mcp-server")
include(":agents:agents-test")
include(":agents:agents-tools")
include(":agents:agents-utils")

include(":integration-tests")

include(":koog-agents")
include(":koog-agents-additions")

include(":prompt:prompt-cache:prompt-cache-files")
include(":prompt:prompt-cache:prompt-cache-model")
include(":prompt:prompt-cache:prompt-cache-redis")

include(":prompt:prompt-executor:prompt-executor-cached")

include(":prompt:prompt-executor:prompt-executor-clients")
include(":prompt:prompt-executor:prompt-executor-clients:prompt-executor-anthropic-client")
include(":prompt:prompt-executor:prompt-executor-clients:prompt-executor-bedrock-client")
include(":prompt:prompt-executor:prompt-executor-clients:prompt-executor-deepseek-client")
include(":prompt:prompt-executor:prompt-executor-clients:prompt-executor-google-client")
include(":prompt:prompt-executor:prompt-executor-clients:prompt-executor-mistralai-client")
include(":prompt:prompt-executor:prompt-executor-clients:prompt-executor-ollama-client")
include(":prompt:prompt-executor:prompt-executor-clients:prompt-executor-openai-client")
include(":prompt:prompt-executor:prompt-executor-clients:prompt-executor-openai-client-base")
include(":prompt:prompt-executor:prompt-executor-clients:prompt-executor-openrouter-client")
include(":prompt:prompt-executor:prompt-executor-clients:prompt-executor-dashscope-client")
include(":prompt:prompt-executor:prompt-executor-clients:prompt-executor-litert-client")

include(":prompt:prompt-executor:prompt-executor-llms-all")
include(":prompt:prompt-executor:prompt-executor-model")
include(":prompt:prompt-llm")
include(":prompt:prompt-markdown")
include(":prompt:prompt-model")
include(":prompt:prompt-processor")
include(":prompt:prompt-structure")
include(":prompt:prompt-tokenizer")
include(":prompt:prompt-xml")

include(":embeddings:embeddings-base")
include(":embeddings:embeddings-llm")

include(":rag:rag-base")
include(":rag:rag-vector")

include(":a2a:a2a-core")
include(":a2a:a2a-server")
include(":a2a:a2a-client")
include(":a2a:a2a-test")
include(":a2a:a2a-transport:a2a-transport-core-jsonrpc")
include(":a2a:a2a-transport:a2a-transport-server-jsonrpc-http")
include(":a2a:a2a-transport:a2a-transport-client-jsonrpc-http")
include(":a2a:test-tck:a2a-test-server-tck")

include(":a2a-v0_3:a2a-v0_3-core")
include(":a2a-v0_3:a2a-v0_3-server")
include(":a2a-v0_3:a2a-v0_3-client")
include(":a2a-v0_3:a2a-v0_3-test")
include(":a2a-v0_3:a2a-v0_3-transport:a2a-v0_3-transport-core-jsonrpc")
include(":a2a-v0_3:a2a-v0_3-transport:a2a-v0_3-transport-server-jsonrpc-http")
include(":a2a-v0_3:a2a-v0_3-transport:a2a-v0_3-transport-client-jsonrpc-http")
include(":a2a-v0_3:test-tck:a2a-v0_3-test-server-tck")
include(":a2a-v0_3:agents-features-a2a-v0_3-core")
include(":a2a-v0_3:agents-features-a2a-v0_3-server")
include(":a2a-v0_3:agents-features-a2a-v0_3-client")

include(":http-client:http-client-core")
include(":http-client:http-client-test")
include(":http-client:http-client-ktor")
include(":http-client:http-client-okhttp")
include(":http-client:http-client-java")
include(":http-client:http-client-spring-webclient")

include(":serialization:serialization-core")
include(":serialization:serialization-test")
include(":serialization:serialization-jackson")

include(":koog-spring-boot-starter")

include(":koog-spring-ai:koog-spring-ai-common")
include(":koog-spring-ai:koog-spring-ai-starter-model-chat")
include(":koog-spring-ai:koog-spring-ai-starter-model-embedding")
include(":koog-spring-ai:koog-spring-ai-starter-chat-memory")
include(":koog-spring-ai:koog-spring-ai-starter-vector-store")

include(":koog-spring-ai-v2:koog-spring-ai-v2-common")
include(":koog-spring-ai-v2:koog-spring-ai-v2-starter-model-chat")
include(":koog-spring-ai-v2:koog-spring-ai-v2-starter-model-embedding")
include(":koog-spring-ai-v2:koog-spring-ai-v2-starter-chat-memory")
include(":koog-spring-ai-v2:koog-spring-ai-v2-starter-vector-store")

include(":koog-bedrock-agentcore-runtime")

include(":koog-ktor")
include(":docs")

include(":test-utils")
include(":utils")

include(":agents:agents-planner")

include("agents:agents-cli")

include(":skills")
