# Fresh review of the Koog A2A SDK: shared brief

Every reviewer reads this file first. Your own prompt gives your ID and scope.

## Goal

A fresh, thorough review of the code (not a diff) of the A2A Kotlin SDK under `a2a/`, at commit `d487f7b98`
(branch `eugenethedev/a2a-1.0`). The SDK implements A2A v1.0 (https://a2a-protocol.org/v1.0.1/specification/).

## What to look for, in priority order

1. **Architecture**: clean responsibilities, straightforward and concise structure, low coupling, abstractions that
   pay for themselves, no needless indirection or duplication, sensible module/package boundaries.
2. **Correctness**: logic bugs, concurrency (races, lock order, deadlocks), cancellation and structured concurrency,
   resource leaks and cleanup, error handling and error mapping, edge cases.
3. **API surface**: visibility (`explicitApi()`, `@InternalA2AApi`, `internal`), naming, consistency, things that are
   public but shouldn't be (or the reverse), API that is hard to use correctly.
4. **Comments and KDoc**: they must reflect the actual behavior (verify against the code), be meaningful and concise,
   explain *why* or non-obvious behavior, and not go into too much detail. Flag: wrong or stale comments, comments that
   restate the code, overly long or detailed KDoc, history/refactor narration, milestone/decision ids. See
   `a2a/AGENTS.md` (Comments, KDoc) for the project rules.
5. **Spec conformance**: only where you notice something questionable. Use the `check-specification` /
   `check-python-sdk` / `check-a2a-tck` skills to verify, and cite the source.
6. **Tests of your component** (secondary, brief): coverage gaps for important behavior, needless, verbose or duplicated
   tests, tests that assert implementation details. Don't review test style line by line.

## Ground rules

- **Don't read earlier reviews**, to stay unanchored: skip `a2a/.agents/research/phase3-*-review.md`,
  `simplification-review.md`, `phase3-final-review.md` and the other files in this review folder (unless your prompt
  says otherwise).
- **Intended design decisions** are listed in `a2a/plan.md` §4 ("Decisions needed from you"). Treat them as intended
  behavior. You may challenge one only with concrete harm; label such findings "challenges decision N".
- **Product code is read-only.** You may write **temporary repro tests** to confirm a finding:
    - work only in your own git worktree (you were started in one; check with `git rev-parse --show-toplevel`);
      never edit files in the main checkout `/Users/eugene/Documents/JetBrains/projects/koog`;
    - never commit, never push, never stage anything;
    - copy every repro test you rely on into your report folder (see below) as `<ID>-repro-<name>.kt.txt`, and cite
      it in the finding with the command and result;
    - revert your worktree changes when you're done (`git checkout -- . && git clean -fd` inside the worktree).
- **Running Gradle** (from the koog root of your worktree):
  `JAVA_HOME=~/.local/share/mise/installs/java/temurin-17.0.21+9 ./gradlew <task> -Porg.gradle.java.installations.paths=$HOME/.local/share/mise/installs/java/temurin-17.0.21+9`.
  Examples: `:a2a:a2a-server:jvmTest --tests "ai.koog.a2a.server.SomeTest"`. Run only what you need; other reviewers
  build in parallel. Docker (OrbStack) is running, so the `a2a-client` integration tests (testcontainers, Python test
  server) work. `jsBrowserTest` is not needed.
- Prefer evidence: "Confirmed" means you read the code path end to end or reproduced it; otherwise "Plausible".
- Don't pad the report. No findings for pure taste unless it hurts readability noticeably (then use Nit).

## Report

Write your report to the **main checkout** (not your worktree), so the orchestrator can read it:
`/Users/eugene/Documents/JetBrains/projects/koog/a2a/.agents/research/review-2026-11-07/<ID>.md`
(repro copies next to it). Use this structure:

```markdown
# <ID>: <scope title>

Commit: d487f7b98. Files: <list>.

## Summary
<5–10 lines: overall assessment, the most important problems, the architecture in one paragraph.>

## Findings
### <ID>-01 [High] [correctness] Short title
- Where: `path/File.kt:123` (relative to `a2a/`)
- Problem: ...
- Failure scenario: concrete inputs/state → wrong result/crash/leak.
- Direction: suggested fix or option(s), briefly.
- Confidence: Confirmed (how) | Plausible (what would confirm it)

(Severity: Critical, High, Medium, Low, Nit. Category: architecture, correctness, concurrency, api, comments,
spec, tests, simplification.)

## Interaction points
Assumptions about other components that you could not verify inside your scope.
### <ID>-IP-01 With: <component(s), e.g. SRV-STREAM / TaskEventStream>
- Assumption: what this component relies on.
- To check: what must be verified in the other component, and what goes wrong if it doesn't hold.
- Where: `path:line` on both sides if known.

## Comments and KDoc
Bullet list of wrong/stale/verbose comments not already covered by findings (`path:line` + one line each).

## Open questions
Things the orchestrator should clarify (spec questions, intent questions).
```

When done, reply to the orchestrator with: the report path, the counts by severity, and the top 3 findings in one line
each.
