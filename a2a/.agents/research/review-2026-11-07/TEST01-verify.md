# Re-verification of TEST-01, TEST-02 and TEST-03 at HEAD `ee0a96179`

**Sources checked:** Koog `eugenethedev/a2a-1.0` @ `ee0a96179`; A2A spec tag `v1.0.1` (`3303592`, repo HEAD `36bf3f4`);
a2a-python tag `v1.3.0` (`0d9dafb`, the version pinned in `test-python-a2a-server/pyproject.toml:7`; repo HEAD `a8e1276`
= v1.4.1+1). No builds or tests were run.
**Confidence:** high for the code facts. The pass/fail predictions for the new assertions come from reading the code
plus the review's repro at `d487f7b98`. They were not re-run at HEAD.

| Finding | Still holds? | Severity now |
|---|---|---|
| TEST-01 suite tied to the Python hello-world agent; the Kotlin fixture copies the Python card, including a URL it doesn't serve | **Yes, unchanged.** `BaseA2AProtocolTest.kt` has had only a KDoc wording change since the review (`24b571f40`). The client rework makes the fake URL harmless, but it is still false. | Medium (Low if the suite stays internal and gets renamed) |
| TEST-02 base methods lack `@Test`; a new base test runs nowhere | **Yes, unchanged.** 8 base methods, 8 wrappers in each of 2 subclasses. The stress class is now env-gated rather than `@Disabled`. | Low |
| TEST-03 free MUST assertions missing (Task-first on subscribe, `historyLength`) | **Yes, unchanged.** Both assertions would pass on both servers today. A **streamed** `historyLength` assertion would fail on Koog until item #7 is fixed. | Low |

## TEST-01

### Evidence
- KDoc still claims "transport-agnostic A2A protocol compliance tests … against different A2A implementations"
  (`a2a-test/src/jvmMain/kotlin/ai/koog/a2a/test/BaseA2AProtocolTest.kt:45-50`). The server subclass repeats the framing:
  "the shared protocol suite" (`a2a-server/src/jvmTest/.../jsonrpc/A2AServerJsonRpcIntegrationTest.kt:42-50`).
- Origin: `809a4dbde` ("Introduce a2a-test module, create BaseA2AProtocolTest") moved the Python-server client
  suite (`A2AClientIntegrationTest`, from `b33b1e890`) into the base unchanged. The Python tie is inherited from that
  move, not designed.
- The contract lives in three places that must agree by hand:
  - `test-python-a2a-server/src/{main.py,agent_executor.py}`;
  - `a2a-server/src/jvmTest/.../TestAgentExecutor.kt` (`:59` "same as the Python test server does");
  - the base assertions.

### What only holds for the Python hello-world agent (per base method)
| Method (`BaseA2AProtocolTest.kt`) | Agent-specific | Generic A2A |
|---|---|---|
| `get extended agent card` `:61-117` | Whole-card equality with the Python extended card: name, description, version `1.0.1`, 2 skills, `supportedInterfaces=[http://localhost:9999/ JSONRPC 1.0]`, modes `text`, all capabilities `true` | The call succeeds when `extendedAgentCard=true` |
| `send message` `:119-138` | Trigger `"hello world"` gives exactly `[TextPart("Hello World")]` | `ROLE_AGENT`. Echoing `contextId` relies on the agent accepting a client-supplied id, which is only a MAY (spec §3.4.1, `docs/specification.md:592-593`) |
| `send message streaming` `:140-197` | `"do task"` gives exactly 3 events: SUBMITTED, WORKING "Working on task", COMPLETED "Task completed" | First event is a `Task` (§3.1.2 MUST, `:210`), stream ends at a terminal state, `contextId` |
| `get task` `:199-227` | `"do task"` returns a `Task` that is already COMPLETED on a blocking send | id/contextId round trip. `historyLength=1` is sent but not checked (TEST-03) |
| `list tasks` `:229-257` | Needs `"do task"` to create a task and the client `contextId` to be accepted | `contextId` filter, created task listed |
| `cancel task` `:259-290` | `"do cancelable task"` leaves the task non-terminal; the status text is "Task canceled" | State becomes CANCELED (§3.1.5) |
| `subscribe to task` `:292-340` | `"do long-running task"` (4×200 ms window), WORKING text starts with "Still working" | taskId/contextId on every event. Task-first is not checked (TEST-03) |
| `push notification configs` `:342-397` | Uses `"do long-running task"` only for an id (TEST-08) | CRUD round trip; get after delete gives `TaskNotFoundError` (§3.1.8) |

### Where it is used
- `a2a-client/src/jvmTest/.../A2AClientJsonRpcIntegrationTest.kt:28` runs the Koog client plus
  `HttpJsonRpcClientTransport` against the Python 1.3.0 server in Docker (`TestA2AServerContainer`). Dependency:
  `a2a-client/build.gradle.kts:34` (jvmTest).
- `a2a-server/src/jvmTest/.../jsonrpc/BaseA2AServerJsonRpcTest.kt:36` is the Koog server fixture (`A2AServer` +
  `TestAgentExecutor` + Ktor routes on port 0). It has two subclasses:
  - `A2AServerJsonRpcIntegrationTest`, which runs the 8 base tests and 4 Koog-only tests;
  - `StressA2AServerJsonRpcIntegrationTest`, which wraps 3 base methods in `@RepeatedTest` and is gated by
    `A2A_STRESS_TESTS=true` (`:23,43-58`).
- `a2a-server/build.gradle.kts:27` also adds `a2a-test` to **commonTest**, but no commonTest code uses it. The base is
  jvmMain-only.

### Kotlin fixture: what it serves vs. what its card claims
| Item | Card (`BaseA2AServerJsonRpcTest.kt:111-153`) | Served |
|---|---|---|
| URL | `http://localhost:9999/` (`:116`), in both the public and the extended card | `http://localhost:<random>/a2a` (`:64,73-74`) |
| Interfaces | JSONRPC 1.0 | JSONRPC 1.0. True |
| Skills | `hello_world` (public), plus `super_hello_world` (extended) | `TestAgentExecutor` has no skill notion. Its triggers (`:81-100`) are unrelated to the skill examples ("hi", "super hi") |
| Capabilities | streaming, push, extendedAgentCard | True: push storage plus a no-op sender (`:57-61`) |
| Name/version | Python's "Hello World Agent" `1.0.0` / extended `1.0.1` | n/a |

- In the container, the Python card's URL is true (`main.py:55,105`, `DEFAULT_RPC_URL`). From the host it isn't,
  because testcontainers maps the port.
- Both suites bind the transport to an explicit, correct `AgentInterface` and never read `supportedInterfaces`:
  `A2AClientJsonRpcIntegrationTest.kt:48-50` and `BaseA2AServerJsonRpcTest.kt:86-89`.
- No production code selects an interface from a card (`rg supportedInterfaces` finds only tests). Interface selection
  is deferred (`plan.md:189`, item 2.4). The fake URL breaks the server suite as soon as such a factory is used here.
- A true URL conflicts with port-0 startup (`c6444b009`). Both the card route (`Routes.kt:175-178`, a fixed
  `AgentCard`) and `A2AServer(agentCard=…)` need the card before the port is known. A fix must either:
  - build the card, the `A2AServer` and the routes after binding (*hypothesis*: Ktor allows adding routing after
    `start`), or
  - assert the card without `supportedInterfaces` and check the URL separately.

### Changed shape since the review
- `A2AClient` is now immutable (`a2a-client/.../A2AClient.kt:30-38,75-76`): `getExtendedAgentCard` no longer replaces
  the client's card. This fixes TEST-08's order dependence.
- The standalone server is gone; the fixture uses the routes (`db111a8ba`).

### Options
- **(a) Rename and re-document as interop scenarios for the hello-world fixture agent.** For example
  `BaseHelloWorldInteropTest`, with a KDoc table of trigger → expected events that points to both fixtures, and the
  subclass KDoc fixed.
  - Cost: ~30 min, 4 files.
  - Does not fix the fake URL.
- **(b) (a) plus making the card expectation per subclass.**
  - Make `expectedExtendedAgentCard` abstract, or compare `response.copy(supportedInterfaces = …)` and check the
    interface separately.
  - Give the server fixture a true URL by mounting routes after bind. Its skills/names can then stop mirroring Python.
  - Cost: ~1–2 h.
- **(c) Split into a generic protocol suite plus agent-specific tests.**
  - The generic base gets abstract scenario hooks (`createCompletedTask()`, `startRunningTask()`,
    `createCancelableTask()`, `messageOnlyRequest()`) and asserts only spec properties: Task-first, terminal close,
    `historyLength ≤ N`, error codes (TEST-04), CANCELED.
  - Texts, event counts and card equality move to a hello-world subclass.
  - Cost: ~0.5–1 day, plus deciding which properties are MUST.
  - It overlaps the TCK for server conformance.

**Recommendation:** (b), with the generic assertions from TEST-03 written so they don't depend on reply texts. The
suite's unique value is client ↔ reference-server interop. Server conformance is the TCK's job (TEST-06), so (c) pays
off only if the suite should become a reusable kit for third-party servers.

## TEST-02

### Evidence
- Base methods are `open fun … = runTest(timeout = testTimeout) {…}` with no annotation: `BaseA2AProtocolTest.kt:61,
  119,140,199,229,259,292,342`.
- Re-declarations use `@Test override fun x() = super.x()`, with `kotlin.test.Test`:
  - `A2AClientJsonRpcIntegrationTest.kt:71-101`;
  - `A2AServerJsonRpcIntegrationTest.kt:83-113`.
- The stress class adds new names with `@RepeatedTest` (`StressA2AServerJsonRpcIntegrationTest.kt:43-58`). It does not
  override.

### Can `@Test` live on the abstract base here?
Yes.
- The base is in `a2a-test` **jvmMain**, and only JVM test source sets consume it.
- `a2a-test` jvmMain gets `kotlin-test-junit5` and JUnit Jupiter through `api(project(":test-utils"))`
  (`a2a-test/build.gradle.kts:24-27`; `test-utils/build.gradle.kts` jvmMain `api(kotlin("test-junit5"))`).
- Test tasks use JUnit Platform (`convention-plugin-ai/.../tests/JvmTestConfigure.kt:17`).
- JUnit Jupiter discovers `@Test` methods inherited from superclasses, including ones from a jar on the classpath,
  unless a subclass overrides them.

Notes:
- `runTest` returns `TestResult` (= `Unit` on JVM), so suspend code is no obstacle.
- Use `org.junit.jupiter.api.Test` explicitly in the base. `kotlin.test.Test` would also resolve through
  `kotlin-test-junit5`, but the explicit annotation is unambiguous in a main source set.
- commonTest is not an option: test source sets aren't visible to other modules, and the consumers are JVM-only
  (Docker, Netty).

### Why the pattern exists
It was carried over from `809a4dbde`; nothing documents it.
- Plausible intents (*hypothesis*): a per-subclass opt-out, and reuse under `@RepeatedTest`.
- Neither needs the wrappers. A subclass can opt out with `@Disabled override fun x() = super.x()`.
- With `@Test` on the base, the stress class would also run the 8 base tests once when enabled (a few seconds).

### Options
- **(a) `@Test` on the base methods, delete the 16 wrappers.** ~15 min, 3 files. Optionally keep `open` for opt-out.
- **(b) Keep the wrappers and add a reflection guard test.** It fails if a concrete subclass doesn't re-declare every
  base method. ~30 min, and the noise stays.

**Recommendation:** (a).

## TEST-03

### Requirements
| # | Requirement | Tier | Citation (spec `v1.0.1`) |
|---|---|---|---|
| R1 | SubscribeToTask returns a `Task` as the first event | MUST, all bindings | `docs/specification.md:311` (§3.1.6) |
| R2 | `historyLength` N: the server MUST NOT return more than N messages and MAY return fewer. 0 = no messages, unset = no client limit | MUST (≤ N) | `specification/a2a.proto:150-154` (SendMessageConfiguration), `:667-671` (GetTaskRequest) |
| R3 | 0 means the `history` field SHOULD be omitted; > 0 means at most N recent messages | SHOULD / restates R2 | `docs/specification.md:465-471` (§3.2.4) |
| — | SubscribeToTaskRequest has no `historyLength` | n/a | `a2a.proto:748-754` |

All are relevant to JSON-RPC. Note that R2 permits fewer messages. A portable assertion is `(history?.size ?: 0) <= N`.
`shouldHaveSize 1` is valid only as a fixture-specific expectation, because both fixtures store at least one message.

### Missing assertions and predicted results
| Assertion | Python 1.3.0 | Koog server today |
|---|---|---|
| `test subscribe to task`: `events.first()` is a `Task` (R1) | Pass: `default_request_handler.py:657-659` yields the stored task first | Pass. Asserted only in the Koog-only test `A2AServerJsonRpcIntegrationTest.kt:138-142` |
| `test get task`: `historyLength=1` gives ≤ 1 message (R2); currently sent at `:213-216` but unchecked | Pass: `:185-192` `apply_history_length` | Pass: `InMemoryTaskStorage.kt:38`. Offline coverage exists in `A2AServerTasksTest.kt:62-66` |
| GetTask `historyLength=0` gives `history.isNullOrEmpty()` (R2/R3) | Pass: `ClearField('history')` (`utils/task.py:55-60`); empty repeated fields are omitted on the wire | Pass: `TaskProjection.kt:35-38` gives `null` |
| Blocking SendMessage with `configuration.historyLength=1` gives ≤ 1 (R2) | Pass: `:459-462` | Pass: `A2AServer.kt:631`. Offline coverage in `A2AServerSendMessageTest.kt:980-998` |
| Streaming `"do task"` with `historyLength=0`: `events[0].history.isNullOrEmpty()` | Pass: every streamed `Task` is projected (`:496-498`) | **Fail (item #7, SRV-API-01, still unfixed).** Only the snapshot of an **existing** task is projected (`TurnManager.kt:521-523`, `A2AServer.kt:644-646`). The agent's `Task` for a new task goes out with the user message added (`TurnEventProcessor.kt:139-141`) |

- The review's repro (`d487f7b98`) confirmed the first two rows on both servers.
- The Koog projection code has changed since (`86e3b9639`, `f9f9e85d6`, `fb323b74d`), but the paths cited above still
  apply the limit.
- Re-run before relying on these predictions.

### Options
- **(a) Add the four passing assertions now.** Use `≤ N` or `isNullOrEmpty` so they stay generic. ~20 min, 1 file.
  Add the streamed `historyLength` assertion together with the item #7 fix.
- **(b) Same as (a), plus the streamed assertion now.** Disable it in the Koog subclass with a reason that names
  item #7. This needs the per-subclass opt-out from TEST-02 (a).

**Recommendation:** (a). Put the streamed check in the item #7 fix as its regression test, so the shared suite never
carries a known-red Koog test.

## Open questions
1. Should the shared suite stay an internal interop test (do TEST-01 (b) and TEST-07), or become a reusable
   conformance kit for Koog-based servers (do TEST-01 (c))?
2. Is it acceptable to mount the fixture routes after binding to port 0, so the card URL is true? Or should the card
   comparison just exclude `supportedInterfaces`?
3. When `@Test` moves to the base, should the stress class also run the 8 base tests once, or stop extending the
   protocol base?
4. Adjacent: `a2a-server/build.gradle.kts:27` puts `a2a-test` on commonTest, where nothing uses it. This belongs to
   TEST-07's module cleanup.
