# Eddy

**Ask your AI assistant for an app. Eddy builds it, signs it with your own key and installs it on your phone.**

Eddy is an Android app that turns your phone into the build server for your own apps. Connect it to
Claude, ChatGPT or Gemini as an MCP connector, then just ask: *"make me an app that tracks where I parked"*.
The assistant writes the code, Eddy packages it **on the phone**, signs it with a key that never leaves the
device and installs a real Android app. Ask for a change and Eddy updates it, keeping its data.

No store in the middle, no third party signing your apps: you are the developer of your own software.

> Status: **0.1.0, early release.** It works every day on the author's phone; expect rough edges.
> Feedback and testers are very welcome (we are also looking for testers for the Play Store release).

## What it does

- **Web apps in seconds.** HTML/JS apps are wrapped into a native shell on the phone (about 100 ms), with
  extra powers through a JS bridge: reminders and notifications, home-screen widgets, share, camera,
  location, background tasks, data export/import.
- **Native apps** (Kotlin, Flutter, React Native/Expo) are built for free with GitHub Actions in *your*
  GitHub account, then downloaded, signed and installed by Eddy as soon as the build is ready.
- **Any APK**: `install_apk` installs an APK from a URL (e.g. F-Droid), re-signed with your key.
- **Updates without friction**: apps installed by Eddy update without a confirmation prompt (Android 12+).
- **Works with Claude, ChatGPT and Gemini** through the Model Context Protocol, with OAuth sign-in and a
  pairing code you approve on the phone.
- **15 languages.**

## How it works

```
assistant ──MCP──► relay ◄──WebSocket/long poll── Eddy (phone)
                                                    ├─ MCP server (tools: create_app, build_and_install, …)
                                                    ├─ packager (shell APK + your files)
                                                    ├─ signer (Android Keystore key, TEE/StrongBox)
                                                    └─ PackageInstaller
```

The phone is not reachable from the internet, so a small **relay** forwards MCP messages to it. Eddy ships
with a hosted relay (Cloudflare Worker, `relay-worker/`) that stores nothing and wakes the phone with a push
when needed. You can run your own: `relay/relay.py` (Python standard library only) behind any HTTPS
endpoint, then paste its URL in Eddy → Developer tools → Relay.

| Path | What |
|---|---|
| `eddy/` | The Android app: MCP server, packager, signer, installer, UI (Java). |
| `shell/` | The precompiled WebView shell that user web apps are built from. |
| `relay-worker/` | The hosted relay (Cloudflare Workers + Durable Objects). |
| `relay/relay.py` | Self-hosted relay, same protocol and sign-in flow. |

## Install

Download the APK from [Releases](../../releases) (or track it with [Obtainium](https://github.com/ImranR98/Obtainium)),
open Eddy and follow the setup. Then add Eddy to your assistant from the connect panel:

- **Claude**: one tap ("Add to Claude").
- **ChatGPT**: Plugins → Add → Add a custom MCP server, paste the URL.
- **Gemini**: from a computer, gemini.google.com/devmode → Create new, paste the URL.

Each assistant shows a code: allow it in Eddy.

Requirements: Android 9+ (Android 12+ recommended for silent updates).

## Build

```bash
./gradlew :eddy:assembleDebug        # includes the :shell APK
adb install -r eddy/build/outputs/apk/debug/eddy-debug.apk
```

Release builds are signed only if `~/.config/eddy/release.properties` exists (`storeFile`, `storePassword`,
`keyAlias`, `keyPassword`); otherwise they are left unsigned.

The hosted relay: `cd relay-worker && npx wrangler deploy` (needs the `FCM_SERVICE_ACCOUNT` secret for push
wake-ups; without it the phone simply stays connected).

## Privacy and security

- Your signing key is generated in the phone's secure hardware and cannot be exported.
- App sources stay on the phone (and in your own GitHub repository for native builds).
- The relay forwards messages and stores no app data; an assistant can reach your phone only after you
  approve its pairing code in Eddy. *Revoke access* in Eddy disconnects every assistant.

## License

[Apache License 2.0](LICENSE)
