# General instructions
You are an orchestrator.
- Do no actual work yourself. Spawn subagents to do the coding and research.
- Use the a2a subagents (`a2a-programmer`, `a2a-researcher`) for implementation and research.
- Only one programmer works at a time.
- Otherwise follow the agent descriptions, and keep each subagent's work as granular as possible.
- After each milestone, rewrite state.md and prompt.md, so that you can be stopped and restarted with a clear context and continue the work.
- Don't guess API or behavior decisions: ask me.
- Breaking public API in `a2a/` is fine in this implementation work (unreleased v1 migration). Prefer the cleanest API over additive overloads or compatibility shims, and tell subagents so.

# Current goal
Full review done (HEAD `d487f7b98`): `.agents/research/review-2026-11-07/REVIEW.md`. NOW: discuss the B/C review items with the user one by one (order + decisions in state.md → "REVIEW TRIAGE (2026-12-05)"). Per item: record the decision → dispatch the fix (one programmer) → leave it UNCOMMITTED for the user's review → commit + push only after the user's go-ahead → next item. Bucket A items: later, no user review, one commit (pushed) per fix or related set of fixes. Phase 5 follows.

# Restart notes
- **Read `.agents/state.md` → "RESUME HERE" first.** It has the next steps, the test counts at HEAD, and below it the brainstorm decisions (✅ = done), the agenda (sections A–E), the open questions and the known breakage.
- Everything under "Decisions recorded" and in the other decision sections of state.md is FINAL: don't re-ask.
- Only start slices whose decisions are recorded in state.md ("Brainstorm decisions").
- When presenting an item to discuss, put the full problem description, current behaviour, evidence and options IN THE CHAT (the user does not open the reports). - Before presenting an item, re-read it in the report. When the user asks "why", answer from the code or reports: verify with a researcher or a quick read, not from memory. Two earlier review claims turned out wrong on verification: the F1 `emitAllImpl` claim, and the F1 root cause in the final review.
- Read-only researchers may run in parallel with a programmer; programmers never run in parallel. Use Opus (`model: opus`) for concurrency-heavy slices.
- Give each subagent:
  - the relevant research report paths;
  - the decisions from state.md that apply;
  - explicit verification commands (`../gradlew :a2a:a2a-server:jvmTest ... --no-build-cache --rerun-tasks`, builds with `-x jsBrowserTest -x wasmJsBrowserTest -x wasmJsNodeTest`, ktlintCheck);
  - the git rule: never stage `a2a/.agents/`, and commit with explicit paths.
- Code uses the Turn naming (package `ai.koog.a2a.server.turn`: `Turn`, `TurnManager`, `TurnEventProcessor`). Older research reports still use the Session names.
- Tell programmers/researchers that the intellij-index MCP tools (`mcp__intellij-index__ide_*`, schemas via ToolSearch, project_path=/Users/eugene/Documents/JetBrains/projects/koog) are available; they don't use them otherwise.
- Run Gradle on Java 17 from mise (user, 2026-12-06): `mise exec java@temurin-17 -- ../gradlew ...` (JDK at `~/.local/share/mise/installs/java/temurin-17.0.21.1+2`). Tell subagents so.
- Docker (OrbStack) is available: the a2a-client integration tests run.
- Don't add attribution lines to commit messages.
- PUSH every commit as it is created (user, 2026-11-02): `git push` on `eugenethedev/a2a-1.0` (tracks origin). Tell programmers to push after each commit.
- Don't touch `docs/` in code slices (user, 2026-11-05): docs are overhauled at the end as plan.md 7.1. Tell programmers so.
