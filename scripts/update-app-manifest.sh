#!/bin/bash
# update-app-manifest.sh <public-base-url>
# Points the Mr Happy Assistant Android app's OTA manifest (latest.json in
# axzoraharry/mr-happy-assistant-app) at a new server address, e.g. after the quick tunnel restarts.
# Installed apps pick it up on next launch / return to the app (GitHub raw can cache ~5 min).
set -euo pipefail
U="${1:?usage: update-app-manifest.sh https://host[/ultron]}"
case "$U" in */ultron|*/ultron/) ;; *) U="${U%/}/ultron" ;; esac
REPO_DIR=/workspace/mr-happy-assistant-app
unset GITHUB_TOKEN GH_TOKEN
exec 9>/workspace/mr-happy-logs/.release-apk.lock; flock -w 300 9
cd "$REPO_DIR"
# Tolerate local edits (e.g. an app change in progress): stash them around the rebase.
STASHED=0
if ! git diff --quiet || ! git diff --cached --quiet; then git stash push -q && STASHED=1; fi
git pull -q --rebase origin main || true
[ "$STASHED" = 1 ] && { git stash pop -q || echo "WARN: could not restore stashed local edits"; }
CUR=$(jq -r .serverUrl latest.json)
if [ "$CUR" = "$U" ]; then echo "app manifest already points at $U"; exit 0; fi
jq --arg u "$U" '.serverUrl=$u' latest.json > latest.json.tmp && mv latest.json.tmp latest.json
git add latest.json
git commit -qm "Point app at $U"
git push -q origin main
TAG=$(gh release view --repo axzoraharry/mr-happy-assistant-app --json tagName -q .tagName 2>/dev/null || true)
[ -n "$TAG" ] && gh release upload "$TAG" latest.json --repo axzoraharry/mr-happy-assistant-app --clobber >/dev/null || true
echo "app manifest serverUrl: $CUR -> $U"
