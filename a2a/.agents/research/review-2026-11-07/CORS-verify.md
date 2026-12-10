# Was CORS in `HttpJSONRPCServerTransport` needed by the TCK, the spec, or the Python reference?

**Sources checked:**
- Koog git history (`10d5b1b85`, `43ab8fac0`, `d75932587`, `0c95155bb`, `1deaf2c3d`), GitHub PR JetBrains/koog#875 (body and comments via `gh`)
- A2A spec repo `a2a-protocol` @ `bf25688` (2026-12-08, `main`), tags `v1.0.1` (baseline) and `v1.1.0-rc`
- A2A TCK research checkout @ `5e6f37c` (2026-11-18, `1.0.0.alpha3-5`); Koog pinned clone `a2a/test-tck/a2a-tck` @ `d4d6fae` (pin in `test-tck/setup_tck.sh:9`); TCK at Sep 2025: `50afdd6` (2025-09-16, the newest TCK commit before the CORS commit)
- a2a-python @ `30c76b0` (2026-12-08), tags `v1.4.1` and `v1.3.0` (the `test-python-a2a-server` pin, `a2a/test-python-a2a-server/pyproject.toml:7`)
- Ktor `ktor-server-cors` 3.3.3 sources (Gradle cache)

**Confidence:** high for 2-4 (exhaustive greps, code read). Medium-high for 1: no commit message, PR text or review comment gives a reason. The ordering of commits and the TCK code show that the TCK did not need it. The "browser client" motive is the most likely one, but it is a hypothesis.

## Answer

1. **History.** No recorded reason. The commit message is only "[a2a] Add CORS configuration", with no body and no issue reference. The TCK did not prompt it:
   - The commit before it is "Implement full TCK compliance with all tests passing", and both landed in PR #875, whose body says "All tests pass". Neither the PR body nor its comments mention CORS.
   - The Sep 2025 TCK used `requests`/`httpx` and never sent `Origin`. Its only CORS code was an informational, REST-only check that was skipped for JSON-RPC.
   - The idea comes from the June 2025 design docs (`1deaf2c3d`, on a separate branch): "CORS: Cross-origin resource sharing for browser clients", with `install(CORS) { anyHost() }` in the sketched server. The A2A Inspector is mentioned nowhere.
2. **Spec.** Nothing. The v1.0.1, `v1.1.0-rc` and `main` text, `a2a.proto` and the ADRs contain no CORS, `Origin`, preflight, `OPTIONS` or `Access-Control-*`. The only grep hits are §13.3 "Extended Agent Card Access Control" (authorization, unrelated), a YouTube iframe and doc-build notes.
3. **TCK.** No `Origin` header, no `OPTIONS` requests, no `Access-Control-*` checks and no CORS requirement ID, both at `5e6f37c` and at the pinned `d4d6fae`. All HTTP goes through `httpx`, a non-browser client that never sends `Origin`. Ktor's CORS plugin skips every request without `Origin`, so for the TCK it was always a no-op. Removing it cannot change any TCK result.
4. **Python 1.4.1.** No CORS anywhere in `src/`, `samples/`, `tck/`, `tests/` or `docs/`, at `v1.4.1`, `v1.3.0` and `main`. Python ships only routes; CORS is left to the app (Starlette/FastAPI middleware).

## Requirements

| # | Requirement | Tier | Bindings | Citation |
|---|-------------|------|----------|----------|
| 1 | Any CORS / `Origin` / preflight behavior | none (not specified) | none | `a2a-protocol` `git grep -i -E 'cors\|cross-origin\|access-control\|preflight\|\borigin\b\|browser'` over `docs specification adrs` at `v1.0.1` and `main`: no normative hit |
| 2 | (context) Clients send `A2A-Version` | MUST (client side) | all HTTP | previously verified in `ITEM4-6-verify.md:194` and V-SPEC. Relevant only because a browser preflight would list it |

## Details

### 1. History

- The change itself, identical in `43ab8fac0` (branch `a2a-support`, committed 2025-10-01 20:27), `10d5b1b85` (on `main`, committed 2025-10-01 22:40, PR #875 merged 2025-10-01T20:40Z) and `d75932587` (cherry-pick onto the 0.5.x release branches, committed 2025-10-03):
  - `HttpJSONRPCServerTransport.kt`: `install(CORS) { anyHost(); allowNonSimpleContentTypes = true }` inside `routing`, before `transportRoutes`;
  - `ktor-server-cors` added to `build.gradle.kts` and `libs.versions.toml`.
  - All three have author date 2025-09-29 22:56 and no body or trailer.
- **Neighboring commits** (author dates):
  - `0c95155bb` 2025-09-29 05:24, "[a2a] Implement full TCK compliance with all tests passing". It adds `.github/workflows/a2a-tck-test.yml` and touches `HttpJSONRPCServerTransport.kt`, but not CORS.
  - Then CORS, 17 h later.
  - Then `b1d5e2b84`, "Add A2A server and A2A client agent features" (2025-09-30), and `98643aaf6`, "Add interactive joke agent example" (2025-09-30).
  - So the TCK passed before CORS existed. CORS arrived just before the agent features and examples, which points to manual or demo use, not the TCK.
- **GitHub.** `gh api repos/JetBrains/koog/commits/10d5b1b85…/pulls` returns only #875, "[KG-4] Initial version of A2A SDK and integration". Its body mentions only the SDK and the TCK ("All tests pass"). No issue comment or review comment matches `cors|browser|inspector|origin`. `gh pr list --search CORS` finds no Koog A2A PR about CORS.
- **TCK setup at that time.** At `10d5b1b85`, `test-tck/setup_tck.sh` cloned TCK `main` with `--depth=1`, unpinned. The README ran `./run_tck.sh --sut-url http://localhost:9999/a2a --category all`. TCK `main` at that date was `50afdd6`.
- **Sep 2025 TCK and CORS:**
  - The only code is `tests/optional/capabilities/test_transport_security_v030.py:215-254` @ `50afdd6`, `test_rest_api_security`.
  - It is `@optional_capability` and skips unless the transport is `"rest"` (`:228-229`).
  - It sends `requests.options(sut_url)` without an `Origin` header (`:234`) and only logs the `Access-Control-*` headers it finds (`:237-251`). It never asserts.
  - The JSON-RPC counterpart, `test_json_rpc_security_headers` (`:141-184`), logs HSTS/CSP-style headers only, with no CORS.
  - There is no `Origin` header anywhere in that TCK's Python code (`git grep -i origin 50afdd6 -- '*.py'`).
  - Koog was JSON-RPC-only, so the test skipped. Even for REST, a Ktor CORS plugin would ignore an `OPTIONS` request without `Origin` (see below).
  - This file was deleted in the v1 TCK rewrite (`0e159ef`, `2bb20c2`, "implemented task 1.1").
- **`1deaf2c3d` (2025-06-03, "[agents] add a2a implementation docs")** is on `eugenethedev/a2a` and is not an ancestor of the CORS commit. These are AI-written planning docs:
  - `a2a_docs/A2A_Library_Usage.md:16`: "**CORS**: Cross-origin resource sharing for browser clients". `:48` has `install(CORS) { anyHost() }`.
  - `a2a_docs/A2A_Implementation_Guide.md:352-354` has `install(CORS) { anyHost() }` in the sketched `A2AServer`. `:641` reads "Browser: Full browser support with CORS handling", about the JS client.
  - `a2a_docs/A2A_Testing_Strategy.md:89, 216-218`: FastAPI `CORSMiddleware(allow_origins=["*"])` in a sketched Python test server.
  - This is the only written rationale: let browser clients (the Koog JS/browser client target) call the server.
- **A2A Inspector:** no mention anywhere in Koog history or PR #875. A link to the Inspector is a hypothesis. Note: I did not verify it here, but my understanding is that the Inspector calls agents from its Python backend, not from the browser, so it would not need CORS either.

### 2. Ktor CORS behavior (why it never mattered to non-browser clients)

`ktor-server-cors-3.3.3-sources.jar`, `commonMain/io/ktor/server/plugins/cors/CORS.kt:96-101`:

```kotlin
val origin = call.request.headers.getAll(HttpHeaders.Origin)?.singleOrNull()
if (origin == null) {
    LOGGER.info { "...: Skip CORS handler because request lacks the Origin header" }
    return@onCall
}
```

httpx, requests, Ktor's client on the JVM, and the Python SDK client send no `Origin` header, so the plugin passes every such call through untouched.

### 3. TCK (current)

- No CORS anywhere. I grepped `cors|access-control|preflight|\bOrigin\b|"OPTIONS"|.options(` over `*.py`, `*.feature`, `*.md`, `*.toml`, `*.java`, `*.yaml` and `*.j2`, excluding the vendored `specification/`. The only hits are `run_sut.py:180` (`refs/remotes/origin/…`, git) and a JSON `"origin"` field in a spec example. Same result in the pinned clone `a2a/test-tck/a2a-tck` @ `d4d6fae`.
- No requirement ID about CORS in `tck/requirements/`. IDs are `CORE-*`, `JSONRPC-*`, `HTTP_JSON-*`, `GRPC-*`, `CARD-*`, `PUSH-*` and so on.
- **HTTP client:** `httpx` (`pyproject.toml:23`).
  - `tck/transport/jsonrpc_client.py:81-86`: a `httpx.Client` with default header `A2A-Version`.
  - `:105-109`: unary `POST "/"` with `Content-Type: application/json`.
  - `:139-147`: streaming `POST` with `Accept: text/event-stream`.
  - `tests/compatibility/conftest.py:113`: card fetch with `httpx.get`.
  - Raw calls use `httpx.post` and `httpx.request` with only `GET`, `POST` and `DELETE` (`test_error_handling.py:110, 127`; `test_transport_behavior.py:371-375`).
- Response headers the TCK does check, so they are transport-sensitive:
  - `content-type`: `test_transport_behavior.py:110, 224, 425` and `test_error_handling.py:778`;
  - card caching `cache-control`, `etag` and `last-modified`: `agent_card/test_agent_card_caching.py:91, 113, 147, 180`;
  - the webhook `authorization` header on push delivery: `test_push_notifications.py:441`.
  - None are `Access-Control-*`.

### 4. Python SDK

`git grep -i -E 'cors|access-control|CORSMiddleware|allow_origins'` over `src samples tck tests docs` at `v1.4.1` and `HEAD`: no hits. `git grep -i cors v1.3.0`: no hits. Server routes are in `src/a2a/server/routes/` (`jsonrpc_routes.py`, `agent_card_routes.py`, `fastapi_routes.py`, …). There is no standalone server and no middleware. The TCK's own Python SUT (`sut/a2a-python`) has no CORS either (covered by the TCK grep).

## Koog status

- **Working tree** (another agent is editing): `test-tck/a2a-test-server-tck/src/main/kotlin/ai/koog/a2a/test/tck/Main.kt:74` already uses `embeddedServer(Netty, port = PORT)`. There is no `CORS` left in any `*.kt`/`*.kts` under `a2a/` (`grep -rn CORS`).
- The deleted setup had no `allowHeader`, so it rejected browser preflights that list `A2A-Version` or `Authorization` (`TR-SERVER-HTTP.md:51`, `ITEM4-6-verify.md:188`). Browser support was effectively broken anyway, and removing it loses no working browser path.

## Testability notes: how to run the TCK after the change

Sources: `test-tck/README.md`, `.agents/research/phase4-tck-sut.md:221-233`, `plan.md` 4.1-4.4, and `.github/workflows/a2a-tck-test.yml:58-85`. The CLI was checked against `run_tck.py` (`--sut-host`, `--transport`, `--level`, `-v`, `--verbose-log`, `-- <pytest args>`). No Docker; Python 3.11+ with `uv`.

```bash
cd /Users/eugene/Documents/JetBrains/projects/koog/a2a/test-tck
./setup_tck.sh                                    # checkout pin d4d6fae into a2a-tck/, uv sync
../../gradlew :a2a:test-tck:a2a-test-server-tck:assemble   # optional, as in CI
./run_sut.sh > /tmp/sut.log 2>&1 &                # = ./gradlew :a2a:test-tck:a2a-test-server-tck:run, port 9999
until curl -sf http://localhost:9999/.well-known/agent-card.json > /dev/null; do sleep 1; done
./run_tck.sh --sut-host http://localhost:9999 --transport jsonrpc --level must -v   # MUST gate
./run_tck.sh --sut-host http://localhost:9999 --transport jsonrpc -v                # full run = CI gate (exit code)
# one test: ./run_tck.sh --sut-host http://localhost:9999 --verbose-log -- -k <test_name> --tb=long
# reports: a2a/test-tck/a2a-tck/reports/{compatibility.json,compatibility.html,tck_report.html,junitreport.xml}
# stop the SUT afterwards (kill the background gradle/java process on :9999)
```

- The old `README` flags (`--sut-url`, `--category`) and the TCK's `docs/SUT_REQUIREMENTS.md` are stale.
- The pinned clone currently shows ` M uv.lock`, a `uv sync` artifact and harmless.

**Last known results** (`plan.md` 3.43, at `fa38133ae`, with push declared and card caching headers):
- MUST run (`--level must`): **88 passed, 0 failed** (147 skipped);
- full run: **100 passed, 165 skipped, 0 failed**, exit code 0.

**Tests that are sensitive to transport and route details** (from `plan.md` 4.1-4.4 and the README):
- **JSON-RPC route at `/`.** The TCK posts to the base URL with a trailing slash (`jsonrpc_client.py:106`), and the card's interface URL is `http://localhost:9999`.
- **Card route caching headers**, CARD-CACHE-001..003. These are hard failures, not xfail. They need `Cache-Control: max-age=…`, `ETag` and `Last-Modified`, with 304 on conditional requests. They failed (4 tests) before the card route sent them by default, so the inline server must keep using the stock `a2aAgentCardRoute` defaults.
- **`install(SSE)`** is required by the streaming route. The TCK checks for `text/event-stream`, and with heartbeats off every stream must end by itself.
- **snake_case params**, CORE-HIST-002 (`history_length`), which the JSON-RPC transport normalizes.
- **PUSH-\***: the SUT must keep `pushNotifications = true` with storage and `SimplePushNotificationSender`, or 10 MUST tests become skipped and CORE-CAP-001 runs instead.
- **ErrorInfo in `error.data`**, JSONRPC-ERR-003, which the TCK enforces as MUST. This is relevant to today's ErrorInfo commits, not to CORS.

CORS is unobservable to the TCK: no `Origin` is sent, and Ktor skips CORS without it. Expect identical counts.

## Discrepancies

None between sources. The spec, the TCK and the Python SDK are all silent on CORS. The Sep 2025 TCK's informational REST check had no spec basis (it cited "v0.3.0 §3.3") and asserted nothing.

## Open questions

- Should Koog docs (later `docs/` pass) tell browser users to add Ktor `CORS` with `allowHeader("A2A-Version")`, `allowHeader("A2A-Extensions")` and `allowHeader(HttpHeaders.Authorization)` in their own `embeddedServer`? This is out of scope here and needs a user decision.
