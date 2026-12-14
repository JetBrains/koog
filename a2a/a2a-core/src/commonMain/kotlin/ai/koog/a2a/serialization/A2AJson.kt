package ai.koog.a2a.serialization

import kotlinx.serialization.json.Json

/**
 * The [Json] configuration for A2A models on the wire, following the ProtoJSON mapping the A2A specification uses.
 *
 * ### Settings
 *
 * - `explicitNulls = false` and `encodeDefaults = false`: unset fields are omitted rather than written as `null` or
 *   as their default, as ProtoJSON omits fields that aren't set.
 * - `ignoreUnknownKeys = true`: fields added by a newer peer are tolerated, as ProtoJSON parsers ignore them.
 *
 * Polymorphic models (parts, events, security schemes) are selected by the content-based serializers of the models
 * themselves, so no class discriminator or serializers module is configured.
 *
 * ### Usage
 *
 * Every Koog A2A component serializes through this instance: the client and server, the JSON-RPC transport, the
 * agent card resolver and the push notification sender.
 *
 * Use it too whenever you serialize A2A models yourself, e.g. in a custom task or push notification config storage,
 * a custom push notification sender, a webhook receiver or an agent card resolver. A default [Json] would fail on
 * unknown keys and write the models in a different shape than other A2A peers expect.
 *
 * To derive a variant, e.g. for pretty printing, use `Json(from = A2AJson) { prettyPrint = true }`.
 */
public val A2AJson: Json = Json {
    explicitNulls = false
    encodeDefaults = false
    ignoreUnknownKeys = true
}
