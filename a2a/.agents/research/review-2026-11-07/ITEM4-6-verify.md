# Items 4 (Low part), 5 and 6 re-verification: empty tenant, error messages and ErrorInfo, standalone HTTP server

**Sources checked:**
- Koog `a2a/` @ `d058286e0` (HEAD). The review was written at `d487f7b98`.
- A2A spec @ tag `v1.0.1` (`3303592`), read with `git show`. `main` @ `bf25688` changes nothing relevant: only a link in
  §3.3.2 and the `AgentInterface.url` comment.
- a2a-python @ `30c76b0` (= `v1.4.1`, latest 1.x, pulled 2026-12-10).
- Ktor 3.3.3 (`gradle/libs.versions.toml:25`). The TCK was not re-checked.

**Confidence:** high for the Koog facts (read and grep at HEAD), the spec citations and the Python citations.
Nothing was re-run. The review repros (INT-WIRE `emptyTenant`/`errorRoundTrip`, TR-SERVER-HTTP B/C) still apply,
because the code they hit has the same logic at HEAD; only its line numbers moved.

Paths: `T/` = `a2a-transport/a2a-transport-core-jsonrpc/src/commonMain/kotlin/ai/koog/a2a/transport/jsonrpc/`,
`H/` = `a2a-transport/a2a-transport-server-jsonrpc-http/src/commonMain/kotlin/ai/koog/a2a/transport/server/jsonrpc/http/`,
`S/` = `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/`, `py/` = a2a-python `src/a2a/`,
`spec:` = `docs/specification.md@v1.0.1`, `proto:` = `specification/a2a.proto@v1.0.1`.

---

## Item 4 (Low part only): `"tenant": ""` vs an omitted tenant. **Status: holds, on both sides.**

### Main #4 fix: the 5 sites still exist
The decision was `request.copy(tenant = ctx.tenant)`. These five calls still pass the client's DTO unchanged:

| Call | Site |
|---|---|
| GetTask | `S/A2AServer.kt:719` `taskStorage.get(request, ctx)` |
| ListTasks | `S/A2AServer.kt:739` `taskStorage.list(request, ctx)` |
| GetTaskPushNotificationConfig | `S/A2AServer.kt:867` `pushStorage.get(request, ctx)` |
| ListTaskPushNotificationConfigs | `S/A2AServer.kt:883` `pushStorage.list(request, ctx)` |
| DeleteTaskPushNotificationConfig | `S/A2AServer.kt:896` `pushStorage.delete(request, ctx)` |

All other storage calls already use `ctx.tenant`: `S/A2AServer.kt:553, 566, 662, 782, 850`, `S/turn/TurnManager.kt:558,
733`, `S/notifications/PushNotificationDispatcher.kt:274`, `S/tasks/TaskStorage.kt:41`.

### Claim vs HEAD
- **Server.** `T/JSONRPCServerTransport.kt:152-154`: `requestTenant` returns `content` for any string, so `""` stays
  `""`. `:132` `ctx.copy(tenant = requestTenant(..) ?: ctx.tenant)`: so `""` gives `ctx.tenant = ""`, and an omitted
  field gives the incoming `ctx.tenant`. That is `null`, because the route builds the context from headers only,
  `H/Routes.kt:121-123`. The `ServerCallContext.tenant` KDoc doesn't mention `""`
  (`a2a-core/.../transport/ServerTransport.kt:204-207, 214`).
- **Client.** `a2a-client/.../A2AClient.kt:271-275`: `requestTenant ?: card…firstOrNull{JSONRPC}?.tenant`.
  - A card interface with `"tenant": ""` decodes to `""`, and the client then sends `"tenant": ""`.
    `JSONRPCJson` has `encodeDefaults = false` and `explicitNulls = false` (`T/serialization/Serialization.kt:36-37`), but
    `""` is not the default (`null`), so it is encoded.
  - A caller's `request.tenant = ""` overrides the card's tenant, because `?:` falls back only on `null`.

### Spec
| Requirement | Tier | Bindings | Citation |
|---|---|---|---|
| Every request `tenant` is a plain proto3 `string` with no `optional`, so it has no presence: `""` and omitted are the same value | normative schema | all | proto:470-472, 649-651, 662-664, 676-678, 716-718, 727-729, 738-740, 749-751; `AgentInterface.tenant` proto:345-350 |
| Only the `optional` keyword distinguishes "set" from "omitted" | normative | all | §5.7 spec:1257, 1267 |
| The client sets `tenant` to exactly the value of the selected interface, and omits it if not set | MUST (client) | all | §8.3.2 spec:1993-2000 (rule 4) |

So normalizing `""` to "no tenant" is correct on both sides. Sending `"tenant": ""` is equivalent on the wire. Rule 4
says "omit", so omitting is the literal reading.

### Python (v1.4.1)
- **Server.** `ServerCallContext.tenant: str = ''` (`py/server/context.py:35`). The JSON-RPC dispatcher calls
  `apply_request_tenant(call_context, getattr(specific_request, 'tenant', ''))` (`py/server/routes/jsonrpc_dispatcher.py:326-328`).
  The params are parsed by protobuf `ParseDict`, so `""` and absent can't be told apart.
- **New in v1.4.1** (#1645, `16d0b5e`): `apply_request_tenant` keeps a tenant set by the context builder. A request that
  names a *different* non-empty tenant gets `InvalidParamsError` (`py/server/context.py:39-57`). An empty request
  tenant never conflicts (`:54` `elif tenant and …`).
- **Client.**
  - The tenant decorator is installed only `if selected_interface.tenant:` (`py/client/client_factory.py:392-395`).
  - `_resolve_tenant` is `tenant or self._tenant` (`py/client/transports/tenant_decorator.py:34-40, 50`), so a caller's
    `""` falls back to the card's tenant.
  - `MessageToDict` omits `""` (`py/client/transports/jsonrpc.py:77` etc.). Python never sends `"tenant": ""`.

### Options: where to normalize (server)
| # | Option | Consequences |
|---|---|---|
| N0 | Keep | `""` and omitted stay two tenants for custom storages. This contradicts proto3. |
| N1 | Transport: `requestTenant` → `takeIf { it.isString && it.content.isNotEmpty() }` (`T/JSONRPCServerTransport.kt:154`) | One line, and it also covers foreign clients. `""` acts as absent, so the `?: ctx.tenant` fallback applies as for an omitted field. The customizer sees `null`. The request DTOs still carry `""`. That is harmless after the main #4 fix, because `A2AServer` reads only `ctx.tenant`. A customizer could still return `""`. |
| N2 | `ServerCallContext` invariant: the constructor maps `""` to `null` (`tenant?.ifEmpty { null }`), plus the KDoc "`null` when absent or empty, never `""`" | Holds for every transport (a future REST `/{tenant}` segment, gRPC), for the customizer's output, and for contexts that users build. Small behaviour change in a public core class: `ServerCallContext(tenant = "").tenant == null`. This is the Kotlin equivalent of Python's single `''` value. On its own it does not give the N1 fallback: `""` would replace a pre-set `ctx.tenant` with `null`. |
| N3 | In `A2AServer` | Covers only `A2AServer`, not other `RequestHandler`s. It also needs a context copy per call, and the customizer still sees `""`. Not recommended. |

**Client:** C1. In `resolveTenant`, map `""` to `null` on both inputs:
`requestTenant?.ifEmpty { null } ?: cardTenant?.ifEmpty { null }`.
- The client then never sends `""`.
- A caller's `""` falls back to the card's tenant (Python parity).
- A caller can then no longer force "no tenant" against a card that declares one. Rule 4 doesn't allow that anyway.

**Recommendation:** N1 + N2 on the server (one line each, plus a KDoc line and a test each), and C1 on the client. The
server fix alone already covers foreign clients. C1 matters only for Koog clients talking to servers that don't
normalize.

---

## Item 5: raw exception messages and dropped A2A `ErrorInfo`. **Status: both parts hold.**

### Claim vs HEAD
- **Message.** `T/JSONRPCServerTransport.kt:362-389` `toJSONRPCErrorResponse`. Any non-A2A exception becomes
  `A2AInternalErrorException("Internal error: ${e.message}")` (`:373`), after `logger.warn(e)` with the request id
  (`:372`). Every error goes through it: the envelope (`:117, 127`), the dispatch (`:145`), the non-streaming path
  (`:249-250`) and the streaming path (`:274-279`).
- **Ways a message reaches it:**
  - The agent fails before any task event reaches the requester: `S/A2AServer.kt:510`
    `is TurnOutcome.Failed -> throw outcome.cause`. Per `S/turn/Turn.kt:106-110`, if a task exists the FAILED update ends
    the events, and the response returns before `:510`.
  - Any storage exception on GetTask, ListTasks or the push RPCs (`S/A2AServer.kt:719, 739, 867, 883, 896`), which have
    no mapping.
  - `customizeCallContext`.
- **`failureMessage` policy.** The `S/A2AServer.kt:905-906` KDoc says "clients see the message, so don't put exception
  details in it". The default is the generic `idGenerator.genericFailureMessage` (`:929-930`). So the two paths still
  disagree.
- **Tests.** No test asserts the `"Internal error: …"` text (grep of `*Test*.kt`).
- **ErrorInfo.** `T/JSONRPCServerTransport.kt:400-408` `toErrorData` adds the A2A `ErrorInfo(reason)` only if
  `e.details.none { it is ErrorInfo }`.
- **Domain.** `ErrorInfo.domain` is a body `val` fixed to `"a2a-protocol.org"`, and not a constructor parameter
  (`a2a-core/.../exceptions/ErrorData.kt:34-48`). So any `ErrorInfo` a user builds claims the A2A domain.
- **Koog's own non-protocol reasons.** They also claim the A2A domain:
  - `SLOW_CONSUMER` (`S/turn/TaskEventStream.kt:530`)
  - `STREAM_INTERRUPTED` (`:545`)
  - `SERVER_SHUTDOWN` (`S/turn/TurnManager.kt:1121`)

  All three are -32603. `A2AErrorReasons.forCode` gives `null` for -32603 (`a2a-core/.../exceptions/Exceptions.kt:46-57`),
  so no A2A reason is lost for them. Only the domain is wrong. The lost-reason case is a *user* `ErrorInfo` on an A2A
  error such as -32001 or -32004.
- **Positional calls.** None in the repo (`ErrorInfo("…"` grep). All calls use `reason =`.

### Spec
| Requirement | Tier | Bindings | Citation |
|---|---|---|---|
| Error responses carry a code, a human-readable message and optional details. Details SHOULD use `google.rpc` types such as `ErrorInfo` | MUST (code, message) / SHOULD (types) | all | §3.3.2 spec:538-544 |
| System errors: log them for diagnostics | SHOULD | all | §3.3.2 spec:530-534 |
| No leaking: only for authorization and not-found (`without leaking sensitive information…`, `MUST NOT reveal the existence`) | SHOULD / MUST | all | spec:513-514, 527 |
| Logs must not contain sensitive data | MUST | all | §13.4 spec:3197 |
| JSON-RPC: `data` entries carry `@type`. Implementations SHOULD use `google.rpc.ErrorInfo` "to refine error reporting". The example has one A2A `ErrorInfo` with `domain: a2a-protocol.org` and `metadata.taskId` | MUST (`@type`) / SHOULD (ErrorInfo) | JSON-RPC | §9.5 spec:2431-2437, 2455, 2482-2500 |
| gRPC: MUST include an `ErrorInfo` for A2A-specific errors (reason, `domain = "a2a-protocol.org"`) | MUST | gRPC | §10.6 spec:2687-2690 |
| HTTP+JSON: the same MUST (the "~2910" line) | MUST | HTTP+JSON | §11.6 spec:2910-2914 |

What this means:
- No spec text governs the message content of system errors, so the message part is hygiene and consistency, not
  conformance (as V-SPEC already found).
- For JSON-RPC, the A2A `ErrorInfo` is a SHOULD (MUST in the other bindings). It is defined only for *A2A-specific
  errors*, and its domain identifies the A2A reason. A non-A2A reason under that domain misattributes it, which is a
  `google.rpc.ErrorInfo` semantics point and not an A2A rule.
- Per Koog's `plan.md:231`, the TCK treats the ErrorInfo as MUST (JSONRPC-ERR-003). Not re-checked.

### Python (v1.4.1)
- **JSON-RPC echoes messages:**
  - `InternalError(message=str(error))` for any non-A2A exception (`py/server/routes/jsonrpc_dispatcher.py:185-186`),
    unary (`:364-367`) and SSE (`:605-612`), each after `logger.exception`.
  - An agent failure is delivered to the requester as the error event (`py/server/agent_execution/active_task.py:144-160`,
    re-raised at `:254`).
- **REST hides them:** a non-A2A exception becomes `message='unknown exception'` with no details
  (`py/utils/error_handlers.py:129-133`). So Python itself is inconsistent across bindings.
- **ErrorInfo:**
  - `build_error_details` *always* emits one leading A2A `ErrorInfo{reason, domain: a2a-protocol.org, metadata: error.data}`
    (`py/utils/error_handlers.py:42-51, 54-65`). For `InvalidParamsError` it then appends a `BadRequest` (`:67-81`).
  - The JSON-RPC response uses it for every `A2AError` (`py/server/request_handlers/response_helpers.py:136-144`),
    including standard codes: `INVALID_PARAMS`, `INTERNAL_ERROR`, etc. (`py/utils/errors.py:163-202`).
  - Python has no API for custom `ErrorInfo` details, so the "custom domain" question doesn't arise there.
- **Python client:** reads the *first* `ErrorInfo`'s metadata (`py/client/transports/jsonrpc.py:297-309`).
  - When a Koog error carries a user `ErrorInfo`, Python gets the user's metadata as the A2A metadata.
  - When a Koog error puts metadata only on a later `ErrorInfo`, Python misses it.

### Options: message
| # | Option | Consequences |
|---|---|---|
| M0 | Keep (= Python JSON-RPC) | Internals leak (`connect to db-prod-3:5432 as svc_user failed`), and it contradicts the `failureMessage` KDoc. |
| M1 | Fixed `"Internal error"` for non-A2A exceptions in `toJSONRPCErrorResponse` (`:373`). The cause is already logged with the request id (`:372`) | One place covers the agent, storages, the customizer and serializers. An explicit `A2AInternalErrorException` keeps its message. Matches Python REST. No existing test breaks. The kotlinx messages in -32700/-32602/-32600 (`:330, 437, 451`) quote the caller's own input and can stay. |
| M2 | Configurable (a constructor flag or an `internalErrorMessage: (Exception) -> String`) | More API. The existing opt-in, overriding `protected open toJSONRPCErrorResponse`, is **unreachable for the standalone server**: `HttpJSONRPCServerTransport` is `final` (`H/HttpJSONRPCServerTransport.kt:48`). See item 6. |
| M3 | Map only in `A2AServer` (`:510`) | Misses the storage and customizer paths. |

### Options: ErrorInfo
| # | Option | Consequences |
|---|---|---|
| E0 | Keep | The A2A reason is lost whenever a user adds any `ErrorInfo`, and Python clients read the wrong metadata. |
| E1 | Always prepend the A2A `ErrorInfo` when `reason != null`, and append the user details after it (Python order). Refinement: if the details already contain an `ErrorInfo` with `reason == e.reason` and the A2A domain, move that one first instead of adding a second, so users can still put metadata on the protocol `ErrorInfo` (as in the spec example) | Fixes the reason loss and Python interop. It's a wire change only for users who relied on replacing the reason. |
| E2 | `data class ErrorInfo(reason, domain = "a2a-protocol.org", metadata = null)` with `@EncodeDefault` on `domain` (CORE-04), and Koog's own three reasons under a Koog domain | Custom domains become possible, and `equals` includes `domain`. Source break only for positional `ErrorInfo(r, metadata)`; none in the repo. Wire change for clients that match `SLOW_CONSUMER`/`SERVER_SHUTDOWN` by domain; the Koog client doesn't. |
| E3 | Also emit an `ErrorInfo` for the standard JSON-RPC codes (Python parity) | Not required: the spec defines it for A2A-specific errors. Optional. |

**Recommendation:** M1 + E1 + E2. E3 is not needed. Keep `toJSONRPCErrorResponse` as the opt-in override, and make it
reachable for the standalone server via item 6.

---

## Item 6: the standalone HTTP server. **Status: all five points hold.**

### Claim vs HEAD (`H/HttpJSONRPCServerTransport.kt`)
| Finding | HEAD evidence | Holds? |
|---|---|---|
| TR-SERVER-HTTP-01: `stop()` hangs after `start(wait = true)` | `start` is `serverMutex.withLock { … }` (`:91`), and `server = embeddedServer(…).startSuspend(wait = wait)` (`:94, 109`). With `wait = true`, the lock is held for the whole run and `server` stays `null`. `stop()` waits on the same lock (`:119`), and if it ever got it, it would still fail `check(server != null)` (`:120`). **New:** `boundPort()` (`c6444b009`) takes the same lock (`:133`), so it hangs as well during `wait = true`. Its KDoc says to call it after `wait = false` (`:129`) | Yes |
| TR-SERVER-HTTP-02: CORS | `install(CORS) { anyHost(); allowNonSimpleContentTypes = true }` (`:98-101`), with no `allowHeader`. A preflight that lists `a2a-version`, `a2a-extensions` or `authorization` gets 403 (review repro C, Ktor 3.3.3 CORS) | Yes |
| TR-SERVER-HTTP-04: a failed or cancelled `start` leaves a server running | `server` is assigned only from the result of `startSuspend` (`:94, 109`), with no `catch`/`finally` cleanup | Yes (Plausible, not reproduced) |
| TR-SERVER-HTTP-05: final subclass, no configure hook | `public class HttpJSONRPCServerTransport(…) : JSONRPCServerTransport(…)` (`:48-51`). `start` has no `host` (binds all interfaces) and no `Application.() -> Unit` hook (`:80-90`). `serverMutex` is still a `var` (`:57`, TR-SERVER-HTTP-06) | Yes |
| INT-WIRE-10: separate card | `start(agentCard = …)` (`:85`). `A2AServer.agentCard` is `protected` (`S/A2AServer.kt:345`), and `RequestHandler` doesn't expose a card | Yes |

### Spec
- No CORS, browser or host text in v1.0.1 (V-SPEC grep).
- Clients MUST send `A2A-Version` on each request (§3.6.1 spec:712). Service parameters MUST be HTTP headers (§9.2
  spec:2242-2246). So every conformant cross-origin browser client preflights `a2a-version`.
- This is not a server conformance requirement, but the fixed CORS defeats its only purpose.

### Python (v1.4.1)
- There is no standalone server and no CORS anywhere in `py/` (grep for `cors` and `uvicorn`). Python ships only route
  factories, and users mount them in their own Starlette or FastAPI app:
  - `create_jsonrpc_routes(request_handler, rpc_url, context_builder, …)` (`py/server/routes/jsonrpc_routes.py:28-34`)
  - `create_agent_card_routes(agent_card, …)` (`py/server/routes/agent_card_routes.py:76-81`)
  - `add_a2a_routes_to_fastapi` (`py/server/routes/fastapi_routes.py:111`)
- The card is passed separately from the handler, the same as Koog's INT-WIRE-10.

### Callers (breaking-change impact)
| Caller | Use |
|---|---|
| TCK SUT `test-tck/a2a-test-server-tck/src/main/kotlin/ai/koog/a2a/test/tck/Main.kt:69-76` | `start(Netty, …, wait = true, agentCard = …)` |
| `a2a-server/src/jvmTest/…/jsonrpc/BaseA2AServerJsonRpcTest.kt:33, 56-67, 97` | `start(port = 0)` + `boundPort()` + `stop()` |
| `a2a-server/src/jvmTest/…/jsonrpc/A2AServerJsonRpcWireTest.kt:106, 140-151, 290, 346` | the same |
| `a2a-transport-server-jsonrpc-http/src/jvmTest/…/HttpJSONRPCServerTransportTest.kt:164, 205, 234, 285, 333` | used only as a `JSONRPCServerTransport` in `a2aJsonRpcTransportRoute`; trivially swapped |
| the same file `:455-510` | start/stop/customizer/boundPort tests |
| `examples/simple-examples/…/a2a/simplejoke/Server.kt:68-78`, `…/advancedjoke/Server.kt:68-78` | `start(CIO, …, wait = true)` |
| KDoc: `S/A2AServer.kt:272-285, 294`; `H/Routes.kt:42`; the class's own KDoc | examples |
| Docs: `docs/docs/a2a/a2a-server.md:262, 289, 350, 471, 565`; `docs/docs/a2a/a2a-koog-integration.md:242` | examples and prose |
| `agents/` modules | **none** (grep) |

### Options
| # | Option | What changes | Breaking? | Leaves open |
|---|---|---|---|---|
| S1 | **Fix in place** | Under the lock, build and assign `server`, then `startSuspend(wait = false)`. On failure or cancellation, `stopSuspend` and reset (TR-04). Release the lock. If `wait`, suspend on a waiter that `stop()` completes, and decide whether a cancelled waiter stops the server. CORS: `allowHeader(A2A_VERSION, A2A_EXTENSIONS, Authorization)` (constants in `a2a-core/.../consts/A2AHeaders.kt:11, 17`). Add the defaulted parameters `host` and `configure: Application.() -> Unit`, plus maybe `cors: (CORSConfig.() -> Unit)?` (`null` = no CORS). `serverMutex` becomes a `val` | Source-compatible (new defaulted parameters). Binary-incompatible for `start` (`$default` changes); acceptable in 0.x | TR-05 (custom transports can't use it, and the `toJSONRPCErrorResponse` override stays unreachable), INT-WIRE-10, D-A4 naming. We still own the lifecycle code |
| S2 | **Composition class** (INT-ARCH change 10, D-A4 rename), e.g. `JsonRpcHttpServer(transport: JSONRPCServerTransport)` plus a `(requestHandler)` convenience constructor, with `start/stop/boundPort/host/configure/cors` and the S1 lifecycle fix inside | Works with any customized transport (fixes the item 5 M2 gap) | Yes: every caller above changes the type and constructor. Call shape stays `start`/`stop`/`boundPort` | We still own the lifecycle code |
| S3 | **Factory that returns Ktor's server**, e.g. `fun a2aJsonRpcServer(engineFactory, port, host, path, transport, agentCard?, …, configure): EmbeddedServer<*, *>`, not started | Ktor owns the lifecycle: `start(wait)`, `stop(…)`, `engine.resolvedConnectors()`. TR-01 and TR-04 disappear by construction. `boundPort()` (just added) goes, and the test fixtures use `resolvedConnectors().first().port` | Yes, as S2. The call shape also changes (`.start(wait = true)`) | Hypothesis to check with a test: Ktor's `stop()` from another coroutine ends a `start(wait = true)` on CIO and Netty (the standard Ktor pattern) |
| S4 | **Drop the standalone server**, document the routes only (Python parity) | Callers write `embeddedServer(E, port) { install(SSE); routing { a2aJsonRpcTransportRoute(…); a2aAgentCardRoute(…) } }`, about 8 lines | Yes, the largest edit: TCK SUT, 2 examples, 2 fixtures and docs each grow by these lines | Users must know `install(SSE)` (the route checks it, `H/Routes.kt:115-116`) and CORS. We lose the prototyping convenience |

INT-WIRE-10 is independent of the option. Either expose the public card on `A2AServer` (now `protected`,
`S/A2AServer.kt:345`) or `RequestHandler`, and default the card from it. Or document that the same object must be
passed twice (Python parity). In S3 and S4 the card is passed explicitly anyway.

**Recommendation:**
- If D-A4 is "now", take **S3**. It is the least own code and has no lifecycle to get wrong. `configure` covers
  CORS, auth and plugins, and any `JSONRPCServerTransport` subclass works. Prefer S2 if an owned
  `start`/`stop`/`boundPort` API matters more than Ktor's.
- If D-A4 is "never", take **S1**.
- Either way, include the three `allowHeader`s, `host`, and an opt-out for CORS.

---

## Open questions for the user
1. **#4 (adjacent to the main fix).** Python v1.4.1 now *rejects* (InvalidParams) a request tenant that differs from
   the tenant the context builder set (`py/server/context.py:39-57`). Koog's customizer silently overrides it. Adopt
   the rejection?
2. **#4 client.** A caller's `request.tenant = ""` falls back to the card's tenant, as in Python. OK?
3. **#5.** Which Koog domain string should the server's own reasons use (`SLOW_CONSUMER`, `STREAM_INTERRUPTED`,
   `SERVER_SHUTDOWN`)? Should Koog also emit an `ErrorInfo` for standard JSON-RPC codes (E3)?
4. **#5 (not verified).** `TurnOutcome.Failed.cause` is a `Throwable` (`S/turn/Turn.kt:110`), rethrown at
   `S/A2AServer.kt:510`. The transport catches only `Exception` (`T/JSONRPCServerTransport.kt:144, 249, 277-278`), so
   an agent `Error` would not become a JSON-RPC error. This needs its own check.
5. **#6.** The D-A4 decision (now or never) picks S1 versus S2/S3/S4. Also: should the new API install CORS by default
   (Python installs none)? Should the default host stay `0.0.0.0`? Should a cancelled `start(wait = true)` stop the
   server (S1/S2)?
6. **TCK.** Not re-checked for `tenant: ""`, error messages, `ErrorInfo` order or CORS.
