# D-W1 / D-W2 / D-W3 re-verification at HEAD (SSE heartbeat, REQUIRED-field leniency, JSON-RPC envelope)

**Sources checked:** Koog `a2a/` @ `200891a4d` (HEAD). Ktor 3.3.3 sources from the Gradle cache (server-sse, client-core,
client-okhttp/cio/apache5/java/darwin). Spec `a2a-protocol` @ `33e0c1a` (`v1.0.1-109`, main); baseline tag `v1.0.1`.
The local copies `spec-v1.0.1/specification.md` and `spec-v1.0.1/a2a.proto` are byte-identical to the tag
(`git show v1.0.1:… | diff`). a2a-python @ `16d0b5e` (`v1.4.0-16`, main, pulled 2026-12-08). Koog's Python test server
pins `a2a-sdk 1.3.0` and `sse-starlette 3.0.2` (`test-python-a2a-server/uv.lock:10-11,412-413`). The dispatcher diff
v1.3.0→main is cosmetic only (tenant helper, RecursionError and UnicodeDecodeError → -32700). JSON-RPC 2.0 spec
(jsonrpc.org/specification, fetched). TCK `a2a-tck` @ `5e6f37c` (`1.0.0.alpha3-5`).
**Confidence:** high for the Koog, Ktor and Python facts (read in code). Medium for the Apache5 and Darwin idle-timeout
outcomes (read in code or docs, not run). Nothing was built or run.

Path keys:
- `CT/` = `a2a-transport/a2a-transport-client-jsonrpc-http/src/`
- `ST/` = `a2a-transport/a2a-transport-server-jsonrpc-http/src/commonMain/kotlin/ai/koog/a2a/transport/server/jsonrpc/http/`
- `J/` = `a2a-transport/a2a-transport-core-jsonrpc/src/commonMain/kotlin/ai/koog/a2a/transport/jsonrpc/`
- `M/` = `a2a-core/src/commonMain/kotlin/ai/koog/a2a/model/`
- `py/` = a2a-python `src/a2a/`
- `spec:N` / `proto:N` = the v1.0.1 copies in `spec-v1.0.1/`

## Summary

| Item | Review claim | Status at HEAD |
|---|---|---|
| D-W1 | Heartbeat 15 s like Python (recommended) or off as now. OkHttp's 10 s read timeout argues for on | **Holds, with corrections.** The default is still off. OkHttp still kills a stream that is silent for more than 10 s, and so does Apache5 by its default. The client-side comment crash is **moot** (fixed in `fb6746dae`). The "CIO kills streams at 15 s" worry is **moot** for streams. Two limits were missed: a heartbeat can't cover the gap before the first event, and Python's own client times out after 5 s |
| D-W2 | Strict AgentCard arrays. Lenient defaults only for `ListTasksResponse.tasks/totalSize/pageSize` and OAuth `scopes` | **Holds, with corrections.** The models are unchanged. Add `ListTasksResponse.nextPageToken` to the lenient set. "Python hides it" is true only for cards with a v0.3-compatible interface: a 1.0-only Python card omits empty arrays and maps |
| D-W3 | Keep rejecting notifications and `"id": null`, document it, fix only the wrong codes | **Holds.** The code is unchanged since the review (docs only). All TR-JSONRPC-03 code mistakes are still there. One correction: for "missing id + unknown method → -32601", Python also returns -32601 |

---

## D-W1 — SSE heartbeat default

### Koog server (at HEAD)
- **Config:** `heartbeatPeriod: Duration? = null`, on two entry points:
  - `Route.a2aJsonRpcTransportRoute` (`ST/Routes.kt:109-114`, KDoc `:96-102`);
  - `HttpJSONRPCServerTransport.start` (`ST/HttpJSONRPCServerTransport.kt:72,87,101`).

  The docs call it opt-in (`docs/docs/a2a/a2a-server.md:349-359`). The plan history says it was once drafted as
  `15.seconds` and then made opt-in (`.agents/state.md:112`; plan 3.36).
- **Emission:** `ST/Routes.kt:146` calls Ktor's `heartbeat { period }`. Ktor's default event is an SSE comment,
  `ServerSentEvent(comments = "heartbeat")`, so the wire shows `: heartbeat` (Ktor `ServerSSESession.kt:188-191`).
  - The Ktor loop is `send(event); delay(period)` (`:168-173`), so the first heartbeat goes out as soon as the SSE body
    starts.
  - The heartbeat job is a child of the call job (`:167`).
- **The heartbeat can't cover the gap before the first event.** `SSEServerContent` is created only inside
  `respondStreaming` (`ST/Routes.kt:144-151`). `JSONRPCServerTransport.respondStreamingOrError` calls `respondStreaming`
  only after the first event has arrived (`J/JSONRPCServerTransport.kt:166-187`). Until then, no headers and no
  heartbeats are sent.
  - For a new-task `SendStreamingMessage`, the first event comes from the agent. So a client read timeout can fire
    before the first event whatever the heartbeat setting.
  - For SubscribeToTask and follow-ups, the first event is the stored Task snapshot, which is immediate.
- **Tests:** `a2a-server/src/jvmTest/.../A2AServerJsonRpcTransportIntegrationTest.kt`:
  - `:314,323`: release of a closed client's stream, on Netty and CIO;
  - `:332`: heartbeat sent only when enabled;
  - `:357`: the Koog client ignores heartbeats. CIO client only. The suite uses a 50 ms period (`:95`).

### Koog client (Ktor SSE, after `fb6746dae`)
- **Comments:** `sseSession(showCommentEvents = false, showRetryEvents = false)` is set per request
  (`CT/commonMain/.../HttpJSONRPCClientTransport.kt:124`). It overrides a base client's `showCommentEvents()`.
  - Ktor drops comment-only events (`DefaultClientSSESession.kt:57`).
  - The transport also skips data-less events (`:140`).
  - Covered on CIO, OkHttp, Apache5 and Java by `testBaseClientPluginsDoNotChangeProtocolBehavior`
    (`CT/jvmTest/.../HttpJSONRPCClientTransportTest.kt:419-464`). Its handler writes `": heartbeat\n\n"` and
    `"retry: 10\n\n"`, and the base client sets `showCommentEvents()`. The engine subclasses are at `:555-577`.
  - So REVIEW top-issue 1's "`showCommentEvents()` makes the first heartbeat crash the stream" is **moot**.
- **Timeouts:** the transport sets none. No `timeout {}` or `HttpTimeout` (grep `timeout` in `CT/commonMain` finds only
  KDoc `:49`), so engine defaults apply.

| Engine | What limits a silent stream | Default | Silent > threshold today | Evidence |
|---|---|---|---|---|
| OkHttp | OkHttp `readTimeout` (idle between reads, and also while waiting for headers) | **10 s**: Ktor builds from `OkHttpClient.Builder().build()` and changes it only through `HttpTimeout.socketTimeoutMillis` | **Fails.** The read throws `java.net.SocketTimeoutException`. Ktor's SSE parser rethrows a socket-timeout root cause (`DefaultClientSSESession.kt:152-163`), and `JSONRPCClientTransport` wraps it in `A2AClientException` (`J/JSONRPCClientTransport.kt:187,203-206`) | `OkHttpEngine.kt:139-153`, `:220-232`. Empirically confirmed at d487 (`V-CLIENT.md:163-167`, `VClientIdleTest`: fails after an 11 s gap). The HEAD path is the same `sseSession` path V-CLIENT called "the old SSE path". **No HEAD test** |
| Apache5 | `Apache5EngineConfig.socketTimeout` | **10 s** (`Apache5EngineConfig.kt:36`; applied at `Apache5Engine.kt:71-101`) | **Likely fails** after 10 s idle (hypothesis, not run). The consumer cancels the body channel with the mapped `SocketTimeoutException` (`ApacheResponseConsumer.kt:153-157`). Whether Ktor's parser then sees it as a timeout or as a clean end (silent truncation) is unverified | Apache5 sources |
| CIO | endpoint `socketTimeout`; engine `requestTimeout` | socket: infinite (`CIOEngineConfig.kt:106`). Request: 15 s (`:47`), but **skipped for SSE requests** (`Endpoint.kt:339-351`) | **OK** | So V-CLIENT's "CIO's 15 s engine timeout kills streams" applied to its own-SSE prototype (a non-SSE request). It is **moot** for HEAD's Ktor-SSE path |
| Java | JDK HttpClient | no read timeout. `HttpTimeout`'s requestTimeout is skipped for SSE (`HttpTimeout.kt:172-177`) | OK | `JavaHttpRequest.kt:42-44` |
| Darwin (if targeted) | `NSURLRequest.timeoutInterval` | Ktor sets it only from `HttpTimeout` (`TimeoutUtils.kt:15-25`). Apple's default is 60 s idle (Apple docs, not code) | Fails after about 60 s silence (hypothesis) | — |

- **Adjacent, not D-W1:** the same engine defaults also hit unary calls. A blocking `SendMessage` whose agent runs
  longer than 10 s fails on OkHttp and Apache5. One running longer than 15 s fails on CIO, because the engine
  `requestTimeout` applies to non-SSE requests without `HttpTimeout` (`Endpoint.kt:343-351`). See Open questions.

### Upstream
- **Spec:** silent. There is no heartbeat, keep-alive or ping text in v1.0.1 or main (grep). **TCK:** no heartbeat
  test. Its JSON-RPC client uses `httpx.Timeout(5.0, read=30.0)` (`tck/transport/jsonrpc_client.py:83`).
- **Python server:**
  - `create_event_source_response` returns `EventSourceResponse(content)` with no `ping` argument
    (`py/server/routes/common.py:65-89`; used by `jsonrpc_dispatcher.py:623`).
  - So sse-starlette's default applies: `DEFAULT_PING_INTERVAL = 15` (sse-starlette 3.0.2 `sse.py:88,143`, and 3.4.4
    too).
  - The ping is an SSE **comment**, `: ping - <UTC timestamp>` (`sse.py:221-235`).
  - It is sent **after** the first interval (sleep first), and only once the response has started. Python also awaits
    the first event before building the response (`jsonrpc_dispatcher.py` `_process_streaming_request`,
    `first_event = await anext(stream)`). So it has the same gap before the first event.
  - **Not configurable through the a2a-sdk API.** Only `shutdown_grace_period` is passed. Changing it means patching
    sse-starlette.
  - sse-starlette's docstring gives the purpose as "keep the connection alive on proxies".
- **Python client:**
  - It ignores comment lines (`py/client/transports/http_helpers.py:131-132`) and data-less events (`:194-195`).
  - Its default `httpx.AsyncClient()` (`py/client/client_factory.py:104`) has httpx's default `Timeout(5.0)`
    (httpx 0.28.1 `_config.py:246`), and the read timeout applies to streams as well.
  - So a default Python client fails any stream that is silent for more than 5 s with `A2AClientTimeoutError`
    (`http_helpers.py:38-39`), **even against Python's own 15 s ping**.
  - The reference does not use the heartbeat to protect clients with short read timeouts.

### Options
1. **Keep it off (`null`), document it.** No behavior change. OkHttp, Apache5 and default Python clients fail on idle
   streams, such as an input-required subscription with no events, after 10 s or 5 s. Disconnected idle streams stay
   until the task ends or shutdown (TR-SERVER-HTTP-03 / INT-WIRE-05 path). Callers must raise client read timeouts.
2. **Default 15 s (Python parity, the review's recommendation).** Disconnected idle streams are released, and proxies
   stay happy. It doesn't fix OkHttp or Apache5 at 10 s, or Python at 5 s, so it is not the client fix the review
   implied.
3. **Default below 10 s (e.g. 5–8 s).** Covers the OkHttp and Apache5 defaults once the stream has started. Costs a
   few bytes per stream per period. It still doesn't help before the first event, or with Python's 5 s.
4. **Client-side fix, independent of 1–3:** have the transport set an infinite (or long) socket/read timeout for
   streaming requests, guarded by `HttpTimeoutCapability` the same way V-CLIENT guarded requestTimeout.
   - It overrides a caller's `socketTimeoutMillis` for streams only.
   - It fixes Koog↔any-server silence, including the gap before the first event.
   - It doesn't help foreign clients of a Koog server, so it pairs with 2 or 3.

---

## D-W2 — REQUIRED fields without presence: strict vs lenient

### Kotlin at HEAD (models unchanged since the review except KDoc: `4110fbfa0`, `24b571f40`)
I parsed every field in `proto` (174 fields). Every proto3 field **without presence** (repeated, map, scalar or enum
without `optional`, outside a oneof) that has **no Kotlin default** is one marked `REQUIRED` in the proto. Every
non-REQUIRED no-presence field already has a Kotlin default (`null`, `emptyList()`, `emptyMap()` or `""`). So
"Kotlin-required ⇔ proto REQUIRED" holds exactly.

The full list of no-default fields, by whether a **legitimate** value equals the proto default (and so is omitted by a
plain ProtoJSON encoder):

| Field (Kotlin) | proto | Kotlin | Legit default value? |
|---|---|---|---|
| `ListTasksResponse.tasks` | 705 | `M/Responses.kt:22` | **Yes** (empty page). It conflicts with §5.7 "arrays… at least one element" (spec:1263): a spec defect |
| `ListTasksResponse.nextPageToken` | 707 | `:23` | **Yes** (`""` on the last page). §3.1.4 spec:246 says it MUST be present as `""`, but a default encoder drops it. **Missing from the review's lenient list** |
| `ListTasksResponse.pageSize` | 709 | `:24` | Theoretically `0` |
| `ListTasksResponse.totalSize` | 711 | `:25` | **Yes** (`0`) |
| `AuthorizationCodeOAuthFlow.scopes`, `ClientCredentialsOAuthFlow.scopes`, `DeviceCodeOAuthFlow.scopes` | 591, 604, 644 | `M/AgentCard.kt:289, 306, 360` | **Yes in practice.** §5.7's ≥1 rule covers arrays only. The deprecated sibling flows already default to `emptyMap()` (`:323, :340`) |
| `AgentCard.supportedInterfaces`, `defaultInputModes`, `defaultOutputModes`, `skills` | 370, 387, 389, 393 | `M/AgentCard.kt:48, 50, 51, 52` | No. REQUIRED arrays must have ≥1 element (§5.7) |
| `AgentSkill.tags` | 443 | `:420` | No (same rule). Often empty in the wild |
| `Message.parts`, `Artifact.parts` | 270, 288 | `M/Message.kt:44`, `M/Task.kt:164` | No |
| REQUIRED strings: `Task.id`, `Message.messageId`, `Artifact.artifactId`, event `taskId`/`contextId`, `AgentInterface.url/protocolBinding/protocolVersion`, `AgentCard.name/description/version`, `AgentProvider.*`, `AgentSkill.id/name/description`, `AgentCardSignature.protected/signature`, `TaskPushNotificationConfig.url`, `AuthenticationInfo.scheme`, security-scheme REQUIRED strings, flow URLs, request ids | various | various | No (`""` is meaningless) |
| REQUIRED enums: `TaskStatus.state`, `Message.role` | 213, 268 | `M/Task.kt:91`, `M/Message.kt:43` | No (`*_UNSPECIFIED`) |

(`AgentCard.capabilities` and `OAuth2SecurityScheme.flows` are REQUIRED **message** fields: they have presence, so they
are out of scope.)

- **Encoding:** `JSONRPCJson` has `encodeDefaults = false` (`J/serialization/Serialization.kt:35-39`). Properties
  without defaults are always emitted, so Koog outputs `"tasks": []`, `"totalSize": 0` and `"nextPageToken": ""`. Adding
  defaults would drop them unless they are marked `@EncodeDefault`.
- **Decoders:** the card resolver uses `Json { ignoreUnknownKeys = true }`
  (`a2a-client/.../AgentCardResolver.kt:96-98`), and responses use `JSONRPCJson`. A missing REQUIRED field →
  `MissingFieldException`. That surfaces as `A2AClientException` from the transport, or as the resolver's failure.

### Upstream
- **Spec:**
  - §5.7 (spec:1263): REQUIRED fields "MUST be present and set"; implementations "SHOULD validate … and reject";
    required arrays MUST have ≥1 element.
  - §8.4.1 (spec:2012-2016, Agent Card canonicalization for signing): "Fields marked with `REQUIRED` MUST always be
    present, even if the field value matches the default". So for the spec, emitting REQUIRED fields at their default
    is the intended form.
  - ADR-001 (v1.0.1) adopts ProtoJSON but has no text on default omission (grep).
  - **A plain ProtoJSON encoder** (protobuf `MessageToDict` or `JsonFormat` with default options) omits no-presence
    fields that hold their default (`[]`, `{}`, `""`, `0`). `field_behavior` doesn't change that. Parsers accept
    missing fields.
- **Python decode:** fully lenient. The client parses the card with `ParseDict(…, ignore_unknown_fields=True)` and no
  REQUIRED check (`py/client/card_resolver.py:23-35`), and JSON-RPC results are parsed the same way. Python is strict
  only for **incoming request params** on the server: `validate_proto_required_fields` → -32602
  (`py/utils/proto_utils.py:327-361`; `request_handler.py:247-283`).
- **Python encode:**
  - ListTasks: `always_print_fields_with_no_presence=True` for the page fields (`py/server/routes/common.py:31-61`), so
    `tasks: []`, `nextPageToken: ""` and `totalSize: 0` are emitted. The same is true at v1.3.0 (`common.py:39`).
  - Card: `agent_card_to_dict` = `MessageToDict(card)` (omits defaults) merged with a v0.3 compat dict
    (`py/server/request_handlers/response_helpers.py:88-118`).
    - **Correction to V-SPEC/CORE:** the compat dict exists only if the card has an interface with an empty or v0.3
      `protocolVersion`. Otherwise `to_compat_agent_card` raises `VersionNotSupportedError` and the compat dict is `{}`
      (`py/compat/v0_3/conversions.py:917-931`).
    - So a 1.0-only Python card omits empty `skills`, `tags`, modes and `scopes`. Koog's own Python test server is
      1.0-only (`test-python-a2a-server/src/main.py:54-57`).
    - Missing REQUIRED card fields only produce a warning (`warn_on_missing_required_fields`, `proto_utils.py:370-400`;
      used at `agent_card_routes.py:102` and `response_helpers.py:90`).
- **TCK:** no test sends an empty ListTasks page or a card without these fields (not found in `tests/`).

### Valid (or tolerated) payloads that fail in Koog today
1. An empty `ListTasks` page or last page from a server using default ProtoJSON (`{}` or `{"pageSize":50}`) → client
   decode fails. **Spec-valid:** omission is just default-value encoding. Python servers are fine.
2. An OAuth AuthorizationCode, ClientCredentials or DeviceCode flow with empty scopes from a default-ProtoJSON
   encoder, **including a 1.0-only Python card** → the whole card fails in `AgentCardResolver`.
3. Non-conformant cards that Python serves with only a warning (no skills, a skill with no tags, no default modes) from
   a 1.0-only Python server → the card fails. These are §5.7 violations, so rejecting them follows the SHOULD.

### Options
1. **Lenient for the "legit default" set only (the review, plus `nextPageToken`).**
   - `tasks = emptyList()`, `nextPageToken = ""`, `pageSize = 0`, `totalSize = 0`, and `scopes = emptyMap()` on the
     three flows, each with `@EncodeDefault`, so Koog still emits them (§3.1.4, §8.4.1).
   - Fixes 1 and 2. The card arrays stay strict (§5.7 SHOULD). The API change is source-compatible (new defaults only).
2. **Option 1, plus lenient REQUIRED card arrays and `tags`** (decode defaults with `@EncodeDefault`).
   - Also fixes 3: robust against Python 1.0-only servers, matching Python's client.
   - But users can then build a `skills = emptyList()` card without noticing. Add a warning or `require` in Koog's
     server or card route if that matters.
3. **Fully lenient** (also REQUIRED strings and enums) for ProtoJSON parity. Not recommended: `""` ids are
   meaningless, and the errors would surface later and less clearly.

---

## D-W3 — JSON-RPC notifications, `"id": null`, envelope codes

### Koog server code path (unchanged since d487 except KDoc)
`J/JSONRPCServerTransport.kt`:
- `handleRequest` (`:94-137`) runs, in order:
  1. `parseJsonRequest` (`:422-439`). Body as a `JsonObject`; any `SerializationException` → `A2AParseException`
     (-32700). Then `id`, if present, through `RequestIdSerializer` (`J/serialization/Serialization.kt:120-135`: string
     or `Long` only); a failure → `A2AInvalidRequestException` (-32600).
  2. `parseJSONRPCRequest` (`:448-486`): **method first** (`:449-455`), then params (`:457-471`), then `jsonrpc`
     (`:473-476`), then id presence (`:479`).
- A non-A2A exception → -32603 plus a WARN log (`:352-365`).
- Error responses always serialize `"id"`, as `null` when unknown (`J/serialization/Serialization.kt:103-112`). HTTP
  status is 200, plain JSON (`ST/Routes.kt:133`).

| Input | Koog today | Response `id` | JSON-RPC 2.0 | Python (1.3.0 = main) | Koog wrong? |
|---|---|---|---|---|---|
| Invalid JSON / empty body | -32700 | null | -32700, id null (§5, §5.1) | -32700, id null | no |
| Batch `[{…}]` | **-32700** (`JsonObject` decode fails) | null | Batch processing expected ("should" respond with an Array, §6). If unsupported, the closest is -32600 | -32600 "Batch requests are not supported" (`jsonrpc_dispatcher.py:252-259`) | **yes** → -32600 |
| `[]` | **-32700** | null | a single -32600 (§6/§7) | -32600 (json-rpc lib `jsonrpc2.py:119-120` → generic catch `:271-276`) | **yes** |
| Scalar `5` / `"x"` | **-32700** | null | -32600 | -32600 ("Each request should be an object", `jsonrpc2.py:122-124`) | **yes** |
| `"id": null` | -32600 ("Invalid RequestId type": `JsonNull` is a `JsonPrimitive`, neither a string nor a long) | null | **Valid** ("MUST contain a String, Number, or NULL… SHOULD normally not be Null", §4) | **Accepted**, processed, null echoed (`:240-247`, `:282`) | policy |
| id bool / fractional / object / array / > Long | -32600 | null | invalid → -32600, id null | -32600, id null (bool explicit `:262-268`, test `tests/server/routes/test_jsonrpc_dispatcher.py:113-126`; float through the lib `jsonrpc2.py:102-105`). Python accepts big ints | no |
| Missing id (notification), known method | -32600 "No id parameter" | null | Server **MUST NOT reply** (§4.1) | **Processed and answered** with `"id": null` (`is_notification` is set but ignored: `:282`, `JSONRPC20Response(_id=None)`) | policy |
| Missing id + unknown method | -32601 (method checked first) | null | (a notification: no reply) | **-32601** too (the lib allows a missing id; method lookup `:299-303`) | cosmetic. TR-JSONRPC's "should be -32600" holds only under Koog's reject-notifications policy |
| `method` missing / non-primitive | -32600 | echoed | -32600 | -32600 | no |
| `method` number or `null` | **-32601** ("Method not found: null"; `.content` of a primitive) | echoed | -32600 (method MUST be a String) | -32600 ("Method should be string", `jsonrpc2.py:71-72`) | **yes** (minor) |
| `jsonrpc` missing / `"1.0"` | -32600, but -32601 if the method is also unknown | echoed | -32600 | -32600, checked before the method (`:260-266`) | ordering only |
| `"jsonrpc": 2.0` (number) | **accepted** (`.content == "2.0"`) | — | MUST be exactly the string "2.0" | -32600 (`body.get('jsonrpc') != '2.0'`) | **yes** |
| `"jsonrpc": {}` or `[]` | **-32603** plus WARN (`.jsonPrimitive` throws a non-Serialization exception) | echoed | -32600 | -32600 | **yes** |
| `params` array | -32602 | echoed | allowed by JSON-RPC (positional). A2A uses named params | -32602 (`ParseDict` fails, `:304-316`) | no |
| `params` scalar | -32602 | echoed | -32600 (params MUST be a Structured value, §4) | -32600 (lib `jsonrpc2.py:89-90`) | minor |
| `params: null` | -32602 (`toRequest`'s `JsonNull` branch `:315` is unreachable for explicit null) | echoed | -32600 strictly | -32602 by reading (`ParseDict(None, …)` raises → `InvalidParamsError`); not run | no (= Python) |
| Unknown top-level member | ignored | — | not addressed | **-32600** (lib `POSSIBLE_FIELDS`, `jsonrpc2.py:46-47,128-132`) | no (Koog is more lenient) |

- **A2A spec:**
  - §9.3 (spec:2270): "All JSON-RPC requests **MUST** follow the standard JSON-RPC 2.0 format", with an example
    using a string id.
  - §9.5 (spec:2443-2447) lists -32700 "invalid JSON" and -32600 "not a valid Request object".
  - There is nothing on notifications, null ids or batches, in v1.0.1 or main.
- **TCK:** no envelope tests. -32700 and -32600 appear only in `tck/requirements/base.py:354-406` bindings and in range
  checks. No A2A client sends notifications or null ids: Python uses `uuid4()` (`py/client/transports/jsonrpc.py:75-78`),
  the TCK uses `_next_id()` (`jsonrpc_client.py:100`), and Koog's `JSONRPCRequest.id` is non-null
  (`J/model/Messages.kt:26-27`).
- **Koog tests:** none for batch, scalar body, null id, missing id, numeric or object `jsonrpc`, or non-string method.
  `JSONRPCServerTransportTest` covers only invalid JSON (`:323-331`) and unknown method (`:314-320`).

### Options
1. **Keep rejecting null ids and notifications with -32600 (document it), and fix the wrong codes (the review's
   recommendation).** The fixes:
   - non-object body → -32600 (optionally the "Batch requests are not supported" message, like Python);
   - `jsonrpc` must be a **string** "2.0" (`isString`), and a non-primitive → -32600, not -32603;
   - a non-string or null `method` → -32600;
   - validate `jsonrpc` (and id) before resolving the method;
   - optionally scalar `params` → -32600.

   Nothing user-visible changes for conformant clients. It deviates from JSON-RPC 2.0 for null ids (allowed) and
   notifications (no reply), which the A2A §9.3 MUST arguably covers.
2. **Python parity:** accept `"id": null` and answer with `"id": null`, process notifications, and answer them too.
   Interop matches the reference. It is still non-conformant to JSON-RPC §4.1 (a reply to a notification), as Python
   is. A null-id success can't be told apart from a "couldn't detect id" error by id alone.
3. **Strict JSON-RPC:** accept the null id. Answer notifications with no JSON-RPC body (e.g. HTTP 204), either
   processed or dropped.
   - Processing an A2A method without returning its result is useless, and a dropped `SendMessage` is silent data loss.
   - Streaming methods have no meaningful notification form.

   Most correct on paper, least useful in practice.

Either way, add envelope tests for the table rows marked "yes".

---

## Discrepancies
- **Spec §5.7 vs proto:** `ListTasksResponse.tasks` is REQUIRED, but empty is normal (already noted). §5.7 "MUST be
  present" vs ProtoJSON default omission is unresolved upstream. §8.4.1 implies REQUIRED fields are emitted even at
  default.
- **Python vs JSON-RPC 2.0:** Python replies to notifications (§4.1 MUST NOT) and rejects unknown top-level members
  (which JSON-RPC doesn't require).
- **Python server ping vs Python client timeout:** a 15 s ping against the client's default 5 s read timeout. The
  reference client fails on silent streams against the reference server.
- **Python card serving:** REQUIRED-field violations only warn (`proto_utils.py:370-400`), so §5.7's SHOULD-reject
  becomes a warning.

## Open questions
1. D-W1: should the client transport set an infinite read/socket timeout for **streams** (option 4)? It overrides the
   caller's `socketTimeoutMillis` for streams only.
2. Adjacent (not in D-W1's scope): engine defaults also cut **unary** calls. A blocking `SendMessage` over 10 s fails on
   OkHttp and Apache5, and over 15 s on CIO (`Endpoint.kt:343-351`). Document it, or set per-request timeouts?
3. The gap before the first event: should Koog's server send response headers (or an initial comment) before the
   agent's first event on `SendStreamingMessage`? That revisits decision 3 (plain-JSON errors before the first event),
   which currently prevents it.
4. Apache5 idle timeout on an SSE body: a clean end (silent truncation) or a thrown `SocketTimeoutException`? It needs a
   matrix test, e.g. an idle-gap test in `HttpJSONRPCClientTransportTest` with short engine timeouts.
5. D-W2: if the card arrays stay strict, should Koog's own server warn or reject when serving a card that violates §5.7
   (empty `skills`, `tags`, modes)? Today it emits `[]` silently.
6. Raise upstream: empty `ListTasksResponse.tasks` vs §5.7, and what REQUIRED means under ProtoJSON omission.
