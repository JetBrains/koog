package ai.koog.a2a.transport

/**
 * Typed key for [ServerCallContext.state] and [ClientCallContext.state]. The type parameter is the type of the value
 * stored under the key.
 */
public data class StateKey<@Suppress("unused") T>(public val name: String) {
    override fun toString(): String = "${super.toString()}(name=$name)"
}
