# Item 11 re-verification: CLIENT-01/02/03 (tenant and extended card) at HEAD `ba1c2a2e7`

**Sources checked:**
- Koog `a2a/` @ `ba1c2a2e7` (branch `eugenethedev/a2a-1.0`).
- A2A spec repo @ `v1.0.1` (`3303592`, baseline). `main` is `36bf3f4`; the diff to `v1.0.1` doesn't touch §3.1.11, §8.3, §13.3 or `AgentInterface` (only a migration-text line about `protocolVersion`). `v1.1.0-rc` exists but is a release candidate, so it wasn't used.
- a2a-python @ `a8e1276` (`v1.4.1-1`). The Koog test server pins `a2a-sdk==1.3.0` (`test-python-a2a-server/pyproject.toml:7`). The tenant decorator and the extended-card replacement are the same in 1.3.0. `BaseClient(interface=…)` arrived in `v1.4.0` (`c76e640`).
- Pinned TCK @ `d4d6fae`, for the testability notes only.

**Confidence:** high. The code was read end to end, and all three claims were reproduced at HEAD with a temporary test (deleted afterwards; `git status` is clean).

## Answer

All three claims hold at HEAD. The commits since the review (`fb6746dae`, `cd2ee6484`, `#12`/`71eb20687`, D-W1) changed transport ownership, errors and JSON. None of them touched the card or tenant logic of `A2AClient`.

| Claim | Verdict | Core evidence |
|---|---|---|
| CLIENT-01: tenant from the first JSON-RPC interface of the *current* card | **Holds** | `A2AClient.kt:270-275` (`resolveTenant`, with a `TODO revisit` at :270). It is called on every operation (`:86, :100, :115, :127, :139, :151, :166, :182, :198, :214, :230`). The transport URL is set independently (`HttpJsonRpcClientTransport.kt:90-101`). The existing test `A2AClientTest.kt:117-134` asserts that the tenant switches after the extended card is fetched. |
| CLIENT-02: the extended card replaces client-wide state although credentials are per call | **Holds** (mechanism). The harm is reachable once Phase 5 makes the feature compile. | `A2AClient.kt:63-71, 87` (`_card.exchange(it)`). Credentials travel only per call (`ClientCallContext.headers`, `ClientTransport.kt:197-200`). `A2AAgentClient.kt:40-50` keeps one `A2AClient` per agent id for the feature's lifetime. Its extended-card node takes a per-request `ClientCallContext` (`A2AAgentClientNodes.kt:31, 105-111`). |
| CLIENT-03: the extended-card capability is checked against the replaced card | **Holds** | `A2AClient.kt:84` → `:282-288` reads `card`, which is the replaced card after the first call. A Koog server returns the configured extended card unchanged (`A2AServer.kt:365-379`). So in a Koog-to-Koog setup this bites whenever the configured extended card omits `extendedAgentCard = true`. |

Repro output at HEAD, from a temporary `Item11ReproTest` run with `:a2a:a2a-client:jvmTest`:
```
CLIENT-01a sent: [GetTaskRequest(id=x, historyLength=null, tenant=null)]            // card [v03 JSONRPC 0.3, v1 JSONRPC 1.0 tenant=t1]
CLIENT-01b sent: [GetExtendedAgentCardRequest(tenant=public), GetTaskRequest(id=x, ..., tenant=premium)]  // URL still /rpc
CLIENT-02 card seen by every later caller: skills=[secret]                          // after one call with "Bearer A"
CLIENT-03 second call: Agent card reports that authenticated extended agent card is not supported.
```

## How `A2AClient` works today (HEAD)

| Aspect | Today | Citation |
|---|---|---|
| Construction | `A2AClient(card: AgentCard, transport: ClientTransport)`. The class is `open` and owns the transport (`close()` closes it). | `A2AClient.kt:55-59, 236-238` |
| Card resolver | `UrlAgentCardResolver(baseUrl, path, baseHttpClient?)` fetches the public card once. It has no caching or ETag (§8.6.2 is a SHOULD) and isn't connected to `A2AClient`. `AgentCardResolver`/`ExplicitAgentCardResolver` have no consumer. | `AgentCardResolver.kt:23-35, 55-99` |
| Transport | `HttpJsonRpcClientTransport(url: String, baseHttpClient?)`. The URL is any string the caller chooses; the transport never sees the card or an `AgentInterface`. | `HttpJsonRpcClientTransport.kt:90-101` |
| Interface selection | None. plan.md decision 4 deferred the factory (`plan.md:189, 318-319`). The caller picks the URL by hand; examples and tests pass the server URL directly (`A2AServerJsonRpcWireTest.kt:158`, `A2AClientJsonRpcIntegrationTest.kt:50-58`). | |
| Tenant source | `request.tenant ?: card.supportedInterfaces.firstOrNull { protocolBinding == JSONRPC }?.tenant`. It ignores `protocolVersion` and the URL in use, and reads the *current* card on every call. A blank `""` is kept: an explicit `""` or a card value `"tenant": ""` is sent as is, whereas proto3 and §8.3.2 treat it as unset. | `A2AClient.kt:270-275` |
| Card caching and refresh | `AtomicReference<AgentCard>` (`protected open val _card`, CLIENT-06). There is no refresh or reset API. The only way back to the public card is a new client. | `A2AClient.kt:63-71` |
| Extended card flow | `checkExtendedAgentCardSupported()` on the current card, then the call with the tenant filled in, then `_card.exchange(result)`. | `A2AClient.kt:80-89` |
| Capability checks | Streaming (`:295-299`), push (`:306-310`) and extended card (`:282-288`) are all checked against the current card. Each call reads the card twice (once in the check, once in `resolveTenant`), so a concurrent replacement can mix the two cards in one call. | |
| Version header | `A2A-Version: 1.0` is added unless present, whatever the `protocolVersion` of the URL in use (CLIENT-08). | `A2AClient.kt:253-264` |

**URL vs tenant:** two sources of truth. The URL comes from the transport constructor, which the caller picks. The tenant comes from the card (first JSON-RPC entry). Nothing links them.

## Requirements (spec v1.0.1)

| # | Requirement | Tier | Bindings | Citation |
|---|---|---|---|---|
| R1 | Select the first *supported* interface from `supportedInterfaces`, preferring earlier entries | MUST (client) | all | `docs/specification.md:1993-1999` §8.3.2 (1, 2) |
| R2 | Use the URL of the selected interface | MUST (client) | all | §8.3.2 (3), `:1999` |
| R3 | Set `tenant` in every request to exactly the selected interface's `tenant`; omit it if that entry has none | MUST (client) | all | §8.3.2 (4), `:2000`; proto `a2a.proto:344-350` ("clients MUST include this value … sent to this interface"); every request message's `tenant` field "Must match the `tenant` value from the selected `AgentInterface`" (`a2a.proto:470-472, 649-651, 773-775`) |
| R4 | An interface accurately declares binding, URL and version; the first entry is preferred | MUST/SHOULD (agent) | all | §8.3.1 `:1986-1991`; proto `:351-353` (`protocol_version`) |
| R5 | GetExtendedAgentCard is available only if the **public** card declares `capabilities.extendedAgentCard: true` | capability:extendedAgentCard | all | §3.1.11 `:406, :426`; server side §3.3.4 `:575` (MUST return -32004/UnsupportedOperation) |
| R6 | Clients SHOULD replace the cached public card with the extended one "for the duration of their authenticated session or until the card's version changes" | SHOULD (client) | all | §3.1.11 `:425`; §13.3 `:3158` |
| R7 | Extended cards MAY differ per client identity, MAY add skills or capabilities, and MAY contain user-specific configuration | MAY (agent) | all | §3.1.11 `:424`; §13.3 `:3144, :3148-3152` |
| R8 | Clients SHOULD validate capabilities against the Agent Card before calling | SHOULD (client) | all | §3.3.4 `:577` |
| R9 | The extended card request MUST be authenticated with a scheme from the public card | MUST (client and agent) | all | §3.1.11 `:423`; §13.3 `:3142-3143` |
| R10 | REST: tenant as a path prefix `/{tenant}/extendedAgentCard` (and so on) | MUST (binding) | HTTP+JSON only; not relevant until REST exists | `a2a.proto:122-129` |

**What the spec leaves open:**
- **Can the extended card change `supportedInterfaces`?** Not forbidden. It is a "complete Agent Card object" (`:415`) that MAY differ (R7). The spec doesn't say whether a client should re-run interface selection after replacing the card. Hypothesis: re-selecting is the consistent reading of "replace the cached card". Keeping the connection is the conservative reading. Either way, R3 ties the tenant to the *selected* entry, so tenant and URL must stay a pair. CLIENT-01b breaks that pair.
- **Must clients use the extended card?** No. Replacing is a SHOULD (R6), and the spec defines no API shape. It doesn't say which card the client-side capability checks (R8) should use after a replacement. R5 explicitly names the public card for the extended-card capability.
- **Session:** "authenticated session" is not defined in the A2A spec. `docs/topics/agent-discovery.md:106` (explanatory) says "session-scoped caching".
- **Version in selection:** §8.3.2 says "supported transport". Since `protocolVersion` is part of an interface (R4), a client that speaks only 1.x shouldn't select a `"0.3"` entry (interpretation). `docs/topics/multi-tenancy.md:98-103` (in v1.0.1, explanatory) repeats R3.

## Python a2a-sdk comparison (`a8e1276`; same in 1.3.0 unless noted)

| Aspect | Python | Citation |
|---|---|---|
| Interface selection | `ClientFactory.create(card)` picks a binding by the card's order (or by the client's order if `use_client_preference`). Within a binding, `_find_best_interface` prefers `protocolVersion` 1.0 exactly, then the first >1.0, then the first ≥0.3, then the first with no version. It raises `ValueError` if nothing matches. | `src/a2a/client/client_factory.py:240-284, 337-390` |
| URL | The transport is built from `selected_interface.url`. The transport's version and compat mode come from the interface matched by that URL. | `client_factory.py:115-130, 384-386` |
| Tenant | Pinned once at construction: `TenantTransportDecorator(transport, selected_interface.tenant)` when the tenant is non-empty. Per request it uses `request.tenant or default`, so blank means unset. It never follows a replaced card. | `client_factory.py:392-395`; `transports/tenant_decorator.py:30-40`; test `tests/client/test_client_factory.py:394-406` |
| Selected interface on the client | `BaseClient(…, interface=selected_interface)` is exposed to interceptors and plugins (v1.4.0+). | `base_client.py:56, 75, 413-425` |
| Extended card | `BaseClient.get_extended_agent_card` **replaces** `self._card` for the client. | `base_client.py:375-407` (`:406`) |
| Extended-card capability check | Done in the transport, against `transport.agent_card`, which is the **original public card** and is never updated. If the flag is unset it returns that card without a network call; there is no error. | `transports/jsonrpc.py:254-263` (same in `rest.py:372-374`, `grpc.py:289-290`) |
| Other capability checks | Streaming is checked against `self._card` (the *replaced* card), so extended capabilities take effect. If unsupported it falls back to a blocking send instead of failing. There is no client-side push check. | `base_client.py:100, 357` |
| Per-call credentials vs shared client | Credentials can be per call: `AuthInterceptor` plus `InMemoryContextCredentialStore`, keyed by `ClientCallContext.state['sessionId']`. So one Python client is *designed* to serve several sessions, yet the extended card still replaces the card for all of them. The interceptor even reads `security_requirements`/`security_schemes` from that replaced card. Python therefore has the same CLIENT-02 hazard and doesn't document a "one client per session" rule. | `auth/credentials.py:20-47`; `auth/interceptor.py:23-41`; `base_client.py:406, 422` |

In short, Python fixes CLIENT-01 (tenant and URL come from one selected interface, pinned at construction) and CLIENT-03 (the public card is checked). It shares CLIENT-02.

## Options and recommendation

The user prefers the cleanest API, and breaking changes are fine. Only JSON-RPC exists.

### CLIENT-01: tenant tied to the interface in use

| Option | API shape | Pros | Cons | Size |
|---|---|---|---|---|
| **01-A** (review's direction) | `A2AClient(card, transport, interface: AgentInterface)`; the client pins `tenant = interface.tenant.takeUnless { it.isNullOrBlank() }` at construction | Small. The tenant is fixed. | The URL still goes to the transport separately, so there are still two sources of truth and nothing can check they match (the transport exposes no URL) | S: ~30 LOC plus tests |
| **01-B (recommended)** | The transport is built from the interface: `HttpJsonRpcClientTransport(interface: AgentInterface, baseHttpClient: HttpClient? = null)`. It `require`s `protocolBinding == JSONRPC` and a 1.x `protocolVersion`, and fills `tenant` when the request's is null or blank. `A2AClient` stops touching the tenant (`resolveTenant` is deleted). Add a pure helper `AgentCard.selectInterface(bindings = listOf(JSONRPC)): AgentInterface?` implementing §8.3.2 (first entry whose binding is supported and whose `protocolVersion` major is 1). | URL and tenant come from one object, so a mismatch is impossible (R2 + R3). Raw `ClientTransport` users are compliant too. It generalizes to REST, where the tenant is a URL path segment the transport must build anyway (R10). It is also where a future factory plugs in. | Changes the transport constructor (3 test sites, 2 examples, docs) | S–M: ~80–120 LOC plus tests |
| 01-C | Factory `A2AClient.connect(card, httpClient)` that selects the interface and builds the transport | One call for users | a2a-client doesn't depend on transport modules (`a2a-client/build.gradle.kts:14-17`). It would need a registry like Python's or a new dependency. Decision 4 deferred this until there is more than one binding. | M; better added on top of 01-B when REST lands |

Where to fill the tenant in 01-B: either `JsonRpcClientTransport` (core-jsonrpc, holding the interface) or the HTTP subclass. Prefer the base class, so any JSON-RPC carrier gets it. Treat a blank tenant as unset (Python parity, §8.3.2 "omit"). Keep "an explicit `request.tenant` wins" (current behaviour and Python's).

### CLIENT-02: extended card vs shared client

| Option | API shape | Pros | Cons | Size |
|---|---|---|---|---|
| 02-a (review's direction) | Keep the replacement; KDoc says "one `A2AClient` per authenticated session" | Python parity, tiny | The hazard stays. Koog's own feature shares clients. Hidden mutable state persists, including the double card read per call and the protected `_card`. | XS: KDoc only |
| **02-b (recommended)** | Immutable client: `public val card: AgentCard` as a constructor property, no `_card`, no atomic. `getExtendedAgentCard` just returns the card. KDoc: "to use the extended card for an authenticated session, create a client with it", e.g. `A2AClient(ext, HttpJsonRpcClientTransport(ext.selectInterface()!!, sharedHttpClient))` | No cross-caller leak by construction. Capability checks read one immutable card. The session boundary is explicit and owned by the caller (R6 is a SHOULD and is still achievable). Since D-C1 a per-session transport is cheap: it derives from the shared base `HttpClient`, and `close()` releases only the derived client. Fixes CLIENT-03 and CLIENT-06 and the double-read Low for free. | Users who relied on the automatic replacement must build a session client. That is a behaviour difference from Python. | S: about −30 LOC in `A2AClient`, delete `testTenantFollowsReplacedCard`, add 2 tests |
| 02-c | Explicit mutation: `getExtendedAgentCard` doesn't mutate; add `useCard(card)`/`resetCard()` | Keeps a single client | Still shared mutable state, the same footgun with a different name | S |

### CLIENT-03: capability flag

| Option | Shape | Note |
|---|---|---|
| **03-a (recommended, with 02-b)** | No code beyond 02-b. The check reads the client's construction card, which is the public card for the "public" client (R5). Refresh from the public client. | A session client built from an extended card that omits the flag can't refresh itself. Document it: refresh through the public client. |
| 03-b (if 02-a is chosen) | Keep `publicCard` (or just its `extendedAgentCard` flag) from construction and check that | Python parity (`jsonrpc.py:261-263`) |
| 03-c | Drop the client-side check for GetExtendedAgentCard only; the server MUST return -32004 (R5, §3.3.4) | Same exception type with one extra round-trip, but inconsistent with the streaming and push checks |

**Recommended combination: 01-B + 02-b + 03-a.** Total S–M: roughly 150–200 LOC changed including tests, plus construction-site updates in 3 tests, 2 examples and the docs (docs in the existing DOCS PASS TODO). It also removes CLIENT-06 (`_card`), the concurrent double-read Low, and the blank-tenant Low. REVIEW Architecture item 9's `A2AClient(…, interface)` becomes unnecessary: the interface goes to the transport.

**Testability:** unit tests in `A2AClientTest` and the transport tests. Cases:
- the tenant comes from the interface the transport was built with, including blank → omitted;
- an explicit request tenant wins;
- the extended card doesn't change `client.card`;
- the extended-card check uses the construction card;
- `selectInterface`: first supported entry, skips 0.3/other bindings, returns null when nothing matches.

The TCK tests the server SUT only, so client tenant and extended-card behaviour has no TCK coverage. A2AClient isn't used by the SUT.

## Koog status / Phase 5 impact (`agents-features-a2a-client`; currently doesn't compile)

Phase 5 must account for:
- `A2AAgentClient(a2aClients: Map<String, A2AClient>)` (`A2AAgentClient.kt:40-50`). Under 02-b these are immutable "public" clients and can be shared safely. Document that client-side capability checks use the card each client was built with.
- `nodeA2AClientGetAuthenticatedExtendedAgentCard` (`A2AAgentClientNodes.kt:105-111`): rename it to the new API. It returns the card for the per-request `ClientCallContext` and no longer alters the shared client.
- `nodeA2AClientGetAllAgents`/`nodeA2AClientCachedAgentCard` (`:61, :90-95`) use the removed `cachedAgentCard()` → `client.card`. `nodeA2AClientGetAgentCard` (`:74-79`) calls the removed `getAgentCard()`. Decide whether it goes away or uses `UrlAgentCardResolver`.
- If agents must use capabilities granted only by the extended card (for example streaming), the feature needs a per-session client source, such as a `(agentId, ctx) -> A2AClient` provider instead of a fixed map. That is a Phase 5 design point, not a blocker.
- Docs (`docs/docs/a2a/a2a-koog-integration.md:343`) and the examples must build the transport from `card.selectInterface()`.

## Discrepancies

- **Python vs spec R1:** Python prefers `protocolVersion` "1.0" over earlier entries of the same binding (`client_factory.py:269-284`). §8.3.2 says to prefer earlier supported entries. The two differ only when several versions of one binding are supported. For a 1.x-only Koog client, "first entry with major 1" satisfies both.
- **Python vs spec R6/R5:** Python replaces the card for all sessions of a client that is designed for per-session credentials. This is a reference-implementation hazard, not a spec conflict.
- **Python's extended-card check** silently returns the public card instead of failing. The spec doesn't define client behaviour here.
- No spec/proto or TCK conflict was found.

## Open questions for the user

1. **01-B transport constructor:** replace `HttpJsonRpcClientTransport(url, …)` with `(interface, …)` outright, or keep a `url` overload, which can't carry a tenant? Recommendation: replace it. Tests can pass `AgentInterface(url, JSONRPC, "1.0")`.
2. **Selection helper:** where does `selectInterface` live (a2a-core next to `AgentCard`, or a2a-client)? Should it reject non-1.x versions, or just prefer 1.x?
3. **02-b vs 02-a:** accept the behaviour difference from Python (no automatic card replacement) for an immutable client?
4. **Extended card with different `supportedInterfaces`:** with 02-b the caller decides when building the session client. Should the KDoc recommend re-selecting from the extended card (our reading) or keeping the public interface?
5. **Adjacent, not in scope:** with the interface known to the transport, should `A2A-Version` come from `interface.protocolVersion` and move to the transport (CLIENT-08)? Should the streaming capability error be raised during collection (CLIENT-04)? Both touch the same lines.
