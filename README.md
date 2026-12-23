# Conduit for Android

Conduit is a native Kotlin client for [Hermes](https://hermes-agent.nousresearch.com),
the agent server you run yourself. It's the Android port of
[Hermes Conduit for iOS](https://github.com/kaishi00/hermes-conduit) by kaishi00.
Your bots live on your machine; Conduit just talks to them. There is no Conduit
cloud and no account.

<p align="center">
  <a href="https://discord.gg/JCJCSqnktV">
    <img src="https://img.shields.io/badge/Join%20our%20Discord-5865F2?style=for-the-badge&logo=discord&logoColor=white" alt="Join our Discord">
  </a>
</p>

<p align="center">
  <a href="https://github.com/twbluenaxela/conduit-android/blob/master/docs/media/conduit-launch.mp4">
    <img src="docs/play/assets/promo-launch.png" alt="Conduit launch film" width="720">
  </a>
</p>

<p align="center"><sub>▶ Watch the 27-second launch film</sub></p>

<p align="center">
  <img src="docs/play/assets/mascot-512.png" alt="Conduit-chan, the Conduit mascot" width="150">
  &nbsp;&nbsp;&nbsp;
  <img src="docs/play/assets/icon-512.png" alt="Conduit app icon" width="150">
</p>

## Why Conduit

- Conduit connects to the Hermes dashboard you run. Your chats, files and
  history stay on your machine.
- Every bot gets its own profile and personality. Meet Conduit-chan, Mira,
  Piko, Riri and Default in the screenshots below. Switch in a tap, or put
  them all in one group room.
- Pulse arrives as cards from your own chats: morning briefs, follow-ups
  and reports. Your ratings teach it what matters.
- Tailscale is the recommended path. A free Cloudflare Tunnel, your own
  domain, or the same Wi-Fi also work. Sign in by password, QR scan, or a
  pasted `conduit://connect` link.
- Location and Health Connect are opt-in and sealed to your own
  server.
- 14 locales ship with the app. Chinese (Simplified and Traditional) is
  nearly complete; other languages fall back to English for strings that
  have no translation yet (see
  [localization status](docs/superpowers/L10N-untranslated.md)).

## Screenshots

<table>
  <tr>
    <td align="center"><img src="docs/play/assets/screenshots/06-chats-demo.png" alt="Chats" width="270"><br><sub>Chats</sub></td>
    <td align="center"><img src="docs/play/assets/screenshots/07-chat.png" alt="Conversation" width="270"><br><sub>Conversation</sub></td>
    <td align="center"><img src="docs/play/assets/screenshots/08-pulse.png" alt="Pulse" width="270"><br><sub>Pulse</sub></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/play/assets/screenshots/09-bots.png" alt="Bots" width="270"><br><sub>Bots</sub></td>
    <td align="center"><img src="docs/play/assets/screenshots/01-signin.png" alt="Sign-in" width="270"><br><sub>Sign-in</sub></td>
    <td align="center"><img src="docs/play/assets/screenshots/10-settings.png" alt="Settings" width="270"><br><sub>Settings</sub></td>
  </tr>
</table>

## Features

- **Chat** — streaming replies with Markdown, tool steps, approvals and
  clarify cards, attachments (photo/camera/file), quote/react/copy, steer &
  queue, branch/pin/archive, slash commands, and a context meter.
- **Pulse** — Hermes brings things up as cards: morning briefs, follow-ups,
  and reports, with ratings that teach it what matters. Pulse's own chat
  stays hidden behind the Pulse screen, like on iOS.
- **Bots & groups** — Bots Home with pictures and categories, bot chats,
  mention bots with `@`, group rooms with lead routing, turn limits and
  shared files.
- **Voice** — dictation (phone recognizer or your Hermes server), Read
  Aloud, wake phrase, and live voice conversations: Classic, Gemini Live,
  Qwen Live, Grok Live, and Local Live through your own speech server.
- **Calls from Hermes** — Hermes can ring your phone like a real call
  (native Telecom integration), with per-bot ringtones and auto-answer.
- **Tasks & files** — Kanban boards, scheduled jobs and cron runs, Pulse,
  Artifacts browser, and project/workspace file browsing.
- **Your phone, with permission** — opt-in Location (including Walking past
  shop watches) and Health Connect sync, sealed to your own server.
- **14 locales** (Chinese nearly complete; other languages fall back to
  English where untranslated, see
  [localization status](docs/superpowers/L10N-untranslated.md)), offline
  chat cache, and push notifications via FCM through a paired relay,
  UnifiedPush through a distributor, or Direct Connection to your Hermes
  host (end-to-end encrypted when pairing encryption is set up; otherwise
  plaintext).

## Install

Download the signed APK or AAB from
[Releases](https://github.com/twbluenaxela/conduit-android/releases) and
install it on **Android 8.0+**. There is no Play Store release yet.

Before you install a download, verify it against `checksums-sha256.txt`
on the release page (see [signed releases](docs/RELEASE-GITHUB.md)). Once
installed, Conduit can also update itself from GitHub Releases under
**Settings > App > Updates** (see [Features](docs/FEATURES.md#in-app-updates)).

## Connect to your Hermes

Conduit connects to a Hermes dashboard **you** run. It has no servers of
its own and collects nothing (see [Privacy](docs/PRIVACY.md)).

1. Make sure the Hermes dashboard is running (with authentication on).
2. Open Conduit and tap **Need help connecting?** for the guided setup, or
   go straight to the address. **Recommended for now: Tailscale** (free
   for personal use); install it on the Hermes machine and this phone,
   sign in to the same tailnet, and use the address Hermes shows you (its
   Serve URL or your machine's tailnet name). Same Wi-Fi, a free
   **Cloudflare Tunnel** (`cloudflared tunnel --url http://localhost:9119`
   on the Hermes machine), or **your own domain** work too. Conduit accepts
   any HTTPS (or private-network `http://`) dashboard address.
3. Sign in with your dashboard username and password, scan the pairing QR
   from the sign-in screen, or paste a `conduit://connect` link from
   Hermes/your desktop to prefill it.

If the tunnel is behind **Cloudflare Access**, create a Zero Trust service
token and paste its Client ID and secret on the sign-in screen (or later
under **Settings > Connection**). The token is bound to that dashboard's
address and stored only on this device. For another reverse proxy that checks
a header, use **Extra headers** in the same two places.

For optional push, see [relay setup](relay/README.md). Direct Connection
needs no relay.

## Build from source

Needs JDK 17 and the Android SDK (`ANDROID_HOME`):

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Testing & pull requests

Run the same check groups CI runs before opening a PR: repo/l10n/manifest
checks, relay tests, and Android unit tests + lint + debug build. CI invokes
Gradle in separate steps with higher heap flags, so a resource failure can
differ by machine (see [Development](docs/DEVELOPMENT.md)):

```sh
./tools/check.sh            # repo/l10n/manifest checks + relay tests + Android unit tests, lint & debug build
./tools/check.sh --quick    # fast checks only (repo/l10n + relay, no Gradle)
```

Pull requests run path-filtered GitHub Actions checks (docs-only, `relay/`-only, and tooling PRs skip the Android build automatically).

Signed release builds (GitHub Releases now, Play later) are documented in
[docs/RELEASE-GITHUB.md](docs/RELEASE-GITHUB.md) and
[docs/PLAY-RELEASE.md](docs/PLAY-RELEASE.md).

## Documentation

- [Features](docs/FEATURES.md) — user & operator guide: sign-in, deep
  links, chat, voice, calls, phone data, updates.
- [Architecture](docs/ARCHITECTURE.md) — package map and transport notes.
- [Development](docs/DEVELOPMENT.md) — build, checks, and tooling details.
- [Contributing](CONTRIBUTING.md) — prerequisites, checks, and PR flow.
- [Push relay](relay/README.md) — optional FCM relay runbook.
- [GitHub releases](docs/RELEASE-GITHUB.md) — signed builds and publishing.
- [Play release](docs/PLAY-RELEASE.md) — Play publishing checklist.
- [Privacy](docs/PRIVACY.md) — what Conduit sends, and where.
- [Port audit](docs/PORT-AUDIT.md) — dated Android-vs-iOS gap list with
  code evidence.

## Project status

Pre-1.0: the full roadmap (plans 1–9) is largely built. Remaining work is
GPT-Live voice, Hermes speech streaming (`speak-stream`), a Quick
Settings tile, Assistant app actions, outgoing calls, plus on-device
verification. The self-hosted relay is built but optional, because Direct
Connection needs no relay. See
[ROADMAP](docs/superpowers/ROADMAP.md) and
[TODO](docs/superpowers/TODO.md). To contribute or dig deeper, see
[CONTRIBUTING](CONTRIBUTING.md) and
[Architecture](docs/ARCHITECTURE.md).

## Credits & license

Conduit for Android is licensed under the [MIT License](LICENSE).

Based on **Hermes Conduit for iOS** by
[kaishi00](https://github.com/kaishi00/hermes-conduit) (MIT — see
[NOTICE.md](NOTICE.md)). Android port by twbluenaxela. Icons: Lucide (ISC).
Not affiliated with or endorsed by Nous Research.
