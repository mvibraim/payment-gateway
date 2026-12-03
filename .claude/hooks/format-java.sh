#!/usr/bin/env bash
# PostToolUse hook: format the Java file Claude Code just wrote or edited.
# Reads the hook JSON from stdin and runs Spotless on that one file only.
input=$(cat)
file=$(printf '%s' "$input" | grep -o '"file_path"[[:space:]]*:[[:space:]]*"[^"]*"' | head -n 1 | sed -e 's/^[^:]*:[[:space:]]*"//' -e 's/"$//' -e 's/\\\\/\\/g')

case "$file" in
  *.java) ;;
  *) exit 0 ;;
esac
[ -f "$file" ] || exit 0

cd "${CLAUDE_PROJECT_DIR:-.}" || exit 0
if ! out=$(./gradlew --quiet --console=plain spotlessApply "-PspotlessIdeHook=$file" 2>&1); then
  printf 'spotlessApply failed for %s:\n%s\n' "$file" "$out" >&2
  exit 2
fi
