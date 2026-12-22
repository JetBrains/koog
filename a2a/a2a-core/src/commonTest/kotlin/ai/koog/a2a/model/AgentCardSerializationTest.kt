package ai.koog.a2a.model

import ai.koog.a2a.serialization.A2AJson
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals

class AgentCardSerializationTest {
    @Suppress("PrivatePropertyName")
    private val TestJson = Json(from = A2AJson) { prettyPrint = true }

    @Test
    fun testMinimalAgentCardSerialization() {
        val agentCard = AgentCard(
            name = "Test Agent",
            description = "A test agent",
            supportedInterfaces = listOf(
                AgentInterface(
                    url = "https://api.example.com/a2a",
                    protocolBinding = TransportProtocol.JSONRPC,
                    protocolVersion = "1.0"
                )
            ),
            version = "1.0.0",
            capabilities = AgentCapabilities(),
            defaultInputModes = listOf("text/plain"),
            defaultOutputModes = listOf("text/plain"),
            skills = listOf(
                AgentSkill(
                    id = "test-skill",
                    name = "Test Skill",
                    description = "A test skill",
                    tags = listOf("test")
                )
            )
        )

        //language=JSON
        val expectedJson = """
            {
                "name": "Test Agent",
                "description": "A test agent",
                "supportedInterfaces": [
                    {
                        "url": "https://api.example.com/a2a",
                        "protocolBinding": "JSONRPC",
                        "protocolVersion": "1.0"
                    }
                ],
                "version": "1.0.0",
                "defaultInputModes": [
                    "text/plain"
                ],
                "defaultOutputModes": [
                    "text/plain"
                ],
                "skills": [
                    {
                        "id": "test-skill",
                        "name": "Test Skill",
                        "description": "A test skill",
                        "tags": [
                            "test"
                        ]
                    }
                ],
                "capabilities": {}
            }
        """.trimIndent()

        val actualJson = TestJson.encodeToString(agentCard)
        assertEquals(expectedJson, actualJson)

        val deserializedCard = TestJson.decodeFromString<AgentCard>(actualJson)
        assertEquals(agentCard, deserializedCard)
    }

    @Test
    fun testFullAgentCardSerialization() {
        val agentCard = AgentCard(
            name = "GeoSpatial Route Planner Agent",
            description = "Provides advanced route planning, traffic analysis, and custom map generation services. This agent can calculate optimal routes, estimate travel times considering real-time traffic, and create personalized maps with points of interest.",
            supportedInterfaces = listOf(
                AgentInterface(
                    url = "https://georoute-agent.example.com/a2a/v1",
                    protocolBinding = TransportProtocol.JSONRPC,
                    protocolVersion = "1.0"
                ),
                AgentInterface(
                    url = "https://georoute-agent.example.com/a2a/grpc",
                    protocolBinding = TransportProtocol.GRPC,
                    protocolVersion = "1.0"
                ),
                AgentInterface(
                    url = "https://georoute-agent.example.com/a2a/json",
                    protocolBinding = TransportProtocol.HTTP_JSON,
                    protocolVersion = "1.0"
                )
            ),
            provider = AgentProvider(
                organization = "Example Geo Services Inc.",
                url = "https://www.examplegeoservices.com"
            ),
            iconUrl = "https://georoute-agent.example.com/icon.png",
            version = "1.2.0",
            documentationUrl = "https://docs.examplegeoservices.com/georoute-agent/api",
            capabilities = AgentCapabilities(
                streaming = true,
                pushNotifications = true,
                extendedAgentCard = true
            ),
            securitySchemes = mapOf(
                "google" to OpenIdConnectSecurityScheme(
                    openIdConnectUrl = "https://accounts.google.com/.well-known/openid-configuration"
                )
            ),
            securityRequirements = listOf(
                SecurityRequirement(
                    schemes = mapOf("google" to StringList(listOf("openid", "profile", "email")))
                )
            ),
            defaultInputModes = listOf("application/json", "text/plain"),
            defaultOutputModes = listOf("application/json", "image/png"),
            skills = listOf(
                AgentSkill(
                    id = "route-optimizer-traffic",
                    name = "Traffic-Aware Route Optimizer",
                    description = "Calculates the optimal driving route between two or more locations, taking into account real-time traffic conditions, road closures, and user preferences (e.g., avoid tolls, prefer highways).",
                    tags = listOf("maps", "routing", "navigation", "directions", "traffic"),
                    examples = listOf(
                        "Plan a route from '1600 Amphitheatre Parkway, Mountain View, CA' to 'San Francisco International Airport' avoiding tolls.",
                        "{\"origin\": {\"lat\": 37.422, \"lng\": -122.084}, \"destination\": {\"lat\": 37.7749, \"lng\": -122.4194}, \"preferences\": [\"avoid_ferries\"]}"
                    ),
                    inputModes = listOf("application/json", "text/plain"),
                    outputModes = listOf(
                        "application/json",
                        "application/vnd.geo+json",
                        "text/html"
                    )
                ),
                AgentSkill(
                    id = "custom-map-generator",
                    name = "Personalized Map Generator",
                    description = "Creates custom map images or interactive map views based on user-defined points of interest, routes, and style preferences. Can overlay data layers.",
                    tags = listOf("maps", "customization", "visualization", "cartography"),
                    examples = listOf(
                        "Generate a map of my upcoming road trip with all planned stops highlighted.",
                        "Show me a map visualizing all coffee shops within a 1-mile radius of my current location."
                    ),
                    inputModes = listOf("application/json"),
                    outputModes = listOf(
                        "image/png",
                        "image/jpeg",
                        "application/json",
                        "text/html"
                    )
                )
            ),
            signatures = listOf(
                AgentCardSignature(
                    `protected` = "eyJhbGciOiJFUzI1NiIsInR5cCI6IkpPU0UiLCJraWQiOiJrZXktMSIsImprdSI6Imh0dHBzOi8vZXhhbXBsZS5jb20vYWdlbnQvandrcy5qc29uIn0",
                    signature = "QFdkNLNszlGj3z3u0YQGt_T9LixY3qtdQpZmsTdDHDe3fXV9y9-B3m2-XgCpzuhiLt8E0tV6HXoZKHv4GtHgKQ"
                )
            )
        )

        //language=JSON
        val expectedJson = """
        {
            "name": "GeoSpatial Route Planner Agent",
            "description": "Provides advanced route planning, traffic analysis, and custom map generation services. This agent can calculate optimal routes, estimate travel times considering real-time traffic, and create personalized maps with points of interest.",
            "supportedInterfaces": [
                {
                    "url": "https://georoute-agent.example.com/a2a/v1",
                    "protocolBinding": "JSONRPC",
                    "protocolVersion": "1.0"
                },
                {
                    "url": "https://georoute-agent.example.com/a2a/grpc",
                    "protocolBinding": "GRPC",
                    "protocolVersion": "1.0"
                },
                {
                    "url": "https://georoute-agent.example.com/a2a/json",
                    "protocolBinding": "HTTP+JSON",
                    "protocolVersion": "1.0"
                }
            ],
            "version": "1.2.0",
            "defaultInputModes": [
                "application/json",
                "text/plain"
            ],
            "defaultOutputModes": [
                "application/json",
                "image/png"
            ],
            "skills": [
                {
                    "id": "route-optimizer-traffic",
                    "name": "Traffic-Aware Route Optimizer",
                    "description": "Calculates the optimal driving route between two or more locations, taking into account real-time traffic conditions, road closures, and user preferences (e.g., avoid tolls, prefer highways).",
                    "tags": [
                        "maps",
                        "routing",
                        "navigation",
                        "directions",
                        "traffic"
                    ],
                    "examples": [
                        "Plan a route from '1600 Amphitheatre Parkway, Mountain View, CA' to 'San Francisco International Airport' avoiding tolls.",
                        "{\"origin\": {\"lat\": 37.422, \"lng\": -122.084}, \"destination\": {\"lat\": 37.7749, \"lng\": -122.4194}, \"preferences\": [\"avoid_ferries\"]}"
                    ],
                    "inputModes": [
                        "application/json",
                        "text/plain"
                    ],
                    "outputModes": [
                        "application/json",
                        "application/vnd.geo+json",
                        "text/html"
                    ]
                },
                {
                    "id": "custom-map-generator",
                    "name": "Personalized Map Generator",
                    "description": "Creates custom map images or interactive map views based on user-defined points of interest, routes, and style preferences. Can overlay data layers.",
                    "tags": [
                        "maps",
                        "customization",
                        "visualization",
                        "cartography"
                    ],
                    "examples": [
                        "Generate a map of my upcoming road trip with all planned stops highlighted.",
                        "Show me a map visualizing all coffee shops within a 1-mile radius of my current location."
                    ],
                    "inputModes": [
                        "application/json"
                    ],
                    "outputModes": [
                        "image/png",
                        "image/jpeg",
                        "application/json",
                        "text/html"
                    ]
                }
            ],
            "iconUrl": "https://georoute-agent.example.com/icon.png",
            "provider": {
                "organization": "Example Geo Services Inc.",
                "url": "https://www.examplegeoservices.com"
            },
            "documentationUrl": "https://docs.examplegeoservices.com/georoute-agent/api",
            "capabilities": {
                "streaming": true,
                "pushNotifications": true,
                "extendedAgentCard": true
            },
            "securitySchemes": {
                "google": {
                    "openIdConnectSecurityScheme": {
                        "openIdConnectUrl": "https://accounts.google.com/.well-known/openid-configuration"
                    }
                }
            },
            "securityRequirements": [
                {
                    "schemes": {
                        "google": {
                            "list": [
                                "openid",
                                "profile",
                                "email"
                            ]
                        }
                    }
                }
            ],
            "signatures": [
                {
                    "protected": "eyJhbGciOiJFUzI1NiIsInR5cCI6IkpPU0UiLCJraWQiOiJrZXktMSIsImprdSI6Imh0dHBzOi8vZXhhbXBsZS5jb20vYWdlbnQvandrcy5qc29uIn0",
                    "signature": "QFdkNLNszlGj3z3u0YQGt_T9LixY3qtdQpZmsTdDHDe3fXV9y9-B3m2-XgCpzuhiLt8E0tV6HXoZKHv4GtHgKQ"
                }
            ]
        }
        """.trimIndent()

        val actualJson = TestJson.encodeToString(agentCard)
        assertEquals(expectedJson, actualJson)

        val deserializedCard = TestJson.decodeFromString<AgentCard>(actualJson)
        assertEquals(agentCard, deserializedCard)
    }

    @Test
    fun testAgentCardWithOmittedEmptyFields() {
        // ProtoJSON omits empty lists and unset messages, so these keys may be missing on the wire.
        val withoutKeys =
            """{"name":"Test Agent","description":"A test agent","version":"1.0.0"}"""
        val expectedCard = AgentCard(
            name = "Test Agent",
            description = "A test agent",
            supportedInterfaces = emptyList(),
            version = "1.0.0",
            defaultInputModes = emptyList(),
            defaultOutputModes = emptyList(),
            skills = emptyList(),
            capabilities = AgentCapabilities()
        )
        assertEquals(expectedCard, A2AJson.decodeFromString<AgentCard>(withoutKeys))

        assertEquals(
            """{"name":"Test Agent","description":"A test agent","supportedInterfaces":[],"version":"1.0.0",""" +
                """"defaultInputModes":[],"defaultOutputModes":[],"skills":[],"capabilities":{}}""",
            A2AJson.encodeToString(expectedCard)
        )
    }

    @Test
    fun testAgentSkillWithOmittedTags() {
        val withoutTags = """{"id":"test-skill","name":"Test Skill","description":"A test skill"}"""
        val expectedSkill = AgentSkill(
            id = "test-skill",
            name = "Test Skill",
            description = "A test skill",
            tags = emptyList()
        )
        assertEquals(expectedSkill, A2AJson.decodeFromString<AgentSkill>(withoutTags))

        assertEquals(
            """{"id":"test-skill","name":"Test Skill","description":"A test skill","tags":[]}""",
            A2AJson.encodeToString(expectedSkill)
        )
    }

    @Test
    fun testTransportProtocolSerialization() {
        val jsonRpc = TransportProtocol.JSONRPC
        val httpJson = TransportProtocol.HTTP_JSON
        val grpc = TransportProtocol.GRPC
        val custom = TransportProtocol("CUSTOM")

        assertEquals("\"JSONRPC\"", TestJson.encodeToString(jsonRpc))
        assertEquals("\"HTTP+JSON\"", TestJson.encodeToString(httpJson))
        assertEquals("\"GRPC\"", TestJson.encodeToString(grpc))
        assertEquals("\"CUSTOM\"", TestJson.encodeToString(custom))

        assertEquals(jsonRpc, TestJson.decodeFromString("\"JSONRPC\""))
        assertEquals(httpJson, TestJson.decodeFromString("\"HTTP+JSON\""))
        assertEquals(grpc, TestJson.decodeFromString("\"GRPC\""))
        assertEquals(custom, TestJson.decodeFromString("\"CUSTOM\""))
    }

    @Test
    fun testSecuritySchemeSerialization() {
        // API Key Security Scheme
        val apiKeyScheme = APIKeySecurityScheme(
            location = In.Header,
            name = "Authorization",
            description = "Bearer token"
        )
        //language=JSON
        val apiKeyJson = """
            {
                "apiKeySecurityScheme": {
                    "location": "header",
                    "name": "Authorization",
                    "description": "Bearer token"
                }
            }
        """.trimIndent()
        assertEquals(apiKeyJson, TestJson.encodeToString<SecurityScheme>(apiKeyScheme))

        // HTTP Auth Security Scheme
        val httpScheme = HTTPAuthSecurityScheme(
            scheme = "Bearer",
            bearerFormat = "JWT",
            description = "JWT Bearer token"
        )
        //language=JSON
        val httpJson = """
            {
                "httpAuthSecurityScheme": {
                    "scheme": "Bearer",
                    "bearerFormat": "JWT",
                    "description": "JWT Bearer token"
                }
            }
        """.trimIndent()
        assertEquals(httpJson, TestJson.encodeToString<SecurityScheme>(httpScheme))

        // OAuth2 Security Scheme
        val oauth2Scheme = OAuth2SecurityScheme(
            flows = AuthorizationCodeOAuthFlow(
                authorizationUrl = "https://auth.example.com/oauth/authorize",
                tokenUrl = "https://auth.example.com/oauth/token",
                scopes = mapOf("read" to "Read access", "write" to "Write access")
            ),
            description = "OAuth2 with authorization code flow"
        )
        //language=JSON
        val expectedOAuth2Json = """
            {
                "oauth2SecurityScheme": {
                    "flows": {
                        "authorizationCode": {
                            "authorizationUrl": "https://auth.example.com/oauth/authorize",
                            "tokenUrl": "https://auth.example.com/oauth/token",
                            "scopes": {
                                "read": "Read access",
                                "write": "Write access"
                            }
                        }
                    },
                    "description": "OAuth2 with authorization code flow"
                }
            }
        """.trimIndent()

        val oauth2Json = TestJson.encodeToString<SecurityScheme>(oauth2Scheme)
        assertEquals(expectedOAuth2Json, oauth2Json)

        // OpenID Connect Security Scheme
        val oidcScheme = OpenIdConnectSecurityScheme(
            openIdConnectUrl = "https://auth.example.com/.well-known/openid_configuration"
        )
        //language=JSON
        val oidcJson = """
            {
                "openIdConnectSecurityScheme": {
                    "openIdConnectUrl": "https://auth.example.com/.well-known/openid_configuration"
                }
            }
        """.trimIndent()
        assertEquals(oidcJson, TestJson.encodeToString<SecurityScheme>(oidcScheme))

        // Mutual TLS Security Scheme
        val mtlsScheme = MutualTlsSecurityScheme(
            description = "Client certificate authentication"
        )
        //language=JSON
        val mtlsJson = """
            {
                "mtlsSecurityScheme": {
                    "description": "Client certificate authentication"
                }
            }
        """.trimIndent()
        assertEquals(mtlsJson, TestJson.encodeToString<SecurityScheme>(mtlsScheme))

        assertEquals(apiKeyScheme, TestJson.decodeFromString<SecurityScheme>(apiKeyJson))
        assertEquals(httpScheme, TestJson.decodeFromString<SecurityScheme>(httpJson))
        assertEquals(oauth2Scheme, TestJson.decodeFromString<SecurityScheme>(expectedOAuth2Json))
        assertEquals(oidcScheme, TestJson.decodeFromString<SecurityScheme>(oidcJson))
        assertEquals(mtlsScheme, TestJson.decodeFromString<SecurityScheme>(mtlsJson))
    }

    @Suppress("DEPRECATION")
    @Test
    fun testOAuthFlowsSerialization() {
        val flows: List<OAuthFlow> = listOf(
            AuthorizationCodeOAuthFlow(
                authorizationUrl = "https://auth.example.com/oauth/authorize",
                tokenUrl = "https://auth.example.com/oauth/token",
                scopes = mapOf("read" to "Read access"),
                refreshUrl = "https://auth.example.com/oauth/refresh"
            ),
            ClientCredentialsOAuthFlow(
                tokenUrl = "https://auth.example.com/oauth/token",
                scopes = mapOf("admin" to "Admin access")
            ),
            ImplicitOAuthFlow(
                authorizationUrl = "https://auth.example.com/oauth/authorize",
                scopes = mapOf("read" to "Read access")
            ),
            PasswordOAuthFlow(
                tokenUrl = "https://auth.example.com/oauth/token",
                scopes = mapOf("user" to "User access")
            )
        )

        flows.forEach { flow ->
            val json = TestJson.encodeToString<OAuthFlow>(flow)
            val deserialized = TestJson.decodeFromString<OAuthFlow>(json)
            assertEquals(flow, deserialized)
        }
    }

    @Test
    fun testOAuthFlowsWithoutScopes() {
        // ProtoJSON omits an empty map, so a flow without scopes arrives without the key.
        val flows: Map<OAuthFlow, String> = mapOf(
            AuthorizationCodeOAuthFlow(
                authorizationUrl = "https://auth.example.com/authorize",
                tokenUrl = "https://auth.example.com/token"
            ) to """{"authorizationCode":{"authorizationUrl":"https://auth.example.com/authorize","tokenUrl":"https://auth.example.com/token","scopes":{}}}""",
            ClientCredentialsOAuthFlow(
                tokenUrl = "https://auth.example.com/token"
            ) to """{"clientCredentials":{"tokenUrl":"https://auth.example.com/token","scopes":{}}}""",
            DeviceCodeOAuthFlow(
                deviceAuthorizationUrl = "https://auth.example.com/device",
                tokenUrl = "https://auth.example.com/token"
            ) to """{"deviceCode":{"deviceAuthorizationUrl":"https://auth.example.com/device","tokenUrl":"https://auth.example.com/token","scopes":{}}}"""
        )

        flows.forEach { (flow, expectedJson) ->
            val withoutScopes = expectedJson.replace(""","scopes":{}""", "")
            assertEquals(flow, Json.decodeFromString<OAuthFlow>(withoutScopes))
            assertEquals(expectedJson, Json.encodeToString<OAuthFlow>(flow))
        }
    }

    @Test
    fun testAgentCapabilitiesSerialization() {
        // Test default capabilities
        val defaultCapabilities = AgentCapabilities()
        //language=JSON
        val defaultJson = """
            {}
        """.trimIndent()
        assertEquals(defaultJson, TestJson.encodeToString(defaultCapabilities))

        // Test full capabilities
        val fullCapabilities = AgentCapabilities(
            streaming = true,
            pushNotifications = true,
            extendedAgentCard = true,
            extensions = listOf(
                AgentExtension(
                    uri = "https://example.com/ext/v1",
                    description = "Test extension",
                    required = true
                )
            )
        )
        //language=JSON
        val expectedFullJson = """
            {
                "streaming": true,
                "pushNotifications": true,
                "extensions": [
                    {
                        "uri": "https://example.com/ext/v1",
                        "description": "Test extension",
                        "required": true
                    }
                ],
                "extendedAgentCard": true
            }
        """.trimIndent()

        val fullJson = TestJson.encodeToString(fullCapabilities)
        assertEquals(expectedFullJson, fullJson)

        assertEquals(fullCapabilities, TestJson.decodeFromString<AgentCapabilities>(expectedFullJson))
    }

    @Test
    fun testAgentSkillSerialization() {
        val skill = AgentSkill(
            id = "test-skill",
            name = "Test Skill",
            description = "A comprehensive test skill",
            tags = listOf("test", "demo"),
            examples = listOf("How to test?", "Show me a demo"),
            inputModes = listOf("text/plain", "application/json"),
            outputModes = listOf("text/plain"),
            securityRequirements = listOf(
                SecurityRequirement(mapOf("oauth" to StringList(listOf("read", "write")))),
                SecurityRequirement(mapOf("api-key" to StringList()))
            )
        )

        //language=JSON
        val expectedJson = """
            {
                "id": "test-skill",
                "name": "Test Skill",
                "description": "A comprehensive test skill",
                "tags": [
                    "test",
                    "demo"
                ],
                "examples": [
                    "How to test?",
                    "Show me a demo"
                ],
                "inputModes": [
                    "text/plain",
                    "application/json"
                ],
                "outputModes": [
                    "text/plain"
                ],
                "securityRequirements": [
                    {
                        "schemes": {
                            "oauth": {
                                "list": [
                                    "read",
                                    "write"
                                ]
                            }
                        }
                    },
                    {
                        "schemes": {
                            "api-key": {}
                        }
                    }
                ]
            }
        """.trimIndent()

        val json = TestJson.encodeToString(skill)
        assertEquals(expectedJson, json)

        val deserialized = TestJson.decodeFromString<AgentSkill>(json)
        assertEquals(skill, deserialized)
    }

    @Test
    fun testEnumSerialization() {
        assertEquals("\"cookie\"", TestJson.encodeToString(In.Cookie))
        assertEquals("\"header\"", TestJson.encodeToString(In.Header))
        assertEquals("\"query\"", TestJson.encodeToString(In.Query))

        assertEquals(In.Cookie, TestJson.decodeFromString("\"cookie\""))
        assertEquals(In.Header, TestJson.decodeFromString("\"header\""))
        assertEquals(In.Query, TestJson.decodeFromString("\"query\""))
    }

    @Test
    fun testAgentExtensionWithoutUriDecodes() {
        assertEquals(
            AgentExtension(description = "No uri"),
            TestJson.decodeFromString<AgentExtension>("""{"description": "No uri"}""")
        )
    }

    @Suppress("DEPRECATION")
    @Test
    fun testDeprecatedOAuthFlowsWithOmittedFieldsDecode() {
        assertEquals(
            ImplicitOAuthFlow(authorizationUrl = "https://auth.example.com/authorize"),
            TestJson.decodeFromString<OAuthFlow>("""{"implicit": {"authorizationUrl": "https://auth.example.com/authorize"}}""")
        )
        assertEquals(
            PasswordOAuthFlow(tokenUrl = "https://auth.example.com/token"),
            TestJson.decodeFromString<OAuthFlow>("""{"password": {"tokenUrl": "https://auth.example.com/token"}}""")
        )
    }

    @Test
    fun testAgentCardSignatureSerialization() {
        val signature = AgentCardSignature(
            `protected` = "eyJ0eXAiOiJKV1QiLCJhbGciOiJSUzI1NiJ9",
            signature = "signature-data-here",
            header = mapOf("kid" to kotlinx.serialization.json.JsonPrimitive("key-id-123"))
        )

        //language=JSON
        val expectedJson = """
            {
                "protected": "eyJ0eXAiOiJKV1QiLCJhbGciOiJSUzI1NiJ9",
                "signature": "signature-data-here",
                "header": {
                    "kid": "key-id-123"
                }
            }
        """.trimIndent()

        val json = TestJson.encodeToString(signature)
        assertEquals(expectedJson, json)

        val deserialized = TestJson.decodeFromString<AgentCardSignature>(json)
        assertEquals(signature, deserialized)
    }
}
