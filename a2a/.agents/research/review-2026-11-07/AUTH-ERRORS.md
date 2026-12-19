# Authentication / authorization errors: what A2A, the SDKs and the test suites do, and what Koog should do

**Sources checked:**
- A2A spec repo `a2aproject/A2A` @ `v1.0.1` (baseline; identical to the local copy `spec-v1.0.1/specification.md`) and `main` @ `bdd9c9e` (2026-12-15, `v1.0.1-113`).
- a2a-python @ `a8e1276` (main, 2026-12-14, `v1.4.1-1`), plus issue a2aproject/a2a-python#1410 and closed PR #1543.
- a2a-tck @ `5e6f37c` (main, 2026-11-18). Koog pins `d4d6fae` (`test-tck/setup_tck.sh:9`), 3 commits behind; the auth-relevant code below is in both.
- ACTS (A2A Conformance Test Suite, in `a2aproject/a2a-itk`) @ `b6b7280` (main, 2026-12-16), `scenarios/acts/auth-security.acts.yaml`. This is not the a2a-tck, but the official SDKs run it in CI (a2a-python `.github/workflows/acts.yaml`).
- a2a-go @ `1f82680` (main, 2026-12-07; latest release v2.9.0), a2a-java @ `8dee5f9` (main), a2a-js @ `e324a1c` (main): only the files cited below.
- Ktor `ktor-server-auth` @ tag `3.3.3` (Koog's `ktor3` version): `UnauthorizedResponse.kt`, `BearerAuth.kt`, `BasicAuth.kt`, `AuthenticationInterceptors.kt`.
- Koog @ `eugenethedev/a2a-1.0` (`d5889a6f6`).

**Confidence:** high for the facts. The spec, Python, TCK and Ktor findings come from reading the code and text. The code choice in the recommendation is a judgement call: upstream has not standardized one.

## Summary

- **The spec defines no A2A error, JSON-RPC code or `ErrorInfo.reason` for authentication or authorization.**
  - §3.3.2 makes rejection a MUST. Its only examples are HTTP 401/403, gRPC `UNAUTHENTICATED`/`PERMISSION_DENIED` and "JSON-RPC custom error".
  - The §5.4 table and the §9.5 code list have no auth row.
  - `main` changes none of this.
  - The spec's text puts identity at the HTTP/transport layer. The explanatory topic doc says a failed or missing credential *should* get HTTP 401 with `WWW-Authenticate`, and insufficient permission HTTP 403. The spec says nothing about the HTTP status of a JSON-RPC response that carries an error.
- **Python SDK:** no auth error type. Authentication is Starlette middleware, and `request.user` becomes `ServerCallContext.user`.
  - An `A2AError` raised in a handler is answered at HTTP 200 on JSON-RPC.
  - Any other exception becomes `-32603` on JSON-RPC and 500 on REST.
  - A Starlette `HTTPException` re-raised from the JSON-RPC dispatcher does keep its status.
  - Issue #1410 asks for `PermissionDeniedError` (and a contributor offers `UnauthenticatedError`), using a2a-go's codes. It is open, and maintainers agree in principle. PR #1543, which proposed `-32010`, was closed.
  - The ITK fixtures of python, go and java all reject at the HTTP layer with 401 + `WWW-Authenticate` / 403 and a `google.rpc.Status` JSON body, on the JSON-RPC mount too.
- **a2a-tck:** auth requirements exist (`AUTH-SERVER-002`, `AUTH-SCOPE-003`) but no test runs them, and the TCK cannot send credentials.
  - The only auth-aware logic is the extended-card probe. It treats HTTP 401/403 as "auth required", so the CARD-EXT tests are skipped.
  - A JSON-RPC custom error at HTTP 200 on `GetExtendedAgentCard` is classified `WRONG_ERROR` and **fails** CARD-EXT-001/002.
- **ACTS** (`SEC-AUTH-001/002/004`, JSON-RPC) accepts HTTP 200, 401 or 403, but the body must contain an `error` key. `SEC-AUTH-006` (REST, SHOULD) and `SEC-EXTCARD-*` (REST) need 401/403.
- **a2a-go** is the only SDK with first-class errors:
  - `ErrUnauthenticated` → JSON-RPC **-31401**, HTTP 401, gRPC `UNAUTHENTICATED`.
  - `ErrUnauthorized` → **-31403**, HTTP 403, gRPC `PERMISSION_DENIED`.
  - JSON-RPC errors are still sent at HTTP 200, and its client maps a bare 401/403 to these errors.
  - a2a-java uses HTTP 401/403 only (Quarkus security), with no JSON-RPC code. a2a-js has no auth error class.
- **Koog:**
  - Any non-`A2AException` thrown in `customizeCallContext`/`checkRequest` becomes `-32603 Internal error`.
  - Every JSON-RPC response, error or not, is sent at HTTP 200.
  - `A2AServerException` only allows codes `-32099..-32000`, so `-31401`/`-31403` would have to subclass `A2AException` directly. They would sit next to `A2AParseException`/`A2AInternalErrorException`.
  - `A2AUnknownException(message, errorCode, details)` is already public, so a user can send `-31401` today without new API.
  - Wrapping `a2aJsonRpcTransportRoute` in Ktor `authenticate {}` works: an unauthenticated request gets 401 + `WWW-Authenticate` before the route body runs. The 401 has an **empty body**, which fails ACTS's `body.error exists`.

## Recommendation

Use options **(a) + (b)** below. It is an API decision, so per `a2a/CLAUDE.md` it needs the user's approval.

1. Document HTTP-layer authentication as the primary pattern: Ktor `authenticate { a2aJsonRpcTransportRoute(...) }`, which gives 401 + challenge, and say how to add a body.
2. Add `A2AUnauthenticatedException` (`-31401`, reason `UNAUTHENTICATED`) and `A2APermissionDeniedException` (`-31403`, reason `PERMISSION_DENIED`) for denials decided in `checkRequest`. They are sent like every other Koog JSON-RPC error, at HTTP 200.
3. Rewrite the `A2AServer` KDoc example to use them:
   - `A2AUnauthenticatedException` when the user is missing (defence in depth).
   - `A2APermissionDeniedException` for the method permission.
   - `TaskNotFound` (via a user-scoped `TaskStorage`) for other users' tasks.
4. Mark the codes as not defined by the A2A specification and aligned with a2a-go.

If the user does not want to commit to codes before upstream decides, choose **(a')**: no new API, and the KDoc throws `A2AUnknownException(..., -31401/-31403)`.

Do not do (c) (HTTP 401/403 for these JSON-RPC errors) now. It breaks Koog's own client, which uses `expectSuccess` and so drops the body, and the Python SDK never does it.

## Requirements

| # | Requirement | Tier | Bindings | Citation (spec v1.0.1 unless noted) |
|---|---|---|---|---|
| R1 | Reject requests with invalid or missing credentials | MUST | all | §3.3.2, `specification.md:504-505` |
| R2 | Include authentication challenge info in the error response; name the required scheme | SHOULD | all | §3.3.2 `:506-507`; §7.4 `:1896-1897` |
| R3 | Authentication error codes: "HTTP `401 Unauthorized`, gRPC `UNAUTHENTICATED`, JSON-RPC custom error" | example only (not normative) | all | §3.3.2 `:508` |
| R4 | Return an authorization error when the authenticated client lacks permissions | MUST | all | §3.3.2 `:512` |
| R5 | Say which permission/scope is missing, without leaking resource info | SHOULD | all | §3.3.2 `:513` |
| R6 | Do not reveal the existence of resources the client cannot access | MUST NOT | all | §3.3.2 `:514`; §13.1 `:3098` |
| R7 | Authorization error codes: "HTTP `403 Forbidden`, gRPC `PERMISSION_DENIED`, JSON-RPC custom error" | example only | all | §3.3.2 `:515` |
| R8 | Inaccessible resource → not-found error; do not tell "does not exist" from "not authorized" | MUST / SHOULD NOT | all | §3.3.2 `:526-527` |
| R9 | Authenticate every incoming request | MUST | all | §7.4 `:1895` |
| R10 | Use binding-specific error codes for authentication challenges/rejections | SHOULD | all | §7.4 `:1896` |
| R11 | Authorization checks on every operation; Get/List/Cancel/Subscribe/push-config scoped to the caller | MUST | all | §13.1 `:3079-3093` |
| R12 | `GetExtendedAgentCard` MUST require authentication | MUST, capability:`extendedAgentCard` | all | §3.1.11 `:423`; §13.3 `:3142-3143` |
| R13 | Same auth schemes on every binding the agent declares | MUST | multi-binding | §5.1 `:1152` |
| R14 | Every error carries code, message, optional details (`@type`, `google.rpc.ErrorInfo` SHOULD) | MUST / SHOULD | all | §3.3.2 `:537-545`; §9.5 `:2431-2447` |
| R15 | A2A-specific errors use `-32001..-32099` | MUST (range) | JSON-RPC | §9.5 `:2449-2451` |

For Koog (JSON-RPC over HTTP only):
- R1, R4, R6, R8, R9 and R11 are relevant and are the deployer's job (Koog ships no authentication).
- R2/R10 are SHOULD, and only HTTP-layer rejection (`WWW-Authenticate`) meets them.
- R12 applies because Koog serves `GetExtendedAgentCard`.

## Details

### Q1. Spec (v1.0.1 and main)

- **§3.3.2** (`:498-527`): the five error categories. Authentication and authorization are *categories*, not entries in the **A2A-Specific Errors** table (`:549-558`), which has no auth error.
- **§5.4** (`:1176-1190`): the canonical mapping lists only `TaskNotFoundError` … `VersionNotSupportedError` (`-32001..-32009`). There is no auth row, so no JSON-RPC code, gRPC status or HTTP status is defined for auth.
- **§9.5** (`:2431-2503`):
  - Standard JSON-RPC codes plus "A2A-specific errors use codes in the range `-32001` to `-32099`".
  - `data` entries need `@type`, and `google.rpc.ErrorInfo` is a SHOULD.
  - The spec says nothing about the HTTP status of JSON-RPC responses: no JSON-RPC error example shows one, and §9.1 (`:2233-2240`) only fixes `application/json`.
- **§10.6** (`:2677-2694`, gRPC) and **§11.6** (`:2896-2916`, REST): `ErrorInfo` with `reason` = "A2A error type in UPPER_SNAKE_CASE without the Error suffix" and `domain = "a2a-protocol.org"` is required *for A2A-specific errors*. With no A2A auth error type, there is no defined `reason` such as `UNAUTHENTICATED`/`PERMISSION_DENIED` in the `a2a-protocol.org` domain.
- **§7** (`:1871-1907`):
  - §7 intro, `:1873`: "Identity information is handled at the protocol layer, not within A2A semantics."
  - §7.3 has credentials go in "protocol-appropriate headers or metadata".
  - §7.4 has the MUST/SHOULDs above.
  - §7.5 says authorization logic is implementation-specific.
  - §7.6 (`TASK_STATE_AUTH_REQUIRED`) is in-task authorization, a different mechanism.
- **§13.1** (`:3073-3099`) covers authorization scoping, and **§13.3** (`:3136-3158`) extended-card access control.
- **`a2a.proto`**: no error messages at all; auth appears only as `SecurityScheme`s, `AuthenticationInfo` (push) and `TASK_STATE_AUTH_REQUIRED`.
- **Topic doc** (explanatory, not normative), `docs/topics/enterprise-ready.md` @ v1.0.1, lines 30-56:
  - "Identity is established at the transport/HTTP layer"; JSON-RPC payloads carry no identity.
  - On failure the server "**should** respond with a standard HTTP status code": `401` with a `WWW-Authenticate` header for missing/invalid credentials, `403` for valid but insufficient credentials.
- **main vs v1.0.1:** `git diff v1.0.1 main` on `specification.md`/`a2a.proto` changes nothing here. It only adds §7.6.4 "In-Task Authorization Scope" (main `:1941`), which is about `AUTH_REQUIRED` and is unrelated. The upstream issue search found no proposal for a standard auth error code.

**Answer to "HTTP layer or inside JSON-RPC?"** The spec allows both: its example list includes HTTP 401 and a "JSON-RPC custom error". The non-normative topic doc, the challenge SHOULDs (R2/R10, which only HTTP `WWW-Authenticate` can carry well) and every ITK fixture point to HTTP-layer 401/403 for *authentication*. Method-level *authorization* decided after the JSON-RPC body is parsed can only be a JSON-RPC error, unless the server writes an HTTP status for it.

### Q2. Python SDK (main `a8e1276`)

- **Error types:**
  - `src/a2a/utils/errors.py:18-120` has `A2AError` and its subclasses, with no auth error.
  - `JSON_RPC_ERROR_CODE_MAP` (`:145-160`) and `A2A_ERROR_MAPPING` (`:163-203`) have no 401/403/`UNAUTHENTICATED`/`PERMISSION_DENIED`.
  - `rg` over `src/` (excluding generated types/compat) finds no `Unauthenticated*Error`/`PermissionDenied*`.
- **Identity:**
  - `src/a2a/server/routes/common.py:130-153` (`DefaultServerCallContextBuilder`) copies `request.auth` into `state['auth']`, and sets `user = StarletteUser(request.user)` if Starlette's `AuthenticationMiddleware` populated `scope['user']`, else `UnauthenticatedUser()`.
  - `ServerCallContext.user` defaults to `UnauthenticatedUser` (`src/a2a/server/context.py:34`; `src/a2a/auth/user.py:20-31`).
  - The test `tests/server/test_integration.py:490-546` installs `AuthenticationMiddleware` with an always-authenticating backend and checks `context.user.user_name`. The response is HTTP 200.
  - Starlette's `AuthenticationMiddleware` does not reject on its own; its default `on_error` answers **400** plain text (`.venv/.../starlette/middleware/authentication.py:51-52`, Starlette 1.0.0).
- **JSON-RPC handler** (`src/a2a/server/routes/jsonrpc_dispatcher.py:341-368`):
  - An `A2AError` from a handler becomes a JSON-RPC error response at HTTP 200.
  - A Starlette `HTTPException` (other than 413) is **re-raised** (`:355-361`), so Starlette answers with that status and headers (`starlette/middleware/exceptions.py:65-69`: `PlainTextResponse(detail, status, headers)`). A handler or context builder can therefore produce 401 + `WWW-Authenticate` on JSON-RPC, with a plain-text body (an interpretation of the code; no test).
  - Any other exception becomes `-32603` (`:364-368`).
- **REST handler** (`src/a2a/utils/error_handlers.py:103-133, 188-193`):
  - `@rest_error_handler` catches every exception.
  - Mapped `A2AError`s get their status.
  - Everything else, an `HTTPException` included, becomes **500 `INTERNAL` "unknown exception"**. The context builder runs inside the wrapped handler (`src/a2a/server/routes/rest_dispatcher.py:107-121, 174-193`), so on REST, auth must happen in middleware before the route.
- **Client:**
  - Bare HTTP 401/403 surface as `A2AClientError` "HTTP Error 403" (`tests/client/transports/test_jsonrpc_client.py:571-594`, `tests/client/transports/test_rest_client.py:184, 409-434`).
  - The body is not mapped to an auth error.
- **ITK fixture** (`itk/main.py:551-600, 603-636, 783-795`, added by #1243):
  - Starlette middleware on the **JSON-RPC and REST sub-apps** answers 401 + `WWW-Authenticate: Bearer realm="a2a", scheme="bearerAuth"`, or 403.
  - The body is `{"error":{"code":401|403,"status":"UNAUTHENTICATED"|"PERMISSION_DENIED","message":…,"details":[ErrorInfo{reason: same, domain:"a2a-protocol.org"}]}}`.
  - That is a `google.rpc.Status` shape, not a JSON-RPC response, even on the JSON-RPC mount.
- **Upstream direction:**
  - Issue a2aproject/a2a-python#1410 (open, 2026-11-01) asks for `PermissionDeniedError` with HTTP 403, gRPC `PERMISSION_DENIED`, "an SDK-owned JSON-RPC custom error mapping" and `ErrorInfo` reason `PERMISSION_DENIED`.
  - A maintainer agreed (2026-11-02) and, as a workaround, told users to reject in ASGI middleware or a gRPC interceptor.
  - A contributor (2026-11-18) offered `PermissionDeniedError` + `UnauthenticatedError` "mapped the way a2a-go does it (JSON-RPC -31403/-31401, HTTP 403/401, gRPC …)".
  - PR #1543 (`PermissionDeniedError`, JSON-RPC **-32010**, reason `PERMISSION_DENIED`) was closed unmerged on 2026-12-01 ("CI is not passing").

### Q3. TCK (a2a-tck main `5e6f37c`; pinned `d4d6fae` has the same code)

- **Requirements without tests:**
  - `tck/requirements/auth.py:69-81` `AUTH-SERVER-002` (§7.4 MUST authenticate every request).
  - `:193-205` `AUTH-SCOPE-003` (§3.3.2 MUST NOT reveal resources).
  - `AUTH-SCOPE-001/002` (§13.1).
  - None of these IDs appears under `tests/compatibility/`. The TCK has no credential support (`rg` for `Authorization|bearer|auth.token` in `run_tck.py`, `tck/`, `tests/compatibility/conftest.py` finds nothing).
- **Only auth-aware logic:**
  - `tck/validators/extended_card.py:21-54` sorts a `GetExtendedAgentCard` response into success → CONFIGURED; **HTTP status 401/403** (or gRPC `UNAUTHENTICATED`/`PERMISSION_DENIED`) → AUTH_REQUIRED; `ExtendedAgentCardNotConfiguredError` → NOT_CONFIGURED; anything else → `WRONG_ERROR`.
  - CARD-EXT-001/002 (`tests/compatibility/core_operations/test_error_handling.py:410-437, 485-509`) skip on AUTH_REQUIRED and **fail** on WRONG_ERROR.
  - So on JSON-RPC, a server that denies the extended card with a JSON-RPC custom error at HTTP 200 (e.g. `-31401`) fails these tests. HTTP 401/403 passes.
- **JSON-RPC client caveat:** `tck/transport/jsonrpc_client.py:104-122` calls `response.json()` and catches only `httpx.HTTPError`. A 401 with an empty or non-JSON body (Ktor's default `UnauthorizedResponse`) would raise `JSONDecodeError` and error the test. This is an interpretation; the main suite cannot run against an auth-enforcing SUT anyway.
- **ACTS** (`a2aproject/a2a-itk` @ `b6b7280`, `scenarios/acts/auth-security.acts.yaml`; a separate suite, `spec_version: "1.1"` at `:2`):
  - `SEC-AUTH-001` (`:12-61`, MUST, JSON-RPC): an unauthenticated `SendMessage` must get status `one_of: [200, 401, 403]` and a body with `error` present.
  - `SEC-AUTH-002` (`:63-112`, MUST, JSON-RPC): an insufficient token must get `[200, 403]` and `error` present.
  - `SEC-AUTH-003` (`:114-148`): another user's task must give `TaskNotFoundError`, the same as a missing one.
  - `SEC-AUTH-004` (`:150-190`): unauthenticated `GetTask` must get `[200, 401, 403]` with `error`.
  - `SEC-EXTCARD-001/002/004` (`:345-463`, REST) need `[401, 403]` with `error`.
  - `SEC-AUTH-006` (`:465-498`, SHOULD, REST) needs `[401, 403]`.
  - None of them checks `WWW-Authenticate` or a specific JSON-RPC code. They are preconditioned on the card declaring `authentication` (security schemes and requirements).
  - **Both** a JSON-RPC error object at 200 and a `google.rpc.Status` at 401/403 satisfy the JSON-RPC tests. An empty 401 body does not.

### Q4. Other SDKs (only the auth error type/code)

| SDK | Auth error types | JSON-RPC | HTTP (REST) | gRPC | `ErrorInfo.reason` | Citation |
|---|---|---|---|---|---|---|
| a2a-go | `a2a.ErrUnauthenticated`, `a2a.ErrUnauthorized` | **-31401**, **-31403**, sent at HTTP 200 (server never sets the status for JSON-RPC errors) | 401 / 403 | `UNAUTHENTICATED` / `PERMISSION_DENIED` | `UNAUTHENTICATED` / **`UNAUTHORIZED`** on JSON-RPC; REST `status` `PERMISSION_DENIED` | `a2a/errors.go:76-80, 109-110`; `internal/jsonrpc/jsonrpc.go:88-89, 184-193, 205-241`; `a2asrv/jsonrpc.go:438-445`; `internal/rest/rest.go:230-231, 358-361`; `internal/grpcutil/errors.go:47-48`. Introduced in "feat: custom errors (#180)", 2026-01. |
| a2a-go client | the same | maps a bare HTTP 401/403 on JSON-RPC to the same errors, and parses a JSON-RPC body on non-200 | | | | `internal/jsonrpc/jsonrpc.go:160-193` |
| a2a-java | none in `A2AErrorCodes` (`-32001..-32009`, standard codes only) | JSON-RPC route catches Quarkus `UnauthorizedException`/`ForbiddenException` and answers **HTTP 401 (with the authenticator's challenge headers) / 403, empty body** | same | `SecurityException` → `UNAUTHENTICATED`/`PERMISSION_DENIED` by class name | none | `reference/jsonrpc/.../A2AServerRoutes.java:217-227`; `reference/common/.../VertxSecurityHelper.java:236-258`; `transport/grpc/.../GrpcHandler.java:841-858`; `spec/.../A2AErrorCodes.java` |
| a2a-js | no error class; only status constant tables (`UNAUTHORIZED: 401`, `UNAUTHENTICATED`, `PERMISSION_DENIED`) | no code (`src/errors/json_rpc.ts:25-33` has `-32001..-32009` only) | | | | `src/errors/rest.ts:30, 49, 58`; `src/errors/grpc/grpc.ts:44, 53` |
| a2a-serve (via a2aproject/a2a-cli#139) | — | HTTP 401 with a JSON-RPC body, code **-31401** | | | | issue text |

### Q5. Koog today

- **Exception model** (`a2a-core/src/commonMain/kotlin/ai/koog/a2a/exceptions/Exceptions.kt`):
  - `A2AErrorCodes` (`:7-25`) and `A2AErrorReasons` (`:32-58`, `forCode` `:47-58`) are plain objects with room for more constants.
  - `A2AException` is `sealed` (`:67`), so users cannot subclass it.
  - `A2AServerException` `require`s `-32099..-32000` (`:155-163`), so `-31401`/`-31403` cannot use it.
  - `A2AUnknownException(message, errorCode, details)` (`:246-250`) is public with any code.
  - `A2AException.create` (`:85-107`) maps unknown codes to `A2AUnknownException`, so a Koog client talking to a2a-go/a2a-serve gets `A2AUnknownException(-31401)` today.
- **Server transport** (`a2a-transport/a2a-transport-core-jsonrpc/.../JsonRpcServerTransport.kt`):
  - `customizeCallContext`, `checkVersion` and dispatch run in one `try` (`:129-143`).
  - `toJsonRpcErrorResponse` (`:360-385`) sends an `A2AException` with its `errorCode`/`message`. Any other exception is logged and replaced by `-32603 "Internal error"`.
  - `toErrorData` (`:397-401`) prepends `ErrorInfo(reason, domain = a2a-protocol.org)` only when `reason != null`, i.e. only for codes in `A2AErrorReasons.forCode`. A new exception gets an `ErrorInfo` automatically if its code is added to `forCode`.
- **Ktor route** (`a2a-transport/a2a-transport-server-jsonrpc-http/.../Routes.kt`):
  - `respond` is `call.respondText(json, Application/Json)` (`:128-134`), **always HTTP 200**. There is no hook to choose a status per error.
  - The streaming path likewise answers a pre-first-event error as plain JSON at 200 (`JsonRpcServerTransport.kt:168-199`).
  - `customizeCallContext` runs inside the transport's `try`. Calling `call.respond(401)` there and then returning would make the transport respond a second time (`ResponseAlreadySentException`, which the transport catches and tries to answer again). Not a usable pattern.
- **Ktor `authenticate {}` around `a2aJsonRpcTransportRoute`** (the KDoc example at `Routes.kt:84-92`) works for **authentication**:
  - `AuthenticationInterceptors` (`ktor-server-auth` 3.3.3 `AuthenticationInterceptors.kt:100-120, 175-209`) runs in the `AuthenticationHook` phase before the route handler. On failure the provider's challenge responds `UnauthorizedResponse(...)`, then the plugin falls back to `UnauthorizedResponse()`.
  - `UnauthorizedResponse` (`UnauthorizedResponse.kt:18-28`) is `OutgoingContent.NoContent`: **401, `WWW-Authenticate` from the challenge, empty body**. `bearer`/`basic` challenges are fixed (`BearerAuth.kt:30-43`, `BasicAuth.kt:45-47`).
  - The route body (`post {}` in `Routes.kt:119`) therefore never runs, and Koog code is not involved.
  - To add a body (for ACTS or clients), use a provider whose challenge is customizable (e.g. `jwt { challenge { … } }`, or a custom provider calling `context.challenge(key, cause) { c, call -> call.respond(...); c.complete() }`) or a `StatusPages` handler. This is a Ktor pattern, not verified in this run.
  - **403 at the HTTP layer:** a route-scoped plugin using `on(AuthenticationChecked) { call -> if (!allowed) call.respond(HttpStatusCode.Forbidden, …) }` inside the `authenticate` block. This is Ktor's documented authorization pattern; the hook is defined at `AuthenticationInterceptors.kt:40-50`, but it was not exercised here. It can only see the principal and HTTP request, not the JSON-RPC `method`. Method-level authorization therefore stays in `checkRequest`.
  - `ktor-server-auth` is not in `gradle/libs.versions.toml`; the KDoc example is uncompiled.
- **`A2AServer` KDoc** (`a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/A2AServer.kt:96-135`):
  - The `checkRequest` override throws `A2AUnsupportedOperationException` for both cases (`:118-123`), on the wire `-32004` + `ErrorInfo{UNSUPPORTED_OPERATION}`.
  - That misreports the failure: the spec defines `UnsupportedOperationError` as the operation not being supported, and clients may cache it as a capability (the argument of issue #1410).
  - `checkRequest` (`:880-893`) runs for every method including `GetExtendedAgentCard` (`:297`). The base version skips only the required-extension check for it.
- **Koog client** (`a2a-transport/a2a-transport-client-jsonrpc-http/.../HttpJsonRpcClientTransport.kt`):
  - `expectSuccess = true` (`:54, 112`), so a 401/403 on a non-streaming call throws Ktor's `ClientRequestException` (`:128-134`); the body is not parsed and the exception is not an `A2AException`.
  - On streaming, `SSEClientException.toJsonRpcResponse()` (`:153-157`) parses a JSON-RPC body if there is one, otherwise rethrows.

## Options for Koog

### (a) No new exception types; document HTTP-layer auth plus a recommended in-handler error

- **API:** none.
- **KDoc:**
  - `A2AServer` "Production usage with authorization":
    - Authenticate with Ktor `authenticate("…") { a2aJsonRpcTransportRoute(…) { ctx -> ctx.copy(state = ctx.state + (UserKey to principal<…>()!!.toUser())) } }`.
    - The 401 + `WWW-Authenticate` comes from Ktor.
    - Mention that the default 401 has no body and that a custom challenge can add one.
  - Optionally, HTTP-layer 403 via a route-scoped plugin for coarse, token-level authorization.
  - `checkRequest` keeps method-level authorization.
  - Per-task authorization stays "scope the TaskStorage → TaskNotFound", as now (R6/R8, ACTS SEC-AUTH-003).
- **In-handler error:** **(a')** `throw A2AUnknownException("Insufficient permissions for ${method.value}", -31403)` (and `-31401` for a missing user), giving wire `{"code":-31403,"message":…,"data":[]}` at HTTP 200, with no `ErrorInfo` unless the user adds `ErrorInfo(reason = "PERMISSION_DENIED")` to `details` themselves.
- **Wire:**
  - Unauthenticated: HTTP 401, `WWW-Authenticate`, empty body (Ktor).
  - Denied in handler: HTTP 200 JSON-RPC error `-31403`.
- **Size:** KDoc only, about 30-40 lines in `A2AServer.kt` and `Routes.kt`.
- **Trade-off:** `A2AUnknownException` reads badly in a recommended example, and the client sees `A2AUnknownException` too.

### (b) New exceptions with codes and reasons matching a2a-go

```kotlin
public object A2AErrorCodes {
    // …
    // Not defined by the A2A specification ("JSON-RPC custom error", §3.3.2); same codes as the a2a-go SDK.
    public const val UNAUTHENTICATED: Int = -31401
    public const val PERMISSION_DENIED: Int = -31403
}

public object A2AErrorReasons {
    public const val UNAUTHENTICATED: String = "UNAUTHENTICATED"
    public const val PERMISSION_DENIED: String = "PERMISSION_DENIED"
    // forCode: + UNAUTHENTICATED -> UNAUTHENTICATED, PERMISSION_DENIED -> PERMISSION_DENIED
}

/**
 * The request has missing or invalid credentials. …
 */
public class A2AUnauthenticatedException(
    message: String = "Authentication required",
    details: List<ErrorData> = emptyList(),
) : A2AException(message, A2AErrorCodes.UNAUTHENTICATED, details)

/**
 * The authenticated client lacks the permission for the operation. Not for resources the client may not see:
 * report those as not found, e.g. [A2ATaskNotFoundException].
 */
public class A2APermissionDeniedException(
    message: String = "Permission denied",
    details: List<ErrorData> = emptyList(),
) : A2AException(message, A2AErrorCodes.PERMISSION_DENIED, details)

// A2AException.create: + UNAUTHENTICATED -> A2AUnauthenticatedException, PERMISSION_DENIED -> A2APermissionDeniedException
```

- **Wire (JSON-RPC, every path including streaming before the first event):**
  - HTTP 200, `{"jsonrpc":"2.0","id":…,"error":{"code":-31403,"message":"…","data":[{"@type":"type.googleapis.com/google.rpc.ErrorInfo","reason":"PERMISSION_DENIED","domain":"a2a-protocol.org"}]}}`.
  - The `ErrorInfo` is prepended automatically by `toErrorData`, because `reason` comes from `forCode`.
- **Reason choice:**
  - Use `PERMISSION_DENIED`, matching the Python proposal (#1410/#1543), the ITK fixtures and a2a-go's REST status, not a2a-go's JSON-RPC `UNAUTHORIZED`.
  - Using `domain = a2a-protocol.org` for a reason the spec does not define is what a2a-go and the ITK fixtures do, but it is not sanctioned by the spec (see Discrepancies).
  - If that is unwanted, return `null` from `forCode` for these codes (no `ErrorInfo`) or emit them with a Koog domain.
- **Client:** a Koog client gets typed exceptions from Koog, a2a-go and a2a-serve servers, instead of `A2AUnknownException`.
- **KDoc:** the `A2AServer` example throws these. Also document (a): HTTP-layer authentication with Ktor `authenticate`.
- **Future REST/gRPC:** map them to 401/403 and `UNAUTHENTICATED`/`PERMISSION_DENIED`, which matches a2a-go and the spec examples.
- **Size:** about 40 lines in `Exceptions.kt`, a mapping test in `ExceptionsTest`, a wire test in `JsonRpcServerTransportTest` (code, `ErrorInfo`, HTTP 200), a `create` round-trip test, and the KDoc rewrite. Small, but it adds **public API** and a non-standard code choice, so it is an architecture decision (`a2a/CLAUDE.md`).
- **Risk:** upstream may pick other codes. Python's closed PR used `-32010`, which sits inside the A2A-reserved range and could collide with a future A2A error. Koog would then need a deprecation.

### (c) (b), plus the Ktor route sends HTTP 401/403 for these errors

- **API:** (b), plus `Routes.kt`'s `respond` chooses the status from the error code (401 for `-31401`, 403 for `-31403`). Optionally add a `challenge: (ApplicationCall) -> String?` parameter for `WWW-Authenticate`.
- **Wire:** HTTP 401/403 with a JSON-RPC error body. This is what a2a-serve does, it satisfies ACTS, it makes the TCK extended-card probe say AUTH_REQUIRED, and it gives R2/R10 a place for the challenge.
- **Costs:**
  - Koog's own client would need to parse JSON-RPC bodies on non-2xx (today `expectSuccess` throws `ClientRequestException`). Python's client also reports only "HTTP Error 401".
  - It departs from the Python SDK, which always answers A2A errors at 200 on JSON-RPC.
  - It also departs from Koog's "all JSON-RPC responses are 200".
  - There is no spec text either way.
- **Size:** medium. Route, client transport, tests on both sides, and a decision about streaming (a pre-stream error is already plain JSON, so the same status logic applies).

### (d) Only fix the example; no new API, no documented code

- Replace the misleading `A2AUnsupportedOperationException` with HTTP-layer authentication (`authenticate {}`) and a note that method-level denial has no standard JSON-RPC error. Leave the in-handler choice to the user.
- **Size:** smallest. It fixes the semantic error but gives no guidance where it is needed (`checkRequest`).

## Testability notes

- **(b):**
  - Unit: `A2AException.create(-31401/-31403)` returns the new types, and `reason`/`forCode` round-trip.
  - Transport: `JsonRpcServerTransportTest` (`a2a-transport/a2a-transport-core-jsonrpc/src/commonTest/...`) checks the error object with `ErrorInfo` for a `checkRequest` throwing each type, on non-streaming and streaming (pre-first-event) paths.
  - Server: an `A2AServer*Test` that a `checkRequest` override's exception surfaces unchanged.
- **(a)/(c):** a Ktor route test with `ktor-server-auth`, which would need a test dependency added to the version catalog. Check that an unauthenticated POST gets 401 + `WWW-Authenticate` and the transport/`RequestHandler` is not invoked.
- **TCK:** nothing to run; no test covers auth, and the TCK cannot send credentials.
- **Koog SUT:** advertises `extendedAgentCard = true` and serves it without authentication (`test-tck/a2a-test-server-tck/src/main/kotlin/ai/koog/a2a/test/tck/Main.kt:44, 66-80`). That makes CARD-EXT-001 pass. Adding JSON-RPC-level auth to that method would make CARD-EXT-001/002 **fail** (WRONG_ERROR); HTTP 401/403 would make them skip.
- **ACTS:** `SEC-AUTH-001/002/004` pass with (b) at 200, and with (c). They fail with a bare Ktor 401 (empty body). Koog does not run ACTS.

## Discrepancies

- **The spec has no auth error, but SDKs differ:**
  - Python: none (open issue).
  - Go: `-31401`/`-31403`.
  - Java: HTTP-only.
  - JS: none.
  - The one upstream proposal that reached a PR (Python #1543) used `-32010`, inside the A2A-reserved `-32001..-32099` range (§9.5) and different from Go.
- **a2a-go is inconsistent with itself:** JSON-RPC `ErrorInfo.reason` is `UNAUTHORIZED` (`a2a/errors.go:110`), while REST `status` and the gRPC code say `PERMISSION_DENIED` (`internal/rest/rest.go:231`). Python #1410/#1543 and all ITK fixtures use `PERMISSION_DENIED`.
- **`ErrorInfo` domain `a2a-protocol.org` for auth reasons:** the spec defines `a2a-protocol.org` reasons only for A2A-specific errors (§10.6, §11.6). a2a-go and the ITK fixtures still emit `UNAUTHENTICATED`/`PERMISSION_DENIED` in that domain.
- **The ITK fixtures answer JSON-RPC requests with a `google.rpc.Status` body** (`{"error":{"code":401,"status":…}}`), not a JSON-RPC response. ACTS accepts it because it only checks `error` exists. a2a-go's client ignores such a body and uses the status (`internal/jsonrpc/jsonrpc.go:172-176`).
- **TCK vs ACTS on the extended card:**
  - The TCK requires HTTP 401/403 (or success or `-32007`) on **JSON-RPC** `GetExtendedAgentCard` and fails a JSON-RPC custom error.
  - ACTS tests extended-card auth only on REST.
  - The spec (§3.1.11, §13.3) requires authentication but no error shape, so the TCK is stricter than the spec here.
- **ACTS `spec_version: "1.1"`:** the upstream spec has no 1.1 tag; `main` is `v1.0.1-113`.

## Open questions

- Should the Koog TCK SUT (`Main.kt:44`) keep serving the extended card unauthenticated? §13.3 makes authentication a MUST, but the TCK cannot authenticate. This is a SUT/TCK question, not one for this report.
- Should Koog's JSON-RPC client turn HTTP 401/403 (and a JSON-RPC body on non-2xx) into typed exceptions, as a2a-go does (`internal/jsonrpc/jsonrpc.go:160-193`)? Today it throws Ktor's `ClientRequestException`. This becomes required if (c) is chosen.
- Watch a2aproject/a2a-python#1410 for the final code choice before release. If Python lands different codes than `-31401`/`-31403`, revisit (b).
