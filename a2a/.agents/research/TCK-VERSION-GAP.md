# Why did the TCK not catch "0.3 request without A2A-Version → -32601 instead of -32009"?

**Sources checked:**
- A2A spec repo (`a2a-protocol`) — baseline tag `v1.0.1` (= `3303592`); `main` @ `bdd9c9e` (2026-12-15), no relevant diff in §3.6.
- A2A TCK research clone — `main` @ `5e6f37c` (2026-11-18, "fix(tck): correct media type validation (#276)").
- A2A TCK pinned clone used by our runs — `a2a/test-tck/a2a-tck` @ `d4d6fae` (2026-10-22), pinned by `a2a/test-tck/setup_tck.sh:9`. 3 commits behind `main` (`70f6f73`, `104a7b4`, `5e6f37c`); none touches the version tests.
- A2A Python SDK (`a2a-python`) `main` @ `a8e12763` (2026-12-14) — only to see whether the reference has the same ordering.
- Our last local TCK run: `a2a/test-tck/a2a-tck/reports/{junitreport.xml,compatibility.json}` (2026-12-19 02:38 UTC): 100 passed / 165 skipped / 0 failed.

**Confidence:** high — every TCK request that touches `A2A-Version` was read; none sends a 0.3 method name or omits the header, and the one "empty header" test passes on any response that has an `error`.

## Answer

The TCK has no test that could fail on this bug. **It is mainly a TCK gap, made worse by a lenient test. Our config did not cause it:** every version-related JSON-RPC test ran and passed in our setup.

1. **No test sends a 0.3-style request.** Every JSON-RPC version test sends the 1.0 method `SendMessage`. Every request sends an `A2A-Version` header: the transport client and the raw helpers always add `A2A-Version: 1.0` (`tck/transport/jsonrpc_client.py:84`, `tests/compatibility/core_operations/test_error_handling.py:107`, `tests/compatibility/jsonrpc/test_error_codes.py:71`). Tests can only override the value, to `"99.0"` or `""`. They never drop the header. No test file contains `message/send`, `tasks/get` or any other 0.3 method name. On our HEAD code, `SendMessage` resolves and the version check then runs, so the requests the TCK sends never reach the wrong path.
2. **VER-SERVER-003 is too lenient (a TCK bug).** It is the "empty header ⇒ 0.3" MUST (spec §3.6.2, `docs/specification.md:739`). Its test sends `SendMessage` with `A2A-Version: ""` and passes if the body contains `"result"` **or** `"error"` (`test_error_handling.py:628`, pinned `:627`). Any error passes, including -32601, so it asserts nothing about version handling.
3. **VER-SERVER-001 has no test at all.** It is the "process requests using the semantics of the requested version" MUST (`tck/requirements/versioning.py:38-50`). Our report lists it as `NOT TESTED`.
4. **The pinned commit is not the cause.** TCK `main` has the same version tests: `git diff d4d6fae main` shows no change to `versioning.py`, `jsonrpc/test_error_codes.py`, `tck/transport/_helpers.py` or `jsonrpc_client.py`. The only change in `test_error_handling.py` is the REST content-type check. No CLI flag or marker turns on any other version test.

## Requirements

| # | Requirement | Tier | Bindings | Citation |
|---|---|---|---|---|
| 1 | Agents MUST process requests using the semantics of the requested `A2A-Version` (`Major.Minor`) | MUST | all (JSON-RPC relevant) | spec v1.0.1 §3.6.2, `docs/specification.md:737`; TCK `VER-SERVER-001` (`tck/requirements/versioning.py:38-50`), **no test** |
| 2 | If the version is not supported by the interface, agents MUST return `VersionNotSupportedError` (JSON-RPC -32009) | MUST | all | spec §3.6.2 `:737`, error table `:1190`; TCK `VER-SERVER-002` (`versioning.py:51-64`, `expected_error=VERSION_NOT_SUPPORTED_ERROR`; binding `tck/requirements/base.py:344-351`) |
| 3 | Agents MUST interpret an empty value as version 0.3 | MUST | all | spec §3.6.2 `:739`; also §3.6.1 `:712` ("0.3 will be assumed for empty header"); TCK `VER-SERVER-003` (`versioning.py:65-76`) |
| 4 | Clients MUST send `A2A-Version` (except 0.3 clients) | MUST (client) | all | spec §3.6.1 `:712`; TCK `VER-CLIENT-001`, no test (server-only suite) |
| 5 | JSON-RPC service parameters MUST be sent as HTTP headers | MUST | JSON-RPC | spec §9.2 `:2242` |

Requirements 1 + 2 + 3 together mean the following. A request with no or an empty header is a 0.3 request. If the interface does not serve 0.3, the agent must answer -32009, whatever the method name. Under 0.3 semantics, `message/send` is a valid method, so -32601 is wrong. One point is my reading, not spec text: the spec does not state an order of checks. But method names are version-specific (1.0: PascalCase, §9.1 `:2237`), so the method can only be resolved after the version is known.

## Details — what the TCK sends for `A2A-Version`

The research clone's `main` line numbers are given first. In the pinned clone, `test_error_handling.py` is 1 line lower from line 33 on; `test_error_codes.py` has the same line numbers.

| Test (file:line) | Req ID / level | Method | `A2A-Version` header | Assertion | Our run |
|---|---|---|---|---|---|
| `core_operations/test_error_handling.py:552-576` `TestVersionErrors::test_unsupported_version_returns_error_jsonrpc` | VER-SERVER-002, MUST (`@must @core`, `:547-548`) | `SendMessage` | `"99.0"` (`:571`) | exact code -32009 via `validate_jsonrpc_error` (`:574`; validator compares codes at `tck/validators/jsonrpc/error_validator.py:111-118`) | PASSED |
| `core_operations/test_error_handling.py:604-630` `test_empty_version_treated_as_default_jsonrpc` | VER-SERVER-003, MUST | `SendMessage` | `""`, header present with an empty value (`:623`) | `"result" in body or "error" in body` (`:628`), so **any error passes** | PASSED |
| `core_operations/test_error_handling.py:578-602` `…_rest` | VER-SERVER-002 | `POST /message:send` | `"99.0"` | HTTP+JSON error | SKIPPED (no http_json) |
| `jsonrpc/test_error_codes.py:252-293` `TestJsonRpcErrorCodeMappings::test_version_not_supported_error` | JSONRPC-SSE-002, MUST (`@must @jsonrpc`) | `SendMessage` | `"99.0"` (`:272`) | exact -32009 (`:291`) | PASSED |
| `jsonrpc/test_error_codes.py:306-368` `TestJsonRpcErrorCodeRange[SendMessage-bad-version]` | JSONRPC-SSE-002 | `SendMessage` | `"99.0"` (`:343`) | code in range only | PASSED |
| `http_json/test_http_status.py:166-…` | HTTP_JSON-STATUS-001 | REST | `"99.0"` | 400 | SKIPPED (no http_json) |
| `grpc/test_status_codes.py:183` (pinned; `main`: `:153`) | GRPC-ERR-002 | gRPC | `a2a-version: 99.0` | FAILED_PRECONDITION/UNIMPLEMENTED | SKIPPED (no grpc) |
| All other tests | — | 1.0 names | always `1.0` (`tck/transport/_helpers.py:13-14`, `jsonrpc_client.py:84`) | — | — |

Checked with: `grep -rn '"message/send"\|message/stream\|"tasks/' tests tck` gives no matches; `grep VER-SERVER-001` gives no test references.

**Why our HEAD code passed all of these.** At HEAD, `handleRequest` parses the envelope and resolves the method first (`parseJsonRpcRequest`, `A2AMethod.entries.find … ?: throw A2AMethodNotFoundException`, HEAD `JsonRpcServerTransport.kt:483-484`, called at `:121-127`). It checks the version only after that (`checkVersion(callCtx)`, HEAD `:133`). `requireSupportedVersion` maps a blank value to `0.3` (`a2a-core/.../validation/VersionValidation.kt:11,42-48`), and `SUPPORTED_VERSIONS = {1.0}` (`a2a-core/.../consts/A2AVersions.kt:20`). The TCK requests behave like this:
- `SendMessage` + `99.0` → method found → -32009. VER-SERVER-002 and JSONRPC-SSE-002 pass, and the result is correct.
- `SendMessage` + `""` → method found → version 0.3 → -32009. VER-SERVER-003 passes, and the result happens to be correct. Even -32601 would have passed.
- `message/send` + no header → -32601 (the bug). **The TCK never sends this.**

## Koog status

- **The bug at HEAD is as described above.** The working tree has an uncommitted fix by the parallel programmer. It moves `checkVersion(ctx)` before `parseJsonRpcRequest` (diff of `JsonRpcServerTransport.kt`, new "Second step" block). It also adds regression tests:
  - `JsonRpcServerTransportTest.kt:747` `testMissingOrEmptyVersionHeaderIsVersionNotSupported`
  - `:779` `testRequestWithZeroDotThreeMethodNameAndNoVersionIsVersionNotSupported`, for `message/send`, `message/stream`, `tasks/get` and `tasks/resubscribe`
  - `:790` `testUnknownMethodWithUnsupportedVersionIsVersionNotSupported`
  - `JsonRpcTransportRouteTest.kt:398` `testZeroDotThreeRequestWithoutVersionHeaderIsVersionNotSupported`, which goes over HTTP with no header

  I did not review these tests in depth; I only confirmed they exist.
- **CI does not run the 1.0 TCK.** `.github/workflows/a2a-tck-test.yml:22` has `if: false # TODO re-enable after 1.0 is done`. The 100/165/0 result comes from a local run. CI would run `./run_tck.sh --sut-host http://localhost:9999 --transport jsonrpc -v` (`:85`). No run_tck flag enables more tests: the only options are `--sut-host`, `--transport`, `--level` and verbosity (`a2a/test-tck/a2a-tck/run_tck.py:104-133`).
- **Our TCK config is not the cause.** `--transport jsonrpc` keeps every JSON-RPC version test, and they all ran (see the table).

## Skipped tests in our run (165), by reason

Taken from the `<skipped message>` values in `reports/junitreport.xml`:

| Reason | Count | Verdict |
|---|---|---|
| HTTP+JSON transport not configured (54 not in the card, 21 filtered by `--transport`, 3 "HTTP+JSON transport not configured") | 78 | expected: Koog has JSON-RPC only |
| gRPC transport not configured (47 + 21 filtered + 2) | 70 | expected |
| Capability-conditional: SUT supports push notifications, so "not supported" errors cannot be triggered (CORE-CAP-001 ×2, -32003 mapping, gRPC/REST ×2) | 5 | spec MUSTs we never exercise (see below) |
| Capability-conditional: SUT supports streaming (CORE-CAP-002, -32004 mapping, gRPC/REST UnsupportedOperation ×2) | 4 | same |
| SUT has an extended card (CORE-CAP-003 `test_extended_card_not_supported_jsonrpc`; CARD-EXT-002 `test_extended_card_not_configured_jsonrpc`) | 2 | same |
| Card does not declare `urn:a2a:tck:required-extension` (CORE-CAP-004, jsonrpc + http_json) | 2 | same; enabling it would break other tests (see below) |
| `test_should_requirement[no-requirements-*]` ("No requirements at this level") | 3 | placeholder, harmless |
| `test_content_type_not_supported_error`: "Server did not return an error for wrong Content-Type" | 1 | TCK test is disputed upstream (#216); low priority |
| **Total** | **165** | |

Requirement-level view from `compatibility.json`: MUST has 76 PASS, 16 SKIPPED and 22 NOT TESTED. The 22 NOT TESTED are CARD-SIGN-*, AUTH-*, BIND-EQUIV-*, VER-CLIENT-001/002 and VER-SERVER-001; the TCK has no automated test for them.

**Spec MUSTs that we never verify and should (high level):**
- **CORE-CAP-001/002/003 and CARD-EXT-002.** These are the errors for unsupported push (-32003), unsupported streaming (-32004), an unsupported extended card (-32004) and an extended card that is not configured (-32007). They are capability-conditional, and our only SUT enables every capability (`a2a/test-tck/a2a-test-server-tck/src/main/kotlin/ai/koog/a2a/test/tck/Main.kt:41-44`), so these paths in our server never meet the TCK.
- **CORE-CAP-004 (required extension → -32008).** The TCK clients never send `A2A-Extensions` (no match in `tck/transport/`). If our card declared the TCK extension as required, almost every other test would fail. Upstream PR a2aproject/a2a-tck#197 (open) addresses this. Cover it with our own tests for now.
- **VER-SERVER-001.** No TCK test exists; see the recommendations.

## Testability notes

- **Regression tests in Koog are the primary guard.** The programmer's new tests cover it. The cases that matter:
  - `message/send` with no `A2A-Version` header, over HTTP, so the header is really absent and not empty → -32009 and the request's `id`
  - the same with `A2A-Version: ""`
  - a 0.3 method name with `A2A-Version: 1.0` → -32601. Under 1.0 semantics the method is unknown, and this keeps the fix from turning into "reject all slash-style names with -32009".
  - streaming 0.3 methods (`message/stream`, `tasks/resubscribe`) with no header → a plain JSON-RPC -32009 response, not SSE
  - a version error on a body with invalid params or a bad envelope → -32009, not -32602 or -32600. This follows from the new ordering; decide whether that is intended.
- **Capability-conditional MUSTs.** Add unit or integration tests with a `RequestHandler` or `AgentCard` that has `streaming`, `pushNotifications` and `extendedAgentCard` set to false. A second "minimal capabilities" SUT profile is optional: a second TCK pass with it would turn the 11 capability skips into real checks.
- **Python reference has the same ordering.** With `enable_v0_3_compat=False` (the default), `a2a-python` resolves the method first: an unknown method returns `MethodNotFoundError` (`src/a2a/server/routes/jsonrpc_dispatcher.py:304-308`), then the params are parsed (-32602, `:309-322`). Only after that does it run the version check, which is a decorator on the handler methods (`@validate_version(PROTOCOL_VERSION_1_0)` at `:370`, `:521`). So the reference also answers -32601 to a 0.3 `message/send` without a header. A new strict TCK test would fail the reference SUT as well. That is worth saying in the upstream issue so that the maintainers do not "fix" the test to match the SDK.

## Discrepancies

- **TCK vs spec, VER-SERVER-003.** The TCK test accepts any result or error (`test_error_handling.py:626-629`). The spec MUST at `:739` defines a precise outcome: the request is handled as 0.3, so -32009 if 0.3 is unsupported. It also sends a 1.0 method name, which is not a valid 0.3 request, so even a 0.3-capable SUT has no well-defined "correct" success response.
- **TCK coverage vs spec, VER-SERVER-001.** This is a MUST with no test, and no test sends the header-less 0.3 request that §3.6.1 `:712` names explicitly.
- **Python SDK vs spec.** With compat off, the reference returns -32601, not -32009, for a 0.3 request without a header (cited above). With compat on, it routes by method name to the v0.3 adapter (`jsonrpc_dispatcher.py:292-302`), which then checks the version as 0.3 (`compat/v0_3/jsonrpc_adapter.py:163,255`). Python's `_is_version_compatible` compares only the major version (`src/a2a/utils/version_validator.py`, `actual_v.major == expected_v.major`), while the spec says `Major.Minor` (`:737`). Side note; not examined further.
- **Spec example.** The JSON-RPC example sends `A2A-Version: 0.3` with the 1.0 method `SendMessage` (`docs/specification.md:2257,2263`). This is an inconsistent example and may be what inspired the TCK's VER-SERVER-003 shape.
- **Pinned TCK spec copy.** The pinned TCK vendors spec `v1.0.0` (`a2a/test-tck/a2a-tck/specification/version.json`, commit `1736957`). TCK `main` vendors `v1.0.1` (`3303592`). This does not matter for §3.6, which is unchanged.

## Recommendations

1. **Keep and land the Koog fix with its regression tests.** Make sure at least one test is HTTP-level with the header truly absent; `JsonRpcTransportRouteTest.kt:398` appears to be one. Also cover a 0.3 method with `A2A-Version: 1.0` → -32601. This is the only guard until the TCK changes.
2. **Re-enable the 1.0 TCK CI job** (`.github/workflows/a2a-tck-test.yml:22`) once 1.0 is done, so that the 100/0 baseline is enforced.
3. **Bump the TCK pin** (`setup_tck.sh:9`) to `main` (`5e6f37c` or later) when convenient. It brings the v1.0.1 spec copy and fixes to the media-type and error validators. Note that `104a7b4` requires Python 3.15+, while CI sets up 3.12 (`a2a-tck-test.yml:45-48`). The bump will not add version coverage.
4. **Add capability-off tests in Koog** for CORE-CAP-001..004 and CARD-EXT-002, as unit tests or a second SUT profile plus a second TCK pass. These are spec MUSTs that the TCK currently skips for us.
5. **Report upstream (draft only, do not file).** Before filing, check for duplicates: a search for "VER-SERVER", "empty A2A-Version" and "message/send" found none on 2026-12-21. Related issues: #206 (closed; it tightened VER-SERVER-002 but not -003) and #291 (`transport_clients` ignores `protocolVersion`).

### Draft issue for a2aproject/a2a-tck

> **Title:** VER-SERVER-003 accepts any error, and no test sends a 0.3 request without `A2A-Version`
>
> **Requirements:** VER-SERVER-003 (MUST, §3.6.2 "Agents MUST interpret empty value as 0.3 version"), VER-SERVER-002 (MUST, §3.6.2), VER-SERVER-001 (MUST, no test).
>
> **Problem**
> 1. `tests/compatibility/core_operations/test_error_handling.py::TestVersionErrors::test_empty_version_treated_as_default_jsonrpc` passes when the body has `"result"` **or** `"error"` (line 628). A server that ignores the version, or answers -32601, passes this MUST.
> 2. Every version test sends the 1.0 method `SendMessage`, and every request carries an `A2A-Version` header (`_jsonrpc_call` always adds `A2A-Version: 1.0`, and tests can only override its value). No test sends a 0.3-style request, i.e. a 0.3 method such as `message/send` with no header, which §3.6.1 says servers must treat as 0.3. A 1.0-only server that resolves the method before checking the version answers `-32601 Method not found` and still passes the whole suite. The spec requires `-32009 VersionNotSupportedError` here. Both a third-party SDK and, as far as we can see, `a2a-python` with `enable_v0_3_compat=False` (`jsonrpc_dispatcher.py:304-308` runs before `@validate_version`) behave this way.
>
> **Suggested fix**
> - Make VER-SERVER-003 assert the outcome. If no `supportedInterfaces` entry for the binding declares `protocolVersion` `0.3`, expect `VersionNotSupportedError` (-32009 / HTTP 400 / `FAILED_PRECONDITION`) for both an absent and an empty `A2A-Version`. If 0.3 is declared, expect a valid 0.3 response.
> - Send a real 0.3 request: JSON-RPC `message/send` with 0.3 params (`parts[].kind`), and the header **omitted**, not just empty. Do the same for HTTP+JSON (`POST /v1/message:send`) and gRPC (no `a2a-version` metadata).
> - Optionally add a VER-SERVER-001 check: a 0.3 method name with `A2A-Version: 1.0` must not be processed. Expect MethodNotFound (-32601) on a 1.0-only JSON-RPC interface.
>
> **Repro (JSON-RPC, 1.0-only SUT)**
> ```
> curl -s -X POST "$SUT/" -H 'Content-Type: application/json' \
>   -d '{"jsonrpc":"2.0","id":1,"method":"message/send","params":{"message":{"role":"user","parts":[{"kind":"text","text":"hi"}],"messageId":"m1"}}}'
> # expected: {"jsonrpc":"2.0","id":1,"error":{"code":-32009,...}}
> ```

## Open questions

- With the in-progress fix, `checkVersion` runs on the raw `ctx` before `customizeCallContext` (working-tree diff). A subclass or integration that set or normalized `requestedVersion` in `customizeCallContext` no longer affects the version check. Is that intended? Does any caller (Ktor route, `a2a-server`) rely on it? Not examined.
- Should a version error now take precedence over -32600/-32602 for a bad envelope or bad params? The spec does not order these errors. That is a product decision, and the tests should pin whichever is chosen.
- Does Koog plan to serve 0.3 on the same JSON-RPC endpoint (dual-version)? If yes, VER-SERVER-003 has to be handled as "process as 0.3", not "-32009".
