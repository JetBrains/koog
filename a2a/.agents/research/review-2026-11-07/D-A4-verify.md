# D-A4 re-verify: acronym naming in the public API (`JSONRPC*` → `JsonRpc*`?)

**Sources checked:** Koog `eugenethedev/a2a-1.0` @ `e7023af71`; Koog release tags `0.5.0` … `1.4.0` (local tags);
A2A spec repo @ `v1.0.1` (+ `v0.3.0` JSON schema), local copy `spec-v1.0.1/`; a2a-python @ `30c76b0` (`v1.4.1`, pulled
today) and `v0.3.26`; a2a-java local clone @ `a6cbb0a3` (`v1.4.0.Final-3`, not pulled); MCP Kotlin SDK `0.11.1` jar
(the version Koog uses, `gradle/libs.versions.toml:29`) and local clone @ `b37a0f6`. **JS SDK: not checked** (no local
clone).
**Confidence:** high for the inventory, impact and upstream names (grep and tag evidence); the recommendation is a judgement.

## Answer

Only the standalone-server half of D-A4 is settled (`db111a8ba` deleted `HttpJSONRPCServerTransport`). In the public
API, the all-caps acronym runs that matter are the **`JSONRPC*` family (18 names, all in the transport modules)** and
**three security-scheme model classes** (`APIKeySecurityScheme`, `HTTPAuthSecurityScheme`, `MutualTLSSecurityScheme`).
Everything else (`A2A*`, `OAuth*`, SCREAMING_CASE constants, module, package and artifact names) is either conventional
or already lowercase. The branch already mixes the two styles inside one module and even one file
(`a2aJsonRpcTransportRoute`, `ParsedJsonRequest` next to `JSONRPCServerTransport`, `ParsedJSONRPCRequest`). Nothing
serializes Kotlin class names onto the wire, so the rename is mechanical. Outside `a2a/` it touches only the 4 example
files and 2 docs pages, and Phase 5 rewrites all of those anyway.

**Recommendation: option (b+)**, now, together with the other 1.0 breaks, and with no deprecated typealiases:
- rename the `JSONRPC*` family to `JsonRpc*` (Kotlin convention, the reference Python SDK's 1.x naming, the names the
  branch already uses);
- keep the protocol-model names exactly as the 1.0 proto spells them, which also means renaming
  `MutualTLSSecurityScheme` → `MutualTlsSecurityScheme`, the one model class that diverges from proto 1.0;
- keep `A2A`.

## 1. Inventory at HEAD (`a2a/**/src/*Main/**`, non-private)

Paths below are relative to `a2a/`. Method: a declaration-regex scan plus a token sweep over every `*Main` source set
(`a2a-core`, `a2a-client`, `a2a-server`, `a2a-test` common+jvm, three transport modules). Private names are listed only
where they belong to a family being renamed.

### a2a-transport-core-jsonrpc (package `ai.koog.a2a.transport.jsonrpc[.model|.serialization]`)

| Name | Kind | Vis. | Where | Spec/proto name? |
|---|---|---|---|---|
| `JSONRPC_VERSION` | const | public | `model/Messages.kt:15` | constant (SCREAMING); convention form would be `JSON_RPC_VERSION` |
| `JSONRPCMessage` | sealed interface | public | `model/Messages.kt:18` | A2A **v0.3** JSON schema only; not in v1.0.1 proto/spec |
| `JSONRPCResponse` | sealed interface | public | `:23` | same |
| `JSONRPCRequest` | data class | public | `:26` | same |
| `JSONRPCNotification` | data class | public | `:34` | not in A2A 0.3 or 1.0 |
| `JSONRPCSuccessResponse` | data class | public | `:41` | v0.3 schema only |
| `JSONRPCError` | data class | public | `:48` | v0.3 schema only |
| `JSONRPCErrorResponse` | data class | public | `:55` | v0.3 schema only |
| `JSONRPCJson` | top-level val | public | `serialization/Serialization.kt:35` | — |
| `JSONRPCMessageSerializer` | object | public | `serialization/Serialization.kt:41` | — |
| `JSONRPCResponseSerializer` | object | public | `:56` | — |
| `JSONRPCErrorResponseSerializer` | object | public | `:73` (descriptor string `"JSONRPCErrorResponse"` at `:74`) | — |
| `JSONRPCClientTransport` | abstract class, file name | public | `JSONRPCClientTransport.kt:55` | — |
| `toJSONRPCRequest` | fun | protected open | `JSONRPCClientTransport.kt:82` | — |
| `JSONRPCServerTransport` | open class, file name | public | `JSONRPCServerTransport.kt:72` | — |
| `toJSONRPCSuccessResponse` | fun | protected open | `JSONRPCServerTransport.kt:343` | — |
| `toJSONRPCErrorResponse` | fun | protected open | `:365` | — |
| `ParsedJSONRPCRequest` | class | protected | `:421` | — |
| `parseJSONRPCRequest` | fun | protected | `:469` | — |
| *already CamelCase:* `ParsedJsonRequest` `:413`, `parseJsonRequest` `:433`, `RequestId`/`StringId`/`NumberId` `model/RequestId.kt:10-21`, `RequestIdSerializer` `Serialization.kt:120`, `SnakeCaseKeyNormalizer` (internal) | | | | |

### a2a-transport-client-jsonrpc-http (package `…transport.client.jsonrpc.http`)

| Name | Kind | Vis. | Where |
|---|---|---|---|
| `HttpJSONRPCClientTransport` | open class, file name | public | `HttpJSONRPCClientTransport.kt:90` (mixes `Http` and `JSONRPC` in one identifier) |
| `setUpJSONRPCRequest`, `SSEClientException.toJSONRPCResponse` | fun | private | `:171`, `:185` |
| (`SSEClientException`, `SSEServerContent` are Ktor's names, imported) | | | `:12`; `Routes.kt:23` |

### a2a-transport-server-jsonrpc-http (package `…transport.server.jsonrpc.http`)

Already CamelCase: `Route.a2aJsonRpcTransportRoute` (`Routes.kt:109`), `Route.a2aAgentCardRoute` (`:175`). Both are
**unreleased** (added in `eb778ef7f`/`de5367b21` on this branch; absent from `1.4.0`).

### a2a-core

| Name | Kind | Vis. | Where | Spec/proto (v1.0.1) |
|---|---|---|---|---|
| `APIKeySecurityScheme` | data class | public | `model/AgentCard.kt:199` | **same** (`a2a.proto:519`) |
| `HTTPAuthSecurityScheme` | data class | public | `model/AgentCard.kt:234` | **same** (`a2a.proto:529`) |
| `MutualTLSSecurityScheme` | data class | public | `model/AgentCard.kt:400` | **differs**: proto `MutualTlsSecurityScheme` (`a2a.proto:514,561`); `MutualTLS…` is the v0.3 JSON-schema name |
| `OAuth2SecurityScheme`, `OAuthFlow`, `*OAuthFlow`, `OAuthFlowSerializer` | | public | `AgentCard.kt:253-374`, `serialization/Serialization.kt:223` | brand spelling, matches proto |
| `OpenIdConnectSecurityScheme`, `FileUrlPart` | | public | `AgentCard.kt:385`, `model/Parts.kt:91` | already CamelCase (`OpenId…` matches proto) |
| `TransportProtocol.JSONRPC`, `.HTTP_JSON`, `.GRPC` | constants | public | `model/AgentCard.kt:76,81,86` | mirror the wire values `"JSONRPC"`, `"HTTP+JSON"`, `"GRPC"`; keep |
| `A2AException` + 17 `A2A*Exception`, `A2AClientException`, `A2AErrorCodes`, `A2AErrorReasons`, `A2AHeaders`, `A2APaths`, `A2AVersions`, `A2AMethod`, `InternalA2AApi` | | public | `exceptions/Exceptions.kt:7-241`, `exceptions/A2AClientException.kt:10`, `consts/*`, `transport/A2AMethod.kt:9`, `annotations/InternalA2AApi.kt:9` | protocol name; see §2 |
| `A2A_VERSION`, `A2A_EXTENSIONS`, `X_A2A_NOTIFICATION_TOKEN`, `A2A_DOMAIN` etc. | constants | public | `consts/A2AHeaders.kt:11-22`, `exceptions/ErrorData.kt:55` | SCREAMING_CASE; fine |

There are no public `URL`, `SSE` or `ID` runs anywhere: `UrlAgentCardResolver`/`baseUrl` (`a2a-client/.../AgentCardResolver.kt:52-53`),
`IdGenerator`/`UuidIdGenerator` (`a2a-server/.../turn/IdGenerator.kt:15,53`), and all `*Id`/`*Url` properties are already CamelCase.

### a2a-client, a2a-server, a2a-test

Only `A2AClient` (`client/A2AClient.kt:56`), `A2AServer` (`server/A2AServer.kt:312`), the extension
`toA2AException` (public, `server/turn/TurnManager.kt:1100`), and the test fixture `BaseA2AProtocolTest`
(`a2a-test/src/jvmMain/.../BaseA2AProtocolTest.kt:53`).

### Modules, artifacts, packages, test classes

- Gradle modules/artifacts are already lowercase: `a2a-transport-core-jsonrpc`, `a2a-transport-server-jsonrpc-http`,
  `a2a-transport-client-jsonrpc-http` (`settings.gradle.kts:87-89`). Packages `…transport.jsonrpc`,
  `…transport.{client,server}.jsonrpc.http` are lowercase. Nothing to change.
- Test classes are already split between the two styles: `A2AServerJsonRpcIntegrationTest`, `A2AServerJsonRpcWireTest`,
  `BaseA2AServerJsonRpcTest`, `A2AClientJsonRpcIntegrationTest`, versus `JSONRPCClientTransportTest`,
  `JSONRPCServerTransportTest`, `HttpJSONRPCClientTransportTest`.
- a2a modules have **no ABI dump** (`api/*.api` exists only for non-a2a modules), so there is no `apiDump` churn.

### Inconsistencies already present

| Where | Mix |
|---|---|
| `JSONRPCServerTransport.kt:413/421`, `:433/469` | `ParsedJsonRequest` vs `ParsedJSONRPCRequest`, `parseJsonRequest` vs `parseJSONRPCRequest`, in one file |
| `Routes.kt:109` vs `JSONRPCServerTransport.kt:72` | `a2aJsonRpcTransportRoute(path, JSONRPCServerTransport(server))`, used together in one call (TCK SUT `Main.kt:79`) |
| `HttpJSONRPCClientTransport.kt:90` | `Http` CamelCase + `JSONRPC` caps in one identifier |
| `UrlAgentCardResolver`, `FileUrlPart`, `OpenIdConnect…` vs `HTTPAuth…`, `APIKey…`, `MutualTLS…` | `Url`/`Id` CamelCase vs `HTTP`/`API`/`TLS` caps, all in `a2a-core`/`a2a-client` |
| `MutualTLSSecurityScheme` vs proto `MutualTlsSecurityScheme` | the only a2a-core model class whose name differs from proto 1.0 (a diff of model class names against proto message names shows nothing else apart from intentional sealed-hierarchy types like `TextPart`, `FileBytesPart`, `Event`) |
| test classes | `*JsonRpc*Test` vs `*JSONRPC*Test` (see above) |

## 2. Conventions and precedent

**Kotlin coding conventions** ("Choose good names", kotlinlang.org/docs/coding-conventions.html): capitalize both letters
of a two-letter acronym (`IOStream`); for longer acronyms capitalize only the first letter (`XmlFormatter`,
`HttpInputStream`). By that rule, `JSONRPC` → `JsonRpc`, `HTTP` → `Http`, `API` → `Api`, `TLS` → `Tls`, while `ID`/`IO`/`RW`
may stay uppercase. (Quoted from the convention text as I know it; I did not fetch the page in this session.)

**kotlinx / Ktor:** kotlinx.serialization uses `Json`, `JsonElement`, `JsonObject`. Ktor uses `HttpClient`,
`HttpRequestBuilder`, `HttpStatusCode`, `Url`, but also `URLBuilder`/`URLProtocol` and `SSEClientException`/`SSEServerContent`
(imported at `HttpJSONRPCClientTransport.kt:12`, `Routes.kt:23`). So Ktor is mostly CamelCase but not fully consistent.
Stdlib: `kotlin.uuid.Uuid`.

**Rest of Koog** (tracked `*Main` Kotlin outside `a2a/`, distinct declaration names containing the run; approximate):

| Acronym | ALLCAPS | CamelCase | Examples |
|---|---|---|---|
| JSON | 36 | 90 | caps: Koog's own `serialization-core` `JSONElement`/`JSONObject`/`JSONPrimitive` family; camel: `JsonSchema`, `JsonSchemaGenerator`, `JsonStructure` |
| HTTP | 0 | 13 | `KoogHttpClient`, `KtorKoogHttpClient`, `HttpClientFactoryResolver`, `StreamableHttpConfig` |
| URL | 2 | 19 | caps: `AnthropicMCPServerURLDefinition`; camel: `ImageUrl`, `UrlCitation` |
| SSE | 1 | 4 | |
| JSONRPC | 0 | 0 | (no JSON-RPC types outside a2a) |
| ID | 2 | 69 | `AgentcoreConversationIdParser`, `*Id` properties |
| MCP | 1 | 34 | `McpTool`, `McpToolRegistryProvider` |
| API | 20 | 8 | mixed: `AIAgentPipelineAPI`, `InternalPromptAPI` vs `InternalAgentsApi`, `ExperimentalAgentsApi` |
| LLM / AI | 206 / 221 | 3 / 2 | `LLMClient`, `AIAgent`: Koog brand-style caps |
| A2A | 35 | 0 | `A2AAgentServer`, `A2AAgentClient`, `A2AMessage` (agents-features-a2a-*) |

So Koog is CamelCase for the generic protocol and format acronyms (`Http`, `Url`, `Mcp`, `Id`, mostly `Json`), and keeps
caps for product terms (`AI`, `LLM`, `A2A`).

**Other SDKs:**

| SDK | JSON-RPC transport/server | Envelope types | Security schemes | Prefix |
|---|---|---|---|---|
| a2a-python 1.4.1 | `JsonRpcTransport` (`src/a2a/client/transports/jsonrpc.py:52`), `JsonRpcDispatcher` (`src/a2a/server/routes/jsonrpc_dispatcher.py:103`); also `GrpcTransport`, `RestTransport` | none of its own: uses the `jsonrpc` lib's `JSONRPC20Request`/`JSONRPC20Response` (`jsonrpc_dispatcher.py:10`); keeps `JSONRPCError` and `JSONParseError` (`src/a2a/server/jsonrpc_models.py:16,24`) | proto-generated `APIKeySecurityScheme`, `HTTPAuthSecurityScheme`, `MutualTlsSecurityScheme` (`src/a2a/types/a2a_pb2.pyi:338,348,376`) | `A2AClientError`, `A2ACardResolver`, `A2AError` |
| a2a-python v0.3.26 | `JsonRpcTransport` client, but `JSONRPCHandler`/`JSONRPCApplication` server; 1.x dropped both (`3d7309a`, `734d062`) | `JSONRPCRequest`, `JSONRPCErrorResponse`, … (generated from the v0.3 JSON schema) | `MutualTLSSecurityScheme` | `A2A*` |
| a2a-java 1.4.0 | `JSONRPCTransport`, `JSONRPCHandler`, `JSONRPCUtils` (caps; Java style), but `GrpcTransport`, `RestTransport`, `SseFormatter` alongside `SSEEventListener` | `JSONRPCRequest` etc. exist only in `compat-0.3` (`*_v0_3`) | spec `MutualTLSSecurityScheme`, plus the gRPC-generated `MutualTlsSecurityScheme` | `A2A`, `A2AClientException` |
| MCP Kotlin SDK 0.11.1 (Kotlin peer) | `SseClientTransport`, `StreamableHttpClientTransport`; renamed `SSEClientTransport` → `Sse…` with a deprecated typealias (`kotlin-sdk-client/.../SSEClientTransport.kt:35-36` in clone `b37a0f6`) | keeps `JSONRPCRequest`, `JSONRPCMessage`, … (MCP's `schema.ts` uses these exact names) | — | `Mcp*` |
| A2A JS SDK | not checked | | | |

**Spec names for the envelopes:** A2A v1.0.1 defines no JSON-RPC envelope types. Neither the proto nor
`specification.md` §9 names them; §9 only shows `"jsonrpc": "2.0"` examples. The only occurrence of `JSONRPC` is the
binding value (`specification.md:2143`). JSON-RPC 2.0 itself talks about "Request object" and "Response object". The
`JSONRPCRequest`/`JSONRPCErrorResponse` names come from the **A2A v0.3** JSON schema (`v0.3.0:specification/json/a2a.json`),
which 1.0 replaced with the proto. So "mirror the spec" does not apply to them in 1.0, unlike MCP.

**`A2A` → `A2a`?** No. `A2A` is the protocol's proper name. It contains a digit, so it is not a pure acronym run, and
it reads like `OAuth2` or `B2B`. Every SDK (Python, Java, MCP-style peers) and all of Koog (`A2AAgentServer`, 35 names, 0
`A2a`) use `A2A`. `A2aServer` would surprise users for no gain. `InternalA2AApi` (caps protocol name + `Api` suffix) is
already consistent with Koog's `InternalAgentsApi`.

## 3. Impact

**Wire/serialization:** nothing depends on Kotlin class names.
- JSON-RPC envelopes are selected by content (`JsonContentPolymorphicSerializer`, `Serialization.kt:41-71`), with no class
  discriminator.
- Security schemes are keyed by `KIND` string constants such as `"apiKeySecurityScheme"` and `"mtlsSecurityScheme"`
  (`a2a-core/.../serialization/Serialization.kt:211-218`, `AgentCard.kt:205,404`), not by class name.
- `simpleName` appears only in error messages (`a2a-core/.../Serialization.kt:74-135`).
- The one string literal is the descriptor name `"JSONRPCErrorResponse"` (`Serialization.kt:74`). It never reaches the
  wire; update it for tidiness.
- The wire field `jsonrpc` and the binding value `"JSONRPC"` stay.

So the rename is a mechanical IDE rename, plus a grep for backticked mentions in comments. About 20 comment and KDoc
mentions in 10 main files; IDE rename covers `[Foo]` KDoc links but not backticks.

**Footprint** (tracked files containing the names; excludes `.agents/`, `plan.md`, the TCK clone):

| Area | `JSONRPC*` family (b) | + 3 security schemes (c) | `JSONRPC_VERSION` |
|---|---|---|---|
| a2a main | 11 files (3 file renames) | +2 | 3 |
| a2a tests | 10 files (3 file renames) | +3 | 6 |
| TCK SUT `test-tck/a2a-test-server-tck/.../Main.kt:12,79` | 1 | 0 | 0 |
| examples (`simple-examples/.../a2a/{simplejoke,advancedjoke}/{Client,Server}.kt`) | 4 | 0 | 0 |
| agents-features-a2a-* | **0** (they use only model types, `A2AClient`, `RequestContext`, `TurnEventProcessor`) | 0 | 0 |
| docs (`docs/docs/a2a/{a2a-client,a2a-server,a2a-koog-integration}.md`) | 2 files, about 13 refs (6 of them to the already-deleted `HttpJSONRPCServerTransport`) | 1 file, 2 refs | 0 |
| Total | **28 files, about 359 occurrences in a2a/** | **+5 files** (+1 in the vendored proto, untouched) | 9 |

**Phase 5:** this doesn't change the impact. agents-features-a2a-core is already broken by the removed
`FilePart`/`FileWithUri` (plan 5.1), and it and its siblings reference none of the renamed names. The examples (5.4) are
already broken by the v1 client/server API and get rewritten anyway. If the rename lands **before** the Phase 5/7
slices, those slices simply write the new names, so the incremental cost outside `a2a/` is close to zero. After Phase
5/7, the rename would touch the 4 examples and the docs a second time.

**Released surface:** the `JSONRPC*` names, `HttpJSONRPC{Client,Server}Transport`, the three security schemes and
`UrlAgentCardResolver` shipped unchanged in every Koog release from `0.5.0` (2025-10-02) through `1.4.0` (2026-11-27).
The a2a modules are published (`publishToMaven()`, `a2a/a2a-core/build.gradle.kts:49` at `1.4.0`). "0.5.0" in REVIEW.md
therefore really means "0.5.0–1.4.0". This branch already makes much larger breaks against `1.4.0`:
- 86 main files changed, +10.5k/−4k lines;
- `HttpJSONRPCServerTransport` deleted;
- `JSONRPCServerTransport` changed from abstract to concrete with a new constructor;
- `FilePart`/`FileWithUri` removed;
- `A2AMethod` constants renamed;
- the client event model changed.

## 4. Options

| Option | Renames | Size | Risks / notes |
|---|---|---|---|
| **(a) Never** | none; arguably also rename the unreleased `a2aJsonRpcTransportRoute`, `ParsedJsonRequest`, `parseJsonRequest` *back* to caps for consistency | 0, or 3 names | Locks in the in-file and in-module mix. Diverges from the Kotlin conventions, Koog's `Http`/`Url`/`Mcp`, and Python 1.x. The cheapest moment to change (inside the 1.0 break, before Phase 5/7) passes. |
| **(b) `JSONRPC*` → `JsonRpc*` only** | `JsonRpcMessage`, `JsonRpcResponse`, `JsonRpcRequest`, `JsonRpcNotification`, `JsonRpcSuccessResponse`, `JsonRpcError`, `JsonRpcErrorResponse`, `JsonRpc{Message,Response,ErrorResponse}Serializer`, `JsonRpcJson`*, `JsonRpcClientTransport`, `JsonRpcServerTransport`, `HttpJsonRpcClientTransport`, `toJsonRpcRequest`, `toJsonRpcSuccessResponse`, `toJsonRpcErrorResponse`, `ParsedJsonRpcRequest`, `parseJsonRpcRequest` (+2 private, descriptor string, 6 file names). Optional: `JSONRPC_VERSION` → `JSON_RPC_VERSION`. Keep `TransportProtocol.JSONRPC`. | 28 files; a single IDE-rename slice | Low. `JsonRpcJson` reads awkwardly. *INT-ARCH-02 already wants this ProtoJSON instance shared beyond JSON-RPC, so a binding-neutral name (e.g. `A2AJson`) may be better; decide it with INT-ARCH-02. |
| **(b+) = (b) + proto-exact model names** *(recommended)* | (b), plus `MutualTLSSecurityScheme` → `MutualTlsSecurityScheme`. Keep `APIKeySecurityScheme` and `HTTPAuthSecurityScheme`, because proto 1.0 spells them that way. | 28 files + 3 files (`AgentCard.kt`, core `Serialization.kt`, 1–2 tests) | Low. Rule to write down in `a2a/AGENTS.md` naming conventions: "a2a-core protocol model classes use the proto 1.0 message names verbatim; all other declarations follow Kotlin acronym rules; `A2A` stays." It explains the remaining caps (`APIKey…`, `HTTPAuth…`) as deliberate, matching Python's proto-generated types. |
| **(c) Full normalization** | (b), plus `ApiKeySecurityScheme`, `HttpAuthSecurityScheme`, `MutualTlsSecurityScheme`. `URL`/`SSE`/`ID`: nothing to rename (already CamelCase or two letters). | 28 + 5 files | Low technical risk. The cost is drifting from proto names that users cross-reference with the spec and the Python SDK. Java keeps the caps. |
| (d) (b) with deprecated typealiases | as (b), plus `@Deprecated(ReplaceWith) typealias JSONRPCServerTransport = JsonRpcServerTransport` etc. (MCP Kotlin SDK precedent) | +1 file per module | Gives little: 1.4.0 code won't compile against 1.0 anyway. The constructors, the client API, events, models and `HttpJSONRPCServerTransport` all changed, so an alias helps only with the import line and keeps old names in the IDE and the API. |

**Deprecated typealiases: no.** A typealias only pays off when the rest of the API stays source-compatible, and here
it doesn't. The 1.0 migration already needs a guide; list the renames in its table instead (Phase 7 docs). If the team
still wants a soft landing, alias only the two types users actually construct (`HttpJSONRPCClientTransport`,
`JSONRPCServerTransport`) at `DeprecationLevel.ERROR` with `ReplaceWith`, and remove them in the next minor.

## Koog status
Covered in §1 and §3: as of HEAD there is a mixed style, 18 `JSONRPC*` public/protected names, and one model class that
diverges from proto 1.0 (`MutualTLSSecurityScheme`).

## Testability notes
Purely a rename: no new tests. Verify with `./gradlew :a2a:…:jvmTest` for all a2a modules plus the TCK SUT compile.
The wire-shape tests (`A2AServerJsonRpcWireTest`, the security-scheme serialization tests in a2a-core) confirm that the
JSON is unchanged, which the `KIND`-keyed serializer guarantees.

## Discrepancies
- Koog `MutualTLSSecurityScheme` vs proto v1.0.1 `MutualTlsSecurityScheme` (`a2a.proto:514,561`). Python 1.x follows the
  proto; Java 1.x keeps the v0.3 spelling in its hand-written spec types.
- Upstream SDKs disagree on the transport acronym: Python is `JsonRpc*`; Java is `JSONRPC*`.

## Open questions
- Name of the shared ProtoJSON `Json` instance (`JSONRPCJson` → `JsonRpcJson` or a binding-neutral `A2AJson`); tie it to
  INT-ARCH-02.
- `JSONRPC_VERSION` → `JSON_RPC_VERSION`: cosmetic, optional.
- Whether to also rename the test classes `JSONRPC*Test`/`HttpJSONRPC*Test` (yes, if (b) is taken, to follow the main
  classes).
