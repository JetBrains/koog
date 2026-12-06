# Phase 3 brief: verification and clarification

Read `BRIEF.md` and `BRIEF-PHASE2.md` first; they apply, with these changes.

## What Phase 3 is

Phase 1 (component reports) and Phase 2 (`INT-*.md`) are done. Phase 3 settles what is still uncertain: spec claims
that were cited from a non-release checkout, and findings whose fix directions conflict or are unvalidated. Your prompt
names your questions. Answer each one with a clear verdict and evidence.

## Changes to the rules

- **Spec text:** use the exported release files in this folder: `spec-v1.0.1/specification.md` and
  `spec-v1.0.1/a2a.proto` (exported with `git show v1.0.1:...`). `spec-v1.0.1/branch-vs-v1.0.1.diff` shows how the
  local checkout's branch differs. Cite section numbers and quote the sentence.
- **Prototype fixes are allowed** in your own worktree: you may temporarily edit product code there to check that a fix
  direction works (tests green, repro fixed). Revert everything afterwards. Copy the essential diff into your report
  folder as `<ID>-prototype-<name>.diff.txt`. Never commit, stage, push, or touch the main checkout's product code.
- If a repro needs extra test dependencies, add them temporarily in your worktree and say so in the report.

## Report

`<ID>.md`, with this structure:

```markdown
# <ID>: <title>

Commit: d487f7b98.

## Verdicts
| Question / finding | Verdict | Evidence (one line) |
|---|---|---|

## Details
### <question or finding id>
...

## Recommended fix directions
For each settled problem: the recommended direction, what it costs, what it changes in behavior, and what it rules out.

## Remaining open questions for the user
Only decisions that are genuinely the user's (design/policy), each with options and your recommendation.
```
