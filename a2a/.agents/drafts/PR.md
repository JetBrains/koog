Title: feat(a2a)!: migrate the A2A SDK to protocol 1.0.1 and keep the 0.3 SDK as deprecated v0_3 modules

Migrates Koog's A2A SDK (`a2a/*` and `agents-features-a2a-*`) from A2A protocol 0.3 to [A2A 1.0.1](https://a2a-protocol.org/v1.0.1/specification/), JSON-RPC binding only. The 1.0 protocol is not wire compatible with 0.3, and the SDK follows it, so the 1.0 API is not source compatible either. Users who can't migrate yet keep the 0.3 SDK as a frozen, deprecated copy with new artifact IDs and packages: for them the upgrade is a dependency and import change only.

User-facing migration guide: `docs/docs/a2a/migration-from-v0_3.md` (artifact/package tables, API mapping for client, server and Koog features, wire compatibility, running 0.3 and 1.0 side by side).

**Before merge:** this branch is meant to be squash-merged. It still contains the agent notes used during the migration (`a2a/.agents/` and `a2a/plan.md`); they will be removed before merging, so they don't need review.

## What changed

**Protocol 1.0 (`a2a/`)**
- `a2a-core`: data model, requests/responses and errors rewritten to match the 1.0.1 `a2a.proto` (vendored as `a2a/a2a.proto` for reference). ProtoJSON wire format: member-based oneofs instead of `kind`, `TASK_STATE_*`/`ROLE_*` enums, `supportedInterfaces` on the agent card, flattened push notification configs, new error codes -32007/-32008/-32009 with `ErrorInfo` in `error.data`, version utilities. Lenient decoding of snake_case keys, URL-safe/unpadded base64 and unknown oneof siblings.
- JSON-RPC transports: all 11 methods with the 1.0 names (`SendMessage`, ..., `ListTasks`). The server transport validates `A2A-Version` before resolving the method (-32009 otherwise; a request without the header counts as 0.3), reads `A2A-Extensions` and the tenant into `ServerCallContext`, sends errors raised before the first stream event as plain JSON, and always writes `"id": null` when the id is unknown. The client transport is bound to one `AgentInterface` and sends its `protocolVersion` and `tenant`.
- Ktor routes replace the standalone HTTP server: `a2aJsonRpcTransportRoute` (optional SSE heartbeat, `customizeCallContext` hook) and `a2aAgentCardRoute` (`ETag`/`Last-Modified`/`Cache-Control`, 304 on revalidation). `JsonRpcServerTransport.handleRequest` stays framework-independent; the docs show a Spring WebFlux endpoint.
- `a2a-server` reworked around turns (`ai.koog.a2a.server.turn`): blocking `SendMessage` by default (`returnImmediately` opt-out), stream rules (Task snapshot first, close on terminal/interrupted state), `SubscribeToTask` on live and input-required tasks, `ListTasks` with filters and paging, push config CRUD and delivery of `StreamResponse` payloads, inline push config in `SendMessage`, capability gating, required extensions (-32008), user messages persisted to task history.
- New server features: authentication/authorization hook `checkRequest` with `A2AUnauthenticatedException` (-31401) / `A2APermissionDeniedException` (-31403), multi-tenancy plumbing (`ServerCallContext.tenant`, passed to every storage call), graceful `shutdown(gracePeriod)` and immediate `cancel()`, bounded stream queues for slow consumers (`StreamDeliveryConfig`), push delivery config (`PushDeliveryConfig`), `failureMessage` hook, optional loading of referenced tasks.
- Robustness fixes found during the rewrite: an agent crash no longer cancels the whole server, an agent's own `CancellationException` (e.g. `withTimeout`) fails the task instead of leaving it WORKING, subscribers are always closed on terminal events.
- `a2a-client`: `A2AClient(card, transport)` is immutable and `AutoCloseable`, adds `listTasks`, `subscribeToTask`, `getExtendedAgentCard` (returns the card without rebinding the client), capability checks with A2A errors, typed errors from `error.data` and from JSON error responses to streaming requests. `UrlAgentCardResolver` only fetches the card; the caller picks the interface from `supportedInterfaces`.

**Koog agent features (`agents/agents-features/agents-features-a2a-*`)**
- `A2AAgentServer` / `A2AAgentClient` keep their names, configs and accessors, but are now thin holders (the turn's `RequestContext` + `TurnEventProcessor`; a registry of `A2AClient`s). All predefined A2A nodes are removed; KDoc, `Module.md` and the docs show how to write them in a few lines.
- Message converters map 1.0 parts (`FileBytesPart`, `FileUrlPart`, `DataPart` with any JSON value) and keep per-part `filename`/`mediaType`/`metadata` in `MessageA2AMetadata.parts`.

**Deprecated 0.3 SDK (`a2a-v0_3/`)**
- A copy of the 0.3 SDK from `develop` (library modules, feature modules, test utilities, TCK SUT, Python test server), relocated to `a2a-v0_3-*` / `agents-features-a2a-v0_3-*` artifacts and `ai.koog.a2a.v0_3` / `ai.koog.agents.a2a.v0_3` packages. Behaviour and wire format are unchanged; only names and the metadata/storage keys differ, so both versions can be on one classpath and served from one Ktor application.
- Every public top-level declaration is `@Deprecated(level = WARNING)` with a message pointing to the 1.0 SDK (no `ReplaceWith`, since 1.0 is not a rename). The 0.3 modules compile themselves with `-Xwarning-level=DEPRECATION:disabled`.
- 0.3 examples moved to `examples/simple-examples/.../a2a/v0_3/` with `*V0_3` run tasks; the 1.0 examples replace the originals.

**Docs**
- A2A docs rewritten for 1.0: getting started, server (transport, agent executor, streaming, storage and tenants, push notifications, security, shutdown), client (setup, calls), errors, Koog integration, migration guide. The old 0.3 pages are kept under `docs/docs/a2a/v0_3/` marked deprecated; old URLs redirect to the 1.0 pages; `llms.txt` entries updated.
- All Kotlin code snippets on the A2A pages (1.0 and 0.3) are compiled with Knit. This adds Ktor server/auth, Spring Boot BOM, WebFlux and coroutines-reactor to `docs/build.gradle.kts` for the Ktor security and Spring WebFlux examples.

**Outside A2A**
- `agents-utils`: `RWLock` and `KeyedMutex` are cancellation-safe. A reader cancelled while waiting could leak the write lock (all writers hung) or break read/write exclusion; a cancelled `KeyedMutex` holder could leave its key locked forever. Release paths now run under `NonCancellable`. Tests added (common and JVM). No API change.
- Build: the 0.3 modules are registered in `settings.gradle.kts`, excluded from the `koog-agents` and `koog-agents-additions` aggregates (like the 1.0 A2A modules), and included in `checkSplitPackages`. The A2A 1.0, 0.3 and `agents-features-a2a-*` modules are added to the root Dokka aggregation, and the Dokka convention plugin now documents `protected` members too (affects all modules). `.editorconfig` disables ktlint's package-name rule for `a2a-v0_3/**` (the `v0_3` segment). `libs.versions.toml`: `ktor-client-java` and `ktor-server-auth` added, the unused `mokksy` removed.
- CI: `a2a-tck-test.yml` now runs the 1.0 TCK (pinned to `d4d6fae`) as one full run with `--transport jsonrpc`, failing on any failed MUST test. New `a2a-v0_3-tck-test.yml` runs the 0.3 TCK (pinned to `b03fefc`) against the 0.3 copy on changes under `a2a-v0_3/`.

## Out of scope / known limitations
- Only the JSON-RPC binding; no HTTP+JSON (REST) or gRPC.
- Agent card signatures (JWS) are not implemented (optional in the spec).
- The in-memory storages ignore the tenant and the caller; scoping is up to a custom storage (documented).
- Card caching, SSE headers and the heartbeat live in the Ktor routes; an endpoint on another framework has to do that HTTP part itself (documented).

## How to review
All A2A modules are beta (no ABI dumps). Suggested order:
1. `docs/docs/a2a/migration-from-v0_3.md` for the user-visible picture.
2. `a2a/a2a-core`: `model/`, `exceptions/`, `transport/` (call contexts, `A2AMethod`), `validation/`.
3. `a2a/a2a-transport/*`: `JsonRpcServerTransport`, `JsonRpcClientTransport`, `HttpJsonRpcClientTransport`, `Routes.kt`.
4. `a2a/a2a-server`: `A2AServer.kt` (its KDoc describes the contracts), then `turn/` (`TurnManager`, `TaskEventStream`), the storages and `notifications/`.
5. `a2a/a2a-client`: `A2AClient.kt`, `AgentCardResolver.kt`.
6. `agents/agents-features/agents-features-a2a-*` and `examples/simple-examples/.../a2a/`.
7. `agents/agents-utils/.../lock/` (independent fix).
8. `a2a-v0_3/` is a relocated copy: spot-check against `develop` (package/artifact renames, `@Deprecated`, metadata and feature storage keys); no logic changes intended.

## Verification
- A2A TCK 1.0 (pin `d4d6fae`, `--transport jsonrpc`) against the Koog SUT: 100 passed, 165 skipped, 0 failed.
- A2A TCK 0.3 (pin `b03fefc`) against the relocated 0.3 SDK: 85 passed, 67 skipped, 3 xfailed, 1 xpassed, 0 failed, the same as on `develop`.
- `a2a-client` integration tests run against the official Python A2A SDK (`a2a-sdk` 1.3.0; 0.3.22 for the 0.3 copy) in Testcontainers.
- Root `./gradlew build`: all A2A 1.0 and 0.3 modules are green on all targets. The remaining failures are pre-existing on `develop` (JS/Wasm tests in `agents-core`, `koog-ktor`, `prompt-processor`, OpenTelemetry) or environmental (Ollama/API-key integration tests, the Oracle Testcontainer).
- `simple-examples` and `simple-examples-java` build and test green; the docs module compiles all A2A snippets.

BREAKING:
* **Artifacts and packages:** the `a2a-*` and `agents-features-a2a-*` artifact IDs and the `ai.koog.a2a` / `ai.koog.agents.a2a` packages now contain the 1.0 SDK. To stay on 0.3, switch to the `a2a-v0_3-*` / `agents-features-a2a-v0_3-*` artifacts and the `ai.koog.a2a.v0_3` / `ai.koog.agents.a2a.v0_3` packages.
* **Wire protocol:** a 1.0 server rejects 0.3 clients with -32009 (VersionNotSupported); a 0.3 client can't read a 1.0 agent card, and a 1.0 client can't use a 0.3 card. JSON-RPC methods, enum values, oneof encoding and the `A2A-Version` / `A2A-Extensions` headers follow 1.0.
* **Core model:** `AgentCard.url`/`preferredTransport`/`additionalInterfaces`/`protocolVersion` replaced by `supportedInterfaces`; `security` → `securityRequirements` (card and skills); `supportsAuthenticatedExtendedCard` → `capabilities.extendedAgentCard`; API key scheme `in` → `location`; `TransportProtocol.HTTP_JSON_REST` → `HTTP_JSON` (`"HTTP+JSON"`); `TaskState`/`Role` use `TASK_STATE_*`/`ROLE_*` with an `UNSPECIFIED` entry; `FilePart` → `FileBytesPart`/`FileUrlPart`, `filename`/`mediaType` on every part; `DataPart.data` is a `JsonElement`; `TaskStatus.timestamp` defaults to `null`; `TaskPushNotificationConfig` is flattened and `taskId` is nullable; no `kind` and no `final`; request/response types renamed after the 1.0 operations (`SendMessageRequest`, `GetTaskRequest`, ...); `Request`/`Response` wrappers removed; -32007 is now `A2AExtendedAgentCardNotConfiguredException`.
* **JSON-RPC transport:** `JSONRPC*` classes renamed to `JsonRpc*` (`JsonRpcRequest`, `JsonRpcServerTransport`, `HttpJsonRpcClientTransport`, ...); `JSONRPCJson` replaced by `A2AJson`; `A2AMethod` moved to `ai.koog.a2a.transport`; `A2AConsts.AGENT_CARD_WELL_KNOWN_PATH` → `A2APaths.AGENT_CARD_WELL_KNOWN_PATH`.
* **Server transport:** the standalone `HttpJSONRPCServerTransport` (`start`/`stop`) is removed; mount `a2aJsonRpcTransportRoute` and `a2aAgentCardRoute` in your own Ktor application (with the `SSE` plugin).
* **Server:** `ai.koog.a2a.server.session` → `ai.koog.a2a.server.turn`; `SessionEventProcessor` → `TurnEventProcessor` (no `close`, the turn ends when `execute` returns); `AgentExecutor` takes `RequestContext<SendMessageRequest>` / `RequestContext<CancelTaskRequest>`; `SendMessage` blocks by default; `A2AServer` has no `messageStorage` parameter and `RequestContext` has no `messageStorage`/`taskStorage`; `TaskStorage`, `PushNotificationConfigStorage`, `PushNotificationSender` and `MessageStorage` interfaces changed (every method takes a `ServerCallContext`; push delivery sends `StreamResponse` events).
* **Client:** `A2AClient(card, transport)` replaces `A2AClient(transport, resolver)` + `connect()`; no `cachedAgentCard`/`getAgentCard`; the transport is built from an `AgentInterface` picked by the caller from `card.supportedInterfaces`; `resubscribeTask` → `subscribeToTask`, `getAuthenticatedExtendedAgentCard` → `getExtendedAgentCard`, `setTaskPushNotificationConfig` → `createTaskPushNotificationConfig`, `listTaskPushNotificationConfig` → `listTaskPushNotificationConfigs`; `sendMessage` returns the `Message` or `Task` directly and streams return `Flow<Event>`.
* **Koog agent features:** all predefined nodes removed (`nodeA2ARespond*`, `nodeA2AMessageStorage*`, `nodeA2ATaskGet*`, and the `nodeA2AClient*` nodes with `A2AClientRequest`/`A2AClientAgentInfo`); `A2AAgentServer` takes the 1.0 `RequestContext` and `TurnEventProcessor`; `MessageA2AMetadata` gains `parts`, and the 0.3 copy stores its metadata under `a2a_0_3_metadata` (1.0 keeps `a2a_metadata`).

DEPRECATED:
* The whole A2A 0.3 SDK: modules `a2a-v0_3-core`, `a2a-v0_3-client`, `a2a-v0_3-server`, `a2a-v0_3-test`, `a2a-v0_3-transport-{core-jsonrpc,client-jsonrpc-http,server-jsonrpc-http}`, `agents-features-a2a-v0_3-{core,client,server}`; every public declaration in `ai.koog.a2a.v0_3` and `ai.koog.agents.a2a.v0_3` is `@Deprecated(WARNING)`. Migrate to the 1.0 SDK in `ai.koog.a2a` (see the migration guide).

closes #2088, closes #931
