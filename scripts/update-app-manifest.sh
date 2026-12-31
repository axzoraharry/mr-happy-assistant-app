#!/bin/bash
# update-app-manifest.sh <public-https-base-url>
# Points the Mr Happy Assistant Android app's OTA manifest (latest.json in
# axzoraharry/mr-happy-assistant-app) at a new HTTPS server address, e.g. after a tunnel restarts.
# Installed apps pick it up on next launch / return to the app (GitHub raw can cache ~5 min).
#
# Environment overrides:
#   MRHAPPY_REPO_DIR   Path to repo checkout (default: parent dir of this script)
#   MRHAPPY_REPO       GitHub owner/repo (default: axzoraharry/mr-happy-assistant-app)
#   MRHAPPY_LOG_DIR    Directory for lock file (default: /workspace/mr-happy-logs)
set -euo pipefail

U="${1:?usage: update-app-manifest.sh https://host[/ultron]}"
case "$U" in
  https://*) ;;
  *) echo "ERROR: server URL must start with https:// (got: $U)" >&2; exit 2 ;;
esac
case "$U" in */ultron|*/ultron/) ;; *) U="${U%/}/ultron" ;; esac

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="${MRHAPPY_REPO_DIR:-$(cd "$SCRIPT_DIR/.." && pwd)}"
REPO="${MRHAPPY_REPO:-axzoraharry/mr-happy-assistant-app}"
LOG_DIR="${MRHAPPY_LOG_DIR:-/workspace/mr-happy-logs}"

if [ "${MRHAPPY_KEEP_GH_TOKEN:-0}" != "1" ]; then
  unset GITHUB_TOKEN GH_TOKEN
fi

mkdir -p "$LOG_DIR"
exec 9>"$LOG_DIR/.release-apk.lock"
flock -w 300 9
cd "$REPO_DIR"

# Tolerate local edits (e.g. an app change in progress): stash them around the rebase.
STASHED=0
if ! git diff --quiet || ! git diff --cached --quiet; then
  git stash push -q && STASHED=1
fi
git pull -q --rebase origin main || true
if [ "$STASHED" = 1 ]; then
  git stash pop -q || echo "WARN: could not restore stashed local edits" >&2
fi

CUR=$(jq -r '.serverUrl // ""' latest.json)
if [ "$CUR" = "$U" ]; then
  echo "app manifest already points at $U"
  exit 0
fi

jq --arg u "$U" '.serverUrl=$u' latest.json > latest.json.tmp && mv latest.json.tmp latest.json
git add latest.json
git commit -qm "Point app at $U"
git push -q origin main

TAG=$(gh release view --repo "$REPO" --json tagName -q .tagName 2>/dev/null || true)
if [ -n "$TAG" ]; then
  gh release upload "$TAG" latest.json --repo "$REPO" --clobber >/dev/null || true
fi
echo "app manifest serverUrl: $CUR -> $U"
