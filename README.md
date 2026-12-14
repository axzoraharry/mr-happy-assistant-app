# Mr Happy Assistant — Android app

Android shell (Kotlin WebView) for **Mr Happy Assistant**, plus its over-the-air (OTA) update channel.

- Package: `com.axzora.mrhappy`
- The app loads the assistant UI live from the server URL, so UI changes arrive on the next open.
- On launch (and when returning to the app) it reads [`latest.json`](latest.json):

```json
{
  "latestVersionCode": 1,
  "versionName": "1.0",
  "apkUrl": "https://github.com/axzoraharry/mr-happy-assistant-app/releases/download/v1.0/MrHappyAssistant-1.0.apk",
  "serverUrl": "https://…trycloudflare.com/ultron",
  "notes": "…",
  "sha256": "…"
}
```

Manifest URLs (the app tries them in order):

1. https://raw.githubusercontent.com/axzoraharry/mr-happy-assistant-app/main/latest.json
2. https://github.com/axzoraharry/mr-happy-assistant-app/releases/latest/download/latest.json

If `serverUrl` changes, installed apps switch to it automatically. If `latestVersionCode` is higher than the
installed one, the app offers "Update available", downloads the APK and opens Android's installer
(the user taps Install).

Releases are built and published from the build box with `/workspace/mr-happy-logs/release-apk.sh`.
All releases are signed with the same release key (kept off-repo).

Hidden settings: long-press anywhere on the screen (or the top-left corner, or hold Back) to override the server URL.
