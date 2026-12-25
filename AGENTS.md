# KnockKnock workspace rules

## Canonical paths

- Canonical repository checkout: `/Users/jackchen/Codex/敲敲开发 workplace/rhodeslink_ios`
- Active Codex worktree: `/Users/jackchen/.codex/worktrees/persona-editor-access/rhodeslink_ios`
- The former `/Users/jackchen/Hermes/敲敲开发 workplace/rhodeslink_ios` path is retired. Do not create, select, or write there.

## Shared-agent write safety

- Codex and Antigravity share the active worktree. Before editing, run `pwd`, `git worktree list`, and `git status --short`.
- Keep the `.git` pointer and worktree metadata owned by the current macOS user. Do not replace the worktree, run `chmod -R`, `chown`, `git reset --hard`, or delete lock files to work around an access error.
- If a file is not writable, first verify that the path is the active worktree and that its owner is the current user. A stale path or broken `.git` pointer must be repaired at the worktree/config level, not by copying the repository over the existing checkout.
- Preserve other agents' uncommitted files. Do not clean, stash, or overwrite them without explicit authorization.
- Build and test artifacts belong under the active worktree or `/private/tmp`; do not put generated files into the canonical source tree unless the task explicitly requires it.
