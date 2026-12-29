# Mr Happy Assistant — Android App

Android shell (Kotlin WebView) for **Mr Happy Assistant**, plus its over-the-air (OTA) update manifest and release scripts.

- **Package:** `com.axzora.mrhappy`
- **Min / Target / Compile SDK:** 24 / 34 / 34
- **Architecture:** Loads the assistant UI live over HTTPS from `serverUrl`, and checks `latest.json` on launch/resume for tunnel URL changes or newer signed APK releases.

---

## Versioning & OTA Channel Status (`v2` Shell vs. Live `v17` Offline APK)

> **Important:** Do **not** downgrade `latest.json`.

This repository currently tracks two distinct lines:

1. **Repository source ([`version.properties`](version.properties)):** `versionCode=2` (`versionName=1.1`) — the thin Kotlin WebView shell built from this repository.
2. **Live OTA channel ([`latest.json`](latest.json)):** `latestVersionCode=17` (`versionName=2.1.10-offline`) — the live offline-capable APK currently served to installed devices.

Because `latest.json` is fetched by live v17 installations, [`scripts/release-apk.sh`](scripts/release-apk.sh) enforces a strict monotonic guard (`NEW_CODE > latestVersionCode`) and **refuses** to publish a lower `versionCode` (such as `2 → 3`) that would overwrite `latestVersionCode=17`. Before publishing a new APK from this repo to the live OTA channel, explicitly sync `version.properties` so `versionCode >= latestVersionCode` and sign with the same release keystore.

---

## Security Model

- **HTTPS-only transport:** `android:usesCleartextTraffic="false"`, `network_security_config.xml` disallows cleartext globally, WebView enforces `MIXED_CONTENT_NEVER_ALLOW` and disables third-party cookies, and both manifest/server URLs reject `http://`.
- **Verified OTA pipeline ([`OtaSecurity.kt`](app/src/main/java/com/axzora/mrhappy/OtaSecurity.kt)):**
  - Enforces `https://` and a strict GitHub host allowlist (`github.com`, `objects.githubusercontent.com`, `release-assets.githubusercontent.com`, `raw.githubusercontent.com`) on the initial URL **and** every redirect hop (max 8 redirects).
  - Requires a valid 64-character hexadecimal `sha256` checksum (fails closed if missing, blank, or malformed).
  - Bounds manifest downloads to `256 KB` and APK downloads to `150 MB`, deleting partial/failed APKs on error.
  - Verifies downloaded APKs via `PackageManager.getPackageArchiveInfo()` before launching the installer: `packageName` must equal `com.axzora.mrhappy` **and** signing certificate SHA-256 digests must match the installed app.
- **WebView isolation ([`WebSecurity.kt`](app/src/main/java/com/axzora/mrhappy/WebSecurity.kt)):**
  - Microphone (`RESOURCE_AUDIO_CAPTURE`) is granted only when both `request.origin` and the main-frame URL match the trusted HTTPS `serverUrl` (exact `https` scheme, host, and port).
  - Foreign main-frame links open in the external browser and never fall back to loading inside WebView; foreign subframes are blocked.
  - Non-HTTP(S) URIs are restricted to main-frame navigations with a user gesture and an explicit allowlist (`tel`, `mailto`, `sms`, `geo`), rejecting `file:`, `content:`, `intent:`, and unknown schemes.
- **Backup & storage isolation:** `allowBackup="false"` with Android 12+ `data_extraction_rules.xml` and `full_backup_content.xml`, and `FileProvider` restricted to internal `cache/updates/`.

---

## Prerequisites

- **JDK 17+** (`JAVA_HOME`)
- **Android SDK** with Platform 34 and Build-Tools 34.0.0 (`ANDROID_HOME`)
- For release scripts: `jq`, `gh` CLI (authenticated), `sha256sum`, `flock`

---

## Building, Testing, and Linting

### Run JVM Unit Tests, Debug APK Build, and Android Lint

```bash
./gradlew :app:testDebugUnitTest :app:assembleDebug :app:lintDebug --no-daemon
```

- Debug APK output: `app/build/outputs/apk/debug/app-debug.apk`
- Unit tests live in [`app/src/test/java/com/axzora/mrhappy/`](app/src/test/java/com/axzora/mrhappy/) and cover OTA URL/redirect allowlisting, mandatory SHA-256 checks, bounded reads, signing-cert verification, WebView origin matching, and URI scheme allowlisting.

### Release Builds & Signing

Release builds (`:app:assembleRelease`) **fail by default** if `keystore.properties` or the keystore file is missing, preventing accidental unsigned release builds.

Create an off-repo directory (never commit keys to git) containing your `.jks` keystore and `keystore.properties`:

```properties
storeFile=mrhappy-release.jks
storePassword=YOUR_STORE_PASSWORD
keyAlias=YOUR_KEY_ALIAS
keyPassword=YOUR_KEY_PASSWORD
```

Then build a signed release APK:

```bash
export MRHAPPY_KEYS_DIR=/path/to/mr-happy-keys
./gradlew :app:assembleRelease --no-daemon
```

For local unsigned release smoke testing only:

```bash
./gradlew :app:assembleRelease -PallowUnsignedRelease=true --no-daemon
```

---

## Environment Variables

| Variable | Used By | Purpose |
| :--- | :--- | :--- |
| `ANDROID_HOME` | Gradle & `release-apk.sh` | Path to Android SDK root |
| `JAVA_HOME` | Gradle & `release-apk.sh` | Path to JDK 17+ |
| `MRHAPPY_KEYS_DIR` | Gradle & `release-apk.sh` | Directory containing `keystore.properties` and release keystore |
| `MRHAPPY_SERVER_URL` | Gradle | Override baked-in `BuildConfig.DEFAULT_SERVER_URL` (must be `https://`) |
| `MRHAPPY_REPO_DIR` | `scripts/*.sh` | Override repo checkout directory (defaults to repo root) |
| `MRHAPPY_REPO` | `scripts/*.sh` | GitHub `owner/repo` slug (default: `axzoraharry/mr-happy-assistant-app`) |
| `MRHAPPY_LOG_DIR` | `scripts/*.sh` | Directory for `.release-apk.lock` and `apk-build.log` |
| `MRHAPPY_OUT_DIR` | `release-apk.sh` | Directory for exported release APKs |
| `MRHAPPY_BUILD_TOOLS` | `release-apk.sh` | Path to Android SDK build-tools containing `aapt` and `apksigner` |

---

## OTA Manifest & Scripts

The app fetches `latest.json` from these URLs in order:

1. `https://raw.githubusercontent.com/axzoraharry/mr-happy-assistant-app/main/latest.json`
2. `https://github.com/axzoraharry/mr-happy-assistant-app/releases/latest/download/latest.json`

Manifest schema:

```json
{
  "latestVersionCode": 17,
  "versionName": "2.1.10-offline",
  "apkUrl": "https://github.com/axzoraharry/mr-happy-assistant-app/releases/download/v2.1.10/MrHappy-offline-v2.1.10.apk",
  "serverUrl": "https://example.ngrok-free.dev/ultron",
  "notes": "Release notes",
  "sha256": "<64 lowercase hex characters>"
}
```

- **Update server URL only:** `./scripts/update-app-manifest.sh https://your-tunnel.example/ultron`
- **Publish a new signed release:** `./scripts/release-apk.sh [--minor|--major] [--notes "..."] [--server-url https://...] [--dry-run]`
  - Uploads the GitHub Release APK asset **before** committing and pushing `latest.json` + `version.properties`.

---

## Accessing App Settings

- Tap **Server settings** on the offline / status screen, or hold the hardware/navigation **Back** button (or press **Menu**) to view app version info, override the HTTPS server URL, switch back to automatic manifest tracking, or manually **Check updates** (with immediate status feedback).
- Normal text selection and copy/paste in the WebView remain unobstructed.
