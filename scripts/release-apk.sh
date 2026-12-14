#!/bin/bash
# release-apk.sh — build, sign and publish a new Mr Happy Assistant Android release (OTA).
#
# Usage:
#   release-apk.sh [--minor|--major] [--notes "What's new"] [--server-url https://.../ultron]
#   release-apk.sh --server-url https://.../ultron --manifest-only   # only point installed apps at a new server
#   release-apk.sh --dry-run                                        # bump + build + verify, publish nothing
#
# Default bump: versionCode + 1, versionName minor + 1 (1.0 -> 1.1).
# Signing key: /workspace/mr-happy-keys (never commit it; every update must use this same key).
set -euo pipefail

REPO_DIR=/workspace/mr-happy-assistant-app
REPO=axzoraharry/mr-happy-assistant-app
KEYS=/workspace/mr-happy-keys
OUT=/workspace/mr-happy-logs/apk
TOOLS=/workspace/tools/android
BT=$TOOLS/android-sdk/build-tools/34.0.0
export JAVA_HOME=$TOOLS/jdk17 ANDROID_HOME=$TOOLS/android-sdk
export GRADLE_USER_HOME=/workspace/ota-builder/gradle-home
export PATH=$JAVA_HOME/bin:$PATH
# The box env carries a stale GITHUB_TOKEN; gh/git must use the stored gh login.
unset GITHUB_TOKEN GH_TOKEN

BUMP=minor; NOTES=""; SERVER_URL=""; MANIFEST_ONLY=0; DRY=0
while [ $# -gt 0 ]; do
  case "$1" in
    --minor) BUMP=minor ;;
    --major) BUMP=major ;;
    --notes) NOTES="$2"; shift ;;
    --server-url) SERVER_URL="$2"; shift ;;
    --manifest-only) MANIFEST_ONLY=1 ;;
    --dry-run) DRY=1 ;;
    -h|--help) sed -n 2,11p "$0"; exit 0 ;;
    *) echo "unknown arg: $1"; exit 2 ;;
  esac
  shift
done

cd "$REPO_DIR"
git config user.name axzoraharry; git config user.email axzoraharry@users.noreply.github.com
exec 9>/workspace/mr-happy-logs/.release-apk.lock; flock -w 300 9

git pull -q --rebase origin main

publish_manifest() {  # commit + push latest.json, and refresh the asset on the latest release
  git add latest.json version.properties
  git diff --cached --quiet || git commit -qm "$1"
  git push -q origin main
  TAG=$(gh release view --repo "$REPO" --json tagName -q .tagName 2>/dev/null || true)
  if [ -n "$TAG" ]; then gh release upload "$TAG" latest.json --repo "$REPO" --clobber >/dev/null; fi
}

if [ -n "$SERVER_URL" ]; then
  case "$SERVER_URL" in http://*|https://*) ;; *) echo "server url must start with http(s)://"; exit 2 ;; esac
fi

if [ "$MANIFEST_ONLY" = 1 ]; then
  [ -n "$SERVER_URL" ] || { echo "--manifest-only needs --server-url"; exit 2; }
  jq --arg u "$SERVER_URL" '.serverUrl=$u' latest.json > latest.json.tmp && mv latest.json.tmp latest.json
  publish_manifest "Point app at $SERVER_URL"
  echo "manifest serverUrl -> $SERVER_URL"; jq -c . latest.json
  exit 0
fi

[ -f "$KEYS/keystore.properties" ] && [ -f "$KEYS/mrhappy-release.jks" ] || { echo "release key missing in $KEYS"; exit 1; }

OLD_CODE=$(sed -n 's/^versionCode=//p' version.properties)
OLD_NAME=$(sed -n 's/^versionName=//p' version.properties)
NEW_CODE=$((OLD_CODE + 1))
MAJ=${OLD_NAME%%.*}; MIN=${OLD_NAME#*.}; MIN=${MIN%%.*}
if [ "$BUMP" = major ]; then NEW_NAME="$((MAJ + 1)).0"; else NEW_NAME="$MAJ.$((MIN + 1))"; fi
printf 'versionCode=%s\nversionName=%s\n' "$NEW_CODE" "$NEW_NAME" > version.properties
echo "version $OLD_NAME ($OLD_CODE) -> $NEW_NAME ($NEW_CODE)"

restore_version() { printf 'versionCode=%s\nversionName=%s\n' "$OLD_CODE" "$OLD_NAME" > version.properties; }

CUR_SERVER=$(jq -r .serverUrl latest.json)
export MRHAPPY_SERVER_URL="${SERVER_URL:-$CUR_SERVER}"
export MRHAPPY_KEYS_DIR="$KEYS"
if ! ./gradlew :app:assembleRelease --no-daemon -q > /workspace/mr-happy-logs/apk-build.log 2>&1; then
  tail -30 /workspace/mr-happy-logs/apk-build.log; restore_version; echo "BUILD FAILED"; exit 1
fi
APK=app/build/outputs/apk/release/app-release.apk
BADGING=$($BT/aapt dump badging "$APK")
GOT_CODE=$(echo "$BADGING" | sed -n "s/^package: name='\([^']*\)' versionCode='\([0-9]*\)'.*/\2/p")
PKG=$(echo "$BADGING" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
LABEL=$(echo "$BADGING" | sed -n "s/^application-label:'\(.*\)'/\1/p")
if [ "$PKG" != com.axzora.mrhappy ] || [ "$GOT_CODE" != "$NEW_CODE" ] || [ "$LABEL" != "Mr Happy Assistant" ]; then
  restore_version; echo "APK check failed: pkg=$PKG code=$GOT_CODE label=$LABEL"; exit 1
fi
echo "$BADGING" | grep -q "RECORD_AUDIO" || { restore_version; echo "RECORD_AUDIO missing"; exit 1; }
$BT/apksigner verify "$APK" || { restore_version; echo "signature verify failed"; exit 1; }
CERT=$($BT/apksigner verify --print-certs "$APK" | sed -n 's/.*certificate SHA-256 digest: //p' | head -1)
echo "signed by cert sha256 $CERT"

mkdir -p "$OUT"
NAME="MrHappyAssistant-$NEW_NAME.apk"
cp "$APK" "$OUT/$NAME"
SHA=$(sha256sum "$OUT/$NAME" | cut -d' ' -f1)
TAG="v$NEW_NAME"
APK_URL="https://github.com/$REPO/releases/download/$TAG/$NAME"
[ -n "$NOTES" ] || NOTES="Mr Happy Assistant $NEW_NAME."

jq --argjson c "$NEW_CODE" --arg n "$NEW_NAME" --arg a "$APK_URL" --arg s "${SERVER_URL:-$CUR_SERVER}" \
   --arg notes "$NOTES" --arg sha "$SHA" \
   '.latestVersionCode=$c | .versionName=$n | .apkUrl=$a | .serverUrl=$s | .notes=$notes | .sha256=$sha' \
   latest.json > latest.json.tmp && mv latest.json.tmp latest.json

if [ "$DRY" = 1 ]; then
  echo "dry run: built $OUT/$NAME (sha256 $SHA); nothing published"
  git checkout -q -- latest.json; restore_version
  exit 0
fi

git add latest.json version.properties app
git commit -qm "Release $NEW_NAME (versionCode $NEW_CODE)"
git push -q origin main
gh release create "$TAG" "$OUT/$NAME" latest.json --repo "$REPO" --target main \
  --title "Mr Happy Assistant $NEW_NAME (versionCode $NEW_CODE)" --notes "$NOTES" >/dev/null
echo "published: $APK_URL"
echo "manifest:  https://raw.githubusercontent.com/$REPO/main/latest.json"
jq -c . latest.json
