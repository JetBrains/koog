# Item #12 re-verification: one `A2AJson` and normalizer in core, plus the `RequestHandler` streaming contract

**Sources checked:** Koog `eugenethedev/a2a-1.0` @ `56dfb5af3` (main code and tests, read-only); A2A spec v1.0.1
(local copy `spec-v1.0.1/specification.md`, recorded in review commit `fb6746dae`); a2a-python `main` @ `a8e1276`
(2026-12-14, latest tag `v1.4.1`). The TCK was not needed: nothing here changes wire output.
**Confidence:** high. Every config and call site was read, and `rg` over all a2a modules, Koog `agents-features-a2a-*`
and `examples/` (main code) found no other `Json` instance used for A2A models.

Underlying findings: REVIEW.md:358 (Architecture 3) → INT-ARCH-02 (INT-ARCH.md:103-135, "Now, cheap" items at :128-130),
which merges CORE-02 (CORE.md:57-75), CORE-12 (CORE.md:181-189), CORE-IP-02 (CORE.md:224-230) and TR-JSONRPC-07
(TR-JSONRPC.md:166-171, KDoc for `JSONRPCJson`). Naming: INT-ARCH-08 (INT-ARCH.md:286), D-A4-verify.md:215/240 (the
`JSONRPCJson` rename was left for this item).

## Answer

- The finding still holds at HEAD, but it is less severe than the review suggests:
  - The three configs do **not** produce different wire output today. The push sender's private `Json` has the same
    encode settings as `JSONRPCJson`, and the card route already encodes with `JSONRPCJson`.
  - The one real behavioral divergence is on input: `UrlAgentCardResolver` doesn't use the snake_case normalizer.
    So a snake_case agent card fails there, while the same card decodes through JSON-RPC `GetExtendedAgentCard`.
    Python's resolver accepts it.
  - The remaining cost is structural. `a2a-server` and `a2a-client` can't reach `JSONRPCJson` without depending on the
    JSON-RPC module, so they copy the config.
- Recommendation:
  - Add one public `A2AJson` (top-level `val`) in `a2a-core/.../serialization`, and move `SnakeCaseKeyNormalizer` next
    to it as `@InternalA2AApi public`.
  - Delete `JSONRPCJson` and the two private copies.
  - Let `UrlAgentCardResolver` normalize.
  - Switch the core model tests to `A2AJson`.
  - Cost: about 9 main files and about 16 test files. No wire change.
- The streaming contract is still missing. `RequestHandler` (ServerTransport.kt:45-159) says nothing about streaming,
  and the two `Flow` methods carry a misleading `@throws`.
  - Parts of the contract exist on `A2AServer` (A2AServer.kt:637-663, 766-779), `JsonRpcServerTransport`
    (`:93-95`, `:166-171`) and `ClientTransport` (`:59`, `:102`), but not on the interface a new binding implements.
  - No earlier slice (D-W1..W3, item #3, D-A1) touched it. `git log` of ServerTransport.kt shows only the
    comment-style pass `4110fbfa0`.

## Requirements

| # | Requirement | Tier | Bindings | Citation |
|---|---|---|---|---|
| R1 | JSON serializations use camelCase field names (on output) | MUST | JSON-RPC, HTTP+JSON | spec §5.5, specification.md:1204 |
| R2 | ProtoJSON parsers accept the original proto names as well; Python parses cards and payloads with `ParseDict(…, ignore_unknown_fields=True)` | Implementation evidence; the spec text doesn't say it | all JSON | a2a-python `src/a2a/client/card_resolver.py:35`, `src/a2a/utils/proto_utils.py:90,252` |
| R3 | A streaming message response is either exactly one `Message` and then closes, or begins with the `Task` and closes at a terminal state | MUST, capability:streaming | all | §3.1.2, specification.md:206-210 |
| R4 | SubscribeToTask: the first event is the `Task`; the stream terminates at a terminal state | MUST, capability:streaming | all | §3.1.6, specification.md:309-311 |
| R5 | Stream: first a `Task` or a single `Message`, then updates until a terminal or **interrupted** state, then close | descriptive (REST section) | HTTP+JSON (text), applied to all by Koog | §11.7, specification.md:2973 |
| R6 | Events aren't reordered. Closing one stream doesn't affect others, and the task lifecycle is independent of any stream | MUST | all | §3.5.2, specification.md:681-695 |
| R7 | Streaming unsupported → `UnsupportedOperationError` | MUST | all | §3.3, specification.md:574 |

## 1. Inventory of `Json` instances at HEAD (main code)

| Instance | Where | Visibility | Settings | Users |
|---|---|---|---|---|
| `JSONRPCJson` | `a2a-transport-core-jsonrpc/.../serialization/Serialization.kt:35-39` | `public` top-level `val`, no KDoc (file-level `@Suppress("MissingKDocForPublicAPI")` `:1`) | `explicitNulls=false`, `encodeDefaults=false`, `ignoreUnknownKeys=true`; no naming strategy, no serializers module, no class discriminator (polymorphism is done by core's content-based serializers) | **Server transport:** `JsonRpcServerTransport.kt:328` (params decode, **normalized**), `:350` (result), `:385` (error data), `:435` (raw parse), `:449` (request id). **Client transport:** `JsonRpcClientTransport.kt:90` (params), `:112` (result, **normalized**), `:147` (error data, **not normalized**). **HTTP client:** `HttpJsonRpcClientTransport.kt:129,161,178,193` (envelope). **HTTP server:** `Routes.kt:133,148` (envelope), `:183` (**agent card route**) |
| `SimplePushNotificationSender.json` | `a2a-server/.../notifications/SimplePushNotificationSender.kt:81-84` | `private` (companion) | `explicitNulls=false`, `encodeDefaults=false` (no `ignoreUnknownKeys`, which is irrelevant: encode only) | `:109` encodes `Event` with `EventSerializer` (StreamResponse) |
| `UrlAgentCardResolver.agentCardJson` | `a2a-client/.../AgentCardResolver.kt:96-98` | `private` (companion) | `ignoreUnknownKeys=true` (`explicitNulls` and `encodeDefaults` at their defaults, irrelevant: decode only) | `:78` decodes `AgentCard`, **no normalizer** |
| `A2AFeatureJson` (Koog) | `agents/agents-features/agents-features-a2a-core/.../Serialization.kt:5-7` | `internal` | `prettyPrint=true` | `MessageConverters.kt:144` (pretty-prints the free-form `DataPart.data` into LLM text), `MessageA2AMetadata.kt:35,45` (Koog's own `MessageA2AMetadata`, not an A2A wire type). **Out of scope:** not A2A wire |

Absent: `a2a-test`, the TCK SUT (`test-tck/a2a-test-server-tck`), the in-memory storages and `A2AClient` serialize nothing
themselves (`rg kotlinx.serialization`). No `ContentNegotiation` in a2a main code. Both transports decode manually
(`HttpJsonRpcClientTransport.kt:115-118`, `Routes.kt:44,162`).

### Divergence analysis

| Difference | Wire effect today | Verdict |
|---|---|---|
| Push sender has no `ignoreUnknownKeys` | none (encode only) | harmless duplication |
| Push sender and `JSONRPCJson` encode settings | identical (`explicitNulls=false`, `encodeDefaults=false`). `SimplePushNotificationSenderTest.kt:85,104` pins the body | harmless duplication; can drift (CORE-02 failure scenario) |
| Resolver `explicitNulls=true` on decode | none. Every nullable model property has a `= null` default; no nullable property without a default and none with a non-null default (`rg` over `a2a-core/src/commonMain/.../model`), so the setting is never consulted | harmless |
| Resolver without `SnakeCaseKeyNormalizer` | **real**: `default_input_modes` etc. are ignored as unknown, then reported missing → `A2AClientException`. The same card decodes through JSON-RPC (`JsonRpcClientTransport.kt:112`). Python accepts it (`card_resolver.py:35`) | **bug** (asymmetry, CORE-02) |
| JSON-RPC error `data` decoded without the normalizer (`JsonRpcClientTransport.kt:147`) | a snake_case `field_violations` in `BadRequest` (`ErrorData.kt:65`) fails typed decoding and is kept as `GenericErrorData` (lossless, untyped) | minor gap, optional fix |
| Core tests use ad-hoc configs (`SerializersTest.kt:14`, `ErrorDataSerializationTest.kt:11`, `RequestsSerializationTest.kt:10`, `AgentCardSerializationTest.kt:9`, `PartsSerializationTest.kt:16`, `TaskSerializationTest.kt:11`, `EventsSerializationTest.kt:11`, `ResponsesSerializationTest.kt:8`; none sets `explicitNulls=false`) | tests don't exercise the production config | test gap (CORE-02) |
| `A2AFeatureJson` | not A2A wire | intentional, leave it |

### Where the normalizer lives and what bypasses it

- Location: `a2a-transport-core-jsonrpc/.../serialization/SnakeCaseKeyNormalizer.kt:19`, `internal`. Applied only to
  JSON-RPC `params` on the server (`JsonRpcServerTransport.kt:328`) and `result` on the client
  (`JsonRpcClientTransport.kt:112`). Its KDoc (`:16-17`) calls it "a transport quirk".
- Bypassing inputs:
  1. agent card resolution (`AgentCardResolver.kt:78`);
  2. JSON-RPC error `data` (`JsonRpcClientTransport.kt:147`);
  3. push webhook bodies: Koog only sends them and has no receiver, so this is n/a in the SDK. A user-written receiver
     can't reach the normalizer at all, because it is `internal`;
  4. anything a user decodes from storage.
- The envelope itself (`jsonrpc`/`id`/`method`) is never snake_case, so it needs no normalizer.

## 2. Proposal: one ProtoJSON `Json` in core

What moves (dependency direction OK: core already has `api(libs.kotlinx.serialization.json)`, `a2a-core/build.gradle.kts:20`.
Both pieces use only kotlinx-json; `a2a-server` and `a2a-client` main depend on core only, see their `build.gradle.kts:14`):

| Piece | From | To | Visibility |
|---|---|---|---|
| `JSONRPCJson` → `A2AJson` (same three settings, with KDoc stating them and why: ProtoJSON omits unset fields, tolerates unknown fields) | transport `Serialization.kt:35` | `a2a-core/.../serialization/A2AJson.kt` (or `Serialization.kt`) | `public val A2AJson: Json`. `Json` is sealed, so it can't be an `object`; a top-level `val` like kotlinx's `Json.Default` is the idiom |
| `SnakeCaseKeyNormalizer` | transport `SnakeCaseKeyNormalizer.kt` | core `serialization/` | `@InternalA2AApi public object` (core has no `@InternalA2AApi` user in main today; this would be the first). KDoc: "ProtoJSON input tolerance", no longer "transport quirk" |
| Push sender `json` | `SimplePushNotificationSender.kt:81-84` | deleted, uses `A2AJson` | n/a |
| Resolver `agentCardJson` | `AgentCardResolver.kt:96-98` | deleted. `A2AJson.decodeFromJsonElement(AgentCard.serializer(), SnakeCaseKeyNormalizer.normalize(A2AJson.parseToJsonElement(body)))` | n/a |
| `SnakeCaseKeyNormalizerTest`, `SnakeCaseKeyNormalizerCoverageTest` | transport `commonTest/.../serialization/` | core `commonTest` (CoverageTest imports only core models and serializers, `:6-48`) | n/a |

The transport keeps:
- the envelope models (`model/Messages.kt`);
- `JsonRpcMessageSerializer`, `JsonRpcResponseSerializer`, `JsonRpcErrorResponseSerializer`, `RequestIdSerializer`
  (`Serialization.kt:41+`);
- the call sites, switched to `A2AJson`.

No separate envelope `Json` is needed. The envelope relies on the same settings: `JsonRpcErrorResponseSerializer` KDoc
`:71` (`explicitNulls=false`) and the `= JsonNull` defaults in `Messages.kt:29,36,43,51` (`encodeDefaults=false`). Update
the `:71` reference to `[A2AJson]`.

### Public or `@InternalA2AApi`?

| For public `A2AJson` | Against |
|---|---|
| Users serialize A2A models themselves: custom `TaskStorage`/`PushNotificationConfigStorage` persisted as JSON, custom `PushNotificationSender`, webhook receivers, custom `AgentCardResolver`, the Koog feature. A default `Json` fails on unknown keys (`ignoreUnknownKeys=false`), so stored or received JSON from a newer peer breaks | Users then depend on its settings. That is fine: the settings *are* the ProtoJSON contract, and any change (e.g. `coerceInputValues`, plan 1.13) should reach them too |
| Python uses one engine (`MessageToDict`/`ParseDict`) everywhere, including its DB store (`database_push_notification_config_store.py:190`) and push sender (`base_push_notification_sender.py:169`) | |
| `Json(A2AJson) { prettyPrint = true }` is the natural way to log or print models (cf. `examples/.../advancedjoke/Client.kt:30,76`) | |

Recommendation:
- Make `A2AJson` public.
- Make the normalizer `@InternalA2AApi`: its rules (opaque keys `:25`, user-keyed maps `:31`) are an implementation
  detail.
- If users need snake_case tolerance later, add a public decode helper rather than exposing the object.

Name options (AGENTS.md:83-85 allows the `A2A` prefix; `Json` is capitalized like a word):

| Name | Note |
|---|---|
| **`A2AJson`** (recommended) | matches INT-ARCH/CORE wording and the `A2A*` constants (`A2AHeaders`, `A2APaths`, `A2AVersions`). Says "the A2A wire config", which it is |
| `ProtoJson` | suggests a general ProtoJSON engine. It isn't one: it only works with core's hand-written serializers |
| `A2AProtoJson` | precise but long |
| `JsonRpcJson` | rejected: binding-specific, and the push and card paths aren't JSON-RPC (D-A4-verify.md:215) |

## 3. The `RequestHandler` streaming contract

- **Finding (CORE-12, CORE.md:181-189):**
  - Decision 3 works only because the transport awaits the first element before it commits the response.
  - The §3.1.2 first-element and termination rules aren't stated on `onSendMessageStreaming`/`onSubscribeToTask`.
  - `@throws A2AException` on a non-suspending `Flow` function is misleading.
- **At HEAD:** unchanged. `ServerTransport.kt:70-78` and `:110-118` carry only "Handles X" plus `@throws A2AException`.
  The interface KDoc `:45-48` has nothing on streaming.
- **Where parts of it are stated today:**

| Topic | Stated where | On `RequestHandler`? |
|---|---|---|
| Request errors before the first element → plain error response | `JsonRpcServerTransport.kt:93-95` (`respond` param), `:166-171` (`respondStreamingOrError`); `A2AServer.kt:652-654,773-774` | no |
| Errors after the first element → last stream event | `JsonRpcServerTransport.kt:170`, `:256-276` (`.catch` → error response) | no |
| First element Task/Message; ends at Message, terminal or interrupted | `A2AServer.kt:641-650` (send), `:766-767` (subscribe: terminal only) | no |
| Cold flow, completion, cancellation releases the connection | `ClientTransport.kt:59-60,102-103` (client side only) | no |
| Client disconnect doesn't cancel the task | `A2AServer` behavior (turn goes on, `:657-658`); spec R6 | no |
| Empty flow | `JsonRpcServerTransport.kt:186` sends an empty stream; not documented anywhere | no |

- **Two subtleties a contract must capture:**
  - `onRequestStreaming` calls the handler eagerly (`JsonRpcServerTransport.kt:311-312`), so a *synchronous* throw from
    the function is also answered as a plain error, through `handleRequest`'s catch at `:134-138`. Both "throw from the
    call" and "fail before the first element" are supported.
  - `A2AServer` uses the second form (`flow { checkLifecycle… }`, `A2AServer.kt:667-672,783-789`).

**What to state** (one normative `### Streaming` section on the `RequestHandler` interface KDoc, per item 6's "one
normative place"; the two methods replace `@throws` with one line pointing at it):

1. The returned flow is cold. Calling the function starts no work, and the transport collects the flow once.
2. Request errors: throw an `A2AException` from the call, or fail the flow before its first element. The transport
   waits for the first element (or the failure) before committing the response, so these become a plain error
   response of the binding.
3. First element: a `Task`, or a single `Message` after which the flow completes (R3). For SubscribeToTask, the `Task`
   snapshot (R4). Emit at least one element.
4. The flow completes when the stream must close: after the `Message`, at a terminal state, or at an interrupted state
   for SendStreamingMessage (R3/R5). The transport closes the stream when the flow completes.
5. A failure after the first element is sent as the stream's last event. Exceptions other than `A2AException` become
   an internal error.
6. The transport cancels collection when the client disconnects. This must not cancel the task (R6), and
   `CancellationException` must propagate.
7. Events are emitted in order, and the transport must not reorder them (R6).

Lines 2, 4 and 5 are transport obligations too. Optionally restate 2 in one line on `ServerTransport`'s "must" list
(`ServerTransport.kt:30-36`).

## 4. Options and recommendation

| Option | Content | Files | Risk |
|---|---|---|---|
| **A (recommended)** | Public `A2AJson` and `@InternalA2AApi` normalizer in core. Delete `JSONRPCJson` and both private copies; resolver normalizes; core tests on `A2AJson`; `RequestHandler` `### Streaming` section | main ~9: core `A2AJson.kt` (new), core `SnakeCaseKeyNormalizer.kt` (moved), core `ServerTransport.kt`, transport `Serialization.kt`, `JsonRpcServerTransport.kt`, `JsonRpcClientTransport.kt`, `HttpJsonRpcClientTransport.kt`, `Routes.kt`, `SimplePushNotificationSender.kt`, `AgentCardResolver.kt` (≈10 with the new file). Tests ~16: 2 moved normalizer tests, 7 transport/server tests importing `JSONRPCJson` (`A2AServerJsonRpcWireTest`, `HttpJsonRpcClientTransportTest`, `JsonRpcClientTransportTest`, `JsonRpcSerializationTest`, `JsonRpcServerTransportTest`, `AgentCardRouteTest`, `JsonRpcTransportRouteTest`), 8 core model tests, plus 1 new `UrlAgentCardResolverTest` case for a snake_case card | Low. Encode output unchanged. Resolver decode changes, and that is intended |
| A + error data | As A, and normalize JSON-RPC error `data` before typed decoding (`JsonRpcClientTransport.kt:147`) | +1 test | Low |
| B | Only rename `JSONRPCJson` → `JsonRpcJson` and add KDoc (TR-JSONRPC-07) | ~9 | Leaves the copies and the resolver asymmetry. A REST binding would still depend on the JSON-RPC module |
| C | As A but `A2AJson` `@InternalA2AApi` | same as A | Users who persist or receive models keep writing their own (wrong-by-default) `Json` |

- **Wire risk.**
  - Encode settings are identical everywhere, so no encoded byte changes.
  - Tests that pin the wire and would catch an accident: `SimplePushNotificationSenderTest.kt:85,104` (push body),
    `JsonRpcSerializationTest.kt:168` (exact `ListTasksResponse`), `A2AServerJsonRpcWireTest` (error frames `:485-557`).
    `AgentCardRouteTest.kt:82,130,149,161` only round-trips (it doesn't pin the bytes).
  - TCK: no requirement is affected, because the server params path already normalizes. A TCK run is optional.
- **Behavior changes.**
  - `UrlAgentCardResolver` now accepts snake_case cards.
  - It now *rejects* a card that has the same key in both spellings (`SnakeCaseKeyNormalizer.kt:51-52` throws
    `SerializationException`, wrapped in `A2AClientException`). Before, the snake key was silently ignored. This is
    consistent with the JSON-RPC path.
- **API break:** `JSONRPCJson` is removed (public since 0.5.0). Accepted per the user's "breaking is fine" and D-A4.
  `docs/` has no reference to it (`rg`).

## Testability notes

- Covered by moving the existing normalizer tests to core. CoverageTest still fails on a new free-form property.
- New: `UrlAgentCardResolverTest` with a snake_case card (`default_input_modes`, `security_schemes` →
  `api_key_security_scheme`).
- Core model tests on `A2AJson` exercise the production config (CORE-02 direction).
- The streaming contract is KDoc only. Its behavior is already covered by JSON-RPC transport tests (pre-stream error →
  plain response, mid-stream error → last event). The empty-flow case (`JsonRpcServerTransport.kt:186`) is untested; add
  a test only if the contract says "at least one element" and the transport should enforce it (see open questions).

## Discrepancies

- §11.7 (specification.md:2973) ends a stream at "terminal **or interrupted**". §3.1.2/§3.1.6 (`:210`, `:309`) say
  terminal only. Koog follows §11.7 for SendStreamingMessage (`A2AServer.kt:650`) and §3.1.6 for SubscribeToTask
  (`:767`). The contract text should state both explicitly. This is a known spec inconsistency (see V-SPEC) and doesn't
  block this item.

## Open questions (for the user)

1. Name: `A2AJson` (recommended), `ProtoJson`, or `A2AProtoJson`?
2. Visibility: public `A2AJson` (recommended) or `@InternalA2AApi`? Normalizer `@InternalA2AApi` (recommended), or a
   public decode helper now?
3. Also normalize JSON-RPC error `data` (option A + error data)?
4. Empty streaming flow: should the contract forbid it only (recommended), or should the transport turn an empty flow
   into an internal error instead of an empty stream (`JsonRpcServerTransport.kt:186`)?
5. Adjacent, not in scope: `JsonRpcSuccessResponse.result = JsonNull` with `encodeDefaults=false` (`Messages.kt:43`)
   would omit `result` for a null result. Today no handler returns `null` (`Unit` encodes as `{}`), so this is
   unobservable now.
