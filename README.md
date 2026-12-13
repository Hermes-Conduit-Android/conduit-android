# Conduit for Android

**Your self-hosted Hermes, in your pocket.**

Conduit is a native Kotlin client for [Hermes](https://hermes-agent.nousresearch.com) —
the agent server you run yourself. It's the Android port of
[Hermes Conduit for iOS](https://github.com/kaishi00/hermes-conduit) by kaishi00.
Your bots live on your machine; Conduit just talks to them. No Conduit cloud,
no account, nobody else's servers.

<p align="center"><em>你的 Hermes，裝進口袋裡。</em></p>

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

- **Self-hosted means yours.** Conduit connects to the Hermes dashboard you
  run. Your chats, files and history stay on your machine.
- **A bench of bots.** Every bot gets its own profile and personality — meet
  Conduit-chan, Mira, Piko, Riri and Default in the screenshots below. Switch
  in a tap, or put them all in one group room.
- **Pulse keeps track.** Morning briefs, follow-ups and reports arrive as
  cards from your own chats, and your ratings teach it what matters.
- **Reachable anywhere, your way.** Tailscale is the recommended path; a free
  Cloudflare Tunnel, your own domain or plain same Wi-Fi all work too. Sign
  in by password, QR scan, or a pasted `conduit://connect` link.
- **Phone-aware only if you say so.** Location and Health Connect are opt-in
  and sealed to your own server.
- **Speaks your language.** 14 languages, including a full Traditional
  Chinese UI.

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
- **14 languages**, offline chat cache, and push notifications through a
  relay you pair yourself (end-to-end encrypted).

## Install

Download the signed APK or AAB from
[Releases](https://github.com/twbluenaxela/conduit-android/releases) and
install it on **Android 8.0+**. There is no Play Store release yet — the Play
listing comes later.

## Connect to your Hermes

Conduit connects to a Hermes dashboard **you** run — it has no servers of
its own and collects nothing (see [Privacy](docs/PRIVACY.md)). To get
rolling:

1. Make sure the Hermes dashboard is running (with authentication on).
2. Open Conduit and tap **Need help connecting?** for the guided setup, or
   go straight to the address. **Recommended for now: Tailscale** (free
   for personal use) — install it on the Hermes machine and this phone,
   sign in to the same tailnet, and use the address Hermes shows you (its
   Serve URL or your machine's tailnet name). Same Wi-Fi, a free
   **Cloudflare Tunnel** (`cloudflared tunnel --url http://localhost:9119`
   on the Hermes machine), or **your own domain** work too — any HTTPS (or
   private-network `http://`) dashboard address is accepted.
3. Sign in with your dashboard username and password, scan the pairing QR
   from the sign-in screen, or paste a `conduit://connect` link from
   Hermes/your desktop to prefill it.

If the tunnel is behind **Cloudflare Access**, create a Zero Trust service
token and paste its Client ID and secret on the sign-in screen (or later
under **Settings > Connection**). The token is bound to that dashboard's
address and stored only on this device.

## Build from source

Needs JDK 17 and the Android SDK (`ANDROID_HOME`):

```sh
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### Testing & pull requests

Run the same automated checks CI runs before opening a PR:

```sh
./tools/check.sh            # repo/l10n/manifest checks + relay tests + Android unit tests, lint & debug build
./tools/check.sh --quick    # fast checks only (repo/l10n + relay, no Gradle)
```

Pull requests run path-filtered GitHub Actions checks (docs-only, `relay/`-only, and tooling PRs skip the Android build automatically).

Signed release builds (GitHub Releases now, Play later) are documented in
[docs/RELEASE-GITHUB.md](docs/RELEASE-GITHUB.md) and
[docs/PLAY-RELEASE.md](docs/PLAY-RELEASE.md).

## Project status

Pre-1.0 and moving fast: the full roadmap (plans 1–9) is largely built —
remaining work is mostly on-device verification and a tail of features
(GPT-Live voice, an optional self-hosted relay). See
[ROADMAP](docs/superpowers/ROADMAP.md) and
[TODO](docs/superpowers/TODO.md).

## Credits & license

Conduit for Android is licensed under the [MIT License](LICENSE).

Based on **Hermes Conduit for iOS** by
[kaishi00](https://github.com/kaishi00/hermes-conduit) (MIT — see
[NOTICE.md](NOTICE.md)). Android port by twbluenaxela. Icons: Lucide (ISC).
Not affiliated with or endorsed by Nous Research.
