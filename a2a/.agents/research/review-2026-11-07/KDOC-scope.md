# KDoc consolidation: scope (REVIEW.md Architecture #6)

**Sources checked:** koog `a2a/` @ `3663b1a0c` (branch `eugenethedev/a2a-1.0`), main sources only (`src/*Main`, TCK SUT
excluded as in the baseline); root `build.gradle.kts`, `convention-plugin-ai/.../ai.kotlin.dokka.gradle.kts`,
`docs/build.gradle.kts`, `docs/knit.properties`; spec text `spec-v1.0.1/specification.md` (local copy) for anchors.
**Confidence:** high for counts, places, and the contradictions (all read in code). Medium for the "what remains"
estimates. The `@sample` rendering details are from Dokka 2.x behaviour as I know it; I didn't build Dokka to check.
**Method:** a comment line is any whole line inside `/* */`, `/** */`, or starting with `//`. This counter matches the
2026-12-07 baseline exactly for 6 modules and gives +21 for server (1892 vs 1871). Compare server against 1892.

## Summary

| Part | Size now | Proposed slices | Rough cost |
|---|---|---|---|
| 0. Contradictions/bugs | 12 items (below), ~60 lines | Fold into K1/K2. Two need a behaviour decision (C1, C2). | Low |
| 1. One normative place per rule | 16 rules, ~80 places. ~45 places are public-to-public restatements; the rest are internal copies that Part 3 removes. About -150 lines. | **K2** server contract dedup; **K4** transport/client dedup (small) | Medium (K2 ~1 day), low (K4) |
| 2. Compile-checked examples | 12 fenced examples, 300 lines. 2 broken, 1 misleading (security), 3 stale-style. | **K3** `@sample` from `jvmTest` samples plus trimming. A2AServer goes from 3 examples (172 lines) to 1. | Low–medium (~0.5–1 day) |
| 3. Internal turn layer cut | Non-public comment lines: 1,156 (979 KDoc + 177 inline). `turn/` internal files: 849. | **K1** TurnManager/TaskEventStream/Turn/PushNotificationDispatcher | Low (comment-only, ~0.5 day) |

Recommended order: **K1 (Part 3 + C-fixes in internal code) → K2 (Part 1 server) → K3 (examples) → K4 (transports/client)**.
K1 first removes most of the restatements, because most copies are internal. K2 then handles only public-to-public
duplicates.

### Comment lines per module (main), vs the 2026-12-07 baseline

| Module | Baseline (pre-pass) | After pass `9d5abf179` | Now | Δ vs baseline | Code lines now |
|---|---|---|---|---|---|
| a2a-server | 1871 (1892 by this counter) | 2027 | **2282** | +390 | 2155 (ratio 1.06:1) |
| a2a-core | 1005 | 970 | **1078** | +73 (≈+30 from `SnakeCaseKeyNormalizer` moved in, +23 `A2AJson`) | 1285 |
| core-jsonrpc | 223 | 238 | **253** | +30 (−30 normalizer moved out) | 703 |
| server-jsonrpc-http | 150 | 156 | **106** | −44 (`HttpJSONRPCServerTransport` deleted, `db111a8ba`; only `Routes.kt` left) | 105 |
| a2a-client | 138 | 163 | **179** | +41 | 183 |
| client-jsonrpc-http | 50 | 56 | **85** | +35 (Streams/Timeouts sections) | 117 |
| a2a-test | 16 | 14 | **37** | +21 (`BaseHelloWorldInteropTest` moved to jvmMain) | 299 |
| **Total** | 3474 | 3624 | **4020** | **+546** | 4847 |

Module directories weren't renamed. The classes were (`JSONRPC*` → `JsonRpc*`, `c30a78a2d`), and
`SnakeCaseKeyNormalizer` moved core-jsonrpc → core. Server growth since the pass (+255) is spread across files:
`TurnEvents.kt` +70 (new helpers), `PushNotificationDispatcher` +33, `TurnManager` +28, `TaskEventStream` +28,
`PushDeliveryConfig` +28 (new), `SimplePushNotificationSender` +28, `TaskEvents.kt` +27. `A2AServer.kt` went down
(598 → 581).

## Contradictions and bugs (fix in this slice)

| # | Sev. | What | Where |
|---|---|---|---|
| **C1** | **Med (decision)** | The normative streaming contract says a SendStreamingMessage flow **completes at an interrupted state** (e.g. input required). `A2AServer` completes only at a `Message`, at a terminal state, or **when the turn ends**. An agent that sends INPUT_REQUIRED and keeps running keeps the stream open. An agent that returns in WORKING ends it with no interrupted state (D-S5). Contract and default implementation disagree. | `ServerTransport.kt:63-64` vs `A2AServer.kt:458-473` (stops only on `Message`/terminal) and `A2AServer.kt:647-650` |
| **C2** | **Med (decision)** | `onCancelTask` can propagate `TurnNotActiveException`. It isn't an `A2AException`, so the client gets "Internal error". This is documented only on the internal `TurnManager.cancelTask`. `A2AServer.onCancelTask` and `AgentExecutor.cancel` say nothing. (Already OPEN in state.md.) | `TurnManager.kt:863-864, 914` vs `A2AServer.kt:717-742`, `AgentExecutor.kt:114-169` |
| C3 | Low | "Rejected events don't count" as published is wrong for storage rejections. `onPublished()` runs on any publish failure, including `TaskOperationException`, which `Turn.kt` calls a rejection. So an agent that throws an `A2AException` after a storage-rejected event gets FAILED, not "request rejected, task unchanged". The public text "(events rejected as invalid … don't count)" is ambiguous. | `Turn.kt:118-119`, `AgentExecutor.kt:78-79` vs `TurnEventProcessor.kt:176-178`, `Turn.kt:94-95` |
| C4 | Low | Wrong spec anchor `#1049-listtaskpushnotificationconfigs`, which is the gRPC section 10.4.9. Every other method, including `A2AClient`, uses section 3.1.x (`#319-list-push-notification-configs`). | `ServerTransport.kt:164`, `ClientTransport.kt:133` |
| C5 | Low | The normative error mapping says other exceptions become an internal error "with an appropriate message". The implementation deliberately sends the fixed "Internal error" and never the exception (`a9ec6ce21`). The normative text should require that. | `ServerTransport.kt:37` vs `JsonRpcServerTransport.kt:356-361` |
| **C6** | **Gap (blocks K1)** | *Which* events are pushed is stated only in **internal** KDoc: every persisted TaskEvent, including the server's FAILED/CANCELED, and not Messages, ignored Tasks, or history appends. No public KDoc says it. K1 would delete it, so move it to a public owner first. | `TurnManager.kt:180-182`, `TaskEventStream.kt:110-113` |
| C7 | Gap | `TaskStorage.get` doesn't say the storage applies `request.historyLength`. `SendMessageConfiguration.historyLength` lacks the unset/0 semantics that `GetTaskRequest.historyLength` has. | `TaskStorage.kt:25-31`, `Requests.kt:37` vs `:53-56` |
| C8 | Bug | Broken examples. `AgentExecutor.cancel` builds `Message(...)` without the required `messageId`. The `ServerCallContext` example passes a `List<String>` where a `String` is expected and doesn't return `super.onSendMessage(...)`. | `AgentExecutor.kt:141-163`, `ServerTransport.kt:194-216` |
| C9 | Bug (security) | The authorization example in the `A2AServer` class KDoc authorizes only `onSendMessage`/`onGetTask`. SendStreamingMessage, SubscribeToTask, CancelTask, ListTasks and the push operations stay open. This contradicts the same KDoc's advice to put common checks in `checkRequest`. It also rejects missing auth with `A2AInvalidParamsException`. | `A2AServer.kt:93-167` vs `:73-75` |
| C10 | Stale | "According to A2A TCK" inline notes. The first one is really a JSON-RPC 2.0 rule (reply with the id if it can be read). | `JsonRpcServerTransport.kt:447, 492` |
| C11 | Style/leak | The public `TurnEventProcessor` KDoc documents its **internal** constructor parameters (`callContext`, `taskExists`, `userMessage`, `onRejected`, `onPublished`, ~9 lines). | `TurnEventProcessor.kt:47-55` |
| C12 | Link | A KDoc link to `ai.koog.a2a.transport.jsonrpc.model.JsonRpcError` from a2a-core, which doesn't depend on core-jsonrpc, so the link is unresolvable. | `ErrorData.kt:13` |

These REVIEW items are now fixed: `transportRoutes`, "for persisting messages", the shutdown KDoc and `Turn.join()`
(SRV-TURN-01), the Lock/IO claims, and the `AgentExecutor.execute` example (it now uses the helpers).

## Part 1: rules restated in several KDocs

"→ link" means replace the restatement with one sentence plus `[Owner]`. "→ drop" means delete it. Copies in
internal code are removed by K1 (marked *int*).

| Rule | Stated at | Normative place | Others become |
|---|---|---|---|
| **Streaming contract** (cold, first element, errors before first element, completion, disconnect ≠ cancel) | `ServerTransport.kt:52-70` (RequestHandler); `A2AServer.kt:641-662` (onSendMessageStreaming Events/Errors), `:766-779` (onSubscribeToTask); `RequestHandler.onSendMessageStreaming/onSubscribeToTask` "as described in…" (`:96, :136`); `JsonRpcServerTransport.kt:94-95, 134, 166-171`; `Routes.kt:129-132`; *int* `TurnManager.kt:708-727`, `Turn.kt:48-59`, `TaskEventStream.kt:64-72` | **RequestHandler** (after resolving C1) | A2AServer keeps only what's specific to the server (snapshot `historyLength`, shutdown and eviction errors) → link for the rest. Per-method "as described in" lines → drop. Private transport comments stay (they're implementation). |
| **Task history / user message** | `AgentExecutor.kt:63-73`; `TurnEventProcessor.kt:139-143` (sendTaskEvent); `TurnEvents.kt:31-32`; `RequestContext.kt:16-19`; `TaskStorage.kt:83-87` (appendHistory); `A2AServer.kt:731` (cancel), example comments `:234`, `AgentExecutor.kt:95`; *int* `TurnManager.kt:167-176, 360, 781-784, 849-850`, `TaskEventStream.kt:115-124, 271-277`, `InMemoryTaskStorage.kt:108-111` | **AgentExecutor.execute "History"** (agent view); **TaskStorage.appendHistory** (storage mechanics) | `sendTaskEvent` → one line + link. `sendTask` → keep "see". `RequestContext.task` → keep "without the user message", drop the mechanics. |
| **historyLength** | `Requests.kt:37, 53-56, 75-76`; `TaskProjection.kt:8-9`; `A2AServer.kt:551-552, 643-645, 738`; `RequestContext.kt:16-19`; *int* `TurnManager.kt:357-358`, `Turn.kt:32-33` | **GetTaskRequest.historyLength** (semantics); TaskStorage.get/list (who applies it, see C7) | `SendMessageConfiguration.historyLength` → link. A2AServer keeps one clause per read. |
| **Tenant source** | `ServerTransport.kt:227-230` (ServerCallContext.tenant); `JsonRpcServerTransport.kt:85-87, 98-102`; `Routes.kt:103-107` | **ServerCallContext.tenant** | Transport/route params → one clause + link. |
| **Storage scoping / "not visible = not found"** | `TaskStorage.kt:16-20`; `PushNotificationConfigStorage.kt:14-19`; `MessageStorage.kt:11-12`; `A2AServer.kt:169-170, 551, 563-564, 722-723, 735-736, 750, 802, 929`, `@param loadReferencedTasks :307-310`; *int* `TurnManager.kt` 5× "(or isn't visible to the caller)", `:355, 395, 723, 788` | **TaskStorage** class (Push/Message storages keep their own one-liners: separate SPIs) | A2AServer: "with [ctx] and its tenant" repeated 4× → state once in the class KDoc "### Storage" and drop the rest. |
| **Task ids unique across scopes** | `TaskStorage.kt:64-65`; `IdGenerator.kt:19-20, 27-28` | IdGenerator (generation), TaskStorage.update (rejection) | Keep both; they're different obligations. |
| **Push: which events, queueing, order, failures** | `PushDeliveryConfig.kt:3-12`; `PushNotificationSender.kt:7-28`; `StreamDeliveryConfig.kt:19-20`; `A2AServer.kt:291-297`; *int* `TurnManager.kt:178-189`, `TaskEventStream.kt:108-113, 126-128`, `PushNotificationDispatcher.kt:24-37` | **PushDeliveryConfig** (queueing, order, and *which events*, moved here per C6); **PushNotificationSender** (failure, retry, cancellation) | `StreamDeliveryConfig` line → keep (one sentence + link). A2AServer `@param pushDelivery` → drop the restated defaults. |
| **Push enablement** (card flag + storage + sender) | `A2AServer.kt:291-293, 569-571, 589-591, 798-800, 982-985` | `@param pushConfigStorage` | `@throws` lines → keep (contract), but shorten them to "if push notifications aren't enabled, see [pushConfigStorage]". Section text `:569-571` → drop. |
| **Inline push config** | `A2AServer.kt:566-577, 502-509, 905-906`; `PushNotificationConfigStorage.kt:25, 70-77`; *int* `TurnManager.kt:372-379` | **A2AServer.onSendMessage "Inline push notification config"** | Others → drop or link. |
| **Stream delivery / back-pressure** | `StreamDeliveryConfig.kt:6-82`; `A2AServer.kt:304-306, 657-658, 777-778`; `AgentExecutor.kt:58-59`; *int* `TurnManager.kt:151-165`, `TaskEventStream.kt:74-97`, `Turn.kt:57-58` | **StreamDeliveryConfig** (REVIEW chose `TaskEventStream`, but it is internal now) | A2AServer `@param` → one line + link. |
| **Cancellation (CancelTask)**: processor of the running turn vs standalone; forced CANCELED; throw → FAILED | `AgentExecutor.kt:114-169`; `A2AServer.kt:717-742`; *int* `TurnManager.kt:758-793, 841-865` | **AgentExecutor.cancel** (executor contract); **A2AServer.onCancelTask** (request semantics) | A2AServer's "processor" bullets duplicate `AgentExecutor.cancel` "Events" → link. The forced-CANCELED rule is stated 3× → keep it in onCancelTask; AgentExecutor keeps only "if you return non-terminal, the server forces CANCELED". |
| **Shutdown** | `A2AServer.kt:998-1067`, `@param coroutineScope :300-303`; `AgentExecutor.kt:86-90`; `StreamDeliveryConfig.kt:33-42`; *int* `TurnManager.kt:116-149, 191-194, 953-975, 1010-1027`, `Turn.kt:70-75` | **A2AServer.shutdown / cancel** | AgentExecutor keeps the agent-facing consequence (`TurnNotActiveException` on late sends). |
| **Agent failure → FAILED / RequestError / Rejected** | `AgentExecutor.kt:75-84`; `A2AServer.kt:579-585, 868-897`; `IdGenerator.kt:39-41`; *int* `TurnManager.kt:197-200, 381-393, 852-854`, `TaskEventStream.kt:384-396`, `Turn.kt:85-127` | **AgentExecutor.execute "Failures"**; **A2AServer.failureMessage** (hook only) | A2AServer.onSendMessage "Agent failure" → one line + link. Fix C3. |
| **Event validation rules** (ids, Message vs TaskEvent, Task for existing task ignored, terminal closes) | `TurnEventProcessor.kt:25-35`; `AgentExecutor.kt:54-61`; `A2AServer.kt:562-563`; *int* `TurnManager.kt:176`, `TaskEventStream.kt:124, 274` | **TurnEventProcessor "Rules"** (the API that throws them) | AgentExecutor "Events" → keep "persisted on return, delivered to all streams", link the rest. |
| **Turn serialization / follow-up waits** | `A2AServer.kt:556-564, 81`; `AgentExecutor.kt:48-52`; *int* `TurnManager.kt:81-85, 348-350` | **A2AServer.onSendMessage "Turn"** | AgentExecutor keeps the deadlock warning only. |
| **Server error mapping** | `ServerTransport.kt:33-39`, `:66-67`; `JsonRpcServerTransport.kt:98-102, 206-208, 255-257, 356-364`; `Routes.kt:106-107` | **ServerTransport** (after C5) | Transport method KDocs → one line + link. |
| **Client errors** | `ClientTransport.kt:27-33`; `JsonRpcClientTransport.kt:58-59, 196, 212`; `A2AClient.kt:49-55` | **ClientTransport** | Already linked from A2AClient. JsonRpcClientTransport keeps the subclass rule. |
| **Interface → URL/tenant/version** (client) | `JsonRpcClientTransport.kt:61-69`; `HttpJsonRpcClientTransport.kt:38-39`; `A2AClient.kt:33-34, 258-259` | **JsonRpcClientTransport "Agent interface"** | The others already say "see" → shorten to one clause. |
| **HttpClient ownership** | `HttpJsonRpcClientTransport.kt:44-61`, `SimplePushNotificationSender.kt:49-63`, `AgentCardResolver.kt:43-49` (+ the same block comment in 3 `close()`s) | Each class (each is its own contract) | Keep. Shared code is a refactor, out of scope. |

"see [X]" / "as described in" / "see 'Section' above" counts: A2AServer 14, TurnManager 12, TaskEventStream 9,
TurnEvents 5 (3 identical `@throws … see [TaskStorage.update]` / `see [sendTaskEvent]` blocks), RequestHandler 3,
A2AClient 3, others ≤2. The internal ones go with K1. TurnEvents' three identical `@throws` blocks are acceptable
(each function's contract); I'd leave them.

**KDoc pointing to docs pages:** none. KDocs link only to the spec (v1.0.1 anchors), googleapis, swagger, and RFC 8414.
For the docs pass: `docs/docs/a2a/*.md` (4 pages) don't use knit at all (0 `KNIT`/`INCLUDE` markers), unlike the MCP and
ACP pages.

## Part 2: KDoc code examples

| # | Location | Lines | Status against the current API |
|---|---|---|---|
| 1 | `A2AClient.kt:40-46` | 5 | OK (free variables `ctx`, `sharedHttpClient`) |
| 2 | `A2AClient.kt:252-256` | 3 | OK |
| 3 | `ClientTransport.kt:164-192` (ClientCallContext) | 27 | Current names; body elided (`// ...`, no return), so illustrative only |
| 4 | `ServerTransport.kt:194-216` (ServerCallContext) | 21 | **Broken** (C8). It also shows per-operation overriding where the route's `customizeCallContext` (example 12) is the right hook. |
| 5 | `A2AServer.kt:93-167` (authorization) | 73 | Compiles apart from user types. **Misleading/insecure** (C9). |
| 6 | `A2AServer.kt:176-209` (user data in executor) | 32 | `log` undefined, `Uuid` needs opt-in. Builds the `Message` by hand where `agentMessage(taskId = null)` exists. |
| 7 | `A2AServer.kt:215-283` (complete setup) | 67 | Current names (`JsonRpcServerTransport`, `a2aJsonRpcTransportRoute`, `a2aAgentCardRoute`, `A2APaths.AGENT_CARD_WELL_KNOWN_PATH`). Builds events by hand instead of `sendTask`/`sendStatusUpdate`; stale style. |
| 8 | `AgentExecutor.kt:94-106` | 11 | OK (helpers) |
| 9 | `AgentExecutor.kt:141-163` (cancel) | 21 | **Broken** (no `messageId`). With `sendStatusUpdate(CANCELED, agentMessage(...))` it's 3 lines. |
| 10 | `HttpJsonRpcClientTransport.kt:81-88` | 6 | Likely OK (Ktor 3.3.3 `HttpTimeoutConfig.INFINITE_TIMEOUT_MS`); fence has no `kotlin` tag |
| 11 | `Routes.kt:49-77` (several agents) | 27 | OK |
| 12 | `Routes.kt:84-92` (customizeCallContext) | 7 | OK (needs ktor-server-auth on the user's side) |

Totals: 12 examples, 300 lines (A2AServer alone 172). Module.md files have no examples.

**What the build supports**
- **Dokka 2.2.0** (`libs.versions.toml:8`). Every a2a module gets it through
  `ai.kotlin.multiplatform` → `ai.kotlin.dokka`, which only sets `includes.from("Module.md")`, source links and external
  links. `samples` isn't configured anywhere, and **no `@sample` is used anywhere in the repo**.
- **The a2a modules aren't in the root Dokka aggregation** (`build.gradle.kts:245-294` lists agents, prompt,
  embeddings, ktor and spring, but no `:a2a:*`). Today the a2a API reference only exists as per-module Dokka output.
- **Knit 0.5.1** is applied only in `docs/` (`docs/build.gradle.kts:85-92`, `files = docs/**/*.md`, pattern
  `example-…##`, generated into `docs/src/main/kotlin`). `docs` already depends on all six a2a modules
  (`docs/build.gradle.kts:41-46`). Knit processes markdown, not KDoc. I didn't verify any KDoc support in this setup and
  don't rely on it.

**Options**
- (a) **`@sample`**: put sample functions in `src/jvmTest/kotlin/ai/koog/a2a/<module>/samples/*Samples.kt` and point
  KDoc at them with `@sample`.
  - Compile-checked by `jvmTestClasses`, which is already in the quality gates.
  - Rendered by Dokka once `samples.from(...)` is added: per module, or in the a2a modules' `dokka {}` blocks.
  - Cost: the IDE quick-doc of a *published* jar can't resolve test-source samples. Users see only the inline text.
- (b) **Move examples to `docs/` (knit)**: compile-checked through the docs module. Long, tutorial-style examples belong
  there anyway, but this is the docs pass, and it takes the examples out of the API docs.
- (c) **Tests linked from KDoc**: compile-checked, but the KDoc can't link into tests and nobody reads them.
- (d) **Keep inline, fix by hand**: no check, so they rot again (C8 is a repeat of a REVIEW finding).

**Recommendation: (a) for the short API examples, (b) for the tutorials.**
- Keep ≤1 short `@sample` per complex API: `AgentExecutor.execute`/`cancel`, `A2AServer` (one: subclass with
  `checkRequest` plus mounting), `a2aJsonRpcTransportRoute` (customizeCallContext), `ServerCallContext`,
  `ClientCallContext`, `A2AClient`, the `HttpJsonRpcClientTransport` timeouts. About 8 samples, ~120 lines of test code,
  −200 KDoc lines.
- Move the "complete server setup" and "several agents" tutorials to `docs/docs/a2a/a2a-server.md` in the docs pass.
- Add `:a2a:*` to the root Dokka aggregation, or the samples render nowhere public (Q3).

## Part 3: internal (non-public) comments

Non-public = KDoc on internal/private declarations or members of internal classes, plus all non-KDoc comments.
Totals: **979 KDoc + 177 inline = 1,156 lines** (server 945+122, core-jsonrpc 20+12, client-jsonrpc-http 4+20,
server-jsonrpc-http 7+8, test 3+4, core 0+9, client 0+2).

| File (vis.) | Comment lines (KDoc / inline) | Code | What stays (inline, at the line) | Est. after |
|---|---|---|---|---|
| `turn/TurnManager.kt` (internal) | **546** (466 / 80) | 526 | <ul><li>Class: 3–5 sentences (turn = one execute call, per-task slot and gate, streams recreated from storage).</li><li>**Lock order** as one ~8-line block at `turnSlots`/`registryMutex`.</li><li>Why `withContext(NonCancellable)` at `:467`, `:630`; why `CoroutineStart.ATOMIC` at `:493`; "admission check is decisive" at `:459`; why cancelTask joins under the gate.</li><li>`startTurn`/`withTaskProcessor`/`cancelTask`/`subscribe`/`shutdown*`: 2–4 lines each. The class sections "Delivery/History/Push/Shutdown" (≈75 lines) restate public owners → drop.</li></ul> | ~120 |
| `turn/TaskEventStream.kt` (internal) | **231** (224 / 7) | 275 | Purpose (3 lines). "Stream lock guards write + fan-out + subscriber set" at `mutex`. Why `persistAndDeliver` is non-cancellable (already at `:343-344`). Why `unsubscribe` takes no lock. Why a failed write interrupts every subscriber. Class "Delivery/History/Push" (≈50 lines) → drop. | ~60 |
| `turn/Turn.kt` (internal) | 72 (72 / 0) | 48 | `events` "collect once, cancel when gone". The `outcome` ordering. TurnOutcome variants 1 line each (fix C3). | ~30 |
| `turn/TurnEventProcessor.kt` (public class) | 78 (65 pub / 13 priv) | 99 | Public: handled in K2 (Rules normative, history → link, C11 −9) | ~55 |
| `turn/TurnEvents.kt`, `IdGenerator.kt`, `RequestContext.kt` (public) | 70 / 34 / 20 | — | Public contracts; minor K2 trims | ~115 |
| `notifications/PushNotificationDispatcher.kt` (internal) | 74 (66 / 8) | 187 | Class 17 → ~6 lines (router per task, worker per config, why). Keep the atomic-removal and ATOMIC comments. | ~40 |
| `A2AServer.kt` private members | 73 (57 / 16) | — | Mostly short "why" lines; trim `onSendMessageCommon`/`emitTurnEvents`/`resolveInlinePushConfig` | ~50 |
| Transports + client internal/inline | 89 | — | All "why" comments (Ktor internals, SSE, ContentNegotiation); fix C10 | ~80 |
| Other server internal (`TaskEvents`, `InMemoryTaskStorage`, `TaskProjection`) | 24 | — | Keep | ~22 |

**Estimate:** `turn/` internal files 849 → ~210. All non-public 1,156 → ~450 (**about −700**). Together with K2 (−150)
and K3 (−200 KDoc), a2a-server would go from 2282 to ~1,300 lines, about 0.6:1 to code.

**Before cutting:** move C6 ("which events are pushed") to `PushDeliveryConfig`. Check that the Suspend-mode effects
on CancelTask, follow-ups and subscribe are in `StreamDeliveryConfig.Suspend` (they are, `:33-42`). Everything else in
the internal "Delivery/History/Shutdown/Push" sections already has a public owner (A2AServer.shutdown/cancel,
StreamDeliveryConfig, AgentExecutor, TaskStorage).

## Questions for the user

1. **C1: streaming completion at interrupted states.**
   - (a) Relax RequestHandler: "…or, for SendStreamingMessage, when the implementation ends the stream at an
     interrupted state or at the end of the turn". `A2AServer` then documents "end of the turn".
   - (b) Change `A2AServer` to also close the stream at INPUT_REQUIRED/AUTH_REQUIRED.

   *Recommended: (a) now.* (b) changes turn behaviour and needs a spec/Python check (a researcher question).
2. **C2: `TurnNotActiveException` out of CancelTask.**
   - (a) Document it on `onCancelTask` as an internal error.
   - (b) Map it to `A2ATaskNotCancelableException`, or return the stored terminal task.

   *Recommended: (b) as a separate small fix; (a) in K2 if (b) is deferred.*
3. **Examples mechanism.**
   - (a) `@sample` from `jvmTest` samples, plus tutorials moved to docs.
   - (b) Inline, fixed by hand.
   - (c) Everything to docs.

   *Recommended: (a).* Follow-up: **add `:a2a:*` to the root Dokka aggregation** (yes/no)? Without it, `@sample` output
   is visible only in per-module Dokka builds.
4. **Normative owners.** Agent contract → `AgentExecutor`. Event validation rules → `TurnEventProcessor`. Delivery →
   `StreamDeliveryConfig` (REVIEW said `TaskEventStream`, which is now internal). Persistence → `TaskStorage` +
   `Task.apply`. Push → `PushDeliveryConfig`/`PushNotificationSender`. Streaming → `RequestHandler`. *Recommended as
   listed;* confirm or swap AgentExecutor/TurnEventProcessor for the event rules.
5. **Where the lock order lives.**
   - (a) One compact block at TurnManager's lock fields.
   - (b) Split per lock.
   - (c) Move to `AGENTS.md`.

   *Recommended: (a).* The TurnManager "design rule" block comment (`:216-225`): keep it at ~4 lines or move it to
   AGENTS.md? *Recommended: keep it short in place.*
6. **The A2AServer authorization example (C9).**
   - (a) Rewrite on `checkRequest` (authentication) + the route's `customizeCallContext` (user into state) + the
     storage scoping note.
   - (b) Delete it and point to docs.

   *Recommended: (a), as the single A2AServer `@sample`.*
7. **Slice order.**
   - (a) K1 → K2 → K3 → K4.
   - (b) K2 first.

   *Recommended: (a).* K1 is comment-only and removes most duplicates first.
