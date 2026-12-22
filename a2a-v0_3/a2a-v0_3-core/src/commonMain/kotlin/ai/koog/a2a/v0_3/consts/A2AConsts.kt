package ai.koog.a2a.v0_3.consts

/**
 * Some common global A2A constants.
 */
@Deprecated("The Koog A2A 0.3 SDK is deprecated. Migrate to the A2A 1.0 SDK in ai.koog.a2a.")
public object A2AConsts {
    /**
     * The well-known agent card URL following RFC 8615.
     *
     * More info: https://a2a-protocol.org/latest/specification/#53-recommended-location
     */
    public const val AGENT_CARD_WELL_KNOWN_PATH: String = "/.well-known/agent-card.json"
}
