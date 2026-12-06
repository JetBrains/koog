# Phase 2 brief: integration reviews

Read `BRIEF.md` first; everything there applies, with these changes.

## What Phase 2 is

Phase 1 reviewed each component alone (reports `<ID>.md` in this folder) and recorded **interaction points** (IPs):
assumptions about other components that a single reviewer could not check. You verify a group of IPs across components,
reconcile overlapping findings, and look for problems that only appear when the components work together.

- You **may and should read** the Phase 1 reports named in your prompt (and any other report in this folder). Still
  don't read the older reviews listed in `BRIEF.md`.
- Treat Phase 1 findings as claims, not facts. If an IP or finding you touch turns out wrong, say so.

## Report

`INT-<NAME>.md`, same template as `BRIEF.md`, plus a section right after the Summary:

```markdown
## Interaction point verdicts
| IP | Verdict | Note |
|---|---|---|
| SRV-TURN-IP-02 | Holds / Broken → INT-X-03 / Partly → INT-X-04 / Unclear (why) | one line |
```

Every IP assigned to you gets a row. New findings use your ID (`INT-<NAME>-01`). When a finding merges or confirms
Phase 1 findings, list them: "Merges SRV-API-02, TR-JSONRPC-08".

## Practical notes

- **Report location:** writing to the main checkout path may be blocked by the worktree guard. Then write it to the same
  relative path inside your worktree (`<worktree>/a2a/.agents/research/review-2026-11-07/`) and give the path in your
  reply; the orchestrator copies it. Don't `git clean` the report folder away.
- **Commit:** check that your worktree is at `d487f7b98` (`git checkout --detach d487f7b98` if not).
- **Spec version:** the local spec checkout used by `check-specification` is on a feature branch and `git pull` may be
  blocked. Read the release text without checking anything out: `git -C <spec-repo> show v1.0.1:docs/specification.md`
  (and `v1.0.1:specification/a2a.proto`). If the tag is missing locally, say so and cite what you used.
