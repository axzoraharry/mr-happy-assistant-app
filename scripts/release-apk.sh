#!/bin/bash
# release-apk.sh — build, sign and publish a new Mr Happy Assistant Android release (OTA).
#
# Usage:
#   release-apk.sh [--minor|--major] [--notes "What's new"] [--server-url https://.../ultron]
#   release-apk.sh --server-url https://.../ultron --manifest-only   # only point installed apps at a new server
#   release-apk.sh --dry-run                                        # bump + build + verify, publish nothing
#
# Environment overrides:
#   MRHAPPY_REPO_DIR       Path to repo checkout (default: parent dir of this script)
#   MRHAPPY_REPO           GitHub owner/repo (default: axzoraharry/mr-happy-assistant-app)
#   MRHAPPY_KEYS_DIR       Directory holding keystore.properties + release keystore (default: /workspace/mr-happy-keys)
#   MRHAPPY_LOG_DIR        Directory for lock and build logs (default: /workspace/mr-happy-logs)
#   MRHAPPY_OUT_DIR        Output directory for built APKs (default: $MRHAPPY_LOG_DIR/apk)
#   ANDROID_HOME           Android SDK root (default: /workspace/tools/android/android-sdk)
#   MRHAPPY_BUILD_TOOLS    Android build-tools dir (default: $ANDROID_HOME/build-tools/34.0.0)
#   JAVA_HOME              JDK 17+ home (default: /workspace/tools/android/jdk17 if present)
#   GRADLE_USER_HOME       Gradle cache dir
#
# Default bump: versionCode + 1, versionName minor + 1 (1.0 -> 1.1).
# Signing key must stay off-repo; every OTA update must be signed by the same release key.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_DIR="${MRHAPPY_REPO_DIR:-$(cd "$SCRIPT_DIR/.." && pwd)}"
REPO="${MRHAPPY_REPO:-axzoraharry/mr-happy-assistant-app}"
KEYS="${MRHAPPY_KEYS_DIR:-/workspace/mr-happy-keys}"
LOG_DIR="${MRHAPPY_LOG_DIR:-/workspace/mr-happy-logs}"
OUT="${MRHAPPY_OUT_DIR:-$LOG_DIR/apk}"
TOOLS="${MRHAPPY_ANDROID_TOOLS:-/workspace/tools/android}"

export ANDROID_HOME="${ANDROID_HOME:-$TOOLS/android-sdk}"
if [ -z "${JAVA_HOME:-}" ] && [ -d "$TOOLS/jdk17" ]; then
  export JAVA_HOME="$TOOLS/jdk17"
fi
if [ -n "${JAVA_HOME:-}" ]; then
  export PATH="$JAVA_HOME/bin:$PATH"
fi
BT="${MRHAPPY_BUILD_TOOLS:-$ANDROID_HOME/build-tools/34.0.0}"
if [ -n "${MRHAPPY_GRADLE_HOME:-}" ]; then
  export GRADLE_USER_HOME="$MRHAPPY_GRADLE_HOME"
elif [ -z "${GRADLE_USER_HOME:-}" ] && [ -d "/workspace/ota-builder/gradle-home" ]; then
  export GRADLE_USER_HOME="/workspace/ota-builder/gradle-home"
fi

# The box env may carry a stale GITHUB_TOKEN; gh/git use stored gh auth unless overridden.
if [ "${MRHAPPY_KEEP_GH_TOKEN:-0}" != "1" ]; then
  unset GITHUB_TOKEN GH_TOKEN
fi

BUMP=minor; NOTES=""; SERVER_URL=""; MANIFEST_ONLY=0; DRY=0
while [ $# -gt 0 ]; do
  case "$1" in
    --minor) BUMP=minor ;;
    --major) BUMP=major ;;
    --notes) NOTES="${2:?--notes requires a value}"; shift ;;
    --server-url) SERVER_URL="${2:?--server-url requires a value}"; shift ;;
    --manifest-only) MANIFEST_ONLY=1 ;;
    --dry-run) DRY=1 ;;
    -h|--help) sed -n '2,22p' "$0"; exit 0 ;;
    *) echo "unknown arg: $1" >&2; exit 2 ;;
  esac
  shift
done

validate_https_url() {
  case "$1" in
    https://*) ;;
    *) echo "ERROR: URL must use https:// (got: $1)" >&2; exit 2 ;;
  esac
}

if [ -n "$SERVER_URL" ]; then
  validate_https_url "$SERVER_URL"
fi

mkdir -p "$LOG_DIR"
cd "$REPO_DIR"
git config user.name "${MRHAPPY_GIT_USER_NAME:-axzoraharry}"
git config user.email "${MRHAPPY_GIT_USER_EMAIL:-axzoraharry@users.noreply.github.com}"
exec 9>"$LOG_DIR/.release-apk.lock"
flock -w 300 9

git pull -q --rebase origin main

publish_manifest_only() {
  git add latest.json
  git diff --cached --quiet || git commit -qm "$1"
  git push -q origin main
  TAG=$(gh release view --repo "$REPO" --json tagName -q .tagName 2>/dev/null || true)
  if [ -n "$TAG" ]; then
    gh release upload "$TAG" latest.json --repo "$REPO" --clobber >/dev/null
  fi
}

if [ "$MANIFEST_ONLY" = 1 ]; then
  [ -n "$SERVER_URL" ] || { echo "ERROR: --manifest-only needs --server-url" >&2; exit 2; }
  jq --arg u "$SERVER_URL" '.serverUrl=$u' latest.json > latest.json.tmp && mv latest.json.tmp latest.json
  publish_manifest_only "Point app at $SERVER_URL"
  echo "manifest serverUrl -> $SERVER_URL"
  jq -c . latest.json
  exit 0
fi

[ -f "$KEYS/keystore.properties" ] || { echo "ERROR: keystore.properties missing in $KEYS" >&2; exit 1; }
STORE_FILE=$(sed -n 's/^storeFile=//p' "$KEYS/keystore.properties" | head -1)
[ -n "$STORE_FILE" ] && [ -f "$KEYS/$STORE_FILE" ] || { echo "ERROR: release keystore '$STORE_FILE' missing in $KEYS" >&2; exit 1; }

OLD_CODE=$(sed -n 's/^versionCode=//p' version.properties)
OLD_NAME=$(sed -n 's/^versionName=//p' version.properties)
CUR_LATEST_CODE=$(jq -r '.latestVersionCode // 0' latest.json)

case "$OLD_CODE" in ''|*[!0-9]*) echo "ERROR: invalid versionCode in version.properties: '$OLD_CODE'" >&2; exit 1 ;; esac
case "$CUR_LATEST_CODE" in ''|*[!0-9]*) echo "ERROR: invalid latestVersionCode in latest.json: '$CUR_LATEST_CODE'" >&2; exit 1 ;; esac

NEW_CODE=$((OLD_CODE + 1))
if [ "$NEW_CODE" -le "$CUR_LATEST_CODE" ]; then
  echo "ERROR: refusing to publish versionCode=$NEW_CODE because latest.json is already at latestVersionCode=$CUR_LATEST_CODE." >&2
  echo "Sync version.properties (versionCode >= $CUR_LATEST_CODE) before running release-apk.sh so existing installs are not downgraded or broken." >&2
  exit 1
fi

CUR_SERVER=$(jq -r '.serverUrl // ""' latest.json)
FINAL_SERVER="${SERVER_URL:-$CUR_SERVER}"
validate_https_url "$FINAL_SERVER"

MAJ=${OLD_NAME%%.*}; MIN=${OLD_NAME#*.}; MIN=${MIN%%.*}
if [ "$BUMP" = major ]; then NEW_NAME="$((MAJ + 1)).0"; else NEW_NAME="$MAJ.$((MIN + 1))"; fi
printf 'versionCode=%s\nversionName=%s\n' "$NEW_CODE" "$NEW_NAME" > version.properties
echo "version $OLD_NAME ($OLD_CODE) -> $NEW_NAME ($NEW_CODE)"

restore_version() { printf 'versionCode=%s\nversionName=%s\n' "$OLD_CODE" "$OLD_NAME" > version.properties; }

export MRHAPPY_SERVER_URL="$FINAL_SERVER"
export MRHAPPY_KEYS_DIR="$KEYS"
BUILD_LOG="$LOG_DIR/apk-build.log"
if ! ./gradlew :app:assembleRelease --no-daemon -q > "$BUILD_LOG" 2>&1; then
  tail -30 "$BUILD_LOG"
  restore_version
  echo "BUILD FAILED" >&2
  exit 1
fi

APK=app/build/outputs/apk/release/app-release.apk
BADGING=$("$BT/aapt" dump badging "$APK")
GOT_CODE=$(echo "$BADGING" | sed -n "s/^package: name='\([^']*\)' versionCode='\([0-9]*\)'.*/\2/p")
PKG=$(echo "$BADGING" | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
LABEL=$(echo "$BADGING" | sed -n "s/^application-label:'\(.*\)'/\1/p")
if [ "$PKG" != com.axzora.mrhappy ] || [ "$GOT_CODE" != "$NEW_CODE" ] || [ "$LABEL" != "Mr Happy Assistant" ]; then
  restore_version
  echo "ERROR: APK check failed: pkg=$PKG code=$GOT_CODE label=$LABEL" >&2
  exit 1
fi
echo "$BADGING" | grep -q "RECORD_AUDIO" || { restore_version; echo "ERROR: RECORD_AUDIO missing" >&2; exit 1; }
"$BT/apksigner" verify "$APK" || { restore_version; echo "ERROR: signature verify failed" >&2; exit 1; }
CERT=$("$BT/apksigner" verify --print-certs "$APK" | sed -n 's/.*certificate SHA-256 digest: //p' | head -1)
echo "signed by cert sha256 $CERT"

mkdir -p "$OUT"
NAME="MrHappyAssistant-$NEW_NAME.apk"
cp "$APK" "$OUT/$NAME"
SHA=$(sha256sum "$OUT/$NAME" | cut -d' ' -f1 | tr '[:upper:]' '[:lower:]')
if ! echo "$SHA" | grep -Eq '^[0-9a-f]{64}$'; then
  restore_version
  echo "ERROR: invalid SHA-256 digest: $SHA" >&2
  exit 1
fi

TAG="v$NEW_NAME"
APK_URL="https://github.com/$REPO/releases/download/$TAG/$NAME"
validate_https_url "$APK_URL"
[ -n "$NOTES" ] || NOTES="Mr Happy Assistant $NEW_NAME."

jq --argjson c "$NEW_CODE" --arg n "$NEW_NAME" --arg a "$APK_URL" --arg s "$FINAL_SERVER" \
   --arg notes "$NOTES" --arg sha "$SHA" \
   '.latestVersionCode=$c | .versionName=$n | .apkUrl=$a | .serverUrl=$s | .notes=$notes | .sha256=$sha' \
   latest.json > latest.json.tmp

if [ "$DRY" = 1 ]; then
  echo "dry run: built $OUT/$NAME (sha256 $SHA); nothing published"
  rm -f latest.json.tmp
  restore_version
  exit 0
fi

# Upload the GitHub Release APK asset BEFORE committing & pushing latest.json
# so clients never observe a manifest pointing to a 404 APK URL.
gh release create "$TAG" "$OUT/$NAME" --repo "$REPO" --target main \
  --title "Mr Happy Assistant $NEW_NAME (versionCode $NEW_CODE)" --notes "$NOTES" >/dev/null

mv latest.json.tmp latest.json
git add latest.json version.properties
git commit -qm "Release $NEW_NAME (versionCode $NEW_CODE)"
git push -q origin main
gh release upload "$TAG" latest.json --repo "$REPO" --clobber >/dev/null

echo "published: $APK_URL"
echo "manifest:  https://raw.githubusercontent.com/$REPO/main/latest.json"
jq -c . latest.json
