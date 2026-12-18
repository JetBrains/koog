# "Findings to raise with the user later": re-verification at HEAD

**Sources checked:**
- Koog `a2a/` @ `b236eeaa8` (branch `eugenethedev/a2a-1.0`, tree clean).
- Spec v1.0.1: the copy in `spec-v1.0.1/specification.md`.
- a2a-python @ `a8e12763` (`v1.4.1-1`, pulled 2026-12-18).
- a2a-tck @ `5e6f37c` (`1.0.0.alpha3-5`), the tag `0.3.0.beta6`, and the pinned SUT commit `d4d6fae` (`test-tck/setup_tck.sh:9`).
- a2a-protocol @ `bdd9c9e` (`v1.0.1-113`), docs only.
- Ktor 3.3.3 `ktor-server-core-jvm` sources (`DefaultEnginePipeline.kt`).

**Confidence:** high. Items 5 and 9 were reproduced with a scratch jvmTest (`a2a-server`, run once, file deleted, tree
clean afterwards). Item 8 comes from a heuristic scan that I spot-checked by hand; one false positive was removed.

Paths: `S/` = `a2a/a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/`,
`T/` = `a2a/a2a-transport/a2a-transport-core-jsonrpc/src/commonMain/kotlin/ai/koog/a2a/transport/jsonrpc/`,
`py/` = a2a-python `src/a2a/server/`.

## Summary

| # | Item | Still holds? | Severity | Recommendation | Size |
|---|------|--------------|----------|----------------|------|
| 1 | Class-KDoc Ktor example serves the card via ContentNegotiation | **No**, fixed in `db111a8ba` | – | Close (docs/ is a separate TODO) | – |
| 2 | `onCancelTask` leaks `TurnNotActiveException` | **No**, fixed by C2 `30223dddc`. One unreachable-in-practice rethrow remains | Nit | Close; optionally map the leftover rethrow | 0 / ~3 lines |
| 3 | `A2AClient._card` protected AtomicReference | **No**, removed in `a55140862` | – | Close | – |
| 4 | Route KDoc uses `JSONRPCServerTransport` | **Moot**: `HttpJSONRPCServerTransport` deleted, the example uses `JsonRpcServerTransport` correctly | – | Close | – |
| 5 | Storage `CancellationException` drops the transport response | **Yes**, reproduced | Medium-Low | Transport: answer a non-caller `CancellationException` with -32603 | S (~10 lines + 2-3 tests) |
| 6 | Multiple server instances over one store? | Question. Koog assumes a single process in 4 places | – | Document "single instance" now; decide on support separately | Doc: XS |
| 7 | 11 `protected val` ctor params | **Yes**. No subclass in a2a/, examples/ or the TCK SUT reads any of them. docs/ uses `idGenerator` | Low (API hygiene) | Keep 4-6 protected, make the rest private | S |
| 8 | Missing KDoc on public declarations | **Yes**: 53 unsuppressed + 31 suppressed + 14 enum entries | Low | Targeted pass over ~25 real gaps | S (comment-only) |
| 9 | Executor cancel throws a non-caller CE, task stays WORKING | **Yes**, reproduced | Low | Treat it as an executor failure (FAILED + error), per the documented contract | XS (~5 lines + 1 test) |
| 10 | Empty param name `""` rejected with -32602 | Holds. Nothing requires it, and spec §5.7 SHOULD-ignore argues against it | Nit | **Drop** the check and its test | XS |

---

## 1. A2AServer class-KDoc Ktor example: **fixed**

- `S/A2AServer.kt:170-213`: the "Complete server setup example" now mounts `a2aJsonRpcTransportRoute("/a2a", transport)`
  and `a2aAgentCardRoute(A2APaths.AGENT_CARD_WELL_KNOWN_PATH, agentCard)` (`:209-210`). No ContentNegotiation.
- The ContentNegotiation + `get("/a2a/agent-card.json") { call.respond(agentCard) }` block was removed in `db111a8ba`
  (`git log -S ContentNegotiation -- …/A2AServer.kt`).
- The route KDocs now say they install no ContentNegotiation and can be mounted next to it
  (`a2a-transport-server-jsonrpc-http/.../Routes.kt:41-45, 161-162`).
- Out of scope, already on the DOCS PASS TODO: `docs/docs/a2a/a2a-server.md:262,289,350,471,565`,
  `a2a-koog-integration.md:242,251` and `a2a-client.md:77-80,115` still show `HttpJSONRPCServerTransport`,
  `HttpJSONRPCClientTransport(url=…)` and ContentNegotiation.

## 2. `onCancelTask` and `TurnNotActiveException`: **fixed by C2 (`30223dddc`)**

Current behaviour (`S/turn/TurnManager.kt:625-727`):
- If the executor's cancel throws `TurnNotActiveException`, it is caught (`:637-641`).
- The task is re-read (`:676`). If it isn't terminal, the server logs a warning (`:678-681`) and forces CANCELED
  (`:684-719`).
- If the task is gone: `A2ATaskNotFoundException` (`:676, 691, 715`). If it is terminal but not CANCELED:
  `A2ATaskNotCancelableException` (`:722-724`).
- `@throws TurnNotActiveException` is gone from `cancelTask` (`:577-581`) and from `A2AServer.onCancelTask`
  (`S/A2AServer.kt:633-651`).
- `AgentExecutor.cancel` documents it: "Events sent through a closed processor … are rejected, and the server still
  cancels the task" (`S/agent/AgentExecutor.kt:135-136`).
- Tests: `A2AServerCancelTest.kt:737` (stale processor, idle task), `:752` (stale processor, running follow-up),
  `:854` (vanished task).

Residual path (Nit):
- `:718` still rethrows the `TurnNotActiveException` of the forced publish when `stream.publish` rejects it **and** the
  read-back says the task isn't terminal.
- `publish` rejects only when the stream's in-memory `isTerminated` flag is set (`S/turn/TaskEventStream.kt:139, 193-195`).
  That flag is set only after a terminal write or after a read that saw a terminal state (`:251, 272-273`).
- So the path needs a storage that later reads the task as non-terminal again: no read-your-writes, or a second
  writer (see item 6). It is unreachable with `InMemoryTaskStorage`.
- If reached, the client gets -32603 "Internal error" (`T/JsonRpcServerTransport.kt:370-373`).
- Options:
  - (a) Leave it as an assertion. **Recommended.**
  - (b) Map it to `A2ATaskNotCancelableException` with the read-back state. ~3 lines.

## 3. `A2AClient._card`: **fixed in `a55140862`**

`a2a-client/.../A2AClient.kt:70-71` is now `public open class A2AClient(public val card: AgentCard, …)`. There is no
`_card` and no AtomicReference anywhere in `a2a/` (grep).

## 4. Route KDoc example type: **moot**

`HttpJSONRPCServerTransport` was deleted (`db111a8ba`). The route takes a `JsonRpcServerTransport` (`Routes.kt:111`),
and its example builds exactly that (`Routes.kt:51,54`). Nothing to fix in a2a/; docs/ as in item 1.

## 5. A storage `CancellationException` drops the transport response: **holds (reproduced)**

### What happens

- The JSON-RPC transport rethrows every `CancellationException` (CE) without checking whose it is:
  `T/JsonRpcServerTransport.kt:112-113, 122-123, 140-141` (`handleRequest`), `:244-245` (`onRequest`), `:273`
  (streaming `.catch`), `:368` (`toJsonRpcErrorResponse`, documented `@throws CancellationException`, `:359`).
- `A2AServer` doesn't catch it either. So any CE raised **on the request's coroutine** leaves `handleRequest` without
  calling `respond`.
- Which storage calls run on the request coroutine:
  - `taskStorage.get`: `S/A2AServer.kt:450` (referenced tasks), `:542` (blocking SendMessage result), `:605` (GetTask),
    `:839` (task check of the push config operations);
  - `taskStorage.list`: `:625` (ListTasks);
  - `pushStorage.save/get/list/delete`: `:734, 747, 763, 776`;
  - turn layer: `S/turn/TurnManager.kt:395` (follow-up read in `startTurn`), `:313` (inline push config save, under
    `NonCancellable`, which doesn't stop the storage throwing its own CE), `:546` (subscribe snapshot), `:592, 651,
    676, 690, 714` (cancel reads), and the forced-CANCELED `taskStorage.update` via `stream.publish` (`:697` →
    `TaskEventStream.kt:245`).
- Storage calls made by the **agent** are not affected:
  - The CE reaches the agent through `send*`. `runAgent` turns it into `AgentCancellationFailure` while the agent job
    is active (`TurnManager.kt:418-425`), and the task is marked FAILED.
  - The push dispatcher distinguishes it the same way (`notifications/PushNotificationDispatcher.kt:278-279`).
- One related gap: the monitor rethrows a CE from `endTurn`'s FAILED write (`TurnManager.kt:499-500`). That failure is
  then not logged (`:502` logs only non-CE exceptions). Cleanup still runs.

### Caller's own cancellation or storage-internal?

Both reach the same code path, and the transport can't tell them apart:
- **Caller's own** (the client disconnects, Ktor cancels the call): rethrowing is correct, since nobody is listening.
- **Storage-internal** (the realistic case): a `withTimeout` inside the storage (its `TimeoutCancellationException`
  surfaces to the caller as an ordinary exception), or awaiting a cancelled `Deferred`/`Job` of the storage's own
  scope. The request coroutine is still active (`isActive == true`, see the repro), yet no JSON-RPC response is
  written.

### What the client sees

- The CE escapes the Ktor route (`Routes.kt:119-155`) into Ktor's engine pipeline.
- Ktor 3.3.3 catches it (`DefaultEnginePipeline.kt:40-45`) and responds with
  `defaultExceptionStatusCode(error) ?: 500` (`:63-68`): **504 Gateway Timeout for `TimeoutCancellationException`**
  (`:91`), otherwise **500**, with an empty body.
- Ktor logs it at **DEBUG** only (`:112-120`), so the server operator sees nothing at the default level.
- The Koog client gets a non-2xx with no JSON-RPC body, i.e. an `A2AClientException` rather than a typed
  `A2AException`. Python clients get an HTTP error, not a JSON-RPC error.
- For streaming:
  - Before the first event (e.g. the subscribe snapshot read), `respondStreamingOrError` rethrows (`T/…:177-178, 196-198`),
    with the same 500/504.
  - After the first event, the SSE stream is cut with no error event.
- Repro (scratch test, deleted): GetTask over a storage whose `get` is `withTimeout(10.ms) { delay(5.s) }`.
  - Direct `handleRequest`: `respond` never called; `TimeoutCancellationException` thrown; caller still active.
  - Through Netty + `a2aJsonRpcTransportRoute`: `504 Gateway Timeout`, empty body, no Content-Type.

### Python

- The JSON-RPC dispatcher catches `Exception` and answers `InternalError` (`py/routes/jsonrpc_dispatcher.py:362-368`).
- `asyncio.CancelledError` is a `BaseException`, so a real cancellation propagates. A storage timeout
  (`TimeoutError`/`asyncio.TimeoutError`, both `Exception`; `requires-python >=3.10`, `pyproject.toml:8`) gets a
  JSON-RPC -32603.
- Python doesn't conflate the two because asyncio timeouts aren't cancellation exceptions. Kotlin's are, so Koog has to
  check `isActive`.

### Options

- (a) **Transport fix (recommended).** In `JsonRpcServerTransport`, on a CE call `currentCoroutineContext().ensureActive()`
  (rethrows only if the caller is cancelled). Otherwise treat it like any non-A2A exception: logged at WARN, answered
  -32603 "Internal error".
  - Sites: the 4 `catch (ce: CancellationException)` blocks plus `toJsonRpcErrorResponse:368`; update its
    `@throws` (`:359`).
  - One place covers storages, `checkRequest` overrides, executor `cancel` (item 9) and `customizeCallContext`.
  - Cost: ~10 lines and 2-3 tests in `JsonRpcServerTransportTest` (non-streaming; streaming before and after the first
    event).
- (b) Fix it in `A2AServer` around each request-path storage call. About 15 sites, and it misses non-storage CEs. Not
  recommended.
- (c) Doc-only: a `TaskStorage`/`PushNotificationConfigStorage` "### Failures" line saying "don't let a
  `CancellationException` escape except for the caller's own cancellation; wrap timeouts". Worth adding with (a)
  anyway (ITEM9-verify 3e already listed it).

## 6. Multiple server instances sharing one store: **question, facts only**

Koog has no multi-instance support and doesn't document that it has none: `TaskStorage`'s KDoc says only
"Implementations must ensure concurrency safety" (`S/tasks/TaskStorage.kt:22`).

### What assumes a single process

1. **Turn serialization.** The per-task turn slot and turn gate live in the in-memory `entries` map
   (`S/turn/TurnManager.kt:172-193`). The lock order (`:149-166`) and "Storage I/O runs only under per-task locks" are
   process-local. Two SendMessage calls for one task on two instances run two turns concurrently.
2. **Running-turn registry.** `turns` (`:199`) is in memory, so `cancelTask` finds a running turn only on the instance
   that runs it (`:600`).
3. **Stream fan-out.** `TaskEventStream` keeps `subscribers` and the `isTerminated` flag in memory
   (`TaskEventStream.kt:133, 139`). It delivers only events published through this process (`:242-260`). Several
   checks are read-then-write under the per-process stream lock: "Task for an existing task is ignored" (`:199-205`),
   and the subscribe snapshot plus registration (`:150-160`).
4. **Push dispatcher.** The per-task queues are in memory (`notifications/PushNotificationDispatcher.kt:84, 90`). Events
   are enqueued by the instance that persisted them (`TurnManager.kt:829-831`). Configs come from the shared storage,
   so pushes for events written on instance A are sent by A only. That works, but ordering and resync are per
   instance.

### What would break, concretely

- **Subscribe on B while the turn runs on A.** B's subscriber gets the snapshot and then nothing from A's turn. It
  hangs until the client gives up or B shuts down. The same applies to a SendStreamingMessage follow-up that is
  waiting.
- **CancelTask on B while A's agent runs.** B sees no turn and calls `executor.cancel` with `agentJob = null` and a
  fresh processor, then forces CANCELED in the store (`TurnManager.kt:600-615, 684-719`). A's agent keeps running. A's
  stream doesn't know the task is terminal, and `Task.apply` doesn't reject updates to terminal tasks
  (`S/tasks/TaskEvents.kt:41`, it throws only for a context change or a missing artifact). So A's next `WORKING` or
  `COMPLETED` overwrites CANCELED: **the task leaves a terminal state.**
- **Concurrent follow-ups on A and B.** Lost updates in read-modify-write storages; ITEM9-verify 3a describes the same
  for `appendHistory` (now abstract, `TaskStorage.kt:92`). Two `Task` events can both pass the existence check.
- **Graceful shutdown** drains only the local instance. That is fine as is.

### What the spec and Python say

- **Spec:** silent. v1.0.1 has nothing on replicas or shared state. §5.7 (`specification.md:1257-1275`) is about
  fields. The only scaling mention is marketing text: "scale … with the same proven load balancing" (a2a-protocol
  `docs/announcing-1.0.md:22`, v1.0.1, explanatory).
- **Python** has an opt-in **multi-replica cluster mode** since v1.2.0 (#1281, `942d6215`):
  - `VersionedTaskStore` with optimistic versioning and `ConcurrentTaskModificationError`
    (`py/cluster/task_store.py:19, 29-63`), plus `TaskEventStream.publish/subscribe(after=version)` to deliver events
    across replicas (`py/cluster/event_stream.py:24-40`). Database implementations need the `sql` extra
    (`py/cluster/__init__.py:15-45`).
  - CancelTask: cancel locally if this replica holds the task, else write CANCELED to the shared store; "the owner sees
    the version bump on its next save and aborts" (`py/request_handlers/default_request_handler_v2.py:303-309, 336-350`).
  - On a CAS conflict the consumer reloads (`py/agent_execution/active_task.py:202-215`) or reports InternalError
    (`:148-150`).
  - Without a `VersionedTaskStore` plus `event_stream`, Python warns that cross-replica streaming is disabled (`:181-186`).
    It also says custom or distributed `QueueManager`s are ignored by v2, and tells users to route subscriptions to the
    replica holding the task (`:151-161`).
  - So Python's plain mode has the same single-process limits as Koog. Only the cluster mode lifts them.

### Options (no design)

- (a) **Document single-instance now (recommended in any case):** one "### Deployment" paragraph on `A2AServer` and a
  line in `TaskStorage`. It says the turn ordering, streams, cancellation and push queues are per process, and that
  several instances over one store need sticky routing per task (with cross-instance cancel and subscribe
  unsupported). Already in the bucket A doc list (ITEM9-verify, "Pure documentation", 3a).
- (b) Sticky-routing guidance only. The same doc, plus the tenant/task-id routing requirement.
- (c) Real support, as Python does: a versioned store SPI, a cross-instance event bus, cancel through the store,
  terminal-state guard in `apply`/`update`. Large, and an architecture decision for Phase 5+.

## 7. The 11 `protected val` constructor params: **holds**

Visibility today: all 11 are `protected val` (`S/A2AServer.kt:237-249`).

| Param | Read in the class body after construction? | Linked from member KDocs | A subclass need? |
|---|---|---|---|
| `agentExecutor` | yes (`onSendMessage`, `onCancelTask:671`) | no | unlikely (decorating the executor is the ctor's job) |
| `agentCard` | yes (6 refs) | 6 | **plausible**: a `checkRequest` override checking the card's security requirements or capabilities |
| `agentCardExtended` | yes (1) | 2 | **plausible**: an `onGetExtendedAgentCard` override personalising the card (Python has `extended_card_modifier`) |
| `taskStorage` | yes (6) | 1 | **plausible**: an operation override, e.g. authorizing per task (the class KDoc says checks go "in the operations themselves", `:74-75`) |
| `pushConfigStorage` | yes (3) | 5 | rare |
| `pushSender` | yes (2) | 2 | no |
| `pushDelivery` | only to build `turnManager` (`:274`) | 0 | no |
| `idGenerator` | yes (4) | 0 | **yes**: a `failureMessage` override needs a message id. `docs/docs/a2a/a2a-server.md:150` uses `idGenerator.generateMessageId` |
| `coroutineScope` | only for `turnManager` (`:270`) | 3 | no, and **risky**: jobs a subclass launches there are not stopped by `shutdown`/`cancel`, which cancel only the server's child supervisor (`:228-230`, `TurnManager.kt:108, 774-781`) |
| `streamDelivery` | `turnManager` plus one more ref | 3 | no |
| `loadReferencedTasks` | yes (1) | 0 | no |

Actual uses by subclasses:
- None of the 8 test subclasses reads any of them: `A2AServerJsonRpcWireTest.kt:122`,
  `A2AServerPushNotificationsTest.kt:368`, `A2AServerStreamDeliveryTest.kt:72`, `A2AServerFailureMessageTest.kt:61`,
  `A2AServerShutdownTest.kt:69, 188`, `A2AServerLeakTest.kt:36`, `A2AServerRequiredExtensionsTest.kt:156`. They only
  pass ctor args and reach `turnManager` (internal).
- The KDoc example `AuthorizedA2AServer` (`:108-123`) reads none.
- The TCK SUT (`test-tck/.../Main.kt`), `examples/simple-examples/.../a2a/{simplejoke,advancedjoke}/Server.kt` and
  `agents-features-a2a-server` don't subclass `A2AServer` at all.
- The only reader found is `docs/docs/a2a/a2a-server.md:145-160` (`idGenerator`).

Python (`py/request_handlers/default_request_handler_v2.py:165-180`): `agent_executor`, `task_store`,
`extended_agent_card` and `extended_card_modifier` are public attributes. `_agent_card`, `_push_config_store`,
`_push_sender` and the rest are private.

Options:
- (a) Keep all 11 protected and document the set as the subclass surface. XS.
- (b) **Narrow (recommended):** keep `agentCard`, `agentCardExtended`, `taskStorage` and `idGenerator` protected
  (optionally `agentExecutor`, `pushConfigStorage`). Make `pushSender`, `pushDelivery`, `coroutineScope`,
  `streamDelivery` and `loadReferencedTasks` `private val`.
  - Use `private val`, not plain params, so the member-KDoc links `[coroutineScope]`, `[streamDelivery]`,
    `[pushSender]` still resolve in source. Dokka won't link private members in published docs, so those links should
    become prose or `@param` references.
  - Cost: ~5 modifiers plus ~10 KDoc-link edits. Source-breaking only for subclasses that read them; none found.
- (c) Make all private and add explicit protected accessors or hooks, e.g. `protected fun newMessageId(...)`. More API,
  and nothing needs it.

## 8. Missing KDoc on public declarations: **holds**

### How I scanned

- Scope: every `public`/`protected` declaration (not `override`) in the main sources of the 6 `explicitApi()` modules:
  core, client, server, and the 3 transports (`build.gradle.kts` `explicitApi()` in each).
- `a2a-test` (not explicitApi) and the TCK SUT were not scanned.
- Rule: a KDoc directly above (annotations skipped). A primary-constructor property also counts as documented through
  `@property`/`@param` in the class KDoc.
- 529 declarations checked. 84 undocumented, after removing one false positive (`Parts.kt:55`, which has `@property raw`).

### Deliberately suppressed: 31 (`@Suppress("MissingKDocForPublicAPI")`)

- `A2AErrorCodes`, 14 consts: `a2a-core/.../exceptions/Exceptions.kt:6, 9-24`.
- `ClientCallContext.Default`: `a2a-core/.../transport/ClientTransport.kt:243-245`.
- JSON-RPC models, 13: `T/model/Messages.kt:1` (file-level). These are `JsonRpcMessage`, `.jsonrpc`,
  `JsonRpcResponse`, `JsonRpcRequest`, `.id`, `JsonRpcNotification`, `JsonRpcSuccessResponse`, `.id`, `.result`,
  `JsonRpcError`, `JsonRpcErrorResponse`, `.id`, `.error` (`:18-57`).
- JSON-RPC serializers, 3: `T/serialization/Serialization.kt:1` (file-level). These are `JsonRpcMessageSerializer:35`,
  `JsonRpcResponseSerializer:50`, `RequestIdSerializer:114`.

### Unsuppressed: 53

- **Wire discriminator constants, 21.** Self-evident; most are documented by the class:
  - `ErrorData.TYPE_KEY` (`ErrorData.kt:25`), `ErrorInfo.TYPE` (`:50`), `BadRequest.TYPE` (`:72`);
  - `KIND` in `AgentCard.kt:224, 259, 278, 317, 336, 353, 370, 393, 409, 423`;
  - `Message.KIND` (`Message.kt:52`);
  - `DISCRIMINATOR` in `Parts.kt:43, 81, 98, 115`;
  - `KIND` in `Task.kt:31, 52, 77`.
- **`A2AErrorReasons` consts, 9** (`Exceptions.kt:32-40`). The object KDoc explains them collectively. It is the
  same kind of list as the suppressed `A2AErrorCodes`, but has no `@Suppress` (CORE.md already noted the
  inconsistency).
- **Real gaps, 23:**
  - `AgentInterface.protocolVersion`, no `@property` (`AgentCard.kt:125`; the class KDoc `:111-118` covers the others).
  - `A2AException.errorCode` and `.details` (`Exceptions.kt:65-66`).
  - `BadRequest.fieldViolations` (`ErrorData.kt:65`), and `BadRequest.FieldViolation` with `field`, `description`,
    `reason` (`:76-79`).
  - `UrlAgentCardResolver.baseUrl` and `.path` (`a2a-client/.../AgentCardResolver.kt:56-57`; the class KDoc has only
    `@param baseHttpClient`).
  - `JsonRpcServerTransport.ParsedJsonRequest.body/requestId` and `ParsedJsonRpcRequest.request/a2aMethod`
    (`T/JsonRpcServerTransport.kt:410-411, 418-419`; each class has a one-line KDoc, no `@property`).
  - 9 public serializer objects in `a2a-core/.../serialization/Serialization.kt`: `ByteArrayAsBase64Serializer:148`,
    `PartSerializer:174`, `EventSerializer:184`, `ResponseEventSerializer:194`, `TaskEventSerializer:202`,
    `SecuritySchemeSerializer:211`, `OAuthFlowSerializer:223`, `GenericErrorDataSerializer:234`,
    `ErrorDataSerializer:269`.

### Enum entries without KDoc: 14

`A2AMethod`'s 11 entries (`a2a-core/.../transport/A2AMethod.kt:13-23`; values self-evident) and `In.Cookie/Header/Query`
(`AgentCard.kt:232-241`). `TaskState` and `Role` entries are documented.

### Tension

`a2a/AGENTS.md` (= CLAUDE.md) says both "All public APIs have KDoc" and "Tag only what name and type don't make evident".

### Options

- (a) No pass (the default so far).
- (b) **A targeted pass (recommended).** Document the 23 real gaps. For the self-evident groups, choose one: one line
  each, or a class- or file-level `@Suppress("MissingKDocForPublicAPI")` like `A2AErrorCodes`. Then state the
  convention in AGENTS.md. Comment-only, ~30-40 lines, one commit.
- (c) A full pass: everything including the 21 constants and 14 enum entries, and drop the existing suppressions. ~80
  KDocs, mostly noise.
- Open question (not KDoc): should the 9 core serializer objects be public at all, or `@InternalA2AApi`? They are used
  through `@Serializable(with = …)` on public models, so they must stay public. `@InternalA2AApi` would be an option.

## 9. Executor cancel that throws a non-caller `CancellationException`: **holds (reproduced)**

### Code at HEAD

`S/turn/TurnManager.kt:637-674`, in `cancelUnderGate`:

```kotlin
} catch (e: Exception) {
    if (e !is CancellationException && agentJob?.isCancelled == true) { /* join, mark FAILED */ }
    throw e
}
```

1. An executor that does `agentJob.cancel(); agentJob.await()`, or anything that rethrows the agent job's CE, throws a
   `JobCancellationException` while the CancelTask caller is still active.
2. The `e !is CancellationException` guard skips the FAILED marking, and `throw e` rethrows the CE.
3. The turn's monitor sees a cancelled agent job, which counts as `Completed` (`S/turn/Turn.kt:103-104`), so
   `endTurn` doesn't mark the task FAILED (`TaskEventStream.kt:296-297`).
4. The task stays WORKING, with no turn and no agent: a zombie until someone cancels again (a second CancelTask then
   forces CANCELED).
5. The CancelTask caller hits item 5: the transport drops the response, so the client gets HTTP 500 with an empty body
   (a non-timeout CE).

### Repro

Scratch jvmTest, deleted. Agent: `sendTaskEvent(WORKING)`, then `awaitCancellation()`. Executor cancel:
`job.cancel(); job.await()`.
- `onCancelTask` threw `kotlinx.coroutines.JobCancellationException: DeferredCoroutine was cancelled`, with
  `callerActive=true`.
- The blocking requester returned the task in `TASK_STATE_WORKING`.
- Stored state afterwards: `TASK_STATE_WORKING`.

### Contract

`S/agent/AgentExecutor.kt:143-144`: "If it throws, the exception reaches the CancelTask caller; if it cancelled
[agentJob] first, the server also marks the task FAILED … unless it is terminal." A non-caller CE breaks this. The
same pattern is already handled for agents (`runAgent`, `TurnManager.kt:413-425`) and for the push sender
(`PushNotificationDispatcher.kt:278-279`).

### Options

- (a) **Recommended (~5 lines + 1 test in `A2AServerCancelTest`):** in the catch, call
  `if (e is CancellationException) currentCoroutineContext().ensureActive()`. Then let the guard admit the CE, and
  rethrow it wrapped (e.g. `AgentCancellationFailure(e)`, `TurnManager.kt:886`) so the caller gets a normal failure.
  Effect: the task goes FAILED with the generic message, and the client gets -32603. Without the wrap, item 5's
  transport fix would cover the response, but the wrap keeps the server independent of it.
- (b) Treat a non-caller CE as "the executor returned": continue to the forced CANCELED path. Arguably what such an
  executor meant, but it contradicts the documented "if it throws" rule. That would be a contract change.
- (c) Leave it (the orchestrator's earlier suggestion), and document "don't rethrow the agent job's cancellation from
  `cancel`" on `AgentExecutor.cancel`. One line.

## 10. Empty parameter name `""` rejected: **holds; recommend dropping it**

### Koog

- `T/JsonRpcServerTransport.kt:486-491` rejects a top-level params key `""` with
  `A2AInvalidParamsException("Empty parameter names are not allowed")`. It is documented in `@throws` (`:463`) and
  tested at `JsonRpcServerTransportTest.kt:454-460`.
- Origin: `8436b1522` ("According to A2A TCK, empty parameter names are not allowed"). The current wording came in
  `c07b20578`.

### Without the check

- `A2AJson` has `ignoreUnknownKeys = true` (`a2a-core/.../serialization/A2AJson.kt:31`), so `""` is ignored like any
  unknown key. The request then decodes normally, or fails with -32602 if a required field is missing
  (`T/…:325-329`).
- `SnakeCaseKeyNormalizer` leaves `""` as is (`SnakeCaseKeyNormalizer.kt:71-72`).
- The check is also inconsistent: it covers only top-level keys. Nested `""` keys pass, and `"_"` normalizes to `""`
  after the check.

### Upstream

- **JSON-RPC 2.0 §4.2:** by-name params have "member names that match the Server expected parameter names. The
  absence of expected names MAY result in an error". Nothing about extra or empty names. RFC 8259 allows `""` as an
  object name. (Standard text, not re-fetched.)
- **A2A spec v1.0.1 §5.7** (`specification.md:1273-1275`): "Implementations **SHOULD** ignore unrecognized fields in
  messages". A `""` key is an unrecognized field, so rejecting it goes against this SHOULD. §11's -32602 row
  (`:2446`) is generic.
- **TCK:**
  - The only test ever found is in 0.3: `tests/mandatory/jsonrpc/test_json_rpc_compliance.py:56` @ `0.3.0.beta6`,
    which sends `{"jsonrpc":"2.0","method":"message/send","params":{"":"not_a_dict"}}` and expects -32602.
  - That request has **no `id`** and no `message`. Koog today answers it with -32600 for the missing id (`T/…:473`)
    before the params check, and without the check the missing `message` would give -32602 anyway.
  - The 1.0 TCK (HEAD `5e6f37c` and the pinned `d4d6fae`) has no such test. `tests/compatibility/jsonrpc/` has
    `test_error_codes.py`, `test_error_info.py` and `test_sse_streaming.py`, none of which send empty names.
- **Python:** `ParseDict(params, model_class(), ignore_unknown_fields=True)` (`py/routes/jsonrpc_dispatcher.py:313-322`),
  so `""` is ignored. No empty-name check in the dispatcher.

### Recommendation

**Drop it:** delete `:486-491`, the `@throws` clause at `:463` and the test at `:454-460`; optionally add a test that
`{"": "x", "id": "task-1"}` is served. XS. Keeping it is harmless in practice, but it disagrees with §5.7 and with
Python, and serves only an obsolete 0.3 test.

## Discrepancies

- Python v1.2+ cluster mode versus the spec's silence on replicas (item 6). That is an implementation choice, not a
  discrepancy.
- The 0.3 TCK's empty-name test versus spec v1.0.1 §5.7 (item 10). Moot for 1.0, since the test is gone.

## Open questions

- Should the 9 core serializer objects be `@InternalA2AApi` (item 8)?
- Should the Ktor/StatusPages interplay be documented? A user `StatusPages` handler for `Throwable` would turn item 5's
  500/504 into whatever it renders. Not checked.
- `TurnManager.kt:499-502`: a storage CE from the FAILED write in `endTurn` is rethrown and not logged (item 5,
  related). Fold it into the item 5 fix?
