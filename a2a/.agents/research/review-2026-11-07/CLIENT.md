# CLIENT: a2a-client (`A2AClient`, `AgentCardResolver`) and its tests

Commit: d487f7b98. Files:
`a2a-client/src/commonMain/kotlin/ai/koog/a2a/client/A2AClient.kt`,
`a2a-client/src/commonMain/kotlin/ai/koog/a2a/client/AgentCardResolver.kt`,
`a2a-client/build.gradle.kts`, `a2a-client/Module.md`,
`a2a-client/src/commonTest/kotlin/ai/koog/a2a/client/A2AClientTest.kt`,
`a2a-client/src/jvmTest/kotlin/ai/koog/a2a/client/A2AClientJsonRpcIntegrationTest.kt`,
`a2a-client/src/jvmTest/kotlin/ai/koog/a2a/client/TestA2AServerContainer.kt`.
Read for context: `a2a-core/.../transport/ClientTransport.kt`, `a2a-core/.../consts/*`,
`a2a-transport/a2a-transport-core-jsonrpc/.../JSONRPCClientTransport.kt`,
`a2a-transport/a2a-transport-client-jsonrpc-http/.../HttpJSONRPCClientTransport.kt`,
`a2a-test/src/jvmMain/kotlin/ai/koog/a2a/test/BaseA2AProtocolTest.kt`.

Upstream sources: A2A spec repo working copy (`/Users/eugene/Documents/JetBrains/projects/a2a-protocol`,
`docs/specification.md`). Python SDK working copy (`/Users/eugene/Documents/JetBrains/projects/a2a-python`, branch
`main`). Worktree isolation blocked `git -C` on those repos, so I could not run the skills' `pull`/`describe` steps.
The checkouts were not refreshed, and the spec line numbers below come from the working copy's `main`, not a tag.
The spec passages I cite match the `v1.0.1` text quoted in earlier research (§3.1.11, §3.3.4, §8.3.2, §8.6.2).

Test run: `:a2a:a2a-client:jvmTest` with my repros added: 15 tests, 14 passed. The one failure was my
shared-HttpClient repro, whose hypothesis turned out wrong (see CLIENT-IP-01). All 12 existing tests, including the
Docker integration tests against the Python server, passed.

## Summary
The module is small and mostly clean. `A2AClient` is a thin wrapper over `ClientTransport`. It does three things:
1. checks capabilities against the cached card;
2. fills `tenant` from the card's first JSON-RPC `AgentInterface`;
3. adds `A2A-Version` when missing.

`getExtendedAgentCard` replaces the cached card. `AgentCardResolver` is a separate, unconnected helper for fetching the
public card.

The main problems come from the client being separate from interface selection (decision 4, deferred). `A2AClient`
does not know which interface its transport talks to, so:
- the tenant comes from "the first JSON-RPC interface of whatever card is current". When the card has several JSON-RPC
  entries, or after the extended card replaces it, that tenant can differ from the URL actually in use (CLIENT-01,
  §8.3.2 MUST);
- the client-wide card replacement on `getExtendedAgentCard` mixes per-call credentials with client-wide state
  (CLIENT-02);
- the extended-card capability is checked against the replaced card instead of the public one (CLIENT-03, confirmed).

Smaller issues:
- capability errors on the streaming methods are thrown at call time, outside the flow (confirmed);
- `UrlAgentCardResolver` never closes its HttpClient;
- `AgentCardResolver`/`ExplicitAgentCardResolver` have no consumer;
- `_card` exposes an experimental type in a protected API;
- the capability-check and extension-header tests that `plan.md` says exist in `A2AClientTest` do not exist.

## Findings

### CLIENT-01 [Medium] [spec] Tenant comes from the first JSON-RPC interface of the current card, not the interface the transport uses
- Where: `a2a-client/src/commonMain/kotlin/ai/koog/a2a/client/A2AClient.kt:247-250` (`resolveTenant`). Call sites
  `:72, :86, :101, :113, :125, :137, :152, :166, :180, :194, :208`. Card replacement at `:72-74`.
- Problem: spec §8.3.2 (`docs/specification.md:2002-2010`, "Clients **MUST**") says to use the URL of the selected
  interface and to "Set the `tenant` field in every request message to exactly the value declared in the selected
  `AgentInterface` entry". In Koog the user builds the transport with a URL of their choice
  (`HttpJSONRPCClientTransport(url)`). `A2AClient` independently takes the tenant from
  `supportedInterfaces.firstOrNull { protocolBinding == JSONRPC }`. Nothing ties the two together, and
  `protocolVersion` is ignored. Because the tenant is re-read from the *current* card, it also changes after
  `getExtendedAgentCard`, while the transport URL stays the same.
- Failure scenarios:
  - A card lists `[{url: https://a/v03, JSONRPC, protocolVersion "0.3"}, {url: https://a/v1, JSONRPC, "1.0", tenant: "t1"}]`
    (a typical dual-version card), and the user points the transport at `/v1`. Every request goes out with
    `tenant = null`, because it comes from the 0.3 entry. The reverse case, with the tenant on the first entry, sends a
    foreign tenant.
  - A public card has `{url: https://a/rpc, tenant: "public"}`, and the extended card lists
    `{url: https://a/premium, tenant: "premium"}` first. After `getExtendedAgentCard`, requests carry `tenant:
    "premium"` but still go to `/rpc`. `testTenantFollowsReplacedCard` (`A2AClientTest.kt:117-134`) asserts this exact
    behavior.
  - Python does it differently. It picks the interface by binding and prefers `protocolVersion` 1.0
    (`a2a-python src/a2a/client/client_factory.py:239-284`). It builds the transport from that interface's URL and pins
    the tenant once with `TenantTransportDecorator` (`client_factory.py:388-391`, `transports/tenant_decorator.py:31-37`).
    The tenant does not follow a replaced card.
- Direction: tie the tenant to the interface the transport uses. Options:
  - `A2AClient(card, transport, interface: AgentInterface = <first JSON-RPC 1.x entry>)`, with the tenant taken from
    that `interface`, fixed or re-matched by URL in the replaced card;
  - at minimum, prefer `protocolVersion` 1.x among the JSON-RPC entries, and do not switch the tenant on card
    replacement unless the URL matches.
  This partially challenges decision 4: the deferral is fine for a factory, but the tenant half was built without
  knowing the selected interface, and that is where the harm comes from.
- Confidence: Confirmed (code read end to end; the existing test asserts the tenant switch).

### CLIENT-02 [Medium] [architecture] `getExtendedAgentCard` replaces client-wide state using per-call credentials
- Where: `A2AClient.kt:66-75` (`_card.exchange(it)`), `:58` (`card`). Callers in
  `agents/agents-features/agents-features-a2a-client/.../A2AAgentClient.kt:41,50` keep long-lived `A2AClient`s keyed
  by agent id.
- Problem: credentials travel per call in `ClientCallContext.headers`, but the extended card replaces the single
  cached card for every later call by every caller. Spec §3.1.11 (`specification.md:425`) and §13.3 (`:3187`) scope
  the replacement to "the duration of their authenticated session". `A2AClient` has no session concept, and nothing
  can undo the replacement or refresh the public card.
- Failure scenario: a shared client, as in `A2AAgentClient`, is used by user A with A's bearer token to call
  `getExtendedAgentCard`. From then on:
  - user B's calls use A's extended card for the capability checks and for the tenant (CLIENT-01);
  - `client.card` shows A's user-specific skills and configuration (§13.3 says extended cards MAY be user-specific).
  The only way back to the public card is to build a new `A2AClient` around the same transport. That is undocumented,
  and closing either client closes the shared transport.
- Direction: pick one and document it:
  - (a) state that one `A2AClient` instance equals one authenticated session;
  - (b) don't mutate. Return the extended card and let callers build a new client;
  - (c) add an explicit `updateCard(card)`/`resetCard()` API.
  Python mutates as well (`base_client.py:396`), but Python builds one client per factory call, and Koog's integration
  layer shares them.
- Confidence: Confirmed for the mechanism (code read). The harm depends on usage; I did not check whether
  `A2AAgentClient` users ever call `getExtendedAgentCard` with per-user credentials.

### CLIENT-03 [Low] [correctness] The extended-card capability is checked against the replaced card, so a refresh can be blocked
- Where: `A2AClient.kt:70` and `:255-261`.
- Problem: spec §3.1.11 (`specification.md:406,426`) says the operation "is only available if the **public** Agent
  Card declares `capabilities.extendedAgentCard: true`". After the first call, `card` is the extended card. If that
  card does not repeat `extendedAgentCard = true`, every later `getExtendedAgentCard` fails client-side with -32004,
  for example a refresh after re-authentication or a version change, which §3.1.11 encourages. Python checks the
  transport's original public card (`a2a-python src/a2a/client/transports/jsonrpc.py:262-264`). Koog drops it after
  replacement.
- Failure scenario: public card `extendedAgentCard=true`, extended card `capabilities = {streaming: true}`. The first
  call succeeds. The second throws `A2AUnsupportedOperationException: Agent card reports that authenticated extended
  agent card is not supported.`
- Direction: keep the public card's `extendedAgentCard` flag (or the public card itself) and check that, or skip the
  check once one call has succeeded.
- Confidence: Confirmed, reproduced in `CLIENT-repro-capability-checks.kt.txt`
  (`testSecondExtendedCardCallFailsWhenExtendedCardOmitsCapability`). The command is
  `./gradlew :a2a:a2a-client:jvmTest`, with the file copied to `a2a-client/src/commonTest/.../ClientReviewReproTest.kt`.
  It passed, and the second call failed client-side with the message above.

### CLIENT-04 [Low] [api] Streaming capability errors are thrown when the flow is created, not when it is collected
- Where: `A2AClient.kt:95-102`, `:146-153`. The same applies to `prepareContext`/`resolveTenant`, which also run
  eagerly.
- Problem: `sendMessageStreaming`/`subscribeToTask` return a cold `Flow`, but `checkStreamingSupported()` throws
  synchronously from the non-suspend call. The server's own -32004 for the same condition arrives during collection.
  So the same error reaches callers on two different paths, and `catch {}` / `retry {}` operators on the returned flow
  never see the client-side one.
- Failure scenario: `client.sendMessageStreaming(req).catch { fallback() }.collect()` on a card without streaming
  throws past `catch`.
- Direction: wrap the body in `flow { check…(); emitAll(transport.…(…)) }`, so that checks, tenant and headers are
  evaluated at collection. Alternatively, document the eager throw in the KDoc.
- Confidence: Confirmed, reproduced (`testStreamingCapabilityErrorIsNotDeliveredThroughTheFlow` in the same repro
  file: the exception escaped and `catch` received nothing).

### CLIENT-05 [Low] [correctness] `UrlAgentCardResolver` never closes its HttpClient, and the default one leaks an engine
- Where: `a2a-client/src/commonMain/kotlin/ai/koog/a2a/client/AgentCardResolver.kt:38-58`.
- Problem: the resolver creates `baseHttpClient.config { … }` and, by default, a fresh `HttpClient()`. It has no
  `close()` and is not `AutoCloseable`. In Ktor 3.3.3, `config` shares the engine and copies `manageEngine`
  (`ktor-client-core HttpClient.kt:1433-1440`). A default `HttpClient()` owns its engine, so neither client is ever
  closed and the engine (CIO dispatcher, OkHttp pools) stays alive for the life of the process.
- Failure scenario: a service that resolves cards per request with `UrlAgentCardResolver(baseUrl)` creates one
  never-closed engine per resolver.
- Direction: make the resolver `AutoCloseable`, closing its configured copy, or require the caller to pass and own the
  `HttpClient`. Document ownership either way.
- Confidence: Confirmed by reading the code (Koog and the Ktor 3.3.3 source). I did not measure the leak.

### CLIENT-06 [Low] [api] `protected open val _card: AtomicReference<AgentCard>` leaks an experimental type, and the client has no public way to update the card
- Where: `A2AClient.kt:42, 47-51, 58`.
- Problem:
  - `kotlin.concurrent.atomics.AtomicReference` is still `@ExperimentalAtomicApi` in Kotlin 2.3.10 (stdlib
    `Atomics.common.kt:538-540`). Putting it in the protected API of a public `open` class forces every subclass to
    opt in.
  - `open val` on a backing field has no use case: an override would just be a different reference that the base
    class also reads.
  - The underscore name needs `@Suppress("PropertyName")`.
  - Meanwhile the one thing users would need, refreshing the public card from `UrlAgentCardResolver` (§8.6.2 caching,
    CLIENT-02), has no API.
- Direction: make the reference `private` and add a small public or protected `updateCard(card)` if refresh is wanted.
  Otherwise keep `card` read-only and document "build a new client".
- Confidence: Confirmed (code and stdlib source).

### CLIENT-07 [Low] [simplification] `AgentCardResolver` and `ExplicitAgentCardResolver` have no consumer
- Where: `AgentCardResolver.kt:15-33`.
- Problem: `A2AClient` takes an `AgentCard`, not a resolver (`A2AClient.kt:43-46`). Nothing in the repository depends
  on the `AgentCardResolver` interface, apart from stale docs and examples that use the old
  `A2AClient(transport, agentCardResolver)`. `ExplicitAgentCardResolver.resolve()` returns its constructor argument,
  which is pure indirection. The interface only pays off if something accepts a resolver, such as a refreshing client
  or the deferred factory from decision 4.
- Direction: drop the interface and `ExplicitAgentCardResolver`, keeping `UrlAgentCardResolver` as a plain class
  (with CLIENT-05 fixed). Alternatively, keep them and wire them into whatever does refresh or selection later.
- Confidence: Confirmed (grep over `*.kt`/`*.md`).

### CLIENT-08 [Low] [architecture] The MUST `A2A-Version` header is added only by `A2AClient`, not by the transport
- Where: `A2AClient.kt:227-238`, `HttpJSONRPCClientTransport.kt:56-71` (headers forwarded as given).
- Problem: spec §3.2.6/§14.2.1 (`specification.md:712`): "Clients MUST send the `A2A-Version` header with each
  request". `ClientTransport` is public and usable on its own, but the header is a binding-level service parameter,
  and only `A2AClient` adds it. A caller that uses `HttpJSONRPCClientTransport` directly sends no version. Koog's own
  server treats that as 0.3 and rejects it with -32009 (plan.md §4 decision 2).
- Direction: either document on `ClientTransport`/`HttpJSONRPCClientTransport` that callers must supply
  `A2A-Version`, or move the default into the JSON-RPC client transport. The second is more robust; `A2AClient` would
  keep only per-client concerns.
- Confidence: Plausible for the harm: I read the code but did not run a transport-only call against the Koog server.

### CLIENT-09 [Low] [tests] Capability checks and extension-header pass-through are untested, although `plan.md` says they are tested
- Where: `a2a-client/src/commonTest/kotlin/ai/koog/a2a/client/A2AClientTest.kt` (only tenant and version-header
  tests). `plan.md:188` (2.3: "Tests: `A2AClientTest` (commonTest)") and `plan.md:190` (2.5: "tested in
  `A2AClientTest`").
- Problem: no test calls any of the seven `check*Supported` call sites with a card lacking the capability, or checks
  the exception type and code (-32004 vs -32003). No test passes `A2A-Extensions` through. `git log -S` over the test
  file shows they were never there. The integration tests (`BaseA2AProtocolTest`) cover only happy paths plus one
  `A2ATaskNotFoundException`. Error mapping mid-stream, flow cancellation, and the eager-throw behavior (CLIENT-04) are
  not covered at client level.
- Direction: add one table-style test for the checks (unsupported card, each method, expected exception class) and one
  for extension headers. Correct `plan.md` if they are not added.
- Confidence: Confirmed (grep and `git log -S`).

### CLIENT-10 [Nit] [correctness] `UrlAgentCardResolver` decodes with its own `Json`, sets Content-Type instead of Accept, and resolves `path` against the host root
- Where: `AgentCardResolver.kt:43-58`.
- Problems:
  - The resolver uses `Json { ignoreUnknownKeys = true }`, while the same `AgentCard` coming through
    `getExtendedAgentCard` is decoded with `JSONRPCJson` plus `SnakeCaseKeyNormalizer`
    (`JSONRPCClientTransport.kt:104`). A card the client accepts from one path can fail on the other, for example one
    with snake_case keys. A v0.3-shape card (no `supportedInterfaces`) fails with a `SerializationException`; Python
    upgrades legacy cards in `parse_agent_card` (`a2a-python src/a2a/client/card_resolver.py:21-30`).
  - `contentType(Application.Json)` on a body-less GET is dropped by Ktor (the integration log shows
    `BODY Content-Type: null` for the card request). The resolver sends no `Accept: application/json`.
  - An absolute `path` (the default) discards any path in `baseUrl`. This is correct for RFC 8615, but the KDoc
    ("fetches … from the provided [baseUrl] at [path]") does not say so, and users with `baseUrl =
    "https://h/agents/foo"` get the host-root card.
- Direction: reuse the transport's JSON config (or a shared core `A2AJson`), use `accept(...)`, and add one KDoc line
  on path resolution.
- Confidence: Confirmed (code and test log). The snake_case/v0.3 harm is hypothetical, since spec §5.5 requires
  camelCase from emitters.

### CLIENT-11 [Nit] [simplification] Small things in `A2AClient`
- `A2AClient.kt:73`: `_card.exchange(it)` throws away the result. Use `store(it)`.
- The card is read twice per call, once in `check*Supported` and once in `resolveTenant`. A concurrent
  `getExtendedAgentCard` can make one call combine the public card's capability check with the extended card's
  tenant. Read `card` once per call.
- `A2AClient.kt:248-250`: `requestTenant ?: …` keeps an explicit `""`, and a card `tenant: ""` is sent as
  `"tenant": ""`. Proto3 treats `""` as unset, and §8.3.2 says to omit the field when it is not set. Python uses
  `tenant or default` (`tenant_decorator.py:37`). Treat blank as unset.
- `getExtendedAgentCard(request: GetExtendedAgentCardRequest, …)` has no default for a request that has no required
  fields. `= GetExtendedAgentCardRequest()` would read better.

## Interaction points

### CLIENT-IP-01 With: TRANSPORT-CLIENT / `HttpJSONRPCClientTransport`
- Assumption: `A2AClient.close()` closes the transport (`A2AClient.kt:211-213`), which closes its
  `baseHttpClient.config {}` copy (`HttpJSONRPCClientTransport.kt:41,126-128`). In Ktor 3.3.3 the copy shares the
  engine and has `manageEngine` copied (`HttpClient.kt:1433-1440`), and `close()` calls `engine.close()` when
  `manageEngine` is set (`:1486-1488`). So closing one `A2AClient` may close the engine of an `HttpClient` the user
  passed in and shares with other transports or resolvers, as the integration test does
  (`A2AClientJsonRpcIntegrationTest.kt:32-55`).
- To check: my repro (`CLIENT-repro-shared-httpclient-close.kt.txt`) did not reproduce it with CIO: `resolve()` on the
  shared client still worked after `clientA.close()`. So it is engine-dependent at most; check OkHttp/Apache5/JS. Also
  document who owns `baseHttpClient`, for the transport and for `A2AClient.close()`.

### CLIENT-IP-02 With: TRANSPORT-CLIENT
- Assumption: `A2AClient` KDocs say "@throws A2AException if server returned an error", and it forwards transport
  exceptions untouched. The HTTP transport sets `expectSuccess = true` (`HttpJSONRPCClientTransport.kt:53`), so any
  non-2xx response (a gateway 401/403, or a server that sends a JSON-RPC error body with HTTP 4xx/5xx) arrives as a
  Ktor `ClientRequestException`/`ServerResponseException`, not as an `A2AException`.
- To check: whether the Koog server ever returns a non-200 status with a JSON-RPC body, and whether the transport
  should decode such bodies the way it already does for SSE (`HttpJSONRPCClientTransport.kt:89-94`). If not, add the
  non-A2A exceptions to the `A2AClient` KDoc.

### CLIENT-IP-03 With: TRANSPORT-CLIENT / CORE `ClientTransport`
- Assumption: `A2AClient` adds nothing to streaming. Completion when the server closes the SSE stream, cancelling the
  HTTP session when the collector is cancelled, and mapping mid-stream JSON-RPC errors to `A2AException` are all up to
  the transport. `HttpJSONRPCClientTransport.kt:76-105` looks right (`finally { session.cancel() }`, decoded per
  event). `ClientTransport.kt:23-33` does not state the cancellation or completion contract for the `Flow`s.
- To check: the `ClientTransport` KDoc should say that the flows are cold, end when the server ends the stream, and
  release the connection on cancellation.

### CLIENT-IP-04 With: SRV (extended card serving)
- Assumption: for CLIENT-03 not to bite Koog-to-Koog setups, the extended card a Koog server returns should keep
  `capabilities.extendedAgentCard = true`.
- To check: whether `A2AServer`'s GetExtendedAgentCard returns the configured card unchanged, which would let users
  omit the flag, or enforces or copies the flag.

### CLIENT-IP-05 With: `agents-features-a2a-client` (`A2AAgentClient`)
- Assumption: CLIENT-02's harm needs one `A2AClient` shared across callers with different credentials.
  `A2AAgentClient` holds `Map<String, A2AClient>` for the feature's lifetime
  (`agents/agents-features/agents-features-a2a-client/.../A2AAgentClient.kt:41,50`).
- To check: whether those clients are used with per-run credentials and ever call `getExtendedAgentCard`.

## Comments and KDoc
- `A2AClient.kt:60-65`: `getExtendedAgentCard` has no `@throws A2AUnsupportedOperationException` (client-side
  capability check), unlike the streaming methods.
- `A2AClient.kt:155-209`: the four push methods have no `@throws A2APushNotificationNotSupportedException`
  (client-side check).
- `A2AClient.kt:33-41`: the class KDoc doesn't say that `close()` closes the passed transport, or that the client
  assumes the transport talks to the card's (first) JSON-RPC interface. Both are non-obvious and drive CLIENT-01 and
  CLIENT-IP-01.
- `A2AClient.kt:47-49`: "Backing field containing the actual cached [AgentCard]" restates the code.
- `A2AClient.kt:54-57`: "Initially set to the card provided during initialization." restates the constructor.
  "Updated by calls to [getExtendedAgentCard]" is the useful part.
- `A2AClient.kt:240-246`: the `resolveTenant` KDoc says "earlier entries are preferred", which justifies `first`.
  Since `protocolVersion` is ignored (CLIENT-01), it should say so.
- `AgentCardResolver.kt:15-20`: generic and verbose ("which may include network requests, local lookups, or other
  means"). One line is enough.
- `AgentCardResolver.kt:35-37`: should mention that an absolute `path` ignores the path part of `baseUrl`, and who
  owns `baseHttpClient` (CLIENT-05).
- `a2a-client/src/jvmTest/.../TestA2AServerContainer.kt:12-26`: a 15-line KDoc for a test fixture, mostly restating
  "starts a container once".
- `a2a/plan.md:188,190`: these claim tests in `A2AClientTest` that don't exist (CLIENT-09).

## Open questions
- Behavior when streaming is unsupported: Python falls back to a blocking `SendMessage` and yields one event
  (`a2a-python src/a2a/client/base_client.py:90-110`). Koog throws -32004. Is the throw intended? It is a valid
  reading of §3.3.4 "Clients SHOULD validate capability support", but it differs from the reference.
- Push capability check: Python performs no client-side push-capability check. Koog's is stricter. Fine by §3.3.4, but
  confirm it is intended, since it blocks talking to servers whose card under-declares.
- Should `UrlAgentCardResolver` accept v0.3-shape cards (Python does), or should it honor §8.6.2 caching (SHOULD for
  clients: RFC 9111, `If-None-Match`)? Today it doesn't cache at all, which is compliant, but with no refresh path the
  client never sees card changes (CLIENT-02/06).
- `docs/docs/a2a/a2a-client.md` and the `examples/.../a2a/*/Client.kt` files still use the removed
  `A2AClient(transport, agentCardResolver)`, `connect()` and `cachedAgentCard()`. These are known Phase 5/7 items;
  noted only because the examples may not compile against this commit.
