#!/usr/bin/env bash
# What the repository does not keep, checked in CI: plans, notes, reports or archives of work (git
# history is the archive), Markdown outside the files that are read, images outside the app's
# resources and the website, an AGENTS.md that grows past a router, a line added to a SourceRules
# baseline, which only shrinks, an added line with a home path, tracker link or secret, and a
# commit subject that is no Conventional Commit of at most 72 characters.
set -euo pipefail
cd "$(git rev-parse --show-toplevel)"
problems=()

while IFS= read -r file; do
  problems+=("$file: a folder of plans, notes, reports or archives; git history keeps such work")
done < <(git ls-files | grep -iE '(^|/)(plans?|notes|drafts|scratch|wip|todos?|reports?|summaries|archives?|archived)/' || true)

while IFS= read -r file; do
  problems+=("$file: Markdown outside README.md, AGENTS.md, the website's pages and the MCP skill")
done < <(git ls-files '*.md' '*.mdx' '*.mdc' '*.markdown' |
  grep -vE '^(README\.md|AGENTS\.md|docs/content/.+\.mdx|core/src/main/resources/dev/hoori/db/core/mcp/skills/.+\.md)$' || true)

while IFS= read -r file; do
  problems+=("$file: an image outside app/src/main/resources and docs/public, as a pull request's screenshot")
done < <(git ls-files '*.png' '*.jpg' '*.jpeg' '*.gif' '*.webp' '*.bmp' |
  grep -vE '^(app/src/main/resources|docs/public)/' || true)

# AGENTS.md stays minimal: a rule goes into a check, a test or a type, never into prose.
if (($(wc -c < AGENTS.md) > 8192)); then
  problems+=("AGENTS.md: over 8 KiB; code, tests and checks own what it would say")
fi

# HEAD^1 is a pull request's base in its merge commit, and the previous commit of a push.
if git rev-parse -q --verify HEAD^1 >/dev/null; then
  # Only a baseline that was there before: a new one holds what its new module's code holds.
  while IFS= read -r line; do
    problems+=("source-rules-baseline.txt: '${line:1}' added; fix the finding instead")
  done < <(git diff --diff-filter=M HEAD^1 HEAD -- '*/source-rules-baseline.txt' |
    grep -E '^\+[^+]' || true)

  # What a public repository keeps out: home and temp paths, private trackers, keys and tokens.
  while IFS= read -r line; do
    problems+=("added line keeps out of commits a path, tracker link or secret: ${line:0:120}")
  done < <(git diff HEAD^1 HEAD -- . ':!.github/repo-policy.sh' | grep -E '^\+[^+]' |
    grep -E '/home/[a-z]+/|/Users/[A-Za-z]+/|C:\\\\Users\\\\|/tmp/claude-|\.t3/worktrees|linear\.app/|\bRET-[0-9]+\b|-----BEGIN [A-Z ]*PRIVATE KEY|ghp_[A-Za-z0-9]{30,}|sk-ant-|AKIA[0-9A-Z]{16}' || true)
fi

# A pull request's merge commit has its head as HEAD^2: each commit's subject is a Conventional
# Commit of at most 72 characters.
if git rev-parse -q --verify HEAD^2 >/dev/null; then
  while IFS= read -r subject; do
    if ((${#subject} > 72)); then
      problems+=("commit '$subject': a subject of ${#subject} characters, at most 72")
    fi
    if ! grep -qE '^(build|chore|ci|docs|feat|fix|perf|refactor|revert|style|test)(\([a-z0-9-]+\))?!?: [^ ]' <<< "$subject"; then
      problems+=("commit '$subject': not a Conventional Commit, as feat(app): add the dialog")
    fi
  done < <(git log --no-merges --format=%s HEAD^1..HEAD^2)
fi

if ((${#problems[@]} > 0)); then
  printf '%s\n' "${problems[@]}" >&2
  exit 1
fi
