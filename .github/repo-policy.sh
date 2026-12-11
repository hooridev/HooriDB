#!/usr/bin/env bash
# What the repository does not keep, checked in CI: plans, notes, reports or archives of work (git
# history is the archive), Markdown outside the files that are read, images outside the app's
# resources and the website, an AGENTS.md that grows past a router, and a line added to a
# SourceRules baseline, which only shrinks.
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

# A router to code and tests stays short; what a feature does is told by its code and tests.
if (($(wc -c < AGENTS.md) > 8192)); then
  problems+=("AGENTS.md: over 8 KiB; it routes to code, tests and checks and describes no features")
fi

# HEAD^1 is a pull request's base in its merge commit, and the previous commit of a push.
if git rev-parse -q --verify HEAD^1 >/dev/null; then
  while IFS= read -r line; do
    problems+=("source-rules-baseline.txt: '${line:1}' added; fix the finding instead")
  done < <(git diff HEAD^1 HEAD -- '*/source-rules-baseline.txt' | grep -E '^\+[^+]' || true)
fi

if ((${#problems[@]} > 0)); then
  printf '%s\n' "${problems[@]}" >&2
  exit 1
fi
