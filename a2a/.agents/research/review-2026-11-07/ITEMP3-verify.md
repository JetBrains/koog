# Push items still to discuss, re-verified at HEAD (D-P3, SRV-PUSH-05, SRV-PUSH-04)

**Sources checked:**
- Koog `a2a/` @ `07997a98c` (HEAD). Compared with the previous verification `ITEMP-verify.md` (@ `c07b20578`). The push
  commits since then are `f590b9ef4` (per-config dispatcher, `PushDeliveryConfig`), `c8209444d` (sender client
  ownership), `8167f10da` (the sender throws) and `e22efb497` (no `json` param).
- Spec `a2a-protocol` @ `bf25688` (`v1.0.1-110`, main, pulled 2026-12-10, already up to date). Baseline: tag `v1.0.1`.
  The `v1.0.1..main` diff touches nothing cited here.
- a2a-python @ `30c76b0` (= `v1.4.1`, pulled 2026-12-10, already up to date). Koog's Python test server pins
  `a2a-sdk 1.3.0` (`test-python-a2a-server/uv.lock:10-11`). Every Python behaviour cited below is the same in 1.3.0
  unless noted.
- TCK `a2a-tck` @ `5e6f37c` (research checkout, not pulled). Used for one fact only.

**Confidence:** high. Every Koog and Python claim was read in code. Nothing was built or run. The claims about the
coroutines library (how an uncaught `Error` in a supervisor child is reported) are standard kotlinx.coroutines
semantics. I didn't cite them from source.

Path keys:
- `N/` = `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/notifications/`
- `S/` = `a2a-server/src/commonMain/kotlin/ai/koog/a2a/server/`
- `py/` = a2a-python `src/a2a/` @ v1.4.1
- `spec:N` = `docs/specification.md` @ `v1.0.1`, line N

## Summary

| # | Item | Status at HEAD | Recommendation |
|---|---|---|---|
| 1a | D-P3: no limit on configs per task | **Holds.** The hook can enforce a soft limit (a check followed by a save, not atomic). New point: N configs mean N POSTs per event | No built-in limit. Document the recipe in the hook's KDoc |
| 1b | D-P3: no cut-off for failing webhooks | **Holds, changed shape.** Every event is still attempted, with no backoff. But a dead webhook now costs only its own queue (with `Resync` up to 64 events, then resync), plus one WARN per event | No built-in cut-off. A decorator works now that the sender throws. Say so in the KDoc |
| 1c | D-P3: URLs checked only at save | **Holds.** Save: blank check plus a no-op hook. Send: nothing (the sender's KDoc says so). Redirects are not followed for POST | Opt-in `urlValidator` on `SimplePushNotificationSender` (fail-closed), with a KDoc pointer to reuse it in the hook. No default policy |
| 1d | D-P3: the in-memory store shows every caller's credentials | **Holds.** Combined with `InMemoryTaskStorage` (unscoped `ListTasks`), any caller can enumerate tasks and read their configs' `credentials` and `token` | (a) Document both in-memory stores as unscoped and dev-only. Don't default an owner to `tenant`: it is client-chosen |
| 2 | SRV-PUSH-05: the dispatcher runs without `capabilities.pushNotifications` | **Holds.** One enqueue, a router launch and a `getAll` per persisted event. No test relies on it | Gate it at `S/A2AServer.kt:377-378` |
| 3 | SRV-PUSH-04: an `Error` from the sender | **Changed, smaller impact.** Only that config's worker dies, and its pending events are lost. Other configs and the router survive, and the next event starts a new worker. The `Error` goes to the uncaught-exception handler, not to the logger | Catch every `Throwable` per send except our own cancellation. Python's `except Exception` already covers the analogues of Kotlin `Error`s |

---

## 1. D-P3

### 1a. Configs per task: no limit

**Claim.** Nothing bounds the number of configs per task.

**Status: holds.**
- Create: `S/A2AServer.kt:829-849`. It checks the task id, `checkPushUrl` (`:839`) and `checkTaskExists` (`:841`), then
  `validatePushNotificationConfig(config, ctx)` (`:846`), then `pushStorage.save` (`:848`).
- Inline: `resolveInlinePushConfig` (`S/A2AServer.kt:538-557`), called from SendMessage at `:435`. It runs
  `checkPushUrl` (`:549`), then the hook (`:554`). `TurnManager` saves the config when the turn starts
  (`S/turn/TurnManager.kt:469`).
- `InMemoryPushNotificationConfigStorage.save` just puts the config (`N/InMemoryPushNotificationConfigStorage.kt:24-33`).

**Can a deployer enforce a limit?** Yes, through the hook.
- Signature: `protected open suspend fun validatePushNotificationConfig(config: TaskPushNotificationConfig, ctx: ServerCallContext)`
  (`S/A2AServer.kt:937-942`).
- It receives the config with `taskId`, `id` and `tenant` already set (`:845`, `:552`; KDoc `:927-936`). It runs on both
  paths, Create and inline.
- It can read the current count:
  - `pushConfigStorage` is `protected` (`:347`);
  - `getAll(taskId)` counts the configs of every caller, and `list(..., ctx)` only those the caller can see.
- It throws `A2AInvalidParamsException` or another A2A exception to reject the config (KDoc `:935`).

**Caveats of the recipe.**
- The limit is soft. The check and the save are separate calls, so concurrent Creates can overshoot.
- The recipe must not count a config whose id already exists. That is an upsert (`N/PushNotificationConfigStorage.kt:26`).
- An inline config for a new task always passes, since the task has no configs yet. Each SendMessage adds at most one
  config.

**Why a limit matters (new point).** The dispatcher reads `getAll` once per event (`N/PushNotificationDispatcher.kt:167`)
and sends to every config, each with its own queue and worker (`:194-225`).
- So a caller who creates N configs on its own task turns every event of that task into N POSTs to URLs it chose. That
  amplifies SSRF and makes the server usable as a reflector.
- Memory per config is bounded by `Resync(64)` (`N/PushDeliveryConfig.kt:34`), but the number of workers is not.

**Spec:** silent on limits. List "MUST return all active push notification configurations … and MAY support pagination
for tasks with many configurations" (§3.1.9, spec:381).

**Python:** no limit. `set_info` appends (`py/server/tasks/inmemory_push_notification_config_store.py:39-72`).

| Option | Consequences |
|---|---|
| A. No built-in limit. Document the hook recipe in its KDoc (count with `getAll`, skip upserts, the limit is soft) | No API change, Python parity. Nothing is enforced by default |
| B. `maxPushConfigsPerTask: Int? = null` on `A2AServer` | One more constructor parameter on an open class. It is still soft unless the storage SPI gets an atomic "save if under N". Python has nothing like it |
| C. Enforce it in the storage (the SPI's `save` throws when full) | Atomic per storage, but every custom storage has to implement it. It changes the storage contract, so the user must confirm it (CLAUDE.md) |

**Recommendation:** A. Mention the amplification in the hook KDoc next to the SSRF sentence (`S/A2AServer.kt:933`).

### 1b. Cut-off for failing webhooks

**Claim.** A webhook that always fails is attempted forever.

**Status: holds, but the cost changed.** For a config whose webhook always fails:
- The worker takes each event, `send` throws, and the dispatcher logs a WARN with the stack trace and moves on
  (`N/PushNotificationDispatcher.kt:285-293`). So every event is attempted once, with no backoff, no counter and no
  retry (KDoc `:36`; `N/PushNotificationSender.kt:23-24`).
- Fast failure (connection refused, 4xx/5xx): the queue drains at once. Cost: one request and one WARN per event.
- Slow failure (black hole): one attempt per `timeout`, 15 s by default (`N/SimplePushNotificationSender.kt:89`).
  - Events back up only in that config's queue. With the default `Resync(64)`, once the queue is full the backlog is
    replaced by one resync, a read of the current task (`N/PushNotificationDispatcher.kt:211-221`), with one
    "queue is full" WARN per overflow.
  - With `Unbounded`, the queue grows (`N/PushDeliveryConfig.kt:15-19`).
  - Other configs and tasks are not delayed (`N/PushNotificationDispatcher.kt:27-30`; test
    `PushNotificationDispatcherTest.testBlockedConfigDoesNotDelayOtherConfigsOfTask`, `:112`).
- The cost ends with the task. Configs are never deleted on terminal, but no events are stored after it.
- A graceful shutdown waits for the backlog (`S/turn/TurnManager.kt:1007`), at most the grace period.

**Where a cut-off would live now.**

| Place | Fit | Consequences |
|---|---|---|
| `PushNotificationSender` decorator (deployer code) | Possible since `8167f10da`: failures are now thrown, so a wrapper sees them. It keys a consecutive-failure counter by `config.taskId` / `config.id` | No Koog change. To skip, it must either return normally (the dispatcher counts that as delivered, and nothing is logged) or throw a cheap exception (one WARN per event). It never learns that a config was deleted, so it must drop its state itself, e.g. on a terminal event (it sees the event) or by TTL |
| A `PushDeliveryConfig` setting (e.g. `maxConsecutiveFailures`) in the dispatcher | The dispatcher has per-config state | The natural slot, `ConfigQueue`, is removed whenever the queue drains (`N/PushNotificationDispatcher.kt:238-240`). A fast-failing webhook would reset its counter between events, so the counter needs a map that outlives the queue. It would be cleared when the config disappears from `getAll` (as `append` does for queues, `:199-200`) or on a terminal event. About 30-50 lines plus tests. `PushDeliveryConfig` is about queuing today, so this widens its meaning |
| Delete the config after N failures | Literally "stop attempting" | The storage SPI has no unscoped single delete: `delete` needs the caller's ctx (`N/PushNotificationConfigStorage.kt:61`), and `deleteAll` is per task. So it needs an SPI change. The client would see its config vanish from List |

**Spec:** MAY. §4.3.3 Server Guarantees (spec:887) and §13.2 (spec:3112): "Agents MAY stop attempting delivery after
a configured number of consecutive failures".

**Python:** no cut-off and no backoff in `py/server` or `py/plugins`. 1.4.x `PushPlugin` hooks would let a deployer
build one:
- `before_push_send` can set `request.skip` (`py/plugins/types.py:140-158`; called at
  `py/server/tasks/base_push_notification_sender.py:137-161`);
- `on_push_sent` gets the error (`py/plugins/types.py:161-176`).

`PushRequest` carries `task_id` and `url`, not the config id. Absent in 1.3.0.

**Recommendation:** no built-in cut-off.
- A dead webhook is now isolated and, with the `Resync` default, bounded. That covers the operational risk the MAY
  addresses.
- Add one sentence to the `PushNotificationSender` KDoc ("to stop after N consecutive failures, wrap the sender"),
  next to the existing retry sentence (`N/PushNotificationSender.kt:23-24`).
- Revisit a `PushDeliveryConfig` knob only on demand.

### 1c. URL checks and SSRF

**Claim.** URLs are checked only at save time, and no SSRF policy ships.

**Status: holds.**
- **Save time:**
  - `checkPushUrl` rejects only a blank `url` (`S/A2AServer.kt:947-951`), on Create (`:839`) and inline (`:549`);
  - then the no-op hook `validatePushNotificationConfig` (`:937-942`), whose KDoc suggests overriding it for an
    allow-list against SSRF (`:933`);
  - no check of the scheme, the host or the address.
- **Send time:** none. `httpClient.post(config.url)` (`N/SimplePushNotificationSender.kt:111`). Its KDoc: "Doesn't
  perform any configuration validation (for example, the safety of the URL)" (`:47`).
- **Redirects are not a bypass by default:**
  - Ktor's `HttpRedirect` follows only GET and HEAD (see `ITEMP-verify.md` §2);
  - `expectSuccess = true` (`:100`) turns a 3xx into a thrown `ResponseException` (KDoc `:42-43`);
  - a supplied `baseHttpClient` with `checkHttpMethod = false` would re-enable redirects, since its plugins are kept
    (KDoc `:56-63`).
- **Relative URLs:** a relative `url` resolves against a supplied client's `defaultRequest` base URL. With the default
  `baseHttpClient = null` (`:69`, `:103`), there is no base URL.

**Spec:** SHOULD.
- §13.2 (spec:3113-3116): "Agents **SHOULD** validate webhook URLs to prevent SSRF … Reject private IP ranges
  (127.0.0.0/8, 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16); Reject localhost and link-local addresses; Implement URL
  allowlists where appropriate".
- HTTPS is a SHOULD as well (spec:3123, 3129).
- Applies when `capabilities.pushNotifications` is true, whatever the binding (spec:676-677).

**Python (1.3.0 and 1.4.1):** opt-in on both sides, `None` by default.
- Handler: `push_url_validator` (`py/server/request_handlers/default_request_handler_v2.py:139`, `:175`).
  `_reject_unsafe_push_url` raises `InvalidParamsError` (`:227-232`) on Create (`:611`) and inline (`:457-459`).
  `DefaultRequestHandler` is an alias of V2 (`py/server/request_handlers/__init__.py:46`).
- Sender: `push_url_validator` (`py/server/tasks/base_push_notification_sender.py:36`, KDoc `:51-55`). It runs before
  every delivery and fails closed when the validator raises (`:119-131`).
- Shipped policy: `validate_push_notification_url` (`py/utils/push_url_validator.py:38-92`).
  - It allows only http/https and requires a host.
  - It resolves the host with the event-loop resolver and rejects it if any address is not global, or is loopback,
    link-local, multicast, reserved or unspecified (`:13-35`). That covers 100.64/10 and IPv4-mapped IPv6.
  - An unresolvable host is rejected.
- Residual risk (interpretation): the validator resolves the name, then httpx resolves it again, so DNS rebinding
  between the two is not prevented. The same would apply to any Koog equivalent built on Ktor.

**Options.**

| Option | What | Consequences |
|---|---|---|
| (i) | `urlValidator: (suspend (String) -> Boolean)? = null` on `SimplePushNotificationSender`, called before each POST. A `false` result or a throw fails the send with an exception, which the dispatcher logs | Python parity on the sender. Catches URLs that became unsafe after save (DNS changes), and configs written to the storage directly. Additive and common code. Covers only this sender, not custom ones. Same rebinding gap as Python |
| (i′) | (i) plus a matching `pushUrlValidator` parameter on `A2AServer`, applied at save time like Python's handler | Full Python parity, and bad URLs are rejected with InvalidParams instead of failing silently later. One more parameter on an open class's constructor. The existing hook already allows the same, so it is duplicate API |
| (ii) | Ship a JVM policy (e.g. `PushUrlPolicies.publicHttpOnly`) like Python's | Real protection when opted in. JVM-only: DNS resolution and address classes aren't in common code, so it needs a `jvmMain` part. `InetAddress` resolution blocks, so it runs on `Dispatchers.IO`. Java's `isSiteLocal` misses IPv6 ULA `fc00::/7` and 100.64/10, so explicit ranges must be maintained. It must stay opt-in: the TCK webhook defaults to `localhost` (`a2a-tck tck/webhook/server.py:64`), and local development uses loopback |
| (iii) | Document a `PushNotificationSender` decorator that validates, then delegates | Works for any sender, no API. Every deployer writes it. Equivalent to (i) in protection |

**Recommendation:** (i), fail-closed.
- Add KDoc on the sender and on the hook saying that the same function should also back an override of
  `validatePushNotificationConfig`, so bad URLs are rejected at save time.
- Take (ii) only on demand. (i′) is optional if the user wants the Python-shaped API.

### 1d. In-memory config storage shows every caller's configs, credentials included

**Claim.** `InMemoryPushNotificationConfigStorage` ignores the caller, so Get and List return other callers' configs,
including `authentication.credentials` and `token`.

**Status: holds.**
- The KDoc says "The [ServerCallContext] is ignored" (`N/InMemoryPushNotificationConfigStorage.kt:15`).
- `get` keys by (taskId, configId) only (`:35-40`). `list` returns `getAll(taskId)` (`:42-47`), which is every config of
  the task (`:58-60`). `delete` and `deleteAll` are unscoped too (`:49-56`, `:62-66`).
- The server's own guard is `checkTaskExists`, which delegates to the task storage with the caller's ctx
  (`S/A2AServer.kt:956-958`). The default `InMemoryTaskStorage` ignores the context: "all tasks are visible to every
  caller" (`S/tasks/InMemoryTaskStorage.kt:23`).
  - So in the default setup a caller can enumerate task ids with ListTasks, then List each task's configs and read
    their secrets.
  - With an owner-scoped `TaskStorage`, the task check blocks other callers' tasks. But two callers sharing a task (for
    example, two clients with different webhooks on one task) still see each other's credentials.
- The SPI already allows scoping. It says storages "may scope every method that takes a [ServerCallContext] … e.g. by
  an owner in [ServerCallContext.state] and by [ServerCallContext.tenant]", and that `getAll` is not scoped
  (`N/PushNotificationConfigStorage.kt:14-17`, `:63-68`).

**What identity Koog's `ServerCallContext` carries:** `headers`, `state: Map<StateKey<*>, Any>`, `requestedVersion`,
`requestedExtensions` and `tenant` (`a2a-core/src/commonMain/kotlin/ai/koog/a2a/transport/ServerTransport.kt:209-215`).
- There is no user or principal field. Identity is whatever the deployer puts in `state`; the KDoc example derives a
  user from a header (`:180-192`).
- `tenant` is client-supplied. The JSON-RPC transport sets it from the request's `tenant` param, and the call-context
  customizer may override it
  (`a2a-transport/a2a-transport-core-jsonrpc/src/commonMain/kotlin/ai/koog/a2a/transport/jsonrpc/JSONRPCServerTransport.kt:85`,
  `:132`; property KDoc `ServerTransport.kt:203-207`).

**Spec:**
- §13.1 MUST: "Task-related operations (Cancel, Subscribe, Push Notification Config): MUST verify the client has
  appropriate access rights according to the agent's authorization model" (spec:3093-3095). The model itself is the
  agent's to define (spec:3097).
- §13.2 SHOULD: "securely store push notification configurations and credentials", and treat tokens as secrets
  (spec:3130-3131).

**Python:** owner-scoped by default.
- `InMemoryPushNotificationConfigStore(owner_resolver=resolve_user_scope)` (`py/server/tasks/inmemory_push_notification_config_store.py:23-32`).
  Data is keyed by owner, then task. `get_info` and `delete_info` are per owner (`:74-86`, `:102-157`);
  `get_info_for_dispatch` reads across owners (`:88-100`).
- `resolve_user_scope` returns `context.user.user_name` (`py/server/owner_resolver.py:14-16`). The comment warns that
  `ServerCallContext.tenant` "is client-supplied unless the context builder sets it" (`:6-9`).
- Without authentication, the user is `UnauthenticatedUser` with `user_name == ''` (`py/auth/user.py:20-31`;
  `py/server/context.py:34`). So all anonymous callers share one owner, and Python's default scoping protects only
  authenticated deployments.
- Python's `InMemoryTaskStore` is owner-scoped the same way (`py/server/tasks/inmemory_task_store.py:211-231`).

**Options.**

| Option | What | Consequences |
|---|---|---|
| (a) | Document both in-memory stores as unscoped and dev-only. Say that their List and Get expose credentials and tokens to any caller, and that production needs a storage scoped by an authenticated owner | No code change. Honest about the default. Koog stays below Python for authenticated deployments using in-memory stores |
| (b) | `ownerOf: (ServerCallContext) -> String? = { it.tenant }` on `InMemoryPushNotificationConfigStorage`. Scope `save`, `get`, `list`, `delete` and `deleteAll` by it; `getAll` stays unscoped | The default is not security: `tenant` is client-chosen, so anyone can claim another caller's tenant. It looks safe while it isn't. Fixes only the push store, while `InMemoryTaskStorage` stays global |
| (b′) | (b) with the default `{ null }` (one shared owner, as today), and a KDoc recipe: `ownerOf = { it.getFromStateOrNull(USER_KEY)?.id }` | Opt-in owner scoping that matches the SPI's guidance, with no behaviour change. It should come with the same hook on `InMemoryTaskStorage` to be coherent. That is a broader storage item, which the user must confirm (CLAUDE.md) |

**Recommendation:** (a) now. If owner scoping is wanted, do (b′) for both in-memory stores together, as its own item.
Don't default to `tenant`.

---

## 2. SRV-PUSH-05: the dispatcher runs without `capabilities.pushNotifications`

**Status: holds.**
- `A2AServer` passes the storage and the sender to `TurnManager` unconditionally (`S/A2AServer.kt:374-383`, the push
  arguments at `:377-379`).
- `TurnManager` builds the dispatcher when both are non-null (`S/turn/TurnManager.kt:272-277`), and wires `enqueue` into
  every task stream (`:1066-1067`).
- So each persisted `TaskEvent` costs, even with `pushNotifications != true`:
  - a non-cancellable `enqueue` under the leaf lock;
  - a router launch when the task has none;
  - one `configStorage.getAll(taskId)` (`N/PushNotificationDispatcher.kt:110-128`, `:167`).
- In-memory, `getAll` is a scan over all configs (`N/InMemoryPushNotificationConfigStorage.kt:58-60`). A DB-backed
  storage makes one query per event.
- A graceful shutdown also waits for these routers (`S/turn/TurnManager.kt:1007`).
- Only the CRUD paths (`storageIfPushNotificationSupported`, `S/A2AServer.kt:1011-1020`) and the inline path (`:545`)
  check the capability. So with the capability off, the storage is normally empty, and the work is wasted rather than
  harmful. The exception is configs written to the storage directly, which are delivered today.

**Where the gate goes:** one place, `S/A2AServer.kt:377-378`.
```kotlin
val pushEnabled = agentCard.capabilities.pushNotifications == true
pushConfigStorage = pushConfigStorage.takeIf { pushEnabled },
pushSender = pushSender.takeIf { pushEnabled },
```
(Sketch; property-initializer ordering in the class must be respected.)
- `TurnManager` then builds no dispatcher and never saves or deletes inline configs. Inline configs are already
  ignored then (`:545`).
- `TurnManager` itself has no card, so it stays card-agnostic, and `TurnManagerTest` is unaffected.

**Tests relying on the current behaviour:** none found.
- `A2AServerCapabilitiesTest` configures storage and sender for every capability combination (`:77-90`). But its
  operations produce no persisted task event (the reply is a `Message`; SubscribeToTask takes only the snapshot,
  `:106-111`), and its push assertions are about RPC errors.
- `A2AServerPushNotificationsTest.testInlineConfigIsIgnoredWhenPushNotificationsAreNotSupported` (`:435`) asserts
  `pushSender.started` is empty. It passes either way.
- The other suites set `pushNotifications = true` whenever they pass a sender (`A2AServerSendMessageTest.kt:110-113`,
  `A2AServerStorageContextTest.kt:84-87`, `A2AServerCancelTest.kt:103-106`, `A2AServerShutdownTest.kt:72-76`,
  `BaseA2AServerJsonRpcTest.kt:113`).
- The TCK SUT declares it (`test-tck/.../Main.kt:37`). The examples declare `false` and pass no sender
  (`examples/simple-examples/.../a2a/*/Server.kt:37`, `:62`).

**Spec:**
- §3.5.1, push notifications "Requires `AgentCard.capabilities.pushNotifications` to be `true`" (spec:676). This is a
  descriptive bullet, with no RFC 2119 keyword.
- §3.3.4 MUST: return `PushNotificationNotSupportedError` for the CRUD operations only (spec:573).
- So the gate is spec-aligned, but not required.

**Python:** no gate on dispatch.
- `push_sender` goes to the task registry unconditionally (`py/server/request_handlers/default_request_handler_v2.py:210`)
  and is called for every push event (`py/server/agent_execution/active_task.py:400-412`).
- Python even saves an inline config without checking the capability (`default_request_handler_v2.py:454-463`). Only
  the CRUD methods check it (`:593-597`, etc.).
- Koog is already stricter on inline configs.

| Option | Consequences |
|---|---|
| Gate at `A2AServer` (recommended) | No per-event work when push isn't declared. "Declared" becomes the single switch. Behaviour change: configs written to the storage directly are no longer delivered while the card says no push. Document it in the `pushConfigStorage` KDoc (`S/A2AServer.kt:322-324`, which today says only "enabled only if both it and [pushSender] are set") |
| Keep, and document that the dispatcher runs whenever both are set | Python parity. The wasted `getAll` per event stays |

**Recommendation:** gate it, and add one regression test (capability false plus a config saved directly: no send).

---

## 3. SRV-PUSH-04: an `Error` thrown by the sender

**Status: changed by `f590b9ef4`.** The impact is now per config, no longer per task.

**What the code does.**
- The catch is `catch (e: Exception)` (`N/PushNotificationDispatcher.kt:288`). An `Error` escapes `send` (`:285-293`)
  and `deliver`'s loop (`:229-248`).
- **The config's queue and worker:**
  - `deliver`'s `finally` removes the `ConfigQueue` if it is still the registered one, and decrements `workers`
    (`:249-255`, `:261-266`). So `awaitIdle` stays correct.
  - The events still pending in that queue, and a pending resync marker, are lost: up to `capacity` with `Resync`, the
    whole backlog with `Unbounded`. The event being sent is lost too.
- **Later events of that config:** delivered. The router's next `append` finds no queue for the config, creates one and
  starts a new worker (`:203-208`, `:223`, `:175`). If the `Error` is deterministic, every later event repeats this.
- **The router and other configs:** unaffected. Each worker is its own `scope.launch` (`:143-147`), and `scope` runs
  under the TurnManager's `SupervisorJob` (`S/turn/TurnManager.kt:234-236`). So a failed worker cancels neither its
  siblings nor the router. Before `f590b9ef4`, one `coroutineScope { launch }` per event let an `Error` cancel the
  sibling sends and drop the task's whole queue (`ITEMP-verify.md` §3).
- **Other `Error` sites, same pattern:**
  - an `Error` from `configStorage.getAll` (catch `Exception` at `:168`) kills the router. Its `finally` drops the
    task's pending events for all configs (`:177-187`). The next `enqueue` starts a new router (`:113-127`);
  - an `Error` from the resync read `taskStorage.get` (`:273-279`) kills that config's worker, as above.
- **Reporting:** the failed job goes to the coroutine exception machinery. There is no `CoroutineExceptionHandler` in
  the server (grep), and the default `coroutineScope` is `CoroutineScope(SupervisorJob())` (`S/A2AServer.kt:351`).
  - So on the JVM it reaches the thread's uncaught-exception handler (stderr by default), not the server's logger.
  - Under `runTest` it would fail the test.
  - (kotlinx.coroutines semantics, not cited from source.)
- **No test covers it.** The failure test uses `IllegalStateException` and a stray `CancellationException`
  (`PushNotificationDispatcherTest.kt:151-169`).
- **KDoc mismatch:** "Failures of [sender] and of storage reads are logged and skipped" (`N/PushNotificationDispatcher.kt:36`)
  holds only for `Exception`. The sender contract says "Throw when the notification isn't delivered … The server logs
  the failure" (`N/PushNotificationSender.kt:23`).

**Realistic `Error`s from a sender:** `NotImplementedError` (`TODO()` in a stub decorator), `AssertionError`,
`NoClassDefFoundError` or `ExceptionInInitializerError` (a Ktor engine or version mismatch that surfaces on first use),
`StackOverflowError`, `OutOfMemoryError`.

**Precedent in Koog:** the turn monitor treats any `Throwable` of the agent job as an agent failure
(`S/turn/TurnManager.kt:611-620`). So an agent's `Error` marks the task failed and is logged. A push sender's `Error` is
currently treated more harshly than an agent's.

**Python:**
- The per-delivery catch is `except Exception` (`py/server/tasks/base_push_notification_sender.py:174`; v1.3.0 `:152`),
  plus a second guard in the consumer (`py/server/agent_execution/active_task.py:413`).
- In Python, `MemoryError`, `RecursionError`, `AssertionError` and `NotImplementedError` are all `Exception`
  subclasses, so they are logged and skipped.
- Only `BaseException`-only types propagate: `CancelledError`, `KeyboardInterrupt`, `SystemExit`.
- So Python's catch corresponds to Kotlin "every `Throwable` except cancellation", not to Kotlin `Exception`.
- **Spec:** silent.

| Option | What | Consequences |
|---|---|---|
| A. Catch `Throwable` per send (and in the router and resync reads). Rethrow only a `CancellationException` caused by our own cancellation (as `:290` does) | Matches Python's effective behaviour and Koog's agent-failure precedent. One-line change at three sites, plus a test. The KDoc at `:36` becomes true. Also logs and continues after a VM `Error` such as OOM. Usually harmless here, since the stack is unwound and the next send may succeed, but debatable |
| A′. A, but rethrow fatal VM errors (`VirtualMachineError` on the JVM) | Purist. `VirtualMachineError` is JVM-only, so it needs `expect`/`actual` (`isFatal(t)`) across the commonMain/jvm split. Gains little: a rethrown OOM still only kills one worker, as today |
| B. Keep it, and document in `PushNotificationSender` and the dispatcher KDoc that an `Error` loses the config's pending events and goes to the uncaught-exception handler | No code change. Surprising for `TODO()` stubs. Inconsistent with the agent path |

**Recommendation:** A. It is cheap, Python-equivalent, consistent with the agent path, and makes the existing KDoc
true. Take A′ only if the user wants VM errors to surface uncaught.

---

## Discrepancies

- **Spec, cut-off and retries:** §4.3.3 says retries MAY (spec:885) and §13.2 says SHOULD (spec:3111). The cut-off is
  MAY in both (spec:887, 3112). Unchanged on main.
- **Python, inline config and capability:** Python saves an inline config even when the card doesn't declare push
  (`default_request_handler_v2.py:454-463`). Koog ignores it (`S/A2AServer.kt:545`). Not a spec violation: §3.3.4
  (spec:573) covers only the CRUD operations.
- **Koog KDoc vs code:** "Failures … are logged and skipped" (`N/PushNotificationDispatcher.kt:36`) is false for
  `Error` (item 3).
- **Python scoping caveat:** Python's owner scoping is the default, but it is inert without authentication (every
  anonymous caller is owner `''`). Python's own comment warns against scoping by `tenant`.

## Open questions for the user

1. **Config limit (1a):** document the `validatePushNotificationConfig` recipe only (recommended), or add
   `maxPushConfigsPerTask`? Should the hook KDoc mention the N-POSTs-per-event amplification?
2. **Cut-off (1b):** OK to leave it to a decorator, with one KDoc sentence (recommended)? Or add a
   `maxConsecutiveFailures`-style knob to the dispatcher? That needs a counter map that outlives the per-config queue,
   because the queue is removed whenever it drains.
3. **SSRF (1c):** add an opt-in, fail-closed `urlValidator` to `SimplePushNotificationSender` (recommended)? Also a
   save-time `pushUrlValidator` on `A2AServer` (Python parity), or is the existing hook enough? Ship a JVM default
   policy now or only on demand? It must stay opt-in because of the TCK's localhost webhook.
4. **Credentials exposure (1d):** "unscoped, dev-only" docs on both in-memory stores now (recommended)? And is an
   opt-in `ownerOf` for both in-memory stores (default: no scoping) wanted as a separate storage item? Not `tenant` by
   default, since clients choose it.
5. **SRV-PUSH-05:** gate the dispatcher on `capabilities.pushNotifications == true` in `A2AServer` (recommended)? This
   drops delivery to configs written to the storage directly while the card doesn't declare push.
6. **SRV-PUSH-04:** catch every `Throwable` except our own cancellation (A, recommended), or also rethrow VM errors
   (A′, needs an expect/actual), or document the current behaviour (B)?
