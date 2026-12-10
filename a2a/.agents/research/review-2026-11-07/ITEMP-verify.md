# Push items re-verification at HEAD (stall, SRV-PUSH-02 client, D-P1..D-P3, push Lows)

**Sources checked:** Koog `a2a/` @ `c07b20578` (HEAD), compared with the review commit `d487f7b98`. Ktor 3.3.3
`ktor-client-core` sources from the Gradle cache. Spec `a2a-protocol` @ `bf25688` (`v1.0.1-110`, main, pulled
2026-12-09); baseline tag `v1.0.1`. The `v1.0.1..main` diff of `docs/specification.md` is editorial for push (type
renames, anchors), and `a2a.proto` changes only an `AgentInterface.url` comment. a2a-python @ `30c76b0` (= `v1.4.1`,
main, pulled 2026-12-09). Koog's Python test server pins `a2a-sdk 1.3.0` and `httpx 0.28.1`
(`test-python-a2a-server/uv.lock:10-11,230-231`), and it configures no push sender (`src/main.py:90`). TCK `a2a-tck` @
`5e6f37c` (research checkout). The SUT pin is `d4d6fae` (`test-tck/setup_tck.sh:9`).
**Confidence:** high. Every Koog, Ktor and Python claim below was read in code. Nothing was built or run. The
latency numbers are arithmetic, not measurements.

Path keys:
- `N/` = `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/notifications/`
- `S/` = `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/`
- `py/` = a2a-python `src/a2a/` (tag given per citation)
- `spec:N` = `docs/specification.md` at `v1.0.1`

## What changed since d487f7b98 (for push)

- **`notifications/`: KDoc only.** Commit `8a9ce0e42` reformatted the KDoc of all five files. The code didn't change,
  so every SRV-PUSH line number has shifted by a few lines.
- **`aec32be98` (turn layer made internal):** `TurnManager` is now internal. It still builds the dispatcher whenever a
  storage and a sender are set (`S/turn/TurnManager.kt:268-273`). The dispatcher was already internal.
- **`86e3b9639` (storage SPI trimmed):** this touched `TaskStorage`. The push SPI keeps `getAll` (unscoped dispatch
  read) and `deleteAll(taskId, ctx)` (`N/PushNotificationConfigStorage.kt:63-77`). `IdGenerator.generateTaskId` now
  states that task ids are globally unique "since the server keys its in-process state by the bare task ID"
  (`S/turn/IdGenerator.kt:24-30`).
- **`f9f9e85d6` (non-cancellable delivery):**
  - Store, report and fan-out now share one `NonCancellable` block (`S/turn/TaskEventStream.kt:345-366`).
    `onPersisted`, the push enqueue, runs right after the store, under the stream lock (`:356`).
  - Once a task is terminal, no more events are stored, so none are pushed (`:101-102`).
  - A write that fails with an unknown outcome is not pushed. It now ends the task's streams with STREAM_INTERRUPTED
    (`:104-106`, `:350-353`).
  - Push ordering still equals storage order.
- **`200891a4d` (docs only):** a comment on a shutdown race. A late agent send may create the task after
  `deletePushConfigsIfTaskAbsent` ran, which deletes the inline config of a task that exists
  (`S/turn/TurnManager.kt:652-661`).
- **`fb6746dae`:** changed only the client transport and the resolver. `SimplePushNotificationSender` is unchanged.

## Summary

| # | Review claim | Status at HEAD |
|---|---|---|
| 1 | One silent webhook throttles all configs of its task to one event per 15 s. Fix: one queue per (task, config) | **Holds.** Context to add: Python has the same per-event barrier (`asyncio.gather`), and its push also blocks the task's streams |
| 2 | `SimplePushNotificationSender` copies every plugin and default of the supplied client to webhook URLs | **Holds.** New: `close()` closes the base client's engine when that client created it, a path the client transport now avoids. Python uses the supplied httpx client as is, so it has the same exposure |
| 3 (D-P1) | The sender swallows every failure, so a retry or metrics decorator can't see any | **Holds.** Correction: the dispatcher and the sender don't both log a failure; only the sender does. Python 1.4.x added observe-only push hooks, still with no retries |
| 4 (D-P2) | `application/json`, where the spec shows `application/a2a+json` | **Holds.** The spec level is a SHOULD by reference (§3.5.1 → §11.1); the TCK doesn't check it |
| 5 (D-P3) | No per-task config limit, no cut-off, URLs checked only at save, the in-memory store shows other callers' credentials | **All hold.** Python has no limit and no cut-off either. It does check URLs at save and at send, with an optional validator, and its in-memory store is owner-scoped |
| 6 | Push Lows (SRV-PUSH-04/05/08/10/11/12, KDoc nits) | **All hold**, unchanged. The INT-STORAGE-01 push part changed: the event is still not pushed, but the streams now get an error |

---

## 1. Push stall / head-of-line (SRV-PUSH-01)

### Claim
Each event waits until every config of the task has finished the previous one. So one webhook that never answers
limits all configs of the task to one event per 15 s, and the queue grows without bound.

### Status: holds
**Queue structure.**
- There is one `ArrayDeque<TaskEvent>` per task id (`N/PushNotificationDispatcher.kt:51`), with no bound (TODO at
  `:20`).
- One worker per task with pending events, launched `ATOMIC` in the TurnManager supervisor scope (`:77-81`).
- `enqueue` is `NonCancellable` and takes only the leaf lock (`:62-82`). It is called under the stream lock in storage
  order (`S/turn/TaskEventStream.kt:356`, `S/turn/TurnManager.kt:1062-1064`).

**The barrier.**
- `drain` takes one event and calls `dispatch` (`:97-115`).
- `dispatch` reads `configStorage.getAll(taskId)` (`:130-136`), then
  `coroutineScope { configs.forEach { launch { sender.send } } }` (`:138-152`).
- The next event starts only when every send of the current one has returned.
- `PushNotificationDispatcherTest.testEventIsSentToAllConfigsConcurrentlyBeforeNextEvent` (`:76`) pins this behaviour.

**What a silent webhook costs.**
- The sender sets only `HttpTimeout.requestTimeoutMillis`, 15 s by default (`N/SimplePushNotificationSender.kt:61`,
  `:64-67`). It bounds the whole call, connect included.
- With one black-hole config, every event of the task takes 15 s for all of its configs.
- Example: 1000 artifact chunks give a backlog of about 4 h. The events are references the storage already holds as
  merged state.

**Ordering.** Per task and per config, events arrive in storage order (KDoc `:24-26`). Tasks don't wait for each other.

**Task reaches a terminal state.**
- Nothing special happens: the queue drains normally.
- Configs are never deleted on terminal; the only cleanup is `deletePushConfigsIfTaskAbsent`
  (`S/turn/TurnManager.kt:692-702`).
- After the terminal event, no more events are stored, so none are queued (`TaskEventStream.kt:101-102`).

**Config is deleted.**
- `getAll` runs per event at send time (`:130-131`). A deleted config gets no event dequeued after the delete.
- A send already running for it finishes.
- A new config may receive events that were queued before it was created (KDoc `:28-29`).

**Shutdown.**
- `shutdownGracefully` waits for the admitted turns, then for `awaitIdle()` (`S/turn/TurnManager.kt:999-1004`), which
  covers events queued in the meantime.
- So a silent webhook's backlog holds the graceful shutdown until the grace deadline.
- `shutdown()` cancels the supervisor (`:1024-1028`). The worker's `ensureActive` and `finally` then drop the queue
  (`:100`, `:116-125`).

### Upstream
**Spec.**
- §3.5.2 (spec:681-683), MUST: "All implementations MUST deliver events in the order they were generated. Events MUST
  NOT be reordered during transmission, regardless of protocol binding."
  - The heading is "Streaming Event Delivery". Whether it covers webhooks is an interpretation.
  - Per-config FIFO satisfies it under either reading.
- No text relates the delivery to different configs, and none requires a barrier.
- §4.3.3 (spec:877-887) says only:
  - "duplicate deliveries may occur" (clients SHOULD be idempotent);
  - "MUST attempt delivery at least once for each configured webhook";
  - "SHOULD include a reasonable timeout (10-30 s)";
  - "MAY stop attempting delivery after a configured number of consecutive failures".
- Relevant to Koog when `capabilities.pushNotifications` is true. Webhooks are plain HTTP, whatever the binding
  (spec:677).

**Python 1.3.0 and 1.4.1 (identical here).**
- `BasePushNotificationSender.send_notification` reads `get_info_for_dispatch(task_id)` and then
  `await asyncio.gather(*[_dispatch_notification(...)])` over the configs (`py/server/tasks/base_push_notification_sender.py`
  v1.3.0 `:76-102`, v1.4.1 `:84-110`). That is the same per-event barrier.
- It is awaited inline in the task's event consumer, before the event is enqueued to subscribers:
  - `_update_task_state` → `send_notification`: `py/server/agent_execution/active_task.py` v1.3.0 `:272` and
    `:389-411`; v1.4.1 `:284` and `:401-423`;
  - `_enqueue_to_subscribers`: v1.3.0 `:275`, v1.4.1 `:287`.
- So a slow webhook in Python also delays the task's SSE streams.
- No timeout of its own: the httpx client's default of 5 s applies (httpx 0.28.1 `_config.py:246`
  `DEFAULT_TIMEOUT_CONFIG = Timeout(timeout=5.0)`).
- Python bounds memory by back-pressure, not by a queue.

**TCK** (`5e6f37c`): PUSH-DELIVER-001..003 check auth, at-least-once delivery and the payload shape
(`tck/requirements/push_notifications.py:153-190`). Nothing checks ordering, latency or isolation between configs.

### Options
| Option | What | Consequences |
|---|---|---|
| A | Keep the barrier and document it in the `PushNotificationSender` KDoc (`send` must be time-bounded; a slow config paces its task) | No code change. Already better than Python, since streams and the agent are never delayed. One inline config from any client still throttles the other configs of that task |
| B | **Two stages:** the per-task worker reads `getAll` per event, as now, and appends the event to one FIFO per (task, config id), each drained by its own worker | Configs no longer wait for each other. Per-config order holds, and nothing is lost relative to today. Still unbounded: the backlog moves into the silent config's queue (same event references, about the same memory). `awaitIdle` must count both stages. A config deleted while events wait in its queue still gets them, unless the per-config worker drops its queue once the next `getAll` no longer lists the config (in-memory, no extra read). About 40-60 lines. The barrier test is replaced by "a slow config doesn't delay another" |
| B′ | B plus a per-config bound (e.g. 64-256 events, drop with a WARN) and an optional cut-off after N consecutive failures | Resolves the decision-13 TODO and the spec MAY (§4.3.3). Dropping breaks "at least once per event", so it is a policy choice to document. A cut-off needs a reset rule (time, next config save) |
| C | Per-config queues filled at enqueue time | Needs the config list at enqueue, i.e. storage I/O under the stream lock (`enqueue` "must return quickly", `TaskEventStream.kt:127-128`). Rejected |
| D | Only a per-task bound, the decision-13 TODO as written | Bounds memory but not latency; the stall stays |

**Recommendation:** B′, done together with D-P3 (the bound and cut-off belong in the same queues). If the slice
should stay small, do B now and leave the bound as the TODO. With A, note that D-P1 option (a) below lets a deployer add
a per-config circuit breaker decorator, which ends the stall after N timeouts without a dispatcher change.

---

## 2. SRV-PUSH-02: credential leak and the sender's client ownership

### Claim
`SimplePushNotificationSender` copies every plugin and default of the supplied `HttpClient` (`defaultRequest`
headers and base URL, `Auth`, cookies, `Logging`) to requests sent to URLs the client chose.

### Status: holds, with one addition
**Inherited configuration.**
- `baseHttpClient: HttpClient` is required (`N/SimplePushNotificationSender.kt:38-42`).
- `httpClient = baseHttpClient.config { install(HttpTimeout) {...}; expectSuccess = true }` (`:64-70`).
- Ktor's `config` copies the whole user configuration: `plusAssign(userConfig)` (Ktor 3.3.3 `HttpClient.kt:1433-1440`).
  So every `defaultRequest` header or URL, `Auth` provider, `HttpCookies`, `Logging` and `HttpRequestRetry` applies
  to webhook POSTs.
- A relative config `url` resolves against a `defaultRequest` base URL. The server checks only that the URL isn't
  blank (`S/A2AServer.kt:941-945`).
- The KDoc says only "The HTTP client to derive the sender's client from" (`:34`), with no warning.
- Redirects are not a vector by default: Ktor's `HttpRedirect` follows only GET and HEAD unless
  `checkHttpMethod = false` (`HttpRedirect.kt:17`, `:39`, `:113`).

**Who closes what.**
- The sender's `close()` calls `httpClient.close()` on the derived client (`:103-105`).
- `config` passes on the base client's `manageEngine` (Ktor `HttpClient.kt:1439`). For a base client built by a
  factory (`HttpClient(CIO)`), `manageEngine` is true, so the derived `close()` runs `engine.close()` on the base
  client's engine (`:1471-1489`).
- On CIO this didn't break the base client (repro `SRV-PUSH-repro-client-ownership.kt.txt`):
  - the engine job only moves to "completing", because the base client's job is its child (`HttpClient.kt:1299`);
  - the engine checks `isActive` (`engine/HttpClientEngine.kt:107-108,179-180`).
- But it is exactly the path that `HttpJSONRPCClientTransport` now avoids. For a borrowed client it completes only the
  derived client's job (`a2a-transport/.../HttpJSONRPCClientTransport.kt:200-207`, with the comment "HttpClient.close()
  would also close the base client's engine when the base client owns it").
- The TCK SUT closes only the sender and never closes its `HttpClient(CIO)` (`test-tck/.../Main.kt:60`, `:80`).
  Harmless at process exit.

### The model: `HttpJSONRPCClientTransport` after `fb6746dae`
- `baseHttpClient: HttpClient? = null` (`:90-93`):
  - `null` creates and owns a default client, closed with its engine;
  - a supplied client stays the caller's: the transport derives its own with `config`, and `close()` releases only the
    derived one (`:39-44`, `:94`, `:200-207`).
- Derived on purpose: it keeps the base client's plugins (engine, proxy, auth, default request, logging, timeouts) and
  overrides only the protocol settings (SSE reconnection off, no comment or retry events, `expectSuccess`, and its own
  JSON instead of `ContentNegotiation`) (`:46-56`).
- D-C1 (`.agents/state.md:44`) explicitly excluded the sender. Keeping plugins suits the transport, which talks to one
  server the caller chose. It is the leak for the sender, whose URLs come from remote clients.

### Upstream
- **Spec:** nothing on client construction.
  - §13.2 (spec:3103-3134) SHOULD: "securely store push notification configurations and credentials"; webhook URLs
    SHOULD be validated against SSRF.
  - §4.3.3 MUST: include the config's `authentication` (spec:873).
- **Python (1.3.0 and 1.4.1):**
  - `BasePushNotificationSender(httpx_client, config_store, ...)` stores the client and uses it as is
    (`base_push_notification_sender.py` v1.3.0 `:28-66`, `:143-147`; v1.4.1 `:30-74`, `:167-171`).
  - httpx merges client-level `headers`, `auth`, `cookies` and `base_url` into every request, so Python has the same
    exposure.
  - The sender has no `close`/`aclose`: the caller owns the client.
  - Its own integration test passes a dedicated `notification_client` (`tests/integration/push_notifications/agent_app.py:140-158`).

### Options
| Option | What | Consequences |
|---|---|---|
| a | As D-C1: `baseHttpClient: HttpClient? = null`, borrowed vs owned. Fix `close()` like the transport, and add KDoc: "all plugins and defaults of the base client apply to webhook requests; use a dedicated client" | Consistent with the transport and the closest to Python. The leak is only documented. Not source-breaking (adds a default) |
| b | **Bare engine:** `engine: HttpClientEngine? = null`, building `HttpClient(engine) { HttpTimeout; expectSuccess }`. `null` creates and owns a default client | No caller plugin can reach a webhook. Proxy and TLS stay, since they are engine config. Ownership is free: `HttpClient(engine)` has `manageEngine = false` (Ktor `HttpClient.kt:969-972`), so `close()` never closes a supplied engine. Breaks `SimplePushNotificationSender(HttpClient(...))` callers (SUT, tests, 0.5.0 users). No hook for the caller's logging or metrics plugins (the sender logs itself) |
| c | b plus an escape hatch `httpClient: HttpClient` used as is, documented as "trusted: all its plugins apply" | Covers callers who want their plugins; two constructors to document |
| d | Strip the plugins of a supplied client | Not possible: Ktor can't uninstall a plugin, and `config` always copies `userConfig` |

**Recommendation:** b. The sender's URLs come from remote clients, so "nothing of the caller's client is sent" is the
right default. The engine carries the connectivity settings worth sharing. Add c only if someone asks for it. If
source compatibility matters more, take a, with the `close()` fix and the KDoc warning.

---

## 3. D-P1 retries / SRV-PUSH-07: the sender swallows every failure

### Status: holds, with one correction
**Sender.**
- Catches every `Exception` and logs a WARN (`N/SimplePushNotificationSender.kt:96-100`): non-2xx (`expectSuccess`),
  timeout, I/O.
- Rethrows `CancellationException` (`:96-97`).
- So a decorator can't tell a failure from success. Tests pin this: `testDeliveryFailuresAreSwallowed`,
  `testSlowWebhookTimesOutAndIsSwallowed` (`SimplePushNotificationSenderTest.kt:121`, `:132`).

**Dispatcher, for an exception from any sender.**
- `Exception`: logged with task and config id, then skipped (`N/PushNotificationDispatcher.kt:141-149`).
- A `CancellationException`:
  - if the worker itself is cancelled (shutdown), `ensureActive` rethrows it and the queue is dropped;
  - otherwise it is treated as a sender failure and logged (`:144-145`).
- `Error`: not caught. It cancels the sibling sends, escapes `drain`, and the `finally` removes the queue
  (`:116-125`). The task's remaining queued events are lost; see item 6.
- A failing `getAll` is logged and the event is skipped for every config (`:130-136`).
- No retries anywhere (KDoc `:29`).

**Correction.** The review says the sender and the dispatcher "each catch and log failures, so the work is
duplicated". For `SimplePushNotificationSender`, the dispatcher's catch never fires: there is one WARN per failure,
not two. The duplication is in the code paths, not in the logs.

### Upstream
- **Spec:** the spec contradicts itself on retries.
  - §4.3.3 (spec:885): "Agents **MAY** implement retry logic with exponential backoff".
  - §13.2 (spec:3111): "Agents **SHOULD** implement retry logic with exponential backoff".
  - At least one attempt is a MUST (spec:884); see the TCK's PUSH-DELIVER-002.
  - Unchanged on main.
- **Python 1.3.0:**
  - best-effort by design: no retries;
  - `_dispatch_notification` catches `Exception`, logs it with `logger.exception` and returns `False`;
  - `send_notification` logs a summary WARN (`:99-102`, `:152-158`);
  - the handler wraps the call in one more `except Exception` (`active_task.py:397-411`);
  - `CancelledError` (a `BaseException`) propagates.
- **Python 1.4.x (main):** still no retries. It added `PushPlugin` hooks:
  - `before_push_send(PushRequest)` may add headers or skip the delivery;
  - `on_push_sent(PushResult)` receives `status_code`, `error` and `duration_s`;
  - plugins live in `py/plugins/types.py:140-176` and are called at `base_push_notification_sender.py` v1.4.1
    `:132-161`, `:185-191` (absent in 1.3.0).
  - These hooks observe deliveries. A plugin can't retry one.

### Options
| Option | What | Consequences |
|---|---|---|
| a | **The sender throws** (drop the catch at `:96-100`); the dispatcher logs | Decorators for retry, backoff, metrics or a per-config circuit breaker become possible. Behaviour change for anyone calling `send` directly. Two tests flip. With item 1 option B, a retrying decorator delays only its own config |
| b | Keep swallowing; add an observer `onResult: (config, event, Throwable?) -> Unit` | Like Python's `on_push_sent`; observation only, no retry composition. More API |
| c | Built-in retries with backoff | Meets the §13.2 SHOULD. Needs a bound, a policy and shutdown behaviour; with the barrier, it worsens item 1 |

**Recommendation:** a, as the review suggests. Document in the `PushNotificationSender` KDoc that exceptions are logged
and not retried, and that `send` must be time-bounded.

---

## 4. D-P2: webhook Content-Type

- **Koog:** `Content-Type: application/json` (`N/SimplePushNotificationSender.kt:91`), stated in the KDoc (`:23-24`).
  Not configurable.
- **Spec v1.0.1** (unchanged on main):
  - §4.3.3 "Request Format" (spec:847-860) shows `Content-Type: application/a2a+json` in an example block, with no
    RFC 2119 keyword.
  - §3.5.1 (spec:677): "Regardless of the protocol binding being used by the agent, WebHook calls use plain HTTP and
    the JSON payloads as defined in the HTTP protocol binding."
  - §11.1 (spec:2750): "**Content-Type:** application/a2a+json **SHOULD** be used for requests and responses".
  - **Level: SHOULD by reference** (§3.5.1 → §11.1); the example alone isn't normative.
  - Applies to every agent that declares `pushNotifications`, whatever its binding.
- **Python 1.3.0 and 1.4.1:** `self._client.post(url, json=...)` (v1.3.0 `:143-147`, v1.4.1 `:167-171`). httpx then
  sends `Content-Type: application/json`.
- **TCK:** the webhook receiver records the headers (`tck/webhook/server.py:81-90`), but no push test checks the
  Content-Type (`tests/compatibility/core_operations/test_push_notifications.py:416-481`).

| Option | Consequences |
|---|---|
| Keep `application/json` and add a KDoc note on the spec's `application/a2a+json` (recommended) | Python parity. Receivers that parse only `application/json` (common framework defaults) keep working. A documented deviation from a SHOULD |
| Switch to `application/a2a+json` | Spec-first. May break receivers written against Python agents |
| A `contentType` constructor parameter, defaulting to one of the two | One more knob, for a Low item |

---

## 5. D-P3: limits, cut-off, URL checks, credentials exposure

| Sub-item | Koog at HEAD | Spec | Python | Options / recommendation |
|---|---|---|---|---|
| Configs per task | No limit. Create: `S/A2AServer.kt:823-843`; inline: `:536-552`. `InMemoryPushNotificationConfigStorage.save` just puts (`N/…:24-33`) | Silent. List "MAY support pagination for tasks with many configurations" (spec:381) | No limit (`inmemory_push_notification_config_store.py` `set_info`, v1.4.1 `:39-71`) | A deployer can already enforce one in `validatePushNotificationConfig` (open, gets the config and `ctx`; `pushConfigStorage` is `protected`). **Recommend:** no built-in limit; document that recipe. Optional: `maxConfigsPerTask` |
| Cut-off for failing webhooks | None. Every event is attempted for every config (`N/PushNotificationDispatcher.kt:138-152`) | MAY (§4.3.3 spec:887, §13.2 spec:3112) | None | Only useful with per-config queues (item 1 B′) or as a decorator (needs D-P1 a). **Recommend:** part of B′ as an opt-in, or leave it to a decorator |
| URL checks | Save time only: blank check (`S/A2AServer.kt:941-945`) and the no-op hook `validatePushNotificationConfig` (`:931-936`), called on Create (`:840`) and inline (`:548`). Nothing at send time. No scheme check, no SSRF policy shipped | SHOULD validate webhook URLs against SSRF: reject private, loopback and link-local; allowlists (§13.2 spec:3113-3116) | An optional `push_url_validator` on both the handler (save time, `InvalidParamsError`; v1.4.1 `default_request_handler_v2.py:227-232`) and the sender (every delivery, fail-closed; v1.4.1 `:118-131`), `None` by default. Ships `validate_push_notification_url` (resolves DNS, rejects non-global addresses and non-HTTP schemes; `py/utils/push_url_validator.py:38`, same in 1.3.0) | (i) `urlValidator: (suspend (String) -> Boolean)? = null` on the sender, checked before each POST (catches DNS changes after save). (ii) Ship a JVM-only default policy; DNS resolution isn't in common code. (iii) Document the decorator. **Recommend:** (i), plus a KDoc pointer that the same function can back `validatePushNotificationConfig`. (ii) only on demand |
| In-memory store shows other callers' credentials | Holds. "The [ServerCallContext] is ignored" (`N/InMemoryPushNotificationConfigStorage.kt:15`). `get`/`list` return every config of the task, with `authentication.credentials` and `token` (`:35-47`). The server's `checkTaskExists` is scoped (`S/A2AServer.kt:950-952`), but `InMemoryTaskStorage` shows every task to every caller | §13.1 MUST verify access to push config operations under the agent-defined model (spec:3093); §13.2 SHOULD store credentials securely (spec:3131) | Owner-scoped by default (`owner_resolver = resolve_user_scope`, `:23-33`). `get_info` is per owner (`:74-86`); `get_info_for_dispatch` reads across owners (`:88-100`) | (a) Document it as dev-only, like the other in-memory stores. (b) Add `ownerOf: (ServerCallContext) -> String? = { it.tenant }` and scope `get`/`list`/`delete`/`deleteAll` by it; `getAll` stays unscoped. **Recommend:** (b) if the SUT and examples should model correct use; otherwise (a). Koog has no built-in user identity, so the default can only be the tenant |

---

## 6. Other push Lows, one line each (status at HEAD)

- **SRV-PUSH-04** (`Error` drops the queued notifications): **holds.** Only `Exception` is caught
  (`N/PushNotificationDispatcher.kt:132`, `:143`). An `Error` escapes `drain`, and `finally` removes the queue
  (`:116-125`). The supervisor scope keeps the server alive, and the next event starts a new worker.
- **SRV-PUSH-05** (the dispatcher runs although push isn't declared): **holds.** `A2AServer` passes the storage and the
  sender unconditionally (`S/A2AServer.kt:369-376`). The dispatcher is built when both are non-null
  (`S/turn/TurnManager.kt:268-273`). So every persisted event costs a `getAll` even with `pushNotifications != true`.
  Only the CRUD (`:1005-1015`) and inline (`:539`) paths check the capability.
- **SRV-PUSH-08** (the sender contract is underspecified): **holds.** `N/PushNotificationSender.kt:6-22` says nothing
  on the time bound, the concurrency, or exceptions. The parameter is still typed `Event`.
- **SRV-PUSH-10** (empty `credentials` or `token` still produce headers): **holds** (`N/SimplePushNotificationSender.kt:79-89`,
  null checks only). Python checks truthiness and warns on a scheme without credentials (v1.4.1 `:198-213`).
- **SRV-PUSH-11** (`save` throws `IllegalArgumentException`): **holds** (`N/InMemoryPushNotificationConfigStorage.kt:28-29`
  vs `@throws PushNotificationException` at `N/PushNotificationConfigStorage.kt:29`).
- **SRV-PUSH-12** (`activeWorkers()` duplicates `workers`): **holds** (`:87`). It is used only by
  `PushNotificationDispatcherTest.kt:176,181,199`.
- **KDoc nits:** all still present.
  - "A key exists if and only if a worker … runs" (`:49`).
  - "Failures … are logged and skipped" holds only for `Exception` (`:29`).
  - `ignoreUnknownKeys` has no effect in an encode-only `DEFAULT_JSON` (`N/SimplePushNotificationSender.kt:55`).
  - The `baseHttpClient` KDoc doesn't mention the inherited plugins or ownership (`:34`).
- **SRV-PUSH-IP-05 / INT-STORAGE** (configs kept after terminal; Create allowed on terminal tasks): **holds.** Same as
  Python, which has no `delete_info` outside the Delete RPC. Allowed by §3.1.7 "until task completion or explicit
  deletion" (spec:335).
- **INT-STORAGE-01, push part** (commit-then-throw): **changed by `f9f9e85d6`.** The event is still not pushed, now by
  design, and the streams end with STREAM_INTERRUPTED (`S/turn/TaskEventStream.kt:104-106`).
- **INT-STORAGE-02, push part** (raw request DTO with the wire `tenant` passed to push Get/List/Delete): **holds**
  (`S/A2AServer.kt:855`, `:871`, `:884`). This belongs to the tenant item, not here.
- **INT-STORAGE-05** (push queues and `getAll` keyed by bare task id): **addressed in docs.** `IdGenerator.generateTaskId`
  now requires global uniqueness (`S/turn/IdGenerator.kt:24-30`); behaviour is unchanged.
- **Shutdown race** (`200891a4d`): a late agent send after shutdown can create the task after the inline config was
  deleted. Its push is enqueued into a cancelled scope and dropped by the `ATOMIC` worker's `ensureActive`. Accepted
  and documented (`S/turn/TurnManager.kt:652-661`).

## Discrepancies

- **Spec, retries:** §4.3.3 says MAY (spec:885) and §13.2 says SHOULD (spec:3111). Unchanged on main.
- **Spec, Content-Type:** the §4.3.3 example uses `application/a2a+json`, which §3.5.1 → §11.1 makes a SHOULD. Python
  sends `application/json`, and the TCK doesn't check.
- **Spec, ordering:** the §3.5.2 ordering MUST sits under "Streaming Event Delivery" but says "regardless of protocol
  binding". Whether it covers webhooks is unclear, and nothing addresses multiple configs.
- **Review vs code:** the "duplicated logging" of SRV-PUSH-07 doesn't happen (item 3).
- **Review framing:** SRV-PUSH-01 presents the barrier as a Koog defect. Python has the same barrier, inline, and it
  also blocks streams. Koog is already better isolated.

## Open questions for the user

1. **Stall (item 1):** do B (per-config queues) now, B′ (with a bound and cut-off, closing decision 13), or keep A
   (document only)? If B or B′: may a config deleted while events wait in its queue still receive them (simple), or
   must its queue be dropped at the next `getAll`?
2. **Sender client (item 2):** take a bare `HttpClientEngine?` (b, source-breaking, no leak), or keep an `HttpClient?`
   as in D-C1 with a KDoc warning and the `close()` fix (a)? Is an "as is" `HttpClient` escape hatch (c) wanted?
3. **D-P1:** OK for `SimplePushNotificationSender.send` to throw (a behaviour change for direct callers)?
4. **D-P2:** keep `application/json` with a KDoc note (recommended), or follow the spec's SHOULD?
5. **D-P3:**
   - a send-time `urlValidator` on the sender (recommended);
   - owner or tenant scoping in `InMemoryPushNotificationConfigStorage`, or "dev-only" docs;
   - a config limit only as a documented `validatePushNotificationConfig` recipe?
6. **SRV-PUSH-05:** gate the dispatcher on `capabilities.pushNotifications == true` (one condition in `A2AServer`)?
   Recommended, since it is cheap.
7. **SRV-PUSH-04:** catch every `Throwable` except fatal VM errors per send, or keep the "an `Error` drops the task's
   queue" behaviour and document it?
