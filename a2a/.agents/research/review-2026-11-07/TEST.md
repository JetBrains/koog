# TEST: shared protocol test suite (`a2a-test`) and the TCK SUT (`test-tck`)

Commit: d487f7b98. Files: `a2a-test/build.gradle.kts`, `a2a-test/Module.md`,
`a2a-test/src/commonMain/kotlin/ai/koog/a2a/test/Stub.kt`,
`a2a-test/src/jvmMain/kotlin/ai/koog/a2a/test/BaseA2AProtocolTest.kt`,
`test-tck/a2a-test-server-tck/{build.gradle.kts,Module.md,src/main/kotlin/ai/koog/a2a/test/tck/{Main,TckAgentExecutor}.kt,src/main/resources/logback.xml}`,
`test-tck/{README.md,run_sut.sh,run_tck.sh,setup_tck.sh,.gitignore}`. Also read the consumers:
`a2a-client/src/jvmTest/.../A2AClientJsonRpcIntegrationTest.kt`, `a2a-server/src/jvmTest/.../jsonrpc/{BaseA2AServerJsonRpcTest,A2AServerJsonRpcIntegrationTest,StressA2AServerJsonRpcIntegrationTest}.kt`,
`a2a-server/src/jvmTest/.../TestAgentExecutor.kt`, and `.github/workflows/a2a-tck-test.yml`.

Upstream checked: A2A spec `v1.0.1` (repo HEAD `9fff3e0`); a2a-python `v1.3.0` (the version pinned by
`test-python-a2a-server/pyproject.toml:7`; repo HEAD `28f8a62`); a2a-tck at the SUT's pin `d4d6fae` (repo HEAD `104a7b4`,
2 commits ahead).

## Summary

Both components work: the shared suite passes against the Kotlin server (12/12) and the Python 1.3.0 test server
(8/8), and the TCK SUT is a small, readable executor that uses the SDK the way a user would (an `AgentExecutor`, an
`A2AServer` and `HttpJSONRPCServerTransport.start`). The main problem is what `BaseA2AProtocolTest` really is. The KDoc
calls it a "transport-agnostic A2A protocol compliance" suite. In fact it is a scenario contract between two specific
fixture agents (the Python `HelloWorldAgentExecutor` and the Kotlin `TestAgentExecutor`). It hard-codes the Python
server's extended card, trigger phrases and reply texts, so the Kotlin server fixture has to copy the Python card
exactly, including a fake interface URL. It also leaves out cheap protocol assertions that both servers already pass
(verified with a repro). The JUnit wiring has every subclass re-declare every test, so a new base test silently runs
nowhere. The `a2a-test` module is a KMP module with JS and serialization setup that it doesn't use. The TCK SUT
differs from the TCK's scenario files in three places that no test at the pin checks. The TCK pin also predates the
TCK's "align A2A 1.0.1 conformance checks" commit, and the TCK CI job is disabled, so right now nothing runs the SUT.

Architecture in one paragraph: `a2a-test` is a JVM test fixture that holds one abstract class with eight `open`
scenario methods. Each method drives an `A2AClient`. Two concrete classes subclass it. The client one runs the client
plus the JSON-RPC client transport against the Python server in Docker. The server one runs the Koog client against
`A2AServer` + `HttpJSONRPCServerTransport` + `TestAgentExecutor`. So the suite is really a client/server interop
suite, and its "spec" is the behavior of the two fixture agents. The TCK SUT is a standalone JVM `application`
(`Main.kt` plus `TckAgentExecutor`) on port 9999 that selects its behavior by the `messageId` prefix. The shell
scripts clone the pinned TCK, run the SUT through Gradle and run `run_tck.py` through `uv`.

## Findings

### TEST-01 [Medium] [architecture] The "protocol compliance" suite is a fixture-specific scenario contract
- Where: `a2a-test/src/jvmMain/kotlin/ai/koog/a2a/test/BaseA2AProtocolTest.kt:45-52` (KDoc), `:63-119` (hard-coded
  extended card), `:121-399` (trigger phrases and reply texts); `a2a-server/src/jvmTest/kotlin/ai/koog/a2a/server/jsonrpc/BaseA2AServerJsonRpcTest.kt:107-149`.
- Problem: the KDoc says "transport-agnostic A2A protocol compliance tests … run the same test suite against different
  A2A implementations". The assertions, though, encode one agent's behavior. They check the exact extended
  `AgentCard` (name "Hello World Agent - Extended Edition", version "1.0.1", two skills, interface URL
  `http://localhost:9999/`), the triggers ("hello world", "do task", "do cancelable task", "do long-running task"), the
  reply texts ("Working on task", "Still working…", "Task canceled"), exactly 3 streaming events, and a fixed
  `contextId`. To pass, the Kotlin server fixture has to copy the Python fixture field by field. It even advertises
  `AgentInterface(url = "http://localhost:9999/")` (`BaseA2AServerJsonRpcTest.kt:112`) while it serves on a random port
  under `/a2a` (`:42-43`). That only works because the tests build the client with an explicit transport. Any further
  implementation (CLAUDE.md lists REST transports as planned) would have to reimplement the Python
  `HelloWorldAgentExecutor` and its card. Nothing documents the trigger → expected-events contract. It lives in three
  places: the Python `agent_executor.py`, the Kotlin `TestAgentExecutor.kt` and the assertions.
- Failure scenario: someone changes `TestAgentExecutor` or the server fixture card, or gives the server fixture a
  truthful interface URL, and the shared test fails with no hint that the expected values come from the Python
  container. Someone adds a REST subclass, and they have to copy a Python fixture they can't see from the suite.
- Direction: rename and re-document it honestly, for example "interop scenarios for the hello-world fixture agent".
  List the scenario contract (trigger → events) in the KDoc and point to both fixtures. Make the fixture-specific
  expectations abstract members, at least `expectedExtendedAgentCard`, so the server fixture can advertise its real
  URL. Optionally move the protocol-level assertions (first subscribe event is a `Task`, `historyLength`, error
  codes) into helpers that don't depend on reply texts.
- Confidence: Confirmed (read both subclasses, both fixtures, and ran both suites).

### TEST-02 [Low] [tests] New base tests silently run nowhere: every subclass re-declares every test
- Where: `BaseA2AProtocolTest.kt:63,121,142,201,231,261,294,344` (methods are `open fun`, no `@Test`);
  `A2AClientJsonRpcIntegrationTest.kt:69-99`; `A2AServerJsonRpcIntegrationTest.kt:79-109`.
- Problem: the base methods carry no test annotation. Each concrete class has to override all eight with
  `@Test override fun x() = super.x()`. That is 32 lines of boilerplate per subclass, and a test added to the base runs
  only if someone remembers to add the override to every subclass. Nothing fails if they forget. The likely reason is
  that `StressA2AServerJsonRpcIntegrationTest` reuses the base methods under `@RepeatedTest` (`:33-41`), but that class
  is `@Disabled` (`:19`).
- Failure scenario: add `test get task not found` to the base suite and it never runs, in either the client or the
  server suite. CI stays green.
- Direction: annotate the base methods with JUnit 5 `@org.junit.jupiter.api.Test`. The base is JVM-only, and JUnit 5
  discovers inherited test methods. Then drop the overrides. The stress class can keep its `@RepeatedTest` wrappers and
  accept that the base tests also run there once.
- Confidence: Confirmed (code reading). Every subclass overrides exactly the eight current methods.

### TEST-03 [Low] [tests] Protocol MUSTs that both servers satisfy are not asserted by the shared suite
- Where: `BaseA2AProtocolTest.kt:294-342` (`test subscribe to task`), `:201-229` (`test get task`).
- Problem: the shared suite is the one place where the Koog client is checked against both the reference server and the
  Koog server, yet it skips the protocol-level properties those scenarios exist for:
  - SubscribeToTask "MUST return a `Task` object as the first event in the stream" (spec v1.0.1 §3.1.6,
    `docs/specification.md:311`). The base test only checks that the events share `taskId`/`contextId`. Python
    1.3.0 yields the task first (`a2a-python@v1.3.0 src/a2a/server/request_handlers/default_request_handler.py:657`).
    Only the Kotlin-only test `A2AServerJsonRpcIntegrationTest.kt:134-138` asserts it.
  - `test get task` sends `historyLength = 1` (`:215-218`) but never checks `history`, so it doesn't test the
    history projection over the wire, the one non-trivial GetTask parameter.
- Failure scenario: a regression that drops the subscribe snapshot or ignores `historyLength` in the Koog server or
  in the client's request serialization passes the shared suite.
- Direction: add `events.first().shouldBeInstanceOf<Task>()` and `task.history.shouldNotBeNull() shouldHaveSize 1`.
- Confidence: Confirmed. Repro `TEST-repro-base-suite-assertions.kt.txt` (hunks marked REPRO TEST-02 and TEST-03)
  added both assertions. Command: `./gradlew :a2a:a2a-server:jvmTest --tests "ai.koog.a2a.server.jsonrpc.A2AServerJsonRpcIntegrationTest" :a2a:a2a-client:jvmTest --tests "ai.koog.a2a.client.A2AClientJsonRpcIntegrationTest"`.
  Both assertions pass on the Kotlin and on the Python server.

### TEST-04 [Low] [tests] No error-path interop with the reference server beyond one case
- Where: `BaseA2AProtocolTest.kt:396-398` is the only error assertion.
- Problem: the wire-level error mapping between the Python server and the Koog client is checked only for
  "push config not found → `A2ATaskNotFoundException`". That expectation is correct (spec §3.1.8: `TaskNotFoundError`
  "The push notification configuration does not exist", `docs/specification.md:356`). The other common errors are
  not checked against the reference: GetTask/CancelTask on an unknown id (-32001), CancelTask on a completed task
  (-32002), SubscribeToTask on a terminal task (`UnsupportedOperationError`, §9.4.6/§10.4.6,
  `docs/specification.md:2391,2609`). `a2a-core/src/commonTest/.../ExceptionsTest.kt` tests the code → exception
  mapping only offline. The fixtures already provide the needed states ("do task" completes a task).
- Failure scenario: the Python server returns a code or `data` shape that the client maps to a generic `A2AException`.
  No test notices.
- Direction: add 2–3 short error scenarios to the base suite. They hold for both servers.
- Confidence: Plausible for the risk; confirmed that the coverage is missing (grep of client and server tests).

### TEST-05 [Low] [spec] TCK SUT scenarios diverge from the TCK's scenario definitions (currently untested)
- Where: `test-tck/a2a-test-server-tck/src/main/kotlin/ai/koog/a2a/test/tck/TckAgentExecutor.kt:119,123-131`;
  `test-tck/README.md:48,52`.
- Problem: compared with `a2a-tck@d4d6fae scenarios/streaming.feature` and `scenarios/core_operations.feature` (and the
  generated reference SUT `sut/a2a-python/sut_agent.py`):
  - `tck-stream-artifact-file` streams `TextPart("Generated text content")`. The feature says "stream an artifact
    with a file part named "output.txt" with media type "text/plain"", and the reference sends
    `Part(raw=b'tck', filename='output.txt', media_type='text/plain')`.
  - `tck-stream-001`, `-003`, `-ordering-001` and `-artifact-text` all send "Generated text content". The feature texts
    are "Stream hello from TCK", "Stream task lifecycle", "Ordered output" and "Streamed text content".
  - `tck-reject-task` moves the task to `REJECTED`. The feature says "reject with error "rejected"", and the reference
    raises `A2AError('rejected')`. Koog's choice is arguably more meaningful, but it is a different behavior.
  At the pin, no compatibility test uses these prefixes. `git grep` finds them only in codegen unit tests and in
  `sample_input` user texts, so nothing fails today. The README table hides the differences ("artifact" for every
  streaming row).
- Failure scenario: a TCK bump adds a test for `tck-stream-artifact-file` (file part expected) and it fails. That
  looks like an SDK conformance bug, but it is a SUT bug.
- Direction: send a `FileBytesPart` for `STREAM_ARTIFACT_FILE`, use the feature texts, and either mirror the reject
  behavior or document the deliberate difference in the README.
- Confidence: Confirmed (compared code with the feature files and the reference SUT at the pin).

### TEST-06 [Low] [tests] TCK pin predates the TCK's v1.0.1 alignment; the TCK CI job is disabled
- Where: `test-tck/setup_tck.sh:9` (`COMMIT_HASH=d4d6fae…  # A2A version 1.0.x`); `.github/workflows/a2a-tck-test.yml:22`
  (`if: false # TODO re-enable after 1.0 is done`), `:46-48` (Python 3.12).
- Problem: the SDK targets spec v1.0.1. The commit right after the pin, `70f6f73` "fix: align A2A 1.0.1 conformance
  checks and reporting (#258)", says the pinned TCK vendors the v1.0.0 text and has "stale binding assumptions [that]
  reject conforming v1.0.1 errors while accepting incorrect error identities". It changes `binding_jsonrpc.py`,
  `base.py` and the other requirement files. TCK HEAD (`104a7b4`) also needs Python ≥3.15, which the CI pins to 3.12
  (uv may provision its own interpreter). The CI job is disabled, so nothing builds-and-runs the SUT. Its
  compile is covered only by a full build.
- Failure scenario: TCK runs at the pin report false failures, or false passes, on JSON-RPC error identities, and
  someone "fixes" the SDK to match a stale TCK.
- Direction: bump the pin to `70f6f73` at least (or HEAD and raise the CI Python). Re-enable the job, or record why it
  stays off.
- Confidence: Confirmed for the pin and CI state. Plausible for the effect on Koog's results (needs a TCK run, which
  was not done).

### TEST-07 [Low] [simplification] `a2a-test` module setup doesn't match its content
- Where: `a2a-test/build.gradle.kts:1-36`, `a2a-test/src/commonMain/kotlin/ai/koog/a2a/test/Stub.kt:3-7`,
  `a2a-test/Module.md:3-4`; root `build.gradle.kts:350`.
- Problem: the only content is one JVM class used by two JVM test source sets, yet the module is a full KMP module.
  It has a `commonMain` `Stub` whose comment says it is "required for publishing iOS target", but the module is not
  published (no `publishToMaven()`, unlike the other a2a modules). It also has a `jsMain` dependency on `test-js`, the
  serialization plugin with no `@Serializable` code, and `kotlinx.coroutines.test` declared both `api` and
  `implementation` (`:19`, `:22`). `Module.md` promises "common test fixtures, utilities, and integration test
  support for both client and server", but the module has one abstract class. The root `listModules` task excludes
  `":a2a-test"` (`build.gradle.kts:350`), but the project path is `:a2a:a2a-test`, so the task lists the module as a
  beta product module.
- Direction: make it a JVM-only module (`ai.kotlin.jvm`) with `kotest`, `kotlin-test` and `coroutines-test`. Drop
  `Stub`, the JS deps and the serialization plugin. Fix `Module.md` and the `listModules` path.
- Confidence: Confirmed (build files, `rg publishToMaven a2a`).

### TEST-08 [Nit] [tests] Shared client state and slow fixture choice in the base suite
- Where: `BaseA2AProtocolTest.kt:63-119`, `:344-356`; `a2a-client/src/commonMain/kotlin/ai/koog/a2a/client/A2AClient.kt:72-74`.
- Problem: the subclasses use `PER_CLASS` with one `A2AClient`. `test get extended agent card` replaces the client's
  cached card (`_card.exchange(it)`), so the tests that run after it use a different card than the ones before it. This
  is harmless today because the capabilities are the same, but the result depends on test order. `test push
  notification configs` sends a blocking "do long-running task" (≈850 ms per run, from the test reports) but uses the
  task only as an id, so "do task" would do.
- Direction: use a fresh client in the extended-card test, or note the side effect. Use "do task" for the push test.
- Confidence: Confirmed (code reading, test timings).

### TEST-09 [Nit] [correctness] TCK SUT `Main` cleanup and configurability
- Where: `test-tck/a2a-test-server-tck/src/main/kotlin/ai/koog/a2a/test/tck/Main.kt:20,60,70-81`.
- Problem: the `HttpClient(CIO)` passed to `SimplePushNotificationSender` is never closed. The sender derives its own
  client with `baseHttpClient.config {}` and closes only that one (`a2a-server/.../SimplePushNotificationSender.kt:58,97-99`).
  The `finally` runs only after `start(wait = true)` returns, which doesn't happen on SIGTERM/Ctrl-C. The server is
  never shut down gracefully (decision 11's `shutdown(gracePeriod)`), which a real deployment would do. The port is
  hard-coded (`:20`), while the reference SUT reads `SUT_HOST`. None of this matters for a process-lifetime test
  server, but the SUT is the closest thing to a usage example of a standalone server.
- Direction: optional. Add a shutdown hook calling `a2aServer.shutdown(...)`, close the base client, and read the port
  from an env var.
- Confidence: Confirmed (code reading).

## Interaction points

### TEST-IP-01 With: SRV (A2AServer / TurnEventProcessor), message-only replies
- Assumption: a message-only reply may carry `taskId = context.taskId`, an id the server generated for a task that is
  never created. `TestAgentExecutor.kt:58` does this, and `TurnEventProcessor.sendMessage`
  (`a2a-server/.../turn/TurnEventProcessor.kt:103-118`) validates only `contextId`. My repro (hunk REPRO TEST-01,
  asserting `taskId shouldBe null`) failed on both servers: the Python 1.3.0 reply to "hello world" also has a
  non-null `taskId`. So this matches the reference and I don't report it as a finding.
- To check: whether the server should strip or validate `Message.taskId` on a message-only turn. A client that follows
  the id gets `TaskNotFoundError`. The TCK SUT avoids the question by omitting `taskId` (`TckAgentExecutor.kt:70-77`).

### TEST-IP-02 With: SRV / TRANSPORT-SERVER, agent card passed twice
- Assumption: the SUT and the server fixture pass the same card to `A2AServer(agentCard = …)` and to
  `HttpJSONRPCServerTransport.start(agentCard = …)` (`Main.kt:62-77`, `BaseA2AServerJsonRpcTest.kt:53-75`).
- To check: nothing ties the two together. If a user passes different cards, the served card and the card used for
  capability checks (`A2AServer.kt:598,1083-1092`) disagree silently. Should the transport serve `server.agentCard`
  by default?

### TEST-IP-03 With: SRV API surface, event construction helpers
- Assumption: agents build every `Task`, `TaskStatusUpdateEvent` and `Message` by hand, with ids, `contextId` and
  timestamps (`TckAgentExecutor.kt:173-215`, `TestAgentExecutor.kt:24-52`, which duplicate each other). The Python
  SDK provides `TaskUpdater` (`start_work`, `complete`, `add_artifact`, `requires_input`), and its TCK SUT is written
  with it.
- To check: whether a2a-server should offer a small updater on top of `TurnEventProcessor` and `RequestContext`. This
  is an API ergonomics question for the SRV reviewer; the SUT shows the boilerplate a user faces.

### TEST-IP-04 With: SRV turn handling, the SUT's "Task first only for new tasks"
- Assumption: `TckAgentExecutor.kt:83-85` sends a `Task` only when `context.task == null`. The KDoc of
  `TurnEventProcessor.sendTaskEvent` says a `Task` event for an existing task is ignored, so the guard is redundant
  but harmless.
- To check: that "ignored" really holds (no error, no duplicate snapshot on the stream) for a follow-up to an
  `INPUT_REQUIRED` task. The TCK's CORE-MULTI tests rely on this path.

## Comments and KDoc

- `a2a-test/.../BaseA2AProtocolTest.kt:45-52`: "transport-agnostic A2A protocol compliance tests" / "different A2A
  implementations" overclaims (see TEST-01). `@property client` documents a `protected abstract var`, and
  `testTimeout` has no doc.
- `a2a-test/src/commonMain/.../Stub.kt:4`: "required for publishing iOS target", but the module isn't published.
- `a2a-test/Module.md:3-4`: describes utilities and fixtures that don't exist.
- `A2AServerJsonRpcIntegrationTest.kt:111-115`: "wouldn't work with Python A2A SDK server, because their implementation
  has some problems" is vague and possibly stale for a2a-sdk 1.3.0. It should name the behavior and version, or be
  re-checked.
- `test-tck/README.md:4`: links the `latest` spec. The SDK targets v1.0.1 (`a2a/CLAUDE.md` links
  `v1.0.1/specification`).
- `test-tck/README.md:48`: the table row merges five prefixes as "`WORKING`, artifact, `COMPLETED`" and hides the
  file-vs-text difference (TEST-05).
- `test-tck/a2a-test-server-tck/.../Main.kt:59`: "-32003 unless it has both a config storage and a sender". It also
  requires `capabilities.pushNotifications` (`A2AServer.kt:1084`). Minor.
- `TckAgentExecutor.kt:49`: `STREAM_COMPLETE("tck-stream-002")` breaks the naming of its neighbours `STREAM_001` and
  `STREAM_003`.

## Open questions

- The TCK requirement CORE-STREAM-002 is titled "Message-only stream contains exactly one Message then closes"
  (`a2a-tck@d4d6fae tck/requirements/core_operations.py:151-172`), but the scenario for `tck-stream-002` (and both
  SUTs) completes a task. This is a TCK-internal inconsistency to keep in mind when reading its results.
- Should the TCK pin move to `70f6f73` or HEAD before the next TCK run (TEST-06)? HEAD needs Python ≥3.15.
- Is the shared suite meant to grow into a reusable conformance kit for third-party Koog-based servers (then TEST-01
  is the main work), or to stay an internal interop test (then rename it and make it a JVM test fixture, TEST-07)?
