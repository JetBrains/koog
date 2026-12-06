# CORE: a2a-core (models, serialization, transport SPI, call contexts, exceptions, versions)

Commit: d487f7b98. Files: `a2a-core/build.gradle.kts`, `a2a-core/src/commonMain/kotlin/ai/koog/a2a/{annotations/InternalA2AApi.kt,
consts/A2AHeaders.kt, consts/A2APaths.kt, consts/A2AVersions.kt, exceptions/ErrorData.kt, exceptions/Exceptions.kt,
model/AgentCard.kt, model/Events.kt, model/Message.kt, model/Parts.kt, model/Requests.kt, model/Responses.kt, model/Task.kt,
model/TaskPushNotificationConfig.kt, serialization/Serialization.kt, transport/A2AMethod.kt, transport/CallHeaders.kt,
transport/ClientTransport.kt, transport/ServerTransport.kt, transport/StateKey.kt, validation/VersionValidation.kt}`, and
`a2a-core/src/commonTest/**` (briefly).

Upstream: the spec checkout at `/Users/eugene/Documents/JetBrains/projects/a2a-protocol` could not be refreshed (the worktree
sandbox blocks git against other repos; it is checked out on a non-release branch). I used Koog's `a2a/a2a.proto` as the
proto. It differs from the checkout's `specification/a2a.proto` only in the `AgentInterface.url` comment. Spec text comes from
that checkout's `docs/specification.md`. Python SDK: `a2a-python` @ 28f8a62 (2026-11-05), read only.

## Summary

The core module is in good shape. The models follow `a2a.proto` closely: oneofs are member-based, the UNSPECIFIED enum
entries are there, optional fields are nullable, and the proto's deprecated flows are deprecated in Kotlin. The transport
SPI (`ClientTransport`, `RequestHandler`, call contexts) is binding-neutral and should work for REST/gRPC as it is. The main
weakness is decoding *lenience*. Proto3 fields without presence (repeated, map, scalar) are modelled as required Kotlin
properties with no default, so a valid ProtoJSON payload that omits defaults (the protobuf serializers' default behavior)
fails to decode. Confirmed for OAuth `scopes`, `AgentSkill.tags` and `ListTasksResponse`. Second: the ProtoJSON wire
configuration (the `Json` settings and the snake_case normalizer) belongs to core's models but lives in the JSON-RPC transport
and is re-created in three places. The smaller issues are API sharp edges: `StateKey` equality ignores its type, the
case-insensitive headers view has an asymmetric `equals`/`hashCode`, `ErrorInfo.domain` is hard-wired and ignored by
equality, and `A2AException` cannot carry a cause. Hygiene: core depends on `agents-utils` only because of a misplaced
417-line `KeyedMutexTest`, and the serializer internals are public without KDoc. One KDoc example does not compile.

## Findings

### CORE-01 [Medium] [spec] Proto3 implicit-presence fields are required in Kotlin, so ProtoJSON payloads that omit defaults fail to decode
- Where: `a2a-core/.../model/AgentCard.kt:59-63` (`supportedInterfaces`, `defaultInputModes`, `defaultOutputModes`, `skills`), `:448`
  (`AgentSkill.tags`), `:307`, `:324`, `:380` (`scopes` of AuthorizationCode/ClientCredentials/DeviceCode flows),
  `model/Responses.kt:21-26` (`ListTasksResponse.tasks/nextPageToken/pageSize/totalSize`).
- Problem: these are proto3 fields without presence (`repeated`, `map`, `string`, `int32`). By default, ProtoJSON
  serializers omit fields that hold their default value (`[]`, `{}`, `""`, `0`). `field_behavior = REQUIRED` is only an
  annotation; it doesn't change serialization. The Kotlin properties have no default, so kotlinx throws
  `MissingFieldException` and the whole enclosing object fails: the AgentCard, or the ListTasks result. An empty `scopes` map
  is legitimate: OpenAPI allows it, and the proto says "The map MAY be empty" for the sibling flows (`a2a.proto:614-616`).
  `ListTasksResponse` with `tasks: []` and `totalSize: 0` is the normal "no results" answer. The deprecated flows already got
  `scopes = emptyMap()` (plan 1.9), but the non-deprecated flows did not.
- Failure scenario: a card served by a peer that uses plain `protojson`/`MessageToDict` contains
  `{"oauth2SecurityScheme":{"flows":{"clientCredentials":{"tokenUrl":"https://x/token"}}}}`. The Koog `AgentCardResolver`
  fails with `Field 'scopes' is required`. A non-Python server answers an empty ListTasks with `{"pageSize":50}`, and
  `A2AClient.listTasks` fails with `Fields [tasks, nextPageToken, totalSize] are required`. The Python SDK hides this today:
  it merges a v0.3 compat dict into the card, which reintroduces `scopes`/`skills` (`a2a-python
  src/a2a/server/request_handlers/response_helpers.py:93-115`), and ListTasks uses `always_print_fields_with_no_presence=True`
  (`src/a2a/server/routes/common.py:36-40`). Other peers and future Python versions are not covered.
- Direction: give these fields defaults (`emptyList()`, `emptyMap()`, `""`, `0`). Where Koog must still *emit* them (the
  spec says `nextPageToken` MUST always be present, §3.1.4, spec line 246), add `@EncodeDefault`. That is the concern plan
  1.7 cited for leaving `ListTasksResponse` alone, and `@EncodeDefault` resolves it. Consider an `@EncodeDefault` on the
  required repeated AgentCard fields as well, so Koog's own output keeps them.
- Confidence: Confirmed (decode failures reproduced, `CORE-repro-wire-and-contexts.kt.txt`, run with
  `./gradlew :a2a:a2a-core:jvmTest --tests ai.koog.a2a.CoreReviewReproTest -i`; output in
  `CORE-repro-wire-and-contexts.output.txt`). Interop impact is Plausible: it needs a non-Python ProtoJSON peer.

### CORE-02 [Medium] [architecture] Core owns the ProtoJSON models but not the ProtoJSON wire configuration
- Where: the configurations are `a2a-transport/a2a-transport-core-jsonrpc/.../serialization/Serialization.kt:35` (`JSONRPCJson`),
  `a2a-server/.../notifications/SimplePushNotificationSender.kt:48` (`DEFAULT_JSON`, a copy) and
  `a2a-client/.../AgentCardResolver.kt:50-54` (`Json { ignoreUnknownKeys = true }`). The normalizer is
  `a2a-transport-core-jsonrpc/.../serialization/SnakeCaseKeyNormalizer.kt:24` (`internal`).
- Problem: core's models are correct ProtoJSON only when they go through a specific `Json` (`explicitNulls = false`,
  `encodeDefaults = false`, `ignoreUnknownKeys = true`). For snake_case input they also need the normalizer. Neither lives in
  core. As a result:
  - the agent card path (`AgentCardResolver`) and the push payload path use their own configs;
  - the card resolver has no snake_case tolerance, which JSON-RPC `params`/`result` do have;
  - a future HTTP+JSON transport would have to depend on the JSON-RPC module or copy both again.
  Core's own tests use yet other ad-hoc configs (e.g. `SerializersTest.kt:14`, `TaskSerializationTest.kt:11`), so they
  don't exercise the production settings.
- Failure scenario: an agent card with snake_case keys (accepted by ProtoJSON parsers) decodes through JSON-RPC
  `GetExtendedAgentCard` but fails through `AgentCardResolver`, because `default_input_modes` is ignored as unknown and then
  reported as missing. If someone later changes one copy of the configuration (e.g. adds `coerceInputValues`, plan 1.13),
  the others drift.
- Direction: move a single `A2AJson` (and the normalizer, as a `JsonTransformingSerializer` or a public `@InternalA2AApi`
  helper) into `a2a-core.serialization`, then use it in the transports, the card resolver, the card route and the push
  sender. Run the core model tests against it.
- Confidence: Confirmed (read all three configs and their call sites).

### CORE-03 [Low] [spec] Enum decoding fails on integer values and on unknown names, and takes down the whole message
- Where: `model/Task.kt:101-147` (`TaskState`), `model/Message.kt:9-25` (`Role`), `model/AgentCard.kt:229-239` (`In`).
- Problem: ProtoJSON parsers accept both enum names and integer values. With unknown-field ignoring, they treat an unknown
  enum name as unset. kotlinx rejects `"state": 3` and `"state": "TASK_STATE_PAUSED"`. Because `TaskState` sits inside
  `Task`/`TaskStatusUpdateEvent`, one future state value breaks GetTask, ListTasks and the whole SSE event. `In` models a
  proto `string` as a closed enum, so `"Header"` breaks the whole card. Plan 1.13 deliberately skipped integer enums. The
  unknown-name, forward-compatibility half (spec §5.7: "SHOULD ignore unrecognized fields", line 1275) is not covered by that
  decision.
- Failure scenario: a v1.1 server adds a task state. A Koog 1.0 client's `subscribeToTask` flow fails with
  `SerializationException` on the first such event instead of surfacing UNSPECIFIED.
- Direction: a small lenient enum serializer (name or number; unknown name → `*_UNSPECIFIED`) for `TaskState`/`Role`, and
  `String` (or a value class like `TransportProtocol`) for `APIKeySecurityScheme.location`. Low priority.
- Confidence: Confirmed (integer and unknown name reproduced, see CORE-01 repro).

### CORE-04 [Low] [api] `ErrorInfo.domain` is fixed and invisible to equality
- Where: `exceptions/ErrorData.kt:34-49`.
- Problem: `domain` (and `type`) are class-body properties. Users cannot construct an `ErrorInfo` for their own domain, even
  though `google.rpc.ErrorInfo` is meant for any domain and the spec allows extra detail objects (§9.5, line 2486). A
  decoded foreign-domain `ErrorInfo` keeps `domain = "example.com"` but `equals`/`hashCode`/`toString` ignore it. So
  `ErrorInfo("QUOTA")` (A2A domain) equals the decoded `example.com` one.
- Failure scenario: a client test asserts `assertEquals(listOf(ErrorInfo(reason = "TASK_NOT_FOUND")), e.details)` and passes
  for an error from any domain. The server cannot attach an app-specific `ErrorInfo` without it being labelled
  `a2a-protocol.org`.
- Direction: `data class ErrorInfo(reason, domain = A2A_DOMAIN, metadata = null)` with `@EncodeDefault` on `domain`. Keep
  `type` as the body constant.
- Confidence: Confirmed (repro: `domain=example.com, equalsA2A=true`).

### CORE-05 [Low] [api] `StateKey` equality is by name only and ignores its type
- Where: `transport/StateKey.kt:9-11`.
- Problem: `StateKey` is a `data class` keyed on `name`, so `StateKey<String>("user") == StateKey<Int>("user")`. Two
  libraries (or a library and the app) that pick the same name overwrite each other's state, and the typed accessor then
  throws `IllegalStateException` (`ServerTransport.kt:227-231`). The KDoc example even uses `StateKey<User>("42")`, which
  invites collisions. `toString()` calls `super.toString()`, so it prints `StateKey@36ebcb(name=user)`, which looks
  identity-based but isn't.
- Direction: make it a plain class with identity equality (the usual typed-key pattern, as in Ktor's `AttributeKey` or
  coroutine context keys) and `toString() = "StateKey($name)"`. Alternatively, document that names must be globally unique.
- Confidence: Confirmed (repro: `true`, `ai.koog.a2a.transport.StateKey@36ebcb(name=user)`).

### CORE-06 [Low] [correctness] The case-insensitive headers view breaks the equals contract and is lost on `copy`
- Where: `transport/CallHeaders.kt:13-32`, `transport/ServerTransport.kt:212-218`, `:251-258`, `:261-277`.
- Problem: `CaseInsensitiveHeaders.equals` is `source == other`, and `hashCode` is `source.hashCode()`. Take
  `plain = {"A2A-Version": [...]}` and `view = {"a2a-version": [...]}.withCaseInsensitiveNames()`. Then `plain == view` is
  true, `view == plain` is false, and the hash codes differ. `ServerCallContext` value equality (decision 12) inherits this.
  Separately, `ServerCallContext` relies on the transport passing a wrapped map. A user `customizeCallContext` doing
  `ctx.copy(headers = ctx.headers + (k to v))` gets a plain `LinkedHashMap` back. Downstream `ctx.headers["authorization"]`
  lookups then become case-sensitive, while `requestedVersion` is still derived case-insensitively.
- Failure scenario: storages or tests that compare or hash contexts (decision 12 made them comparable) see two "equal"
  contexts with different hash codes. An auth hook after a header-adding customizer stops finding `Authorization` sent as
  `authorization` over HTTP/2.
- Direction: have `ServerCallContext` always store `headers.withCaseInsensitiveNames()` (in `init`/the constructor). Define
  `equals`/`hashCode` on the normalized (lowercased) map, or compare views only with views.
- Confidence: Confirmed (repro: `plain==ci:true, ci==plain:false, hash:false`). The `copy` part was confirmed by reading.

### CORE-07 [Low] [api] `A2AException` cannot carry a cause
- Where: `exceptions/Exceptions.kt:63-67` and every subclass constructor (`:108-243`).
- Problem: no subclass accepts `cause: Throwable?`. Wrapping code loses the original stack trace, e.g. the transport turning
  any exception into `A2AInternalErrorException("Internal error: ${e.message}")`
  (`a2a-transport-core-jsonrpc/.../JSONRPCServerTransport.kt:359`), storages mapping DB errors, or client code. The hierarchy
  is sealed, so users can't add it. On JS there is no `initCause` workaround.
- Direction: add `cause: Throwable? = null` as the last parameter through `A2AException` and the subclasses.
- Confidence: Confirmed (read).

### CORE-08 [Low] [architecture] `a2a-core` depends on `agents-utils` only for a misplaced test
- Where: `a2a-core/build.gradle.kts:22` (`implementation(project(":agents:agents-utils"))` in `commonMain`),
  `a2a-core/src/commonTest/kotlin/ai/koog/a2a/utils/KeyedMutexTest.kt` (417 lines).
- Problem: no core main source imports `ai.koog.agents.*`. The only user is a test of `ai.koog.agents.lock.KeyedMutex`, which
  lives in `agents-utils` and has its own 56-line test there. The dependency adds a published runtime dependency to a module
  described as having "no external dependencies beyond Kotlin stdlib and serialization" (`a2a/CLAUDE.md`). The test runs in
  the wrong module, so it doesn't run when `KeyedMutex` changes.
- Direction: move `KeyedMutexTest` into `agents/agents-utils` (merging it with the existing test) and drop the dependency
  from core. `a2a-server` already declares its own (`a2a-server/build.gradle.kts:20`).
- Confidence: Confirmed (grep shows no main-source usage).

### CORE-09 [Low] [api] Serializer internals are public, undocumented, and their variant tables are duplicated in another module
- Where: `serialization/Serialization.kt:58`, `:92` (generic `PropertyPresencePolymorphicSerializer`/`PropertyWrappingPolymorphicSerializer`),
  `:147-282` (the concrete serializer objects, all public without KDoc), and the duplicated tables in
  `a2a-transport-core-jsonrpc/src/commonTest/.../SnakeCaseKeyNormalizerCoverageTest.kt:79-118`.
- Problem: two generic serializer frameworks and nine concrete serializers are now part of the public API, with no KDoc
  (the project rule requires it). Nothing outside core uses them in main code; they are reached through the models'
  `serializer()`. Because the variant maps are private, the transport's coverage test re-declares every variant
  (discriminator → serializer). A new variant must be added in two modules, or the coverage test silently stops walking it.
- Direction: mark them `@InternalA2AApi` (or `internal`, if the `@Serializable(with=)` usage on public classes compiles,
  which I didn't verify). Expose the variant maps (e.g. an `@InternalA2AApi val variants`) so the coverage test reads them.
- Confidence: Confirmed (grep), apart from the `internal` compile question.

### CORE-10 [Low] [architecture] There is no "interrupted" notion on `TaskState`, though the spec relies on it
- Where: `model/Task.kt:102` (only `terminal`). `a2a-server/.../A2AServer.kt:370` has a private `INTERRUPTED_STATES`.
- Problem: spec §3.2.2 (line 446) and §3.1.2/§11.7 (line 3002) define blocking return and stream closing by
  "terminal or interrupted". Core exposes only `terminal`, so the server keeps a private set, and the client or user code
  (e.g. "stop collecting when input is required") must re-derive it.
- Direction: `TaskState(terminal, interrupted)` or an `isInterrupted` extension in core; have the server use it.
- Confidence: Confirmed (read).

### CORE-11 [Low] [comments] The `ServerCallContext` KDoc example does not compile and points to the wrong hook
- Where: `transport/ServerTransport.kt:181-190`.
- Problem: `ctx.headers.getValue("user-id")` is a `List<String>`, so `User(it)` doesn't type-check. The override has no
  `return`. The example also overrides `onSendMessage` for something that `customizeCallContext` exists for (decision 12;
  `JSONRPCServerTransport.kt:88-99`). Overriding every handler duplicates the logic per method.
- Direction: replace it with a short `customizeCallContext = { ctx -> ctx.copy(state = ctx.state + (USER to …)) }` example
  and keep the read side.
- Confidence: Confirmed (read).

### CORE-12 [Low] [comments] The `RequestHandler` streaming contract is not stated where a new binding would look for it
- Where: `transport/ServerTransport.kt:69-77`, `:109-117`.
- Problem: decision 3 makes pre-stream errors work only because the transport awaits the first element before committing
  the response. Spec §3.1.2 requires the first element to be a `Task` or a single `Message`, and the stream to end at a
  terminal or interrupted state. None of this is on `onSendMessageStreaming`/`onSubscribeToTask`, and `@throws A2AException`
  on a non-suspending `Flow` function is misleading: the exception is thrown on collection. A REST/gRPC transport author has
  only this interface to go by.
- Direction: two or three lines per method: "the flow fails before its first element for request errors, and the transport
  must wait for the first element before committing the response; the first element is a Task or Message".
- Confidence: Confirmed (read).

### CORE-13 [Nit] [simplification] `PropertyWrappingPolymorphicSerializer.serialize` finds the variant indirectly
- Where: `serialization/Serialization.kt:99-122`.
- Problem: it looks up `serializersModule.serializer(value::class, …)` and then searches the map *by serializer equality*
  to find the key. A `KClass → key` map (or `variants.entries.first { it.value.descriptor == … }`) is simpler and doesn't
  depend on serializer instances being singletons. The "unknown/ambiguous variant" message logic is also duplicated with
  `PropertyPresencePolymorphicSerializer.selectDeserializer` (`:62-80` vs `:130-138`).
- Confidence: Confirmed (read).

### CORE-14 [Nit] [api] Unused or odd public surface
- `model/Responses.kt:8`: the `Response` marker is implemented by two classes and used nowhere (not by `Task`, `AgentCard`
  or `ResponseEvent`, which are also responses). Drop it or apply it consistently.
- `serialization/Serialization.kt:202-209` plus `model/Events.kt:33`: `TaskEventSerializer` defines a wire shape for a
  union that has no proto counterpart, and it is unused in main code.
- `exceptions/Exceptions.kt:153-155`: the `require(errorCode in -32099..-32000)` in a sealed class whose every subclass
  passes a constant is dead code.
- `transport/A2AMethod.kt:15`: the entry `SendMessageStreaming` has wire name `SendStreamingMessage`. The name mismatch
  makes it easy to grep for the wrong one.
- `consts/A2AVersions.kt:25`: `CURRENT_VERSION` is a getter that returns a `const`. `validation/VersionValidation.kt:10,20`:
  `normalizeVersion`/`isVersionCompatible` are public but used only inside core.
- `model/Parts.kt:52-83`: `FileBytesPart.toString()` prints the array identity (`[B@…`). The custom `equals`/`hashCode` is
  there, but `toString` is not.

## Interaction points

### CORE-IP-01 With: TR-SERVER (JSONRPCServerTransport)
- Assumption: errors keep their protocol identity on the wire.
- To check: `toErrorData` (`JSONRPCServerTransport.kt:386-392`) skips the protocol `ErrorInfo` whenever `details` already
  contain *any* `ErrorInfo`. So `A2ATaskNotFoundException(details = listOf(ErrorInfo("CUSTOM")))` is sent as -32001 with
  `reason=CUSTOM, domain=a2a-protocol.org`. That breaks the reason/code pairing the spec requires for A2A errors (§10.6/§11.6
  MUST; JSON-RPC SHOULD in v1.0.1). Also, `:359` copies `e.message` of arbitrary internal exceptions into the client-visible
  message, which can leak information.
- Where: `a2a-transport-core-jsonrpc/.../JSONRPCServerTransport.kt:355-361`, `:386-392`; `exceptions/ErrorData.kt:35-49`.

### CORE-IP-02 With: CLIENT (AgentCardResolver), TR-SERVER-HTTP (card route), SRV-PUSH (SimplePushNotificationSender)
- Assumption: every JSON entry point uses the same ProtoJSON settings as JSON-RPC (see CORE-02).
- To check: the card route's encoder config (nulls and defaults omitted?), and whether `AgentCardResolver` should get the
  snake_case normalizer. If they differ, cards and push payloads diverge from the JSON-RPC wire (e.g. `"description": null`
  emitted, or snake_case cards rejected).
- Where: `a2a-client/.../AgentCardResolver.kt:50-54`; `a2a-server/.../SimplePushNotificationSender.kt:48`; card route in
  `a2a-transport-server-jsonrpc-http/.../Routes.kt`.

### CORE-IP-03 With: CLIENT / future REST client
- Assumption: `A2AException.create(message, errorCode, details)` restores the exception type from the JSON-RPC code.
- To check: for HTTP+JSON, several A2A errors share an HTTP status, and the type is carried only by `ErrorInfo.reason`
  (spec line 2939, MUST). Core has `A2AErrorReasons.forCode` but no reverse mapping. A REST client would need
  `reason → code` before `create`. Also, `A2AException.reason` on the client reports the reason *defined for the code*,
  not the one received (e.g. the server's custom `SLOW_CONSUMER` on -32603 is visible only in `details`).
- Where: `exceptions/Exceptions.kt:46-57`, `:72`, `:79-101`.

### CORE-IP-04 With: SRV-* (storages, A2AServer)
- Assumption: `ServerCallContext` equality/hash is sound (decision 12).
- To check: whether any production code keys maps by contexts or compares them. With CORE-06, it would misbehave when one
  side's headers are wrapped and the other's are not. Today I found only test usages (`A2AServerStorageContextTest.kt:194`).

## Comments and KDoc

- `transport/ClientTransport.kt:126`, `transport/ServerTransport.kt:140`: `#1049-listtaskpushnotificationconfigs` links to
  the gRPC section 10.4.9. The operation is §3.1.9 (`#319-list-push-notification-configs`). The other operations link §3.1.x.
- `transport/ServerTransport.kt:207-210`: the `tenant` KDoc describes the JSON-RPC transport's behavior and the storages'
  rationale in core's binding-neutral type. Shorten it to "the tenant of the call, set by the transport from the request (or
  path), and the one the server and storages scope by".
- `transport/ServerTransport.kt:52`, and the others: "processsing" (typo, ×11).
- `exceptions/ErrorData.kt:12-13`: "reponses" typo, and it links to `JSONRPCError` in a downstream module, which is
  unresolvable from core. `:52`: "ojbect". `:67-72`: `BadRequest.FieldViolation` has no KDoc. `:22`: `@SerialName` on an
  interface property has no effect.
- `exceptions/Exceptions.kt:6`: `@Suppress("MissingKDocForPublicAPI")` on `A2AErrorCodes`, while `A2AErrorReasons`'
  constants (`:32-40`) are undocumented without a suppression. Pick one.
- `model/AgentCard.kt:14-34`, `:104-110`, `:421-433`: JSON-schema-style `Examples: ["…"]` blocks and the "Best practices:
  SHOULD/MAY/MUST" list copied from the schema are verbose for KDoc. `AgentInterface` (`:101-118`) has no `@property
  protocolVersion`.
- `model/AgentCard.kt:142`: `streaming` "supports Server-Sent Events (SSE)" is binding-specific. The proto says "supports
  streaming responses".
- `model/AgentCard.kt:168`, `:468` vs. `metadata: JsonObject?` elsewhere: `google.protobuf.Struct` is modelled both as
  `Map<String, JsonElement>` and as `JsonObject`. Not wrong, but inconsistent.
- `model/Parts.kt:15`, `:20`: "Filename for the file" applies to every part type, and "The `media_type`" uses the proto
  snake name in a Kotlin KDoc.
- `consts/A2AHeaders.kt:19-22`: `X-A2A-Notification-Token` is not defined by the spec. It mirrors the Python SDK
  (`base_push_notification_sender.py:201`), and the KDoc could say so.
- `serialization/Serialization.kt:148`, `:174-282`: the public serializer objects have no KDoc (see CORE-09).

## Open questions

- Spec §5.7 (line 1263) says "Arrays marked as required MUST contain at least one element", but `ListTasksResponse.tasks`
  is REQUIRED and is legitimately empty. Worth raising upstream. It also argues for CORE-01's lenient decoding.
- Should Koog follow ProtoJSON's "unknown enum name → default" on decode (CORE-03), given plan 1.13 deliberately skipped
  integer enums only?
- I could not refresh or tag-check the upstream spec checkout from the worktree sandbox. If exact release-tag citations
  matter, someone should run `git -C …/a2a-protocol fetch --tags` and re-diff `specification/a2a.proto` at `v1.0.1`
  against `a2a/a2a.proto`. The working copy differs only in one comment.
