package ai.koog.a2a.model

import ai.koog.a2a.serialization.OAuthFlowSerializer
import ai.koog.a2a.serialization.SecuritySchemeSerializer
import ai.koog.a2a.validation.hasMajorVersion
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlin.jvm.JvmInline

/**
 * The [AgentCard] is a self-describing manifest for an agent. It provides essential metadata including the agent's
 * identity, capabilities, skills, supported communication methods, and security requirements.
 *
 * @property name A human-readable name for the agent. Examples: ["Recipe Agent"].
 * @property description A human-readable description of the agent, assisting users and other agents in understanding
 * its purpose.
 * @property supportedInterfaces A list of supported interfaces (transport and URL combinations). The first entry is
 * preferred.
 *
 *   Best practices:
 *   - SHOULD include all supported transports.
 *   - MAY reuse URLs if multiple transports are available at the same endpoint.
 *   - MUST accurately declare the protocol binding and protocol version available at each URL.
 *
 *   Clients can select any interface from this list based on their transport capabilities and preferences, enabling
 *   transport negotiation and fallback scenarios.
 * @property iconUrl An optional URL to an icon for the agent.
 * @property provider Information about the agent's service provider.
 * @property version The agent's own version number. The format is defined by the provider. Examples: ["1.0.0"].
 * @property documentationUrl An optional URL to the agent's documentation.
 * @property capabilities A declaration of optional capabilities supported by the agent.
 * @property securitySchemes A declaration of the security schemes available to authorize requests. The key is the
 * scheme name. Follows the OpenAPI Security Scheme Object.
 * @property securityRequirements A list of security requirements that apply to all agent interactions. This list can
 * be seen as an OR of ANDs: each [SecurityRequirement] describes one possible set of security schemes that must be
 * present on a request. This allows specifying, for example, "callers must either use OAuth OR an API Key AND mTLS."
 * @property defaultInputModes Default set of supported input MIME types for all skills, which can be overridden on a
 * per-skill basis.
 * @property defaultOutputModes Default set of supported output MIME types for all skills, which can be overridden on
 * a per-skill basis.
 * @property skills The set of skills, or distinct capabilities, that the agent can perform.
 * @property signatures JSON Web Signatures computed for this [AgentCard].
 */
@Serializable
public data class AgentCard(
    public val name: String,
    public val description: String,
    public val supportedInterfaces: List<AgentInterface>,
    public val version: String,
    public val defaultInputModes: List<String>,
    public val defaultOutputModes: List<String>,
    public val skills: List<AgentSkill>,
    public val iconUrl: String? = null,
    public val provider: AgentProvider? = null,
    public val documentationUrl: String? = null,
    public val capabilities: AgentCapabilities,
    public val securitySchemes: SecuritySchemes? = null,
    public val securityRequirements: List<SecurityRequirement>? = null,
    public val signatures: List<AgentCardSignature>? = null
) {
    /**
     * Selects the interface a client should use, as described in
     * [Agent Interface Selection](https://a2a-protocol.org/v1.0.1/specification/#832-client-protocol-selection):
     * the first entry of [supportedInterfaces] whose [AgentInterface.protocolBinding] is in [bindings] and whose
     * [AgentInterface.protocolVersion] has major version 1, so entries for other protocol versions, e.g. `0.3`, are
     * skipped.
     *
     * The result is the pair of URL and tenant to use together: pass it to a client transport.
     *
     * @param bindings The protocol bindings the caller supports. JSON-RPC by default.
     * @return The selected interface, or `null` if no entry matches.
     */
    public fun selectInterface(
        bindings: Collection<TransportProtocol> = listOf(TransportProtocol.JSONRPC)
    ): AgentInterface? = supportedInterfaces.firstOrNull {
        it.protocolBinding in bindings && hasMajorVersion(it.protocolVersion, major = 1)
    }
}

/**
 * The transport protocol for an agent.
 */
@JvmInline
@Serializable
public value class TransportProtocol(public val value: String) {
    /**
     * List of known transport protocols.
     */
    public companion object {
        /**
         * JSON-RPC protocol.
         */
        public val JSONRPC: TransportProtocol = TransportProtocol("JSONRPC")

        /**
         * HTTP+JSON protocol.
         */
        public val HTTP_JSON: TransportProtocol = TransportProtocol("HTTP+JSON")

        /**
         * GRPC protocol.
         */
        public val GRPC: TransportProtocol = TransportProtocol("GRPC")
    }
}

/**
 * Declares a combination of a target URL and a transport protocol for interacting with the agent.
 * This allows agents to expose the same functionality over multiple transport mechanisms.
 *
 * @property url The URL where this interface is available. Must be a valid absolute HTTPS URL in production.
 * Examples: ["https://api.example.com/a2a/v1", "https://grpc.example.com/a2a", "https://rest.example.com/v1"].
 * @property protocolBinding The transport protocol supported at this URL. Examples: ["JSONRPC", "GRPC", "HTTP+JSON"].
 * @property protocolVersion The version of the A2A protocol this interface exposes: the latest supported minor version
 * per major version. Examples: ["0.3", "1.0"].
 * @property tenant An opaque string used for routing requests to a specific agent or tenant when multiple agents are
 * served behind a single A2A endpoint. When set, clients MUST include this value in the `tenant` field of all request
 * messages sent to this interface. The server is responsible for interpreting the value and routing requests
 * accordingly; the protocol does not define its format or semantics.
 */
@Serializable
public data class AgentInterface(
    public val url: String,
    public val protocolBinding: TransportProtocol,
    public val protocolVersion: String,
    public val tenant: String? = null,
)

/**
 * Represents the service provider of an agent.
 *
 * @property organization The name of the agent provider's organization.
 * @property url A URL for the agent provider's website or relevant documentation.
 */
@Serializable
public data class AgentProvider(
    public val organization: String,
    public val url: String
)

/**
 * Defines optional capabilities supported by an agent.
 *
 * @property streaming Indicates if the agent supports Server-Sent Events (SSE) for streaming responses.
 * @property pushNotifications Indicates if the agent supports sending push notifications for asynchronous task updates.
 * @property extendedAgentCard Indicates if the agent supports providing an extended agent card when authenticated.
 * @property extensions A list of protocol extensions supported by the agent.
 */
@Serializable
public data class AgentCapabilities(
    public val streaming: Boolean? = null,
    public val pushNotifications: Boolean? = null,
    public val extensions: List<AgentExtension>? = null,
    public val extendedAgentCard: Boolean? = null,
)

/**
 * A declaration of a protocol extension supported by an Agent.
 *
 * @property uri The unique URI identifying the extension.
 * @property description A human-readable description of how this agent uses the extension.
 * @property required If true, the client must understand and comply with the extension's requirements to interact with the agent.
 * @property params Optional, extension-specific configuration parameters.
 */
@Serializable
public data class AgentExtension(
    public val uri: String? = null,
    public val description: String? = null,
    public val required: Boolean? = null,
    public val params: Map<String, JsonElement>? = null
)

/**
 * A declaration of the security schemes available to authorize requests. The key is the scheme name. The value is the
 * declaration of the security scheme object, which follows the OpenAPI Security Scheme Object.
 */
public typealias SecuritySchemes = Map<String, SecurityScheme>

/**
 * A list of strings. Used as the value of [SecurityRequirement.schemes], where it holds the required scopes.
 *
 * @property list The individual string values.
 */
@Serializable
public data class StringList(
    public val list: List<String> = emptyList(),
)

/**
 * A set of security schemes that must be satisfied together (a logical AND).
 *
 * For example, `{"apiKey": [], "mtls": []}` requires both an API key and mTLS.
 *
 * @property schemes A map of security scheme names (keys of [AgentCard.securitySchemes]) to the required scopes.
 */
@Serializable
public data class SecurityRequirement(
    public val schemes: Map<String, StringList> = emptyMap(),
)

/**
 * Defines a security scheme that can be used to secure an agent's endpoints.
 * This is a discriminated union type based on the OpenAPI Security Scheme Object.
 *
 * @see [OpenAPI Security Scheme Object](https://swagger.io/specification/#security-scheme-object)
 */
@Serializable(with = SecuritySchemeSerializer::class)
public sealed interface SecurityScheme

/**
 * Defines a security scheme using an API key.
 *
 * @property description An optional description for the security scheme.
 * @property location The location of the API key.
 * @property name The name of the header, query, or cookie parameter to be used.
 */
@Serializable
public data class APIKeySecurityScheme(
    public val location: In,
    public val name: String,
    public val description: String? = null,
) : SecurityScheme {
    @Suppress("MissingKDocForPublicAPI")
    public companion object {
        public const val KIND: String = "apiKeySecurityScheme"
    }
}

/**
 * The location of the API key.
 */
@Suppress("MissingKDocForPublicAPI")
@Serializable
public enum class In {
    @SerialName("cookie")
    Cookie,

    @SerialName("header")
    Header,

    @SerialName("query")
    Query
}

/**
 * Defines a security scheme using HTTP authentication.
 *
 * @property scheme The name of the HTTP Authentication scheme to be used in the Authorization header,
 *   as defined in RFC7235 (e.g., "Bearer"). This value should be registered in the IANA Authentication Scheme registry.
 * @property bearerFormat A hint to the client to identify how the bearer token is formatted (e.g., "JWT").
 *   This is primarily for documentation purposes.
 * @property description An optional description for the security scheme.
 */
@Serializable
public data class HTTPAuthSecurityScheme(
    public val scheme: String,
    public val bearerFormat: String? = null,
    public val description: String? = null,
) : SecurityScheme {
    @Suppress("MissingKDocForPublicAPI")
    public companion object {
        public const val KIND: String = "httpAuthSecurityScheme"
    }
}

/**
 * Defines a security scheme using OAuth 2.0.
 *
 * @property flows An object containing configuration information for the supported OAuth 2.0 flows.
 * @property oauth2MetadataUrl URL to the oauth2 authorization server metadata
 *   [RFC8414](https://datatracker.ietf.org/doc/html/rfc8414). TLS is required.
 * @property description An optional description for the security scheme.
 */
@Serializable
public data class OAuth2SecurityScheme(
    public val flows: OAuthFlow,
    public val oauth2MetadataUrl: String? = null,
    public val description: String? = null,
) : SecurityScheme {
    @Suppress("MissingKDocForPublicAPI")
    public companion object {
        public const val KIND: String = "oauth2SecurityScheme"
    }
}

/**
 * Common interface for OAuth 2.0 flows.
 */
@Serializable(with = OAuthFlowSerializer::class)
public sealed interface OAuthFlow {
    /**
     * The available scopes for the OAuth2 security scheme. A map between the scope name and a short description for it.
     */
    public val scopes: Map<String, String>

    /**
     * The URL to be used for obtaining refresh tokens. This MUST be a URL and use TLS.
     */
    public val refreshUrl: String?
}

/**
 * Defines configuration details for the OAuth 2.0 Authorization Code flow.
 *
 * @property authorizationUrl The authorization URL to be used for this flow. This MUST be a URL and use TLS.
 * @property tokenUrl The token URL to be used for this flow. This MUST be a URL and use TLS.
 * @property scopes The available scopes for this flow. May be missing on the wire when empty (a ProtoJSON encoder omits
 * an empty map), but is always emitted.
 * @property pkceRequired Indicates if PKCE (RFC 7636) is required for this flow.
 */
@Serializable
public data class AuthorizationCodeOAuthFlow(
    public val authorizationUrl: String,
    public val tokenUrl: String,
    @EncodeDefault
    override val scopes: Map<String, String> = emptyMap(),
    override val refreshUrl: String? = null,
    public val pkceRequired: Boolean? = null,
) : OAuthFlow {
    @Suppress("MissingKDocForPublicAPI")
    public companion object {
        public const val KIND: String = "authorizationCode"
    }
}

/**
 * Defines configuration details for the OAuth 2.0 Client Credentials flow.
 *
 * @property tokenUrl The token URL to be used for this flow. This MUST be a URL.
 * @property scopes The available scopes for this flow. May be missing on the wire when empty (a ProtoJSON encoder omits
 * an empty map), but is always emitted.
 */
@Serializable
public data class ClientCredentialsOAuthFlow(
    public val tokenUrl: String,
    @EncodeDefault
    override val scopes: Map<String, String> = emptyMap(),
    override val refreshUrl: String? = null
) : OAuthFlow {
    @Suppress("MissingKDocForPublicAPI")
    public companion object {
        public const val KIND: String = "clientCredentials"
    }
}

/**
 * Defines configuration details for the OAuth 2.0 Implicit flow.
 *
 * @property authorizationUrl The authorization URL to be used for this flow. This MUST be a URL.
 */
@Deprecated("Deprecated in A2A 1.0. Use Authorization Code + PKCE instead")
@Serializable
public data class ImplicitOAuthFlow(
    public val authorizationUrl: String? = null,
    override val scopes: Map<String, String> = emptyMap(),
    override val refreshUrl: String? = null
) : OAuthFlow {
    @Suppress("MissingKDocForPublicAPI")
    public companion object {
        public const val KIND: String = "implicit"
    }
}

/**
 * Defines configuration details for the OAuth 2.0 Resource Owner Password flow.
 *
 * @property tokenUrl The token URL to be used for this flow. This MUST be a URL.
 */
@Deprecated("Deprecated in A2A 1.0. Use Authorization Code + PKCE instead")
@Serializable
public data class PasswordOAuthFlow(
    public val tokenUrl: String? = null,
    override val scopes: Map<String, String> = emptyMap(),
    override val refreshUrl: String? = null
) : OAuthFlow {
    @Suppress("MissingKDocForPublicAPI")
    public companion object {
        public const val KIND: String = "password"
    }
}

/**
 * Defines configuration details for the OAuth 2.0 Device Code flow (RFC 8628).
 * This flow is designed for input-constrained devices such as IoT devices,
 * and CLI tools where the user authenticates on a separate device.
 *
 * @property deviceAuthorizationUrl The device authorization endpoint URL.
 * @property tokenUrl The token URL to be used for this flow.
 * @property scopes The available scopes for this flow. May be missing on the wire when empty (a ProtoJSON encoder omits
 * an empty map), but is always emitted.
 */
@Serializable
public data class DeviceCodeOAuthFlow(
    public val deviceAuthorizationUrl: String,
    public val tokenUrl: String,
    @EncodeDefault
    override val scopes: Map<String, String> = emptyMap(),
    override val refreshUrl: String? = null,
) : OAuthFlow {
    @Suppress("MissingKDocForPublicAPI")
    public companion object {
        public const val KIND: String = "deviceCode"
    }
}

/**
 * Defines a security scheme using OpenID Connect.
 *
 * @property openIdConnectUrl The OpenID Connect Discovery URL for the OIDC provider's metadata.
 * @property description An optional description for the security scheme.
 */
@Serializable
public data class OpenIdConnectSecurityScheme(
    public val openIdConnectUrl: String,
    public val description: String? = null,
) : SecurityScheme {
    @Suppress("MissingKDocForPublicAPI")
    public companion object {
        public const val KIND: String = "openIdConnectSecurityScheme"
    }
}

/**
 * Defines a security scheme using mTLS authentication.
 *
 * @property description An optional description for the security scheme.
 */
@Serializable
public data class MutualTlsSecurityScheme(
    public val description: String? = null,
) : SecurityScheme {
    @Suppress("MissingKDocForPublicAPI")
    public companion object {
        public const val KIND: String = "mtlsSecurityScheme"
    }
}

/**
 * Represents a distinct capability or function that an agent can perform.
 *
 * @property id A unique identifier for the agent's skill.
 * @property name A human-readable name for the skill.
 * @property description A detailed description of the skill, intended to help clients or users understand its purpose
 * and functionality.
 * @property tags A set of keywords describing the skill's capabilities. Examples: ["cooking", "customer support",
 * "billing"].
 * @property examples Example prompts or scenarios that this skill can handle. Provides a hint to the client on how to
 * use the skill. Examples: ["I need a recipe for bread"].
 * @property inputModes The set of supported input MIME types for this skill, overriding the agent's defaults.
 * @property outputModes The set of supported output MIME types for this skill, overriding the agent's defaults.
 * @property securityRequirements Security requirements necessary for the agent to leverage this skill. As in
 * [AgentCard.securityRequirements], this list represents a logical OR of [SecurityRequirement]s. Each one is a set of
 * security schemes that must be used together (a logical AND).
 */
@Serializable
public data class AgentSkill(
    public val id: String,
    public val name: String,
    public val description: String,
    public val tags: List<String>,
    public val examples: List<String>? = null,
    public val inputModes: List<String>? = null,
    public val outputModes: List<String>? = null,
    public val securityRequirements: List<SecurityRequirement>? = null
)

/**
 * A JWS signature of an [AgentCard], following the JSON format of an RFC 7515 JSON Web Signature (JWS).
 *
 * @property protected The protected JWS header for the signature. This is a Base64url-encoded JSON object, as per RFC 7515.
 * @property signature The computed signature, Base64url-encoded.
 * @property header The unprotected JWS header values.
 */
@Serializable
public data class AgentCardSignature(
    @SerialName("protected")
    public val `protected`: String,
    public val signature: String,
    public val header: Map<String, JsonElement>? = null
)
