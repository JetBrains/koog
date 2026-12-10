# Koog A2A SDK review (2026-11-07)

A full review of the code in `a2a/` (not a diff), at commit `d487f7b98` on `eugenethedev/a2a-1.0`. The Python test
server was out of scope. Spec claims are checked against the v1.0.1 release (`spec-v1.0.1/`) and Python claims against
a2a-python v1.3.0 ([V-SPEC](V-SPEC.md)).

**How it was done.**
1. **Phase 1:** 13 component reviews.
2. **Phase 2:** 4 cross-component reviews of the interaction points the Phase 1 reviewers recorded.
3. **Phase 3:** 3 verification rounds. One checked every spec and Python claim; two prototyped the disputed fixes and
   ran the test suites against them.

The reviewers ran Opus at high effort in their own git worktrees. They wrote temporary repro tests, and in Phase 3
prototype fixes; all of them were reverted, and copies are in this folder. Every Medium-or-higher finding is
**Confirmed**, by a repro test or by reading the whole code path, unless marked otherwise. Severities below are after
Phase 3 calibration.

## Verdict

The SDK is in good shape.
- **Server:** the architecture is sound. The layering (facade → turn manager → per-task event stream → storages/push)
  is right and proportionate: about 1,330 lines against about 2,030 in Python for the same job. No deadlock was found
  in supported use, and the lock order matches its documentation.
- **Real defects** sit in three places:
  1. **the HTTP client transport:** both High findings;
  2. **cancellation that hits an event mid-delivery** on the server: one Medium cluster, with a prototyped fix;
  3. **a few API seams:** agent messages without resolved ids, the tenant passed through in request DTOs, raw
     exception messages reaching clients.
- **Biggest quality problem: the comments.** a2a-server has about as many comment lines as code lines (1,892 vs
  1,964). The same rules are written in 5–6 places, and several examples are stale or don't compile.

| Severity | Raw findings | After merging duplicates |
|---|---:|---:|
| Critical | 0 | 0 |
| High | 5 | 3 |
| Medium | 39 | ~26 |
| Low | 95 | ~85 |
| Nit | 18 | 18 |

## Top issues

Ranked by impact. Each links to the detailed reports.

### 1. [High] Client streaming leaks calls and depends on the caller's HttpClient plugins
TR-CLIENT-HTTP-01/02, INT-WIRE-01/02, verified and prototyped in [V-CLIENT](V-CLIENT.md).

- **Leak:** cancelling a stream before the server's first event leaks the HTTP call, and the Koog server keeps
  streaming with heartbeats.
  - Ktor's SSE builders launch the request in the HttpClient's scope, not the collector's.
  - Koog's server sends no headers until the first event (decision 3), so this window is long.
- **Inherited plugins:** the caller's base `HttpClient` plugins change the protocol behaviour.
  - With SSE reconnection on, one `sendMessageStreaming` re-sent the message 46 times in 3 s: 46 agent runs.
  - `showCommentEvents()` makes the first heartbeat crash the stream.
  - A `json()` `ContentNegotiation`, which the docs recommend, replaces `JSONRPCJson` for unary calls.
- **Same root cause:**
  - TR-CLIENT-HTTP-03: a stream that is cut off completes normally.
  - TR-CLIENT-HTTP-05: data-less events fail the stream.
  - TR-CLIENT-HTTP-06 / INT-WIRE-06: unary and streaming calls throw different exception types.
  - TR-CLIENT-HTTP-04 / INT-WIRE-08 / CLIENT-05: who owns the `HttpClient` is undefined, and the default one leaks its
    engine.
- **Fix (prototyped, all suites green):**
  - drop `ContentNegotiation` and encode/decode with the A2A `Json`;
  - parse SSE ourselves inside `preparePost().execute {}`, in the collector's coroutine;
  - give streams an infinite request timeout, because CIO's own 15 s engine timeout kills them too;
  - use `httpClient: HttpClient? = null`: the transport owns the client only when it created it.

  This fixes the leak, the re-POSTs, the comment events, the foreign JSON and the data-less events, and unifies the
  exception types.
- **Fix limits:**
  - Truncation is detected on OkHttp, but not for every CIO case: CIO ends the body cleanly at a chunk boundary.
  - JS and wasm were checked from the Ktor source only, not run.
  - The alternative, keeping `sse {}` in a `channelFlow`, still leaks.
- **Cost:** about 60 lines, plus a constructor change (decision D-C1).

### 2. [High] An agent saving the incoming message fails on a first message without `contextId`
SRV-MSG-01, confirmed by repro.

- `RequestContext.params.message` is the client's raw message. `ContextMessageStorage.save` requires
  `message.contextId == contextId`, so `context.messageStorage.save(context.params.message)` throws.
- Both shipped joke examples do this.
- Python fills in the resolved ids before the agent sees the message.
- **Fix:** give the agent the normalized message that `TurnEventProcessor.kt:77` already builds. INT-FLOWS checked that
  this is safe.
- This ties into item 9: whether `MessageStorage` should stay in the server API at all.

### 3. [Medium] Cancellation during delivery: gaps in streams, and terminal states can be undone
SRV-STREAM-01/02, INT-FLOWS-01/02/03, INT-STORAGE-01, SRV-TURN-01, settled in [V-STREAM](V-STREAM.md).

- **Gaps:** when a publisher is cancelled mid-fan-out, for example by CancelTask's `cancelAndJoin`, subscribers it
  hasn't reached silently miss an event that is already saved.
  - For a terminal event, those streams end cleanly without it.
  - This breaks the §3.5.2 MUST that every stream gets the same events in the same order.
- **Terminal states undone:**
  - A terminal send that throws after it was saved leaves the processor open.
  - In real flows, CancelTask can then overwrite COMPLETED with CANCELED and report success.
- **Related:**
  - INT-STORAGE-01: an `update` that commits and then throws strands the event, and a terminal one hangs every
    subscriber.
  - INT-FLOWS-03: an executor `cancel` that stops the agent and then throws leaves the task WORKING with no agent.
  - SRV-TURN-01: on shutdown a turn "ends" before its agent stops, so `Turn.join()` and three KDocs are wrong.
- **Fix (prototyped):** one change in `TaskEventStream` (about 50 lines) covers 5 findings.
  - Delivery of an event that is already saved becomes non-cancellable. It is bounded by the eviction timeout, or by
    the reader in Suspend mode.
  - A "terminated" flag rejects every publish after a terminal event.
  - A storage failure other than `TaskOperationException` ends subscribers with a resync error.
- **Two smaller fixes:**
  - A hybrid shutdown monitor: it releases the slot at once but keeps the stream until the agent stops.
  - A cancel fallback that marks the task FAILED.
- **Cost:** 3 existing tests pin the old behaviour. With the fix they hang instead of failing, so they must be
  rewritten so that a regression fails.
- **Rejected:** the alternative of closing unreached streams with an error. It would fail blocking SendMessages that
  should succeed.
- Decisions D-S1 to D-S4.

### 4. [Medium] Storages still receive the client's raw `tenant` on five paths
SRV-TASKS-03, INT-STORAGE-02, SRV-TESTS-IP-01.

- Commit `d487f7b98` made `ctx.tenant` the single source of the tenant, and `customizeCallContext` may override it.
- But GetTask, ListTasks and push config Get/List/Delete still pass the client's request DTO unchanged
  (`A2AServer.kt:733,752,930,945,957`). A storage that filters by `request.tenant` can be pointed at another tenant.
- **Fix:** `request.copy(tenant = ctx.tenant)` at those five sites, plus one line in the storage KDocs saying to read the
  tenant from the context.
- **Related, Low:** `"tenant": ""` becomes a separate tenant from an omitted one (TR-JSONRPC-04, INT-STORAGE-03,
  INT-WIRE-07). Proto3 treats them as the same; normalize `""` to `null` in the transport.

### 5. [Medium] Raw exception messages reach clients, and custom `ErrorInfo` replaces the A2A reason
SRV-API-02, TR-JSONRPC-08, INT-WIRE-03/04, CORE-IP-01.

- A non-A2A exception from the agent (before a task exists) or from a storage reaches the client as
  `Internal error: <message>`. The repro showed `connect to db-prod-3:5432 as svc_user failed`.
- This contradicts Koog's own `failureMessage` policy. The spec has no rule on it, and Python echoes messages too
  ([V-SPEC](V-SPEC.md)), so it is hygiene and consistency, not conformance.
- **Fix:** one place, `JSONRPCServerTransport.toJSONRPCErrorResponse`: a generic message, with the details only in the
  log.
- INT-WIRE-04: when the details contain any `ErrorInfo`, the A2A reason is dropped, and every `ErrorInfo` claims the
  a2a-protocol.org domain. Python always puts the A2A `ErrorInfo` first.

### 6. [Medium] The standalone HTTP server can't be stopped after `start(wait = true)`, and blocks browsers
TR-SERVER-HTTP-01/02, confirmed by repro.

- **Stop hangs:** `start` holds `serverMutex` for the whole run, so `stop()` hangs and the port stays open. The
  `A2AServer` KDoc example and the TCK SUT both use `wait = true`.
- **CORS:** the fixed setup rejects preflights that carry `A2A-Version`, which clients MUST send, and `Authorization`.
  No browser client can call it cross-origin.
- **Related:**
  - TR-SERVER-HTTP-04: a failed `start()` can leave a server running that `stop()` doesn't know about (Plausible).
  - TR-SERVER-HTTP-05: the server is a final subclass of the transport, with no configure hook (CORS, auth, host).
  - INT-WIRE-10: it serves a card separate from the one `A2AServer` checks against.
- **Direction:** build it by composition, with a `configure` hook (INT-ARCH change 10).

### 7. [Medium] `historyLength` is ignored on streamed Task events of a new task
SRV-API-01, MUST in the proto, confirmed by repro.

- The agent's first `Task` carries the user message even with `historyLength = 0`.
- Python projects every streamed `Task`, and the TCK doesn't test this.
- **Fix:** project Task events in the stream view of the requester.

### 8. [Medium] ListTasks ordering is effectively random; agents build every event by hand
INT-STORAGE-04, INT-ARCH-03, TEST-IP-03.

- The server never stamps `TaskStatus.timestamp`.
  - ListTasks "most recently updated first" (§3.1.4 MUST) falls back to UUID order.
  - `statusTimestampAfter` misses those tasks.
- Agents build every `Task`, status update and `Message` by hand, with ids and timestamps; four or more places do this.
  Python's `TaskUpdater` stamps timestamps.
- **Fix:** about 60 lines of event helpers on `TurnEventProcessor` that set ids and timestamps. Optionally, the server
  also stamps a missing timestamp when it saves an event. Decision D-A3.

### 9. [Medium] The storage SPI puts protocol rules into every implementation and leaves the contract underspecified
SRV-TASKS-01/02/04/05, INT-STORAGE-05/06/07/08, INT-ARCH-05.

- **Rules in every storage:** `TaskStorage.update(event)` must apply each event itself: moving the status message into
  history, dedup by messageId, artifact append, metadata merge. The helpers that do this are `internal`.
  - The in-memory artifact append differs from Python (SRV-TASKS-02, narrowed by V-SPEC).
  - Python keeps the store simple and applies events once, in the server.
- **Missing from the contract** (INT-STORAGE-06/08):
  - writes are serialized only within one process;
  - the owner should be recorded only on create, because cancel and follow-ups save with another caller's context;
  - which calls run under which lock;
  - read-your-writes;
  - what each exception leads to.
- **Smaller problems:**
  - INT-STORAGE-07: the default `appendHistory` writes back a read whose history was capped, so history is lost.
  - INT-STORAGE-05: task ids must be globally unique across tenants, but nothing says so; a collision merges tasks.
  - SRV-TASKS-04: `getAll`/`deleteAll` and the projection overload are unused (challenges decision 12).
- **Fix:** a public pure `Task.apply(event)`, with the contract defined by it; trim the SPI. This is INT-ARCH change 2.

### 10. [Medium] Push: one silent webhook stalls a task's notifications, and shared client credentials leak to webhooks
SRV-PUSH-01 (split by INT-STORAGE), SRV-PUSH-02.

- **Stall:** each event waits until every config of the task has finished the previous one. One inline webhook that
  never answers slows all of the task's configs to one event per 15 s (the sender timeout).
  - Nothing limits the number of configs per task.
  - Nothing turns off a webhook that keeps failing.
  - The unbounded queue itself is the known decision-13 TODO; this head-of-line blocking is not covered by a decision.
  - **Fix:** one queue per (task, config).
- **Credential leak:** `SimplePushNotificationSender` copies every plugin and default of the `HttpClient` it is given.
  A shared client's default API-key header is sent to any URL a client registers. Confirmed by repro.
- **Lows:**
  - The sender swallows every failure, so a retry or metrics wrapper can't see any.
  - URLs are only checked when a config is saved.
  - An `Error` drops the task's queued notifications.
  - The in-memory config store shows other callers' webhook credentials.
  - The content type differs from the spec's example. Decisions D-P1 to D-P3.

### 11. [Medium] Client: tenant and extended card are client-wide and can come from the wrong interface
CLIENT-01/02/03.

- CLIENT-01: the tenant comes from the first JSON-RPC interface of the current card, not the interface in use. After
  `getExtendedAgentCard` it can change while the URL stays (§8.3.2 MUST).
- CLIENT-02: the extended card replaces the card for every caller of a shared client, although credentials are per call.
  A2AAgentClient makes this reachable (INT-ARCH).
- CLIENT-03: the extended-card capability is checked against the replaced card, so a later refresh can be blocked.
- **Direction:** fix the tenant once, from the selected interface. Document "one client per authenticated session" and
  check the public card's capability flag.

### 12. [Medium] Architecture seams
INT-ARCH-01/02, SRV-TURN-03, SRV-API-03, CORE-02, INT-WIRE-09.

- **Turn layer exposed:** `TurnManager`/`Turn` are public and handed to subclasses, but can't be used correctly from
  outside.
  - Making them internal compiles everything, including tests and the TCK SUT.
  - The CancelTask algorithm lives in `A2AServer` but depends on the turn layer's locking. Python puts it next to the
    turn (`ActiveTask.cancel`).
- **Binding-neutral pieces in JSON-RPC modules:**
  - the ProtoJSON `Json` settings, with three copies plus the caller's;
  - the agent card route;
  - the version and context pipeline.

  A REST binding would have to duplicate them.

See [Architecture](#architecture) for the ordered change list.

## Findings by area

Medium findings are listed individually. Lows are summarized; the reports have the details.

### a2a-core ([CORE](CORE.md))
- **CORE-01 [Medium, narrowed]:** fields without presence in the proto have no Kotlin default, so valid payloads fail
  to decode.
  - Still Medium for `ListTasksResponse.tasks`/`totalSize`/`pageSize` and the OAuth `scopes`, which can legitimately
    be empty.
  - Low for the AgentCard arrays and `AgentSkill.tags`: §5.7 requires them, and strict rejection is a SHOULD
    ([V-SPEC](V-SPEC.md)). Decision D-W2.
- **CORE-02 / INT-WIRE-09 [Medium]:** the ProtoJSON config lives in the transport, with copies in the push sender and
  the card resolver; the resolver has no snake_case tolerance.
- **Lows:**
  - integer and unknown enum values fail decoding (CORE-03);
  - `ErrorInfo.domain` is fixed (CORE-04);
  - equality bugs: `StateKey` ignores its type (CORE-05); the headers view has an asymmetric equals and is lost on
    `copy` (CORE-06);
  - `A2AException` has no `cause` (CORE-07);
  - a2a-core → agents-utils exists only for a misplaced test (CORE-08);
  - serializer internals are public (CORE-09);
  - no "interrupted" notion on `TaskState` (CORE-10);
  - KDoc examples don't compile (CORE-11/12).

### a2a-client ([CLIENT](CLIENT.md))
- **CLIENT-01/02 [Medium]:** see top issue 11.
- **Lows:**
  - capability errors on streaming calls are thrown when the flow is created, not when collected (CLIENT-04);
  - the card resolver leaks its client (CLIENT-05);
  - the protected `_card` exposes an experimental type (CLIENT-06);
  - unused resolvers (CLIENT-07);
  - `A2A-Version` is added only by `A2AClient`, not the transport (CLIENT-08);
  - `plan.md` claims capability and extension tests that never existed (CLIENT-09).

### Transports ([TR-JSONRPC](TR-JSONRPC.md), [TR-CLIENT-HTTP](TR-CLIENT-HTTP.md), [TR-SERVER-HTTP](TR-SERVER-HTTP.md), [INT-WIRE](INT-WIRE.md))
- **Client:** top issue 1. **Server:** top issues 5 and 6.
- **Disconnect handling, Low after INT-WIRE.** TR-JSONRPC-01 / TR-SERVER-HTTP-03 / INT-WIRE-05 are one issue: a client
  disconnect without heartbeat goes through the request-error path, with a WARN, a stack trace and a second response.
  - It happens more often once the client really disconnects (after the top-issue-1 fix).
- **Stopping after the first event, Low.** TR-JSONRPC-02: `handleRequest` hangs if the collector stops after the first
  event.
  - The shipped route can't trigger it (INT-WIRE), so it's Low, but the KDoc and comment claiming it's handled are wrong.
- **Other Lows:**
  - envelope error codes for batches, a bad `jsonrpc` and ordering (TR-JSONRPC-03);
  - dispatch re-matches strings, and the protected parse helpers are dead (TR-JSONRPC-05/06);
  - unused public model types (TR-JSONRPC-07);
  - an empty handler stream gives an empty SSE response (TR-JSONRPC-09, Nit).

### a2a-server: facade ([SRV-API](SRV-API.md))
- **SRV-API-01/02/03 [Medium]:** top issues 7, 5 and 12.
- **SRV-API-04 [Medium, comments]:** the class KDoc is about 275 lines and partly stale.
  - It refers to `transportRoutes`, which doesn't exist, and gives the wrong card path.
  - Its auth example uses the wrong error codes, guards 2 of 11 operations, and never mentions `customizeCallContext`.
- **Lows:**
  - `checkAccepting` mixes the lifecycle and extension checks and can't suspend (SRV-API-05);
  - overriding `storageIfPushNotificationSupported` doesn't affect inline configs, which are then silently dropped
    (SRV-API-06);
  - push misconfiguration isn't caught at construction (SRV-API-07);
  - the `AgentExecutor` examples don't compile, and its contract is missing points (SRV-API-08);
  - the term "referenced task" is overloaded (SRV-API-09);
  - exception semantics are undocumented (SRV-API-10);
  - the extended card is unauthenticated by default (SRV-API-11, intended; the docs should say so).

### a2a-server: turns and streams ([SRV-TURN](SRV-TURN.md), [SRV-STREAM](SRV-STREAM.md), [INT-FLOWS](INT-FLOWS.md))
- **SRV-TURN-03 [Medium]:** top issue 12. **The delivery cluster:** top issue 3.
- **Lows:**
  - `startTurn` can throw after launching the agent (SRV-TURN-02; not reachable through the server today);
  - `TurnManager` has four responsibilities (SRV-TURN-04; INT-ARCH: move the gate now, defer the rest);
  - lock and I/O KDoc claims don't match the code (SRV-TURN-05);
  - `RequestContext` and `IdGenerator` sit in the `turn` package (SRV-TURN-06);
  - a throwing `generateMessageId` leaves a failed task non-terminal (SRV-TURN-07);
  - `processorGate` belongs in `TurnManager` (SRV-STREAM-03);
  - `isTaskEventSent` is set before validation (SRV-STREAM-04);
  - the user message is appended after agent-provided history (SRV-STREAM-05);
  - a duplicate generated task id isn't detected (INT-FLOWS-04, §3.4.2 MUST);
  - the shutdown order with the transport is documented only in the docs page (INT-FLOWS-05).

### a2a-server: storages and push ([SRV-TASKS](SRV-TASKS.md), [SRV-MSG](SRV-MSG.md), [SRV-PUSH](SRV-PUSH.md), [INT-STORAGE](INT-STORAGE.md))
- Top issues 2, 4, 9 and 10.
- **SRV-MSG-02 [Medium]:** turns of one context run concurrently, so a read-modify-write of the message log loses
  updates.
  - The Koog Load→Replace nodes do exactly this; the repro lost `user-b`.
  - This is an argument for moving `MessageStorage` out of the server (D-A2).
- **Lows:**
  - an empty `contextId` filter means "empty context", not "no filter" (SRV-TASKS-06);
  - the in-memory stores grow without bound (SRV-TASKS-07);
  - the server owns a message storage it never uses (SRV-MSG-03), and its KDoc implies the server fills it (SRV-MSG-04);
  - context-id checks are duplicated, with two exception types (SRV-MSG-05);
  - the push Lows listed under top issue 10;
  - the dispatcher runs even when push isn't declared (SRV-PUSH-05).

### Tests ([SRV-TESTS](SRV-TESTS.md), [TEST](TEST.md))
- **SRV-TESTS-01 [Medium]:** decision 14 says the duplicates are gone, but about 25 turn-layer tests re-check scenarios
  that the `A2AServer*Test` files cover. The report lists which to delete, with a rule for what the turn layer keeps.
- **SRV-TESTS-02 [Medium]:** no server-level test checks that another owner's task is hidden from GetTask, ListTasks,
  CancelTask, SubscribeToTask or a follow-up. The behavior is correct today (repro).
- **TEST-01 [Medium]:** `BaseA2AProtocolTest` presents itself as protocol compliance, but it is tied to the Python
  hello-world agent. The Kotlin fixture copies the Python card, including a URL it doesn't serve.
- **Lows:**
  - base test methods lack `@Test`, so a new base test runs nowhere (TEST-02);
  - free MUST assertions are missing: Task-first on subscribe, `historyLength` (TEST-03);
  - the TCK SUT scenarios drift from the TCK, the TCK pin predates its 1.0.1 alignment, and CI is disabled
    (TEST-05/06);
  - tests pin read counts and call logs (SRV-TESTS-05, SRV-API-12);
  - turn-layer tests use states the server never produces (SRV-TESTS-04);
  - the `@Disabled` stress class is green in 10.6 s (SRV-TESTS-06);
  - fixture duplication and servers left running (SRV-TESTS-07/08);
  - client transport risky paths are untested (TR-CLIENT-HTTP-09).
- **Suite health:** a2a-server jvmTest takes 16–17 s (328 tests) and showed no flakiness in 5 runs. a2a-client 12/12,
  including Docker.

## Architecture

From [INT-ARCH](INT-ARCH.md), ordered by value per cost. Keep `TaskEventStream` and `TurnEventProcessor` as they are:
each has one job scoped to one lock.

1. **Close the turn layer.**
   - Make `TurnManager`/`Turn` internal.
   - Move cancel into `TurnManager.cancelTask`.
   - Make the accidental hooks private.
   - Replace `checkAccepting` with one `checkRequest` hook plus an unconditional lifecycle check.
   - Cost: low; it compiles today. Decision D-A1.
2. **`Task.apply(event)` public, and the storage contract defined by it;** trim the SPI. Low–medium; challenges decision
   12 on the two service methods.
3. **One `A2AJson` and normalizer in core,** plus the streaming contract stated on `RequestHandler`. Low.
4. **Event helpers for agents,** and move `RequestContext`/`TurnEventProcessor`/`IdGenerator` out of `turn`. Low; it
   fixes the timestamps. Decision D-A3.
5. **`MessageStorage` out of `A2AServer`/`RequestContext`,** into the Koog feature or an executor-bound helper. Low now,
   since Phase 5 rewrites the consumers anyway. Decision D-A2.
6. **KDoc consolidation:** one normative place per rule, and compile-checked examples. Medium effort.
   - Update (2026-12-07): a comment-style pass runs first, under the new `a2a/AGENTS.md` "Comments and KDoc" rules
     (single-line KDocs expanded, block comments, internal KDoc cut to a few sentences, long KDocs split into `###`
     sections). The ~1,000-line estimate predates it; re-measure when this slice starts.
   - Still left for this slice: removing rules restated in several KDocs (keep one normative place, drop "see [X]"
     chains), and compile-checked examples. The style pass only shortens and restructures, not relocates.
   - Also in this slice (user, 2026-12-07): cut the KDoc of the internal turn layer to the "internal → a few short
     sentences" rule. `TurnManager` (class KDoc and `startTurn`/`withTaskProcessor`, ~518 comment lines) and
     `TaskEventStream` (~203) grew in the style pass because their lock-order/delivery text was kept; keep only what the
     code can't say (lock order, why a call is non-cancellable), inline at the line it concerns.
7. **Move the gate into `StreamEntry`;** defer splitting out a `ServerLifecycle`.
8. **Dependency and visibility hygiene.** Examples: unused `api` Ktor dependencies in a2a-server, five `@OptIn`
   annotations that opt into nothing.
9. **When REST starts:** shared pipeline helpers, a binding-neutral card route, and an `A2AClient(…, interface)` that
   also fixes CLIENT-01.
10. **Standalone HTTP server by composition** with a `configure` hook. Rename `a2a-test` and make it JVM-only. This is an
    API change to a 0.5.0 class (D-A4).

## Comments and KDoc

INT-ARCH-06, SRV-API-04, SRV-STREAM-07, SRV-TURN-05, SRV-API-08, CORE-11, plus the per-report comment lists.

- **Volume:** comment lines are about 1:1 with code in a2a-server; Python is about 0.3:1. The class KDocs of
  `A2AServer`, `TurnManager` and `AgentExecutor` are the worst.
- **Duplication:** the delivery, history and push rules are written in 5–6 places, and the copies have started to
  diverge.
- **Wrong or stale:**
  - `transportRoutes` doesn't exist;
  - the shutdown KDoc and `Turn.join()` describe the opposite of what happens (SRV-TURN-01);
  - the "Lock/IO" claims don't match the code (SRV-TURN-05);
  - the comment claiming TR-JSONRPC-02's case is handled;
  - "According to A2A TCK" notes that no longer apply;
  - `A2AServer.kt:326,345` say "for persisting messages".
- **Examples that don't compile:** the `AgentExecutor` examples (no `messageId`), the `ServerCallContext` example, and
  the client docs snippet (`httpClient` vs `baseHttpClient`; this one is Phase 7).
- **Direction:** keep each rule once, at its owner: `TaskEventStream` for delivery, `TaskStorage` for persistence,
  `AgentExecutor` for the agent contract. Link to it from elsewhere, and cut the class KDocs down to purpose plus one
  short example.

## Decisions for you

Each comes with a recommendation; the linked reports have the options in full.

**Server streams and turns ([V-STREAM](V-STREAM.md))**
- **D-S1** Suspend mode: a cancelled publisher now waits for a slow reader. Accept and document (recommended), or end
  the unreached readers with an error.
- **D-S2** An executor `cancel` that stops the agent and then throws: mark the task FAILED, as Python does
  (recommended), or CANCELED.
- **D-S3** Shutdown monitor: the hybrid fix (recommended), or a KDoc-only fix.
- **D-S4** A storage `update` that commits and then throws: a server defence plus the contract "`TaskOperationException`
  = not applied" (recommended), or the contract only.
- **D-S5** A blocking SendMessage returns when the agent returns, even in WORKING. The spec contradicts itself
  (§3.2.2 vs §3.1.1/§3.3.3), and Python does the same. Recommended: keep it, document it on `AgentExecutor.execute`,
  and report the contradiction upstream.
- **D-S6** A follow-up waits without limit for its task's running turn. The spec says nothing, and Python does the
  same. Recommended: document it; a limit would be new design.
- **D-S7** CancelTask racing a COMPLETED task: NotCancelable, as Koog's tests expect (recommended), or return the stored
  task as Python does.

**Wire ([V-CLIENT](V-CLIENT.md), [V-SPEC](V-SPEC.md))**
- **D-C1** Client transport constructor: `httpClient: HttpClient? = null`, where null means the transport owns the
  client (recommended), or keep `baseHttpClient`.
- **D-C2** Exception types on the client: document the four types (recommended by V-CLIENT), or wrap them in one
  transport exception.
- **D-C3** The two verifiers disagree on truncation detection in `A2AClient`, for the CIO cases the transport can't
  see. V-CLIENT recommends failing a stream that ends without a final event. V-SPEC says no, because Python servers
  legitimately end streams in WORKING. My suggestion: no check by default; the transport fix covers OkHttp, and CIO
  stays a documented limit.
- **D-W1** SSE heartbeat default: 15 s like Python (recommended), or off as now. OkHttp's default 10 s read timeout
  supports turning it on.
- **D-W2** AgentCard REQUIRED arrays: strict, as now (recommended), with lenient defaults only for
  `ListTasksResponse` and `scopes`.
- **D-W3** JSON-RPC notifications and `"id": null`: keep rejecting them, document it, and fix only the wrong codes
  (recommended).

**Push ([V-SPEC](V-SPEC.md), [SRV-PUSH](SRV-PUSH.md))**
- **D-P1** Retries: none built in (recommended). Let the sender throw (SRV-PUSH-07) so a retry or circuit-breaker
  decorator can be added.
- **D-P2** Webhook Content-Type: keep `application/json` like Python (recommended), or `application/a2a+json` to follow
  the spec.
- **D-P3** Limits on configs per task and a cut-off for failing webhooks: include them in the decision-13 queue work,
  or not.

**API shape ([INT-ARCH](INT-ARCH.md))**
- **D-A1** Is subclassing `A2AServer` meant to support custom turn handling? If not, close the turn layer
  (architecture change 1).
- **D-A2** Should `MessageStorage` stay in the SDK? Recommended: move it to the Koog feature.
- **D-A3** Event helpers for agents in 1.0? Recommended: yes; they also fix the timestamps.
- **D-A4** Renames that break 0.5.0 users (`JSONRPC*` → `JsonRpc*`, standalone server by composition): now, with the
  other 1.0 breaks, or never.
- **D-A5** Test policy: should turn-layer tests cover only what `A2AServer` can't observe (SRV-TESTS-01)? Enable the
  stress class with small counts, or delete it? Is "a streaming follow-up reads its task exactly once" a guarantee?

## Refuted, downgraded, or dropped

- **Shared HttpClient engine killed by closing one client** (CLIENT-IP-01): not reproduced on CIO or OkHttp. The real
  harm is that the default engine leaks.
- **`ResponseAlreadySentException` logged at ERROR on disconnect** (TR-SERVER-HTTP-03): didn't happen on Netty or CIO.
  Only the WARN and the second response attempt remain.
- **TR-JSONRPC-02:** Medium → Low. The shipped route can't trigger it.
- **CORE-01:** narrowed; see above.
- **SRV-TASKS-02, point 2** (append drops name/description/extensions): Python does the same, so it was removed from
  the finding.
- **SRV-API-02 / INT-WIRE-03:** no spec requirement behind it. It stays Medium as policy consistency and security
  hygiene.
- **INT-FLOWS-01:** `TaskNotCancelableError` is a defined error, not an RFC MUST. The defect is overwriting a terminal
  state.
- **Closing unreached streams with an error** (SRV-STREAM-01 option a): rejected, because it fails blocking
  SendMessages that should succeed.
- **Ktor `sse {}` inside a `channelFlow`** as the client fix: rejected; it still leaks.
- **TEST-IP-01** (message-only replies carry a taskId for a task that never exists): the Python reference does the
  same. Not a finding.
- **SRV-PUSH-01** split: the unbounded queue is the known decision-13 TODO; only the head-of-line blocking is new.

## Caveats

- **JS and wasm streaming** for the client fix was checked from the Ktor source, not run in a browser.
- **Spec checkout:** Phase 1 and 2 reviewers couldn't update the local spec checkout, which is on a feature branch, and
  cited it. V-SPEC re-checked every Medium+ claim against the exported v1.0.1 text, and the branch differs only in
  editorial and additive text.
- **Python version:** claims were read at v1.3.0 or `28f8a62` (v1.3.0 + 19 commits); V-SPEC used the tag.
- **Out of scope:** `agents-features-a2a-*` and the examples were read only as API consumers. They don't compile until
  Phase 5.

## Documents

| Phase | Report | Scope |
|---|---|---|
| Briefs | [BRIEF](BRIEF.md), [BRIEF-PHASE2](BRIEF-PHASE2.md), [BRIEF-PHASE3](BRIEF-PHASE3.md) | Reviewer instructions |
| 1 | [CORE](CORE.md) | a2a-core |
| 1 | [CLIENT](CLIENT.md) | a2a-client |
| 1 | [TR-JSONRPC](TR-JSONRPC.md) | a2a-transport-core-jsonrpc |
| 1 | [TR-CLIENT-HTTP](TR-CLIENT-HTTP.md) | a2a-transport-client-jsonrpc-http |
| 1 | [TR-SERVER-HTTP](TR-SERVER-HTTP.md) | a2a-transport-server-jsonrpc-http |
| 1 | [TEST](TEST.md) | a2a-test, TCK SUT |
| 1 | [SRV-API](SRV-API.md) | A2AServer, AgentExecutor, StreamDeliveryConfig, exceptions |
| 1 | [SRV-TURN](SRV-TURN.md) | TurnManager, Turn, RequestContext, IdGenerator |
| 1 | [SRV-STREAM](SRV-STREAM.md) | TaskEventStream, TurnEventProcessor |
| 1 | [SRV-TASKS](SRV-TASKS.md) | tasks/ |
| 1 | [SRV-MSG](SRV-MSG.md) | messages/ |
| 1 | [SRV-PUSH](SRV-PUSH.md) | notifications/ |
| 1 | [SRV-TESTS](SRV-TESTS.md) | a2a-server test suite |
| 2 | [INT-FLOWS](INT-FLOWS.md) | Server request flows end to end |
| 2 | [INT-STORAGE](INT-STORAGE.md) | Storage and push SPIs as contracts; full server→storage call table |
| 2 | [INT-WIRE](INT-WIRE.md) | Client ↔ server wire path, end-to-end repros |
| 2 | [INT-ARCH](INT-ARCH.md) | Architecture, API surface, comments as a whole |
| 3 | [V-SPEC](V-SPEC.md) | Spec and Python claims vs v1.0.1 / v1.3.0 |
| 3 | [V-STREAM](V-STREAM.md) | Cancellation-during-delivery fix, prototyped |
| 3 | [V-CLIENT](V-CLIENT.md) | Client transport redesign, prototyped |

The repro tests (`*-repro-*.kt.txt`) and prototype diffs (`*-prototype-*.diff.txt`) sit next to their reports. To run a
repro, copy it into the module's test sources, under the package named in the file.
