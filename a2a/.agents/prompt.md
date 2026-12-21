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
Phases 1–7 are done and committed (see `a2a/plan.md`). NOW: prepare the PR of `eugenethedev/a2a-1.0` against `develop`.
The checklist and the open questions are in `.agents/state.md` → topmost "RESUME HERE (2026-12-21, PR PREP)". Ask the user the open
questions first; don't start the PR steps they gate. Per change: record the decision → dispatch (one programmer) → verify
yourself → present → commit + push only after the user's go-ahead (unless the user said to commit when done).

# Restart notes
- **Read `.agents/state.md` → "REVIEW TRIAGE" → the topmost "RESUME HERE" first.** It has the next steps, the test counts at HEAD, and below it the brainstorm decisions (✅ = done), the agenda (sections A–E), the open questions and the known breakage.
- Everything under "Decisions recorded" and in the other decision sections of state.md is FINAL: don't re-ask.
- Only start slices whose decisions are recorded in state.md ("Brainstorm decisions").
- When presenting an item to discuss, put the full problem description, current behaviour, evidence and options IN THE CHAT (the user does not open the reports). - Before presenting an item, re-read it in the report. When the user asks "why", answer from the code or reports: verify with a researcher or a quick read, not from memory. Two earlier review claims turned out wrong on verification: the F1 `emitAllImpl` claim, and the F1 root cause in the final review.
- Before presenting a review item, have a researcher re-verify it at HEAD and write `.agents/research/review-2026-11-07/ITEM<n>-verify.md` (code moved since the review; items #9 and #3 had corrections). Answer the user's follow-up "why/how" questions from the code (quick reads are fine), and re-check your own claims: an earlier claim (CancelTask from the agent's own `execute` deadlocks) was wrong.
- If the `a2a-researcher`/`a2a-programmer` agent types are missing (session started outside a2a/), use `general-purpose` agents whose prompt starts with "read and adopt the role in `a2a/.claude/agents/<name>.md`"; programmers: Sonnet unless concurrency-heavy, researchers: Opus.
- Read-only researchers may run in parallel with a programmer; programmers never run in parallel. Use Opus (`model: opus`) for concurrency-heavy slices.
- Give each subagent:
  - the relevant research report paths;
  - the decisions from state.md that apply;
  - explicit verification commands (`../gradlew :a2a:a2a-server:jvmTest ... --no-build-cache --rerun-tasks`, builds with `-x jsBrowserTest -x wasmJsBrowserTest -x wasmJsNodeTest`, ktlintCheck);
  - the git rule: never stage `a2a/.agents/` (the orchestrator commits it separately), and commit with explicit paths.
- Code uses the Turn naming (package `ai.koog.a2a.server.turn`: `Turn`, `TurnManager`, `TurnEventProcessor`). Older research reports still use the Session names.
- Tell programmers/researchers that the intellij-index MCP tools (`mcp__intellij-index__ide_*`, schemas via ToolSearch, project_path=/Users/eugene/Documents/JetBrains/projects/koog) are available; they don't use them otherwise.
- TCK run (orchestrator verifies after server/transport changes): see `.agents/research/review-2026-11-07/CORS-verify.md` for commands (test-tck/setup_tck.sh, run_sut.sh in background, wait for :9999 card, run_tck.sh --sut-host http://localhost:9999 --transport jsonrpc -v; kill :9999 after). Baseline: 100 passed, 165 skipped, 0 failed.
- Run Gradle on Java 17 from mise (user, 2026-12-06): `mise exec java@temurin-17 -- ../gradlew ...` (JDK at `~/.local/share/mise/installs/java/temurin-17.0.21.1+2`). Tell subagents so.
- Docker (OrbStack) is available, but `/var/run/docker.sock` is missing (2026-12-09), so Testcontainers SKIPS the 8 a2a-client integration tests silently. Run client tests with `DOCKER_HOST=unix:///Users/eugene/.orbstack/run/docker.sock TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock` and check 21 tests / 0 skipped. Tell subagents so.
- Don't add attribution lines to commit messages.
- Commit with explicit paths only (never `git add -A`/`.`); a ktlint pre-commit hook runs on the staged files.
- Before every chore commit run `git diff --cached --name-only` and make sure only `.agents/` paths are staged (subagents' `git mv` stages renames; one slipped into `475e3a64a`).
- `.agents/` (user, 2026-12-10): ALWAYS commit the orchestrator's working files under `.agents/` (state.md, prompt.md, research reports, drafts) whenever they change, as a SEPARATE `chore:` commit (e.g. `chore: update a2a orchestrator state`), pushed; never mixed with project changes. Exception: stable subagent definitions (`.claude/agents/`) or skill changes may go with the related work. Subagents still never stage `.agents/`: the orchestrator commits it.
- Re-run the affected module's jvmTest + ktlintCheck yourself before presenting a slice (the user trusts orchestrator-verified counts, not subagent claims).
- PUSH every commit as it is created (user, 2026-11-02): `git push` on `eugenethedev/a2a-1.0` (tracks origin). Tell programmers to push after each commit.
- Docs (Phase 7 done): code slices that change API/behaviour MUST now update `docs/docs/a2a/**` too (and the KDoc examples).
- Docs rule (user, 2026-12-21): EVERY Kotlin snippet in docs is Knit-compiled with its OWN `<!--- KNIT example-...-NN.kt -->` footer
  (hidden `<!--- INCLUDE ... -->` for imports/stubs; no accumulation into a later footer; no blocks dropped by `<!--- CLEAR -->`).
  Only Gradle dependency blocks are exempt (followed by `<!--- CLEAR -->`). Knit names: `knit.pattern` forbids digits in the name
  part; A2A prefix `example-agent-to-agent-<page>-NN`; 0.3 snippets use `...-legacy-...` (template `docs/knit.code.include` adds
  `@file:Suppress("DEPRECATION")`); a snippet that declares its own `@file:`/`package` uses an `...-own-package-...` name (template
  omits the package line). No fully-qualified-name workarounds in snippets. Verify: `mise exec java@temurin-17 -- ./gradlew
  :docs:knitAssemble` + audit `python3 /tmp/a2a-audit/audit.py` from `docs/` (may be gone after reboot: it classifies each ```kotlin
  block by the next directive: gradle→CLEAR / own KNIT footer / accumulated / dropped) + `docs/.venv/bin/mkdocs build -d
  /tmp/a2a-docs/site` from `docs/` (only unresolved `api:` link warnings are acceptable for A2A pages, D11).
- Docs decisions: don't guess anything affecting the docs' public shape, content or setup: ask the user.
- The ktlint pre-commit hook stashes and re-applies unstaged changes to tracked files: tell a running writer before you commit, or
  commit only when no subagent is editing. The hook sometimes fails transiently in Gradle (convention-plugin jar); just retry.
- zsh: don't put several paths into one `$VAR` for `git add` (no word splitting); list paths explicitly.
